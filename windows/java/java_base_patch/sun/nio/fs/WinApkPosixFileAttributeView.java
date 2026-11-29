/*
 * Win.apk java.base overlay (built by windows/scripts/build_java.sh): the
 * "posix" and "unix" file attribute views of Android's default file system, on
 * the Windows provider (WindowsFileSystemProvider, WindowsFileSystem and
 * WindowsFileStore in this overlay list them and hand them out).
 *
 * An app's code takes the system for Linux (os.name), and Android's java.nio has
 * these views: Files.setPosixFilePermissions after writing a file is common
 * (zip4j calls it after every entry it extracts and catches only IOException,
 * so the JDK's UnsupportedOperationException on Windows ended Sefaria's library
 * download, issue #228), and Files.createTempFile passes rw------- once the
 * default file system lists "posix", as the JDK's TempFileHelper does on Linux.
 *
 * Windows keeps one of the mode's bits: owner-write is the read-only attribute.
 * The mode read back is the one the guest shim's stat gives for the same file
 * (windows/src/bionic/stdio.cpp, fill_stat), so java.nio, android.system.Os and
 * native code agree: a directory 0771, a file 0660, or 0440 when read-only, a
 * symbolic link 0777. Read is always set; execute is set on directories only; a
 * chmod's other bits (group and others, execute, set-id, sticky) are accepted
 * and not kept, and a directory's mode is not kept at all (Windows' read-only
 * attribute does not stop writes into a directory). The owner and group are the
 * app's uid (android.os.Process.myUid(), which android.system.Os.getuid()
 * answers), named as getpwuid names it (u0_a<n>); chown to another user fails
 * with EPERM, as it does for an app on a phone.
 */
package sun.nio.fs;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.FileSystemException;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static sun.nio.fs.WindowsConstants.*;
import static sun.nio.fs.WindowsNativeDispatcher.*;

class WinApkPosixFileAttributeView extends AbstractBasicFileAttributeView implements PosixFileAttributeView {
    private static final String PERMISSIONS_NAME = "permissions";
    private static final String OWNER_NAME = "owner";
    private static final String GROUP_NAME = "group";
    private static final String MODE_NAME = "mode";
    private static final String INO_NAME = "ino";
    private static final String DEV_NAME = "dev";
    private static final String RDEV_NAME = "rdev";
    private static final String NLINK_NAME = "nlink";
    private static final String UID_NAME = "uid";
    private static final String GID_NAME = "gid";
    private static final String CTIME_NAME = "ctime";

    static final Set<String> posixAttributeNames =
        Util.newSet(basicAttributeNames, PERMISSIONS_NAME, OWNER_NAME, GROUP_NAME);
    static final Set<String> unixAttributeNames =
        Util.newSet(posixAttributeNames, MODE_NAME, INO_NAME, DEV_NAME, RDEV_NAME, NLINK_NAME, UID_NAME, GID_NAME,
                    CTIME_NAME);

    // st_mode's file types.
    private static final int S_IFDIR = 0040000, S_IFREG = 0100000, S_IFLNK = 0120000;

    private final WindowsPath file;
    private final boolean followLinks;
    private final boolean unix;

    WinApkPosixFileAttributeView(WindowsPath file, boolean followLinks, boolean unix) {
        this.file = file;
        this.followLinks = followLinks;
        this.unix = unix;
    }

    @Override
    public String name() {
        return unix ? "unix" : "posix";
    }

    // ---- the identity: the app's uid ---------------------------------------------------------

    private static final int FIRST_APPLICATION_UID = 10000;
    private static volatile Method myUid;

    /** The app's uid: what Boot shares as winapk.app.uid (it gives the guest shim the same),
     *  else android.os.Process.myUid() when the framework is on the class path (a JVM of
     *  winapk-runtime with no app, --java-test), else Android's first application uid. */
    static int uid() {
        try {
            String shared = System.getProperty("winapk.app.uid");
            if (shared != null) return Integer.parseInt(shared);
            Method m = myUid;
            if (m == null) {
                if (!jdk.internal.misc.VM.isBooted()) return FIRST_APPLICATION_UID;
                Class<?> process = Class.forName("android.os.Process", true, ClassLoader.getSystemClassLoader());
                myUid = m = process.getMethod("myUid");
            }
            return (Integer) m.invoke(null);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError absent) {
            return FIRST_APPLICATION_UID;
        }
    }

