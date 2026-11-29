// java.nio's POSIX file attributes, as Android's file system has them (Win.apk's
// java.base overlay: sun/nio/fs/WinApkPosixFileAttributeView.java). Android's
// default file system lists the "posix", "unix" and "owner" views, and code that
// reads os.name ("Linux") calls Files.setPosixFilePermissions after writing a
// file: zip4j does after every entry it extracts (Sefaria's offline library,
// issue #228), and catches only IOException, so the JDK's
// UnsupportedOperationException on Windows ended the extraction.
//
// The modes are the ones the guest shim's stat gives (windows/src/bionic/stdio.cpp,
// fill_stat): a directory 0771, a file 0660, or 0440 when read-only; owner-write
// is the file's read-only attribute, the only bit Windows keeps. The owner and
// group are the app's uid, android.system.Os.getuid().
//
//   winapk-runtime --java-test "<android-framework.jar>;<classes>" PosixFileAttributesTest
//
// With zip4j on the class path (CI fetches zip4j 2.11.5, the version
// react-native-zip-archive 7.0.2 bundles), also extracts a zip whose entries were
// made on Unix with mode 0644, as Sefaria's are.
import android.system.Os;
import android.system.StructStat;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileOwnerAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class PosixFileAttributesTest {
    static int failures = 0;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + what);
        if (!ok) failures++;
    }

    interface Step { void run() throws Exception; }

    static void step(String what, Step s) {
        try {
            s.run();
        } catch (Throwable t) {
            if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) t = t.getCause();
            System.out.println("[FAIL] " + what + ": " + t);
            failures++;
        }
    }

    static int mode(Set<PosixFilePermission> perms) {
        int m = 0;
        for (PosixFilePermission p : perms) m |= 0400 >> p.ordinal();
        return m;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("posix-attrs-test");
        Path file = dir.resolve("entry.txt");
        Files.writeString(file, "content");
        int uid = Os.getuid();

        step("the default file system's views", () -> {
            Set<String> views = FileSystems.getDefault().supportedFileAttributeViews();
            System.out.println("  views: " + views);
            check(views.containsAll(Set.of("basic", "posix", "unix", "owner")),
                  "the default file system has the basic, posix, unix and owner views");
            check(Files.getFileStore(file).supportsFileAttributeView("posix")
                  && Files.getFileStore(file).supportsFileAttributeView(PosixFileAttributeView.class),
                  "the file's store supports the posix view");
            check(Files.getFileAttributeView(file, PosixFileAttributeView.class) != null,
                  "Files.getFileAttributeView(PosixFileAttributeView) gives a view");
        });

        step("a new file's mode", () -> {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(file);
            System.out.println("  " + PosixFilePermissions.toString(perms));
            check(mode(perms) == 0660, "a writable file is rw-rw---- (0660), as the shim's stat");
            check(mode(Files.getPosixFilePermissions(dir)) == 0771, "a directory is rwxrwx--x (0771)");
        });

        step("zip4j's call after each entry: chmod 0644", () -> {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
            check(Files.isWritable(file) && file.toFile().canWrite(), "the file stays writable");
            check(mode(Files.getPosixFilePermissions(file)) == 0660, "and reads back as 0660");
        });

        step("chmod 0444 makes the file read-only", () -> {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--r--r--"));
            check(!file.toFile().canWrite(), "java.io sees a read-only file");
            check(mode(Files.getPosixFilePermissions(file)) == 0440, "the mode reads 0440");
            StructStat st = Os.stat(file.toString());
            check(st.st_mode == 0100440, "Os.stat agrees: 0100440, got 0" + Integer.toOctalString(st.st_mode));
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            check(file.toFile().canWrite() && mode(Files.getPosixFilePermissions(file)) == 0660,
                  "chmod 0600 makes it writable again");
        });

        step("a read-only file is deleted, as unlink(2) does", () -> {
            Path a = dir.resolve("ro-nio.txt");
            Files.writeString(a, "x");
            Files.setPosixFilePermissions(a, PosixFilePermissions.fromString("r--------"));
            Files.delete(a);
            check(!Files.exists(a), "Files.delete removes a read-only file");
            File b = dir.resolve("ro-io.txt").toFile();
            Files.writeString(b.toPath(), "x");
            check(b.setReadOnly(), "File.setReadOnly");
            check(b.delete() && !b.exists(), "File.delete removes a read-only file");
        });

        step("a read-only file is replaced, as rename(2) replaces it", () -> {
            Path target = dir.resolve("ro-target.txt");
            Path src = dir.resolve("ro-src.txt");
            Files.writeString(target, "old");
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("r--r--r--"));
            Files.writeString(src, "moved");
            Files.move(src, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            check(Files.readString(target).equals("moved") && !Files.exists(src), "Files.move REPLACE_EXISTING");
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("r--r--r--"));
            Files.writeString(src, "atomic");
            Files.move(src, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            check(Files.readString(target).equals("atomic"), "Files.move ATOMIC_MOVE");
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("r--r--r--"));
            Files.writeString(src, "copied");
            Files.copy(src, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            check(Files.readString(target).equals("copied"), "Files.copy REPLACE_EXISTING");
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("r--r--r--"));
            check(src.toFile().renameTo(target.toFile()) && Files.readString(target).equals("copied")
                  && !Files.exists(src), "File.renameTo");
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("r--r--r--"));
            Files.writeString(src, "x");
            try {
                Files.move(src, target);
                check(false, "Files.move without REPLACE_EXISTING still refuses an existing file");
            } catch (java.nio.file.FileAlreadyExistsException expected) {
                check(!Files.isWritable(target), "Files.move without REPLACE_EXISTING refuses, the target stays read-only");
            }
            Files.delete(src);
            Files.delete(target);
        });

        step("PosixFileAttributes", () -> {
            PosixFileAttributes a = Files.readAttributes(file, PosixFileAttributes.class);
            check(a.isRegularFile() && a.size() == 7, "a regular file of 7 bytes");
            check(a.owner().getName().equals(a.group().getName()), "owner and group: " + a.owner() + ", " + a.group());
            String expected = uid >= 10000 && uid < 20000 ? "u0_a" + (uid - 10000) : null;
            check(expected == null || a.owner().getName().equals(expected),
                  "the owner is the app's user (" + expected + ")");
            check(Files.getOwner(file).getName().equals(a.owner().getName()), "Files.getOwner agrees");
            check(Files.getFileAttributeView(file, FileOwnerAttributeView.class).getOwner().equals(a.owner()),
                  "the owner view agrees");
            check(Files.readAttributes(dir, PosixFileAttributes.class).isDirectory(), "a directory's attributes");
        });

        step("the posix: and unix: names", () -> {
            Object perms = Files.getAttribute(file, "posix:permissions");
            check(perms instanceof Set && mode((Set<PosixFilePermission>) perms) == 0660, "posix:permissions");
            Map<String, Object> all = Files.readAttributes(file, "posix:*");
            check(all.containsKey("permissions") && all.containsKey("owner") && all.containsKey("group")
                  && all.containsKey("size") && all.containsKey("lastModifiedTime"), "posix:* " + all.keySet());
            check(((Integer) Files.getAttribute(file, "unix:mode")) == 0100660, "unix:mode is 0100660");
            check(((Integer) Files.getAttribute(file, "unix:uid")) == uid, "unix:uid is Os.getuid() " + uid);
            check(((Integer) Files.getAttribute(file, "unix:gid")) == Os.getgid(), "unix:gid is Os.getgid()");
            Files.setAttribute(file, "posix:permissions", PosixFilePermissions.fromString("r--r-----"));
            check(!Files.isWritable(file), "setAttribute(posix:permissions) is a chmod");
            Files.setAttribute(file, "unix:mode", 0644);
            check(Files.isWritable(file), "setAttribute(unix:mode) too");
            check(Os.stat(file.toString()).st_uid == uid, "Os.stat's st_uid is Os.getuid()");
        });

        step("a create's mode", () -> {
            // The JDK's TempFileHelper passes rw------- once the file system lists "posix".
            Path tmp = Files.createTempFile(dir, "tmp", ".bin");
            Path tmpDir = Files.createTempDirectory(dir, "tmpdir");
            check(Files.isWritable(tmp) && Files.isDirectory(tmpDir), "Files.createTempFile and createTempDirectory");
            Path ro = dir.resolve("created-ro.txt");
            try (java.nio.channels.SeekableByteChannel ch = Files.newByteChannel(ro,
                    Set.of(java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("r--r--r--")))) {
                ch.write(ByteBuffer.wrap("abc".getBytes(StandardCharsets.UTF_8)));
            }
            check(Files.size(ro) == 3 && !Files.isWritable(ro),
                  "a file created 0444 was written through its channel and is read-only, as open(2) makes it");
            Path existing = dir.resolve("existing.txt");
            Files.writeString(existing, "x");
            Files.newByteChannel(existing, Set.of(java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("r--------"))).close();
            check(Files.isWritable(existing), "an existing file keeps its mode");
        });

        step("Os.stat's identity", () -> {
            StructStat st = Os.stat(file.toString());
            check(st.st_ino != 0 && st.st_ino == (Long) Files.getAttribute(file, "unix:ino"),
                  "st_ino is the file index, as the shim's stat");
            check(Os.lstat(dir.toString()).st_mode == 040771, "Os.lstat of a directory: 040771");
            try (java.io.FileInputStream in = new java.io.FileInputStream(file.toFile())) {
                StructStat f = Os.fstat(in.getFD());
                check(f.st_uid == uid && f.st_gid == Os.getgid(), "Os.fstat's owner is Os.getuid() " + f.st_uid);
            }
        });

        step("Os.chown, as for an app on a phone", () -> {
            Os.chown(file.toString(), uid, Os.getgid());
            Os.chown(file.toString(), -1, -1);
            Os.lchown(file.toString(), uid, -1);
            check(true, "chown and lchown to the app's own uid and gid, or -1, succeed");
            try {
                Os.chown(file.toString(), 0, -1);
                check(false, "chown to root is refused");
            } catch (android.system.ErrnoException e) {
                check(e.errno == android.system.OsConstants.EPERM, "chown to root is EPERM, got " + e.errno);
            }
            try {
                Os.chown(dir.resolve("missing").toString(), uid, -1);
                check(false, "chown of a missing file is refused");
            } catch (android.system.ErrnoException e) {
                check(e.errno == android.system.OsConstants.ENOENT, "chown of a missing file is ENOENT");
            }
            try (java.io.FileInputStream in = new java.io.FileInputStream(file.toFile())) {
                Os.fchown(in.getFD(), uid, -1);
                try {
                    Os.fchown(in.getFD(), -1, uid + 1);
                    check(false, "fchown to another group is refused");
                } catch (android.system.ErrnoException e) {
                    check(e.errno == android.system.OsConstants.EPERM, "fchown to another group is EPERM");
                }
            }
        });

        step("a symbolic link's own attributes", () -> {
            PosixFileAttributes a = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            check(a.isRegularFile(), "NOFOLLOW_LINKS on a file reads the file");
        });

        step("zip4j extracts a zip made on Unix", () -> zip4j(dir));

        Files.walk(dir).sorted((x, y) -> y.compareTo(x)).forEach(p -> p.toFile().delete());
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    // A zip as Unix's zip writes one: "version made by" 3 (Unix) and the mode,
    // 0100644, in the high half of each central entry's external attributes.
    static byte[] unixZip(String... namesAndContents) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bytes)) {
            for (int i = 0; i < namesAndContents.length; i += 2) {
                z.putNextEntry(new ZipEntry(namesAndContents[i]));
                z.write(namesAndContents[i + 1].getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        ByteBuffer b = ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i + 46 <= b.limit(); i++) {
            if (b.getInt(i) != 0x02014b50) continue;  // a central directory header
            b.putShort(i + 4, (short) 0x031e);        // made by: Unix, 3.0
            b.putInt(i + 38, 0100644 << 16);          // external attributes: -rw-r--r--
        }
        return b.array();
    }

    static void zip4j(Path dir) throws Exception {
        Class<?> zipFile;
        try {
            zipFile = Class.forName("net.lingala.zip4j.ZipFile");
        } catch (ClassNotFoundException absent) {
            System.out.println("[SKIP] zip4j is not on the class path");
            return;
        }
        // As Win.apk's Boot sets it, as Android has it: zip4j picks its POSIX
        // path by this name.
        String osName = System.getProperty("os.name");
        System.setProperty("os.name", "Linux");
        try {
            Path zip = dir.resolve("library.zip");
            Files.write(zip, unixZip("books/a.json", "{\"a\":1}", "books/b.json", "{\"b\":2}", "c.txt", "c"));
            Path out = dir.resolve("library");
            Object z = zipFile.getConstructor(File.class).newInstance(zip.toFile());
            Method extractAll = zipFile.getMethod("extractAll", String.class);
            extractAll.invoke(z, out.toString());
            check(Files.readString(out.resolve("books/a.json")).equals("{\"a\":1}")
                  && Files.readString(out.resolve("books/b.json")).equals("{\"b\":2}")
                  && Files.readString(out.resolve("c.txt")).equals("c"), "zip4j extracts every entry");
            check(Files.isWritable(out.resolve("c.txt")), "a 0644 entry is writable");
        } finally {
            System.setProperty("os.name", osName);
        }
    }
}
