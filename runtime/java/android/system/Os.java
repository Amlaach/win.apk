// android.system.Os — POSIX syscall facade. AOSP:
//   https://cs.android.com/android/platform/superproject/main/+/main:libcore/luni/src/main/java/android/system/Os.java
// We bridge stat/lstat/fstat to NIO BasicFileAttributes; signal/sigprocmask
// callers either get an ENOENT-shaped exception or a no-op, whichever is
// safer for the caller. CleanCacheWorker uses lstat to safely traverse
// symlinks under the cache dir; it tolerates ErrnoException.
package android.system;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;

public class Os {
    public Os() {}

    /** lstat — stat the *link* itself, not the target. AOSP throws
     *  ErrnoException on missing. */
    public static StructStat lstat(String path) throws ErrnoException {
        return stat("lstat", path, LinkOption.NOFOLLOW_LINKS);
    }

    /** stat — like lstat, but follows symlinks. */
    public static StructStat stat(String path) throws ErrnoException {
        return stat("stat", path);
    }

    /** Win.apk: the file system's "unix" view (the java.base overlay's
     *  sun.nio.fs.WinApkPosixFileAttributeView), which gives the mode, owner,
     *  device and inode the guest shim's stat gives for the same file, so that
     *  java.nio, Os and native code agree. A JVM without that view (a plain JDK)
     *  gets the type and java.io's access bits. */
    private static StructStat stat(String call, String path, LinkOption... options) throws ErrnoException {
        if (path == null) throw new ErrnoException(call, OsConstants.ENOENT);
        File f = new File(path);
        try {
            Path p = f.toPath();
            StructStat s = new StructStat();
            if (p.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                java.util.Map<String, Object> a = Files.readAttributes(p, "unix:*", options);
                s.st_dev = (Long) a.get("dev");
                s.st_ino = (Long) a.get("ino");
                s.st_mode = (Integer) a.get("mode");
                s.st_nlink = (Integer) a.get("nlink");
                s.st_uid = (Integer) a.get("uid");
                s.st_gid = (Integer) a.get("gid");
                s.st_size = (Long) a.get("size");
                s.st_blksize = 4096;
                s.st_blocks = (s.st_size + 511) / 512;
                // The shim's st_ctime is the CRT's, which on Windows is the creation time ("ctime").
                times(s, (FileTime) a.get("lastAccessTime"), (FileTime) a.get("lastModifiedTime"),
                      (FileTime) a.get("ctime"));
                return s.times();
            }
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, options);
            s.st_size  = a.size();
            times(s, a.lastAccessTime(), a.lastModifiedTime(), a.creationTime());
            if (a.isSymbolicLink())            s.st_mode |= OsConstants.S_IFLNK;
            else if (a.isDirectory())          s.st_mode |= OsConstants.S_IFDIR;
            else if (a.isRegularFile())        s.st_mode |= OsConstants.S_IFREG;
            if (f.canRead())  s.st_mode |= 0400;
            if (f.canWrite()) s.st_mode |= 0200;
            if (f.canExecute()) s.st_mode |= 0100;
            return s.times();
        } catch (java.nio.file.NoSuchFileException nse) {
            throw new ErrnoException(call, OsConstants.ENOENT);
        } catch (IOException ioe) {
            throw new ErrnoException(call, OsConstants.EIO);
        }
    }

    /** st_*time and st_*time_nsec, with the milliseconds Windows keeps as nanoseconds. */
    private static void times(StructStat s, FileTime atime, FileTime mtime, FileTime ctime) {
        s.st_atime = Math.floorDiv(atime.toMillis(), 1000L);
        s.st_mtime = Math.floorDiv(mtime.toMillis(), 1000L);
        s.st_ctime = Math.floorDiv(ctime.toMillis(), 1000L);
        s.st_atime_nsec = Math.floorMod(atime.toMillis(), 1000L) * 1_000_000L;
        s.st_mtime_nsec = Math.floorMod(mtime.toMillis(), 1000L) * 1_000_000L;
        s.st_ctime_nsec = Math.floorMod(ctime.toMillis(), 1000L) * 1_000_000L;
    }

    // --- process environment ---------------------------------------------
    // AOSP (libcore/luni/src/main/java/android/system/Os.java, verified
    // against LineageOS/android_libcore lineage-21.0):
    //   :232  public static String getenv(String name) { return Libcore.os.getenv(name); }
    //   :675  public static void setenv(String name, String value, boolean overwrite) throws ErrnoException
    //   :973  public static void unsetenv(String name) throws ErrnoException
    //
    // setenv RETURNS VOID. Ours previously returned int, so an app compiled
    // against the real SDK emits `invokestatic ...(Ljava/lang/String;
    // Ljava/lang/String;Z)V` and got NoSuchMethodError -- the return type is
    // part of the method descriptor. Measured 2026-07-30: that aborted
    // AnkiDroid's AnkiDroidApp.onCreate, so its late-set singletons stayed
    // null and its IntentHandler trampoline could not route onward.
    //
    // These route to the environment the app's NATIVE code reads (NativeOs ->
    // native_os.cpp -> the shim's __macapk_guest_setenv/getenv/unsetenv, the
    // guest's Bionic `environ`; gate MACAPK_GUEST_ENV_MUTABLE, whose 0 is host
    // setenv(3) as before), not to System.getenv(): the JVM's env map is an
    // immutable startup snapshot that native code cannot observe, and
    // configuring native code is the whole purpose of this API.
    public static String getenv(String name) {
        if (name == null) return null;
        try { return com.macapk.loader.NativeOs.getenv(name); }
        catch (Throwable t) { return System.getenv(name); }
    }

    public static void setenv(String name, String value, boolean overwrite) throws ErrnoException {
        int r = com.macapk.loader.NativeOs.setenv(name, value, overwrite);
        if (r < 0) throw new ErrnoException("setenv", -r);
    }

    public static void unsetenv(String name) throws ErrnoException {
        int r = com.macapk.loader.NativeOs.unsetenv(name);
        if (r < 0) throw new ErrnoException("unsetenv", -r);
    }
    /** AOSP Os.chmod / fchmod -> Libcore.os (chmod(2)), through java.nio's posix view where the
     *  file system has one. Win.apk's (the java.base overlay's WinApkPosixFileAttributeView) keeps
     *  owner-write as the file's read-only attribute, as the guest shim's chmod does, and accepts
     *  the other bits without keeping them, as a FAT sdcard does on a device. Key Mapper's
     *  start-up ran it on its own files directory and died on the missing method. */
    public static void chmod(String path, int mode) throws ErrnoException {
        if (path == null) throw new ErrnoException("chmod", OsConstants.EINVAL);
        java.nio.file.Path p = java.nio.file.Paths.get(path);
        if (!java.nio.file.Files.exists(p)) throw new ErrnoException("chmod", OsConstants.ENOENT);
        try {
            if (p.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                java.util.Set<java.nio.file.attribute.PosixFilePermission> perms =
                        java.util.EnumSet.noneOf(java.nio.file.attribute.PosixFilePermission.class);
                java.nio.file.attribute.PosixFilePermission[] bits = {
                    java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE,
                    java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE,
                    java.nio.file.attribute.PosixFilePermission.OTHERS_READ,
                    java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE,
                    java.nio.file.attribute.PosixFilePermission.GROUP_WRITE,
                    java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                };
                for (int i = 0; i < bits.length; i++) if ((mode & (1 << i)) != 0) perms.add(bits[i]);
                java.nio.file.Files.setPosixFilePermissions(p, perms);
            }
        } catch (java.io.IOException | UnsupportedOperationException e) {
            throw new ErrnoException("chmod", OsConstants.EACCES);
        }
    }

    // rename, remove, mkdir, fsync, pread, getppid: the libcore calls apps make in place of java.io
    // (OkHttp's and Okio's file system, crash reporters, SQLite wrappers). They were missing, a
    // NoSuchMethodError where an app reached one; each maps what failed to the errno a device gives.
    private static int errnoOf(java.io.IOException e) {
        if (e instanceof java.nio.file.NoSuchFileException) return OsConstants.ENOENT;
        if (e instanceof java.nio.file.FileAlreadyExistsException) return OsConstants.EEXIST;
        if (e instanceof java.nio.file.DirectoryNotEmptyException) return OsConstants.ENOTEMPTY;
        if (e instanceof java.nio.file.NotDirectoryException) return OsConstants.ENOTDIR;
        if (e instanceof java.nio.file.AccessDeniedException) return OsConstants.EACCES;
        return OsConstants.EIO;
    }
    public static void rename(String oldPath, String newPath) throws ErrnoException {
        if (oldPath == null || newPath == null) throw new ErrnoException("rename", OsConstants.EINVAL);
        try {
            java.nio.file.Files.move(java.nio.file.Paths.get(oldPath), java.nio.file.Paths.get(newPath),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (java.io.IOException e) {
            throw new ErrnoException("rename", errnoOf(e), e);
        }
    }
    public static void remove(String path) throws ErrnoException {
        if (path == null) throw new ErrnoException("remove", OsConstants.EINVAL);
        try {
            java.nio.file.Files.delete(java.nio.file.Paths.get(path));
        } catch (java.io.IOException e) {
            throw new ErrnoException("remove", errnoOf(e), e);
        }
    }
    public static void unlink(String path) throws ErrnoException {
        if (path != null && new java.io.File(path).isDirectory()) throw new ErrnoException("unlink", OsConstants.EISDIR);
        try { remove(path); } catch (ErrnoException e) { throw new ErrnoException("unlink", e.errno, e); }
    }
    public static void mkdir(String path, int mode) throws ErrnoException {
        if (path == null) throw new ErrnoException("mkdir", OsConstants.EINVAL);
        try {
            java.nio.file.Files.createDirectory(java.nio.file.Paths.get(path));
        } catch (java.io.IOException e) {
            throw new ErrnoException("mkdir", errnoOf(e), e);
        }
    }
    public static void fsync(java.io.FileDescriptor fd) throws ErrnoException {
        if (fd == null || !fd.valid()) throw new ErrnoException("fsync", OsConstants.EBADF);
        try { fd.sync(); } catch (java.io.SyncFailedException e) { throw new ErrnoException("fsync", OsConstants.EIO, e); }
    }
    public static void fdatasync(java.io.FileDescriptor fd) throws ErrnoException {
        try { fsync(fd); } catch (ErrnoException e) { throw new ErrnoException("fdatasync", e.errno, e); }
    }
    /** pread(2): a read at `offset` that leaves the descriptor's position where it was. */
    public static int pread(java.io.FileDescriptor fd, byte[] bytes, int byteOffset, int byteCount, long offset)
            throws ErrnoException, java.io.InterruptedIOException {
        synchronized (fd) {
            long at = lseek(fd, 0, OsConstants.SEEK_CUR);
            lseek(fd, offset, OsConstants.SEEK_SET);
            try {
                return read(fd, bytes, byteOffset, byteCount);
            } finally {
                lseek(fd, at, OsConstants.SEEK_SET);
            }
        }
    }
    public static int pwrite(java.io.FileDescriptor fd, byte[] bytes, int byteOffset, int byteCount, long offset)
            throws ErrnoException, java.io.InterruptedIOException {
        synchronized (fd) {
            long at = lseek(fd, 0, OsConstants.SEEK_CUR);
            lseek(fd, offset, OsConstants.SEEK_SET);
            try {
                return write(fd, bytes, byteOffset, byteCount);
            } finally {
                lseek(fd, at, OsConstants.SEEK_SET);
            }
        }
    }
    /** The parent of an app process is the zygote; here whatever started the runtime, or 1 (init). */
    public static int getppid() {
        return ProcessHandle.current().parent().map(p -> (int) p.pid()).orElse(1);
    }
    public static int geteuid() { return getuid(); }
    public static int getegid() { return getgid(); }

    public static void fchmod(java.io.FileDescriptor fd, int mode) throws ErrnoException {
        if (fd == null || !fd.valid()) throw new ErrnoException("fchmod", OsConstants.EBADF);
        // The descriptor names no path here, so its mode is left as it is (native code's fchmod,
        // which has the path, keeps owner-write: the guest shim's g_fchmod).
    }

    /** AOSP Os.chown / lchown / fchown (chown(2)): an app's files are its own (stat's st_uid
     *  and st_gid, java.nio's owner, are getuid()). To its own uid and gid, or -1 (unchanged),
     *  a chown succeeds and changes nothing; to anyone else it is EPERM, as for an app on a
     *  phone. The guest shim's chown answers the same. */
    public static void chown(String path, int uid, int gid) throws ErrnoException {
        chown("chown", path, uid, gid);
    }
    public static void lchown(String path, int uid, int gid) throws ErrnoException {
        chown("lchown", path, uid, gid, LinkOption.NOFOLLOW_LINKS);
    }
    public static void fchown(java.io.FileDescriptor fd, int uid, int gid) throws ErrnoException {
        if (fd == null || !fd.valid()) throw new ErrnoException("fchown", OsConstants.EBADF);
        checkOwnIds("fchown", uid, gid);
    }
    private static void chown(String call, String path, int uid, int gid, LinkOption... options)
            throws ErrnoException {
        if (path == null) throw new ErrnoException(call, OsConstants.EINVAL);
        if (!Files.exists(new File(path).toPath(), options)) throw new ErrnoException(call, OsConstants.ENOENT);
        checkOwnIds(call, uid, gid);
    }
    private static void checkOwnIds(String call, int uid, int gid) throws ErrnoException {
        if ((uid != -1 && uid != getuid()) || (gid != -1 && gid != getgid()))
            throw new ErrnoException(call, OsConstants.EPERM);
    }

    public static String gethostname() {
        try { return java.net.InetAddress.getLocalHost().getHostName(); }
        catch (Throwable t) { return "localhost"; }
    }
    /** The app's uid, as on a device: Os.getuid() is Process.myUid(), and the owner
     *  and group of its files (stat, java.nio's posix view). */
    public static int getuid() { return android.os.Process.myUid(); }
    public static int getgid() { return android.os.Process.myUid(); }
    public static int getpid() { return (int) ProcessHandle.current().pid(); }
    /** AOSP Os.gettid (libcore Linux_gettid -> gettid(2)); android.os.Process.myTid()
     *  is defined as this on Android, so both answer the same id here. Play Store's
     *  signed-out screen called it from its main thread (NoSuchMethodError). */
    public static int gettid() { return android.os.Process.myTid(); }

    /** AOSP Os.prctl (libcore Linux_prctl -> prctl(2)). macOS has no prctl, and
     *  the options apps reach it for are Linux process attributes with no host
     *  equivalent -- PR_SET_DUMPABLE (toggles core-dump/ptrace eligibility, which
     *  Google Play services' Application sets to 1 to "enable native stack dump
     *  capture") and the like. Report success (0) the way the syscall would on a
     *  device so the caller proceeds; we do not actually change the host
     *  process's dumpability (and must not make ourselves non-debuggable).
     *  PR_GET_DUMPABLE answers the Linux default (1 = dumpable). This is a
     *  faithful no-op surface, not a bypass: no anti-debug is defeated, because
     *  the caller here is ENABLING dumpability, not hardening. */
    public static int prctl(int option, long arg2, long arg3, long arg4, long arg5)
            throws ErrnoException {
        if (option == OsConstants.PR_GET_DUMPABLE) return 1;
        return 0;
    }

    /** AOSP Os.readlink (API 21): the target path of a symlink. libcore's
     *  Linux.readlink is readlink(2) (libcore/luni/src/main/native/
     *  libcore_io_Linux.cpp Linux_readlink: readlink(), throwing ErrnoException
     *  "readlink" on failure), so a path that is NOT a symlink fails with EINVAL,
     *  a missing one with ENOENT, a path through a regular file with ENOTDIR.
     *  This used to hand back the path itself for all three, which is a
     *  different, wrong fact: RetroArch's RetroActivityCommon.cleanupSymlinks
     *  deletes every file in its cores dir whose readlink does not throw, so
     *  each launch deleted every core the user had downloaded.
     *  MACAPK_OS_READLINK_ERRNO=0 restores the old answer. */
    public static String readlink(String path) throws android.system.ErrnoException {
        if (path == null) throw new NullPointerException("path == null");
        final java.nio.file.Path p;
        try {
            p = java.nio.file.Paths.get(path);
        } catch (java.nio.file.InvalidPathException e) {
            throw new ErrnoException("readlink", OsConstants.ENOENT);
        }
        try {
            if (java.nio.file.Files.isSymbolicLink(p)) {
                return java.nio.file.Files.readSymbolicLink(p).toString();
            }
            if (java.nio.file.Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                throw new ErrnoException("readlink", OsConstants.EINVAL);
            }
            // Missing: ENOTDIR when an existing ancestor is not a directory
            // (path resolution fails there), otherwise ENOENT.
            for (java.nio.file.Path a = p.getParent(); a != null; a = a.getParent()) {
                if (java.nio.file.Files.exists(a)) {
                    if (!java.nio.file.Files.isDirectory(a)) {
                        throw new ErrnoException("readlink", OsConstants.ENOTDIR);
                    }
                    break;
                }
            }
            throw new ErrnoException("readlink", OsConstants.ENOENT);
        } catch (java.nio.file.AccessDeniedException e) {
            throw new ErrnoException("readlink", OsConstants.EACCES);
        } catch (IOException e) {
            throw new ErrnoException("readlink", OsConstants.EIO);
        }
    }



    // --- raw-fd operations (JNI via com.macapk.loader.NativeOs -> Darwin libc). ---
    // The int fd lives in java.io.FileDescriptor's private `fd` field; the runtime
    // launches HotSpot with --add-opens=java.base/java.io=ALL-UNNAMED so reflection
    // reaches it. Added v735.
    private static final java.lang.reflect.Field FD_FIELD = fdField();
    private static java.lang.reflect.Field fdField() {
        try { java.lang.reflect.Field f = java.io.FileDescriptor.class.getDeclaredField("fd");
              f.setAccessible(true); return f; } catch (Throwable t) { return null; }
    }
    // On Windows the JDK's FileDescriptor holds a HANDLE; NativeOs bridges it
    // to the descriptor numbers native code uses.
    private static int fdOf(java.io.FileDescriptor fd) {
        return com.macapk.loader.NativeOs.fdOf(fd);
    }
    private static java.io.FileDescriptor newFd(int fd) {
        return com.macapk.loader.NativeOs.wrap(fd);
    }

    /** AOSP libcore Os.open (libcore/luni/src/main/java/android/system/Os.java):
     *  "public static FileDescriptor open(String path, int flags, int mode)
     *   throws ErrnoException". `flags` carries the caller's bionic O_* bits;
     *  the native side translates them to Darwin's before open(2). Returns a
     *  FileDescriptor wrapping the raw fd, matching the framework contract that
     *  callers pass to Os.close / Os.read / new FileInputStream(fd). */
    public static java.io.FileDescriptor open(String path, int flags, int mode) throws ErrnoException {
        int r = com.macapk.loader.NativeOs.open(path, flags, mode);
        if (r < 0) throw new ErrnoException("open", -r);
        return newFd(r);
    }
    public static long lseek(java.io.FileDescriptor fd, long offset, int whence) throws ErrnoException {
        long r = com.macapk.loader.NativeOs.lseek(fdOf(fd), offset, whence);
        if (r < 0) throw new ErrnoException("lseek", (int)(-r));
        return r;
    }

    /** AOSP libcore Os.read (libcore/luni/src/main/java/android/system/Os.java):
     *  "public static int read(FileDescriptor fd, byte[] bytes, int byteOffset,
     *   int byteCount) throws ErrnoException, InterruptedIOException" -- a raw
     *  read(2) that returns the number of bytes read (0 at EOF), NOT owning the
     *  fd. Backed by NativeOs.read (native_os.cpp), which retries EINTR. */
    public static int read(java.io.FileDescriptor fd, byte[] bytes, int byteOffset, int byteCount)
            throws ErrnoException, java.io.InterruptedIOException {
        int r = com.macapk.loader.NativeOs.read(fdOf(fd), bytes, byteOffset, byteCount);
        if (r < 0) throw new ErrnoException("read", -r);
        return r;
    }

    /** AOSP libcore Os.read(FileDescriptor, ByteBuffer): reads into the buffer's
     *  remaining() region and advances its position by the count read. Heap
     *  buffers read straight into the backing array; direct buffers stage
     *  through a temporary (the same split IoBridge uses). */
    public static int read(java.io.FileDescriptor fd, java.nio.ByteBuffer buffer)
            throws ErrnoException, java.io.InterruptedIOException {
        int pos = buffer.position();
        int rem = buffer.remaining();
        if (rem == 0) return 0;
        int n;
        if (buffer.hasArray()) {
            n = read(fd, buffer.array(), buffer.arrayOffset() + pos, rem);
        } else {
            byte[] tmp = new byte[rem];
            n = read(fd, tmp, 0, rem);
            if (n > 0) buffer.put(tmp, 0, n);
        }
        if (n > 0 && buffer.hasArray()) buffer.position(pos + n);
        return n;
    }

    /** AOSP libcore Os.write: a raw write(2) returning the number of bytes
     *  written (may be short); the fd is not owned. Backed by NativeOs.write. */
    public static int write(java.io.FileDescriptor fd, byte[] bytes, int byteOffset, int byteCount)
            throws ErrnoException, java.io.InterruptedIOException {
        int r = com.macapk.loader.NativeOs.write(fdOf(fd), bytes, byteOffset, byteCount);
        if (r < 0) throw new ErrnoException("write", -r);
        return r;
    }

    /** AOSP libcore Os.write(FileDescriptor, ByteBuffer): writes the buffer's
     *  remaining() region and advances its position by the count written. */
    public static int write(java.io.FileDescriptor fd, java.nio.ByteBuffer buffer)
            throws ErrnoException, java.io.InterruptedIOException {
        int pos = buffer.position();
        int rem = buffer.remaining();
        if (rem == 0) return 0;
        int n;
        if (buffer.hasArray()) {
            n = write(fd, buffer.array(), buffer.arrayOffset() + pos, rem);
        } else {
            byte[] tmp = new byte[rem];
            buffer.get(tmp);          // advances position by rem
            buffer.position(pos);     // restore; we advance by the actual count below
            n = write(fd, tmp, 0, rem);
        }
        if (n > 0) buffer.position(pos + n);
        return n;
    }
    public static void close(java.io.FileDescriptor fd) throws ErrnoException {
        int raw = fdOf(fd);
        int r = com.macapk.loader.NativeOs.close(raw);
        if (r < 0) throw new ErrnoException("close", -r);
        try { if (FD_FIELD != null) FD_FIELD.setInt(fd, -1); } catch (Throwable t) {}
        // Windows: the FileDescriptor's own handle is the same open file.
        com.macapk.loader.NativeOs.closeHandleOf(fd);
    }
    public static java.io.FileDescriptor dup(java.io.FileDescriptor fd) throws ErrnoException {
        int r = com.macapk.loader.NativeOs.dup(fdOf(fd));
        if (r < 0) throw new ErrnoException("dup", -r);
        return newFd(r);
    }
    public static java.io.FileDescriptor dup2(java.io.FileDescriptor oldFd, int newFd) throws ErrnoException {
        int r = com.macapk.loader.NativeOs.dup2(fdOf(oldFd), newFd);
        if (r < 0) throw new ErrnoException("dup2", -r);
        return newFd(r);
    }
    public static long sysconf(int name) {
        return com.macapk.loader.NativeOs.sysconf(name);
    }
    public static java.io.FileDescriptor memfd_create(String name, int flags) throws ErrnoException {
        int r = com.macapk.loader.NativeOs.memfdCreate(name, flags);
        if (r < 0) throw new ErrnoException("memfd_create", -r);
        return newFd(r);
    }

    public static void symlink(String oldPath, String newPath) throws ErrnoException {
        try { java.nio.file.Files.createSymbolicLink(java.nio.file.Paths.get(newPath), java.nio.file.Paths.get(oldPath)); }
        catch (java.nio.file.FileAlreadyExistsException e) { throw new ErrnoException("symlink", OsConstants.EEXIST); }
        catch (Exception e) { throw new ErrnoException("symlink", OsConstants.EIO); }
    }

    /** mkfifo -- create a POSIX FIFO (named pipe) at path with permission
     *  bits mode. AOSP delegates straight to the mkfifo(3) libc call:
     *  "public static void mkfifo(String path, int mode) throws
     *  ErrnoException { Libcore.os.mkfifo(path, mode); }" (libcore
     *  luni/src/main/java/android/system/Os.java, android11-release, at
     *  the "See mkfifo(3)" javadoc).
     *
     *  NativeOs (com.macapk.loader.NativeOs, backed by native_os.cpp) has
     *  no raw mkfifo(2) binding -- its raw-fd surface covers lseek/close/
     *  dup/dup2/sysconf/memfd_create/fstat/ftruncate only -- and adding one
     *  means touching native_os.cpp plus a rebuild, both outside this
     *  file's scope. java.nio.file.Files has no FIFO-creation API either
     *  (regular files/dirs/symlinks only, unlike symlink() above), so
     *  there is no pure-JDK path.
     *
     *  macOS ships the real mkfifo(1) utility at /usr/bin/mkfifo, a thin
     *  wrapper over the identical mkfifo(2) syscall AOSP calls; "-m mode"
     *  sets the exact permission bits at creation time (ignoring umask),
     *  matching an explicit mode argument's intent. This produces a real,
     *  fully POSIX-compliant FIFO -- not an approximation of one -- via
     *  the same "shell a host utility" idiom already used elsewhere in
     *  this framework (e.g. android.os.BatteryManager's /usr/bin/pmset
     *  call, android.net.TrafficStats). */
    public static void mkfifo(String path, int mode) throws ErrnoException {
        if (path == null) throw new ErrnoException("mkfifo", OsConstants.ENOENT);
        try {
            String modeArg = Integer.toOctalString(mode & 07777);
            Process p = new ProcessBuilder("/usr/bin/mkfifo", "-m", modeArg, path)
                    .redirectErrorStream(true).start();
            if (p.waitFor() != 0) {
                // mkfifo(1) gives no machine-readable errno back, only an exit
                // code; EEXIST is overwhelmingly the real-world case (a setup
                // step re-run against a FIFO it already created), so surface
                // that specifically rather than a bare "something failed" an
                // app cannot branch on the way it would branch on a real errno.
                throw new ErrnoException("mkfifo", new File(path).exists() ? OsConstants.EEXIST : OsConstants.EIO);
            }
        } catch (ErrnoException e) {
            throw e;
        } catch (IOException e) {
            throw new ErrnoException("mkfifo", OsConstants.EIO);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ErrnoException("mkfifo", OsConstants.EIO);
        }
    }
    public static StructUtsname uname() {
        return new StructUtsname("Linux",
            System.getProperty("user.name", "localhost"),
            System.getProperty("os.version", "0.0.0"),
            "#1 SMP", "aarch64");
    }

    public static StructStat fstat(java.io.FileDescriptor fd) throws ErrnoException {
        long[] v = com.macapk.loader.NativeOs.fstat(fdOf(fd));
        if (v == null) throw new ErrnoException("fstat", OsConstants.EBADF);
        StructStat s = new StructStat();
        s.st_dev = v[0]; s.st_ino = v[1]; s.st_mode = (int) v[2]; s.st_nlink = v[3];
        s.st_size = v[4]; s.st_atime = v[5]; s.st_mtime = v[6]; s.st_ctime = v[7];
        s.st_blksize = v[8]; s.st_blocks = v[9]; s.st_rdev = v[10];
        // The owner of the app's files, as stat and the shim's fstat give it.
        s.st_uid = getuid(); s.st_gid = getgid();
        return s.times();
    }
    public static void ftruncate(java.io.FileDescriptor fd, long length) throws ErrnoException {
        int r = com.macapk.loader.NativeOs.ftruncate(fdOf(fd), length);
        if (r < 0) throw new ErrnoException("ftruncate", -r);
    }
    public static void posix_fallocate(java.io.FileDescriptor fd, long offset, long length) throws ErrnoException {
        int r = com.macapk.loader.NativeOs.ftruncate(fdOf(fd), offset + length);
        if (r < 0) throw new ErrnoException("posix_fallocate", -r);
    }

    /** statvfs(2). AOSP:
     *    public static StructStatVfs statvfs(String path) throws ErrnoException
     *        { return Libcore.os.statvfs(path); }
     *  (libcore/luni/src/main/java/android/system/Os.java:915)
     *
     *  Backed by the host's own statvfs(3) through NativeOs -- Darwin's
     *  struct statvfs is field-for-field identical to Bionic's, so the numbers
     *  are exact rather than derived. Deliberately NOT routed through
     *  java.nio.file.FileStore: that reports total/usable/unallocated BYTES and
     *  a block size, so f_blocks/f_bfree/f_bavail would have to be back-divided
     *  (lossy) and f_files/f_ffree/f_namemax would have to be invented.
     *
     *  Found by the 2026-08-27 fleet census: NewPipe references
     *  Os.statvfs/fstatvfs + StructStatVfs and we provided none of the three. */
    public static StructStatVfs statvfs(String path) throws ErrnoException {
        if (path == null) throw new ErrnoException("statvfs", OsConstants.ENOENT);
        long[] v = com.macapk.loader.NativeOs.statvfs(path);
        if (v == null) throw new ErrnoException("statvfs", OsConstants.ENOENT);
        return structStatVfsOf(v);
    }

    /** fstatvfs(2). AOSP: libcore Os.java:197, same delegation to Libcore.os. */
    public static StructStatVfs fstatvfs(java.io.FileDescriptor fd) throws ErrnoException {
        long[] v = com.macapk.loader.NativeOs.fstatvfs(fdOf(fd));
        if (v == null) throw new ErrnoException("fstatvfs", OsConstants.EBADF);
        return structStatVfsOf(v);
    }

    /** long[11] in struct-declaration order -> StructStatVfs. The order is
     *  pinned on the native side (native_os.cpp statvfs_to_array); keep the two
     *  in step if either changes. */
    private static StructStatVfs structStatVfsOf(long[] v) {
        return new StructStatVfs(v[0], v[1], v[2], v[3], v[4], v[5],
                                 v[6], v[7], v[8], v[9], v[10]);
    }
}