    /** The name getpwuid gives (the shim's fill_passwd, windows/src/bionic/misc.cpp). */
    static String userName(int uid) {
        if (uid >= 10000 && uid < 20000) return "u0_a" + (uid - 10000);
        if (uid == 0) return "root";
        return "uid_" + uid;
    }

    static final class User implements UserPrincipal {
        final int id;
        User(int id) { this.id = id; }
        @Override public String getName() { return userName(id); }
        @Override public String toString() { return getName(); }
        @Override public boolean equals(Object o) { return o instanceof User u && u.id == id; }
        @Override public int hashCode() { return id * 2; }
    }

    static final class Group implements GroupPrincipal {
        final int id;
        Group(int id) { this.id = id; }
        @Override public String getName() { return userName(id); }
        @Override public String toString() { return getName(); }
        @Override public boolean equals(Object o) { return o instanceof Group g && g.id == id; }
        @Override public int hashCode() { return id * 2 + 1; }
    }

    // ---- the mode ----------------------------------------------------------------------------

    /** st_mode as the shim's stat gives it for a file with these attributes. */
    static int mode(WindowsFileAttributes a) {
        if (a.isSymbolicLink()) return S_IFLNK | 0777;
        if (a.isDirectory()) return S_IFDIR | 0771;
        return S_IFREG | (a.isReadOnly() ? 0440 : 0660);
    }

    static Set<PosixFilePermission> permissions(int mode) {
        Set<PosixFilePermission> perms = EnumSet.noneOf(PosixFilePermission.class);
        for (PosixFilePermission p : PosixFilePermission.values()) {
            if ((mode & (0400 >> p.ordinal())) != 0) perms.add(p);
        }
        return perms;
    }

    static int mode(Set<?> perms) {
        int mode = 0;
        for (Object p : perms) {
            if (p == null) throw new NullPointerException();
            mode |= 0400 >> ((PosixFilePermission) p).ordinal();
        }
        return mode;
    }

    final class Attributes implements PosixFileAttributes {
        final WindowsFileAttributes attrs;
        final int mode;
        final int uid = uid();
        Attributes(WindowsFileAttributes attrs) {
            this.attrs = attrs;
            this.mode = mode(attrs);
        }
        @Override public UserPrincipal owner() { return new User(uid); }
        @Override public GroupPrincipal group() { return new Group(uid); }
        @Override public Set<PosixFilePermission> permissions() { return WinApkPosixFileAttributeView.permissions(mode); }
        @Override public FileTime lastModifiedTime() { return attrs.lastModifiedTime(); }
        @Override public FileTime lastAccessTime() { return attrs.lastAccessTime(); }
        @Override public FileTime creationTime() { return attrs.creationTime(); }
        @Override public boolean isRegularFile() { return attrs.isRegularFile(); }
        @Override public boolean isDirectory() { return attrs.isDirectory(); }
        @Override public boolean isSymbolicLink() { return attrs.isSymbolicLink(); }
        @Override public boolean isOther() { return attrs.isOther(); }
        @Override public long size() { return attrs.size(); }
        @Override public Object fileKey() { return attrs.fileKey(); }
    }

    @Override
    public Attributes readAttributes() throws IOException {
        file.checkRead();
        try {
            return new Attributes(WindowsFileAttributes.get(file, followLinks));
        } catch (WindowsException x) {
            x.rethrowAsIOException(file);
            return null;
        }
    }

    /** The file's attributes read through a handle, which also carry the volume serial and the
     *  file index: st_dev and st_ino, as the shim's stat gives them (fill_identity). */
    private WindowsFileAttributes readByHandle() throws IOException {
        file.checkRead();
        try {
            long h = file.openForReadAttributeAccess(followLinks);
            try {
                return WindowsFileAttributes.readAttributes(h);
            } finally {
                CloseHandle(h);
            }
        } catch (WindowsException x) {
            x.rethrowAsIOException(file);
            return null;
        }
    }

    @Override
    public void setTimes(FileTime lastModifiedTime, FileTime lastAccessTime, FileTime createTime) throws IOException {
        ((BasicFileAttributeView) WindowsFileAttributeViews.createBasicView(file, followLinks))
            .setTimes(lastModifiedTime, lastAccessTime, createTime);
    }

    @Override
    public void setPermissions(Set<PosixFilePermission> perms) throws IOException {
        chmod(mode(perms));
    }

    /** chmod(2): owner-write is the file's read-only attribute; the rest is not kept. */
    void chmod(int mode) throws IOException {
        file.checkWrite();
        try {
            WindowsFileAttributes a = WindowsFileAttributes.get(file, followLinks);
            if (a.isDirectory() || a.isSymbolicLink()) return;
            boolean readOnly = (mode & 0200) == 0;
            if (a.isReadOnly() == readOnly) return;
            WindowsFileAttributeViews.createDosView(file, followLinks).setReadOnly(readOnly);
        } catch (WindowsException x) {
            x.rethrowAsIOException(file);
        }
    }

    @Override
    public UserPrincipal getOwner() throws IOException {
        return readAttributes().owner();
    }

    @Override
    public void setOwner(UserPrincipal owner) throws IOException {
        if (owner == null) throw new NullPointerException("'owner' is null");
        chown(owner instanceof User u ? u.id : -2, -1);
    }

    @Override
    public void setGroup(GroupPrincipal group) throws IOException {
        if (group == null) throw new NullPointerException("'owner' is null");
        chown(-1, group instanceof Group g ? g.id : -2);
    }

    /** chown(2) for an app: to its own uid and gid (or -1, unchanged) it succeeds; anything
     *  else is EPERM. The file must exist. */
    private void chown(int uid, int gid) throws IOException {
        file.checkWrite();
        readAttributes();
        int self = uid();
        if ((uid != -1 && uid != self) || (gid != -1 && gid != self))
            throw new FileSystemException(file.getPathForExceptionMessage(), null, "Operation not permitted");
    }

    @Override
    public void setAttribute(String attribute, Object value) throws IOException {
        switch (attribute) {
            case PERMISSIONS_NAME -> setPermissions(checkedPermissions(value));
            case OWNER_NAME -> setOwner((UserPrincipal) value);
            case GROUP_NAME -> setGroup((GroupPrincipal) value);
            default -> {
                if (unix && attribute.equals(MODE_NAME)) chmod((Integer) value);
                else if (unix && attribute.equals(UID_NAME)) chown((Integer) value, -1);
                else if (unix && attribute.equals(GID_NAME)) chown(-1, (Integer) value);
                else super.setAttribute(attribute, value);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Set<PosixFilePermission> checkedPermissions(Object value) {
        Set<?> set = (Set<?>) value;
        for (Object p : set) {
            if (!(p instanceof PosixFilePermission)) throw new ClassCastException();
        }
        return (Set<PosixFilePermission>) set;
    }

    @Override
    public Map<String, Object> readAttributes(String[] requested) throws IOException {
        AttributesBuilder builder =
            AttributesBuilder.create(unix ? unixAttributeNames : posixAttributeNames, requested);
        boolean identity = unix && (builder.match(INO_NAME) || builder.match(DEV_NAME));
        Attributes attrs = new Attributes(identity ? readByHandle() : readAttributes().attrs);
        addRequestedBasicAttributes(attrs, builder);
        if (builder.match(PERMISSIONS_NAME)) builder.add(PERMISSIONS_NAME, attrs.permissions());
        if (builder.match(OWNER_NAME)) builder.add(OWNER_NAME, attrs.owner());
        if (builder.match(GROUP_NAME)) builder.add(GROUP_NAME, attrs.group());
        if (unix) {
            if (builder.match(MODE_NAME)) builder.add(MODE_NAME, attrs.mode);
            if (builder.match(INO_NAME))
                builder.add(INO_NAME, ((long) attrs.attrs.fileIndexHigh() << 32) | (attrs.attrs.fileIndexLow() & 0xffffffffL));
            if (builder.match(DEV_NAME)) builder.add(DEV_NAME, attrs.attrs.volSerialNumber() & 0xffffffffL);
            if (builder.match(RDEV_NAME)) builder.add(RDEV_NAME, 0L);
            if (builder.match(NLINK_NAME)) builder.add(NLINK_NAME, 1);
            if (builder.match(UID_NAME)) builder.add(UID_NAME, attrs.uid);
            if (builder.match(GID_NAME)) builder.add(GID_NAME, attrs.uid);
            // The shim's st_ctime is the CRT's, which on Windows is the creation time.
            if (builder.match(CTIME_NAME)) builder.add(CTIME_NAME, attrs.creationTime());
        }
        return builder.unmodifiableMap();
    }

    // ---- a file's mode given when it is created ---------------------------------------------

    private static boolean isMode(FileAttribute<?> attr) {
        return attr != null && (attr.name().equals("posix:permissions") || attr.name().equals("unix:permissions"));
    }

    /** The mode a create's attributes ask for (Files.createTempFile's rw-------), or -1. */
    static int initialMode(FileAttribute<?>... attrs) {
        int mode = -1;
        for (FileAttribute<?> attr : attrs) {
            if (isMode(attr)) mode = mode((Set<?>) attr.value());
        }
        return mode;
    }

    /** The attributes without the mode, which WindowsSecurityDescriptor does not take. */
    static FileAttribute<?>[] withoutMode(FileAttribute<?>... attrs) {
        List<FileAttribute<?>> rest = new ArrayList<>(attrs.length);
        for (FileAttribute<?> attr : attrs) {
            if (!isMode(attr)) rest.add(attr);
        }
        return rest.size() == attrs.length ? attrs : rest.toArray(new FileAttribute<?>[0]);
    }

    /** Whether a file exists (no link followed), for a create that is to apply its mode only
     *  when it makes the file, as open(2)'s O_CREAT does. */
    static boolean exists(WindowsPath file) {
        try {
            GetFileAttributes(file.getPathForWin32Calls());
            return true;
        } catch (WindowsException x) {
            return false;
        }
    }

    /** A file just created with a mode without owner-write: read-only, the channel that
     *  created it still writing, as the descriptor open(2) returned does. */
    static void createdReadOnly(WindowsPath file) {
        try {
            String path = file.getPathForWin32Calls();
            SetFileAttributes(path, GetFileAttributes(path) | FILE_ATTRIBUTE_READONLY);
        } catch (WindowsException ignored) {
        }
    }

    /** Before a copy or move with REPLACE_EXISTING onto a read-only file: its read-only
     *  attribute cleared, since rename(2) and unlink(2) replace such a file as any other
     *  and Windows refuses. True when it was cleared (the caller puts it back on failure). */
    static boolean replacingReadOnly(WindowsPath target, java.nio.file.CopyOption... options) {
        boolean replace = false;
        for (java.nio.file.CopyOption o : options) {
            if (o == java.nio.file.StandardCopyOption.REPLACE_EXISTING
                || o == java.nio.file.StandardCopyOption.ATOMIC_MOVE) replace = true;
        }
        if (!replace) return false;
        try {
            String path = target.getPathForWin32Calls();
            int a = GetFileAttributes(path);
            if ((a & FILE_ATTRIBUTE_READONLY) == 0 || (a & FILE_ATTRIBUTE_DIRECTORY) != 0) return false;
            SetFileAttributes(path, a & ~FILE_ATTRIBUTE_READONLY);
            return true;
        } catch (WindowsException x) {
            return false;
        }
    }

    /** unlink(2) does not look at the file's own mode: a read-only file is deleted as any
     *  other. DeleteFile refuses one, so its read-only attribute is cleared first (and put
     *  back when the delete still fails). */
    static void deleteReadOnly(WindowsPath file, WindowsFileAttributes attrs, WindowsException refused)
        throws WindowsException
    {
        if (refused.lastError() != ERROR_ACCESS_DENIED || attrs == null || !attrs.isReadOnly()
            || attrs.isDirectory()) throw refused;
        String path = file.getPathForWin32Calls();
        int a = attrs.attributes();
        SetFileAttributes(path, a & ~FILE_ATTRIBUTE_READONLY);
        try {
            DeleteFile(path);
        } catch (WindowsException x) {
            try {
                SetFileAttributes(path, a);
            } catch (WindowsException ignored) {
            }
            throw x;
        }
    }
}
