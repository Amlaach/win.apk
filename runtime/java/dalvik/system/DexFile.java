// dalvik.system.DexFile -- the legacy (deprecated since API 26) handle to a
// loaded DEX file. Still referenced by name: androidx MultiDex's pre-API-21
// install path uses DexFile.loadDex / entries / loadClass, and many old plugin
// SDKs hold a DexFile reflectively. A missing class makes
// `Class.forName("dalvik.system.DexFile")` and those reflective calls fail.
//
// AOSP (libcore/dalvik/src/main/java/dalvik/system/DexFile.java) surface we
// mirror (signatures verified against android.jar javap):
//   public DexFile(String fileName)
//   public DexFile(File file)
//   public static DexFile loadDex(String sourcePathName, String outputPathName, int flags)
//   public String getName()
//   public String toString()
//   public void close()
//   public Class<?> loadClass(String name, ClassLoader loader)
//   public Enumeration<String> entries()
//   public static boolean isDexOptNeeded(String fileName)   // deprecated
//   protected void finalize()
//
// On a real device the class names are read from the DEX's string/class tables
// and loadClass routes through ART. Mac.apk has no DEX interpreter, so we run
// the source file through com.macapk.dex (the same in-process DEX->JVM-bytecode
// converter the primary app dex uses) into a jar, build an internal
// URLClassLoader over it, enumerate the jar's classes for entries(), and resolve
// loadClass through that loader (falling back to the caller's loader).
package dalvik.system;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

// AOSP fidelity: the deprecation usage below MIRRORS AOSP, which deprecates its
// own APIs while continuing to implement them. Removing it would diverge
// from the surface we exist to reproduce, so it is suppressed here rather
// than globally -- every other lint category stays live for this file.
@SuppressWarnings("deprecation")
public final class DexFile {

    private final String name;
    /** ART's fields. mCookie is what DexFile's natives take (on a device a long[]
     *  of native DexFile pointers); here a long[] whose second slot is this
     *  DexFile's number in {@link #COOKIES}, so getClassNameList and
     *  defineClassNative given the cookie find their way back to it. Native
     *  code reads these by name (a protector's JNI GetFieldID). */
    private Object mCookie;
    private Object mInternalCookie;
    private final String mFileName;
    private static final java.util.concurrent.ConcurrentHashMap<Long, DexFile> COOKIES =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicLong NEXT_COOKIE =
            new java.util.concurrent.atomic.AtomicLong(1);
    private volatile ZipFile zip;             // the converted jar, open for classBytes
    private volatile boolean definedOne;
    private final URL convertedJarUrl;        // com.macapk.dex output, or null
    private volatile URLClassLoader loader;   // lazily built over the jar
    private volatile boolean closed;

    /** AOSP: open a DEX/JAR/APK by path. The conversion runs eagerly so a bad
     *  path fails here (AOSP throws IOException on a missing/invalid file). */
    public DexFile(String fileName) throws IOException {
        this(new File(fileName));
    }

    /** AOSP: open a DEX/JAR/APK by File. */
    public DexFile(File file) throws IOException {
        this.name = file.getPath();
        this.mFileName = this.name;
        if (!file.isFile()) {
            throw new IOException("unable to open DEX file: " + file);
        }
        URL u;
        try {
            u = MacApkDexConverter.convertFileToJarUrl(file);
        } catch (RuntimeException e) {
            throw new IOException("failed to load DEX file: " + file, e);
        }
        this.convertedJarUrl = u;
        this.mCookie = this.mInternalCookie = newCookie(this);
    }

    // Internal: wrap an already-converted jar (used by loadDex).
    private DexFile(String name, URL convertedJarUrl) {
        this.name = name;
        this.convertedJarUrl = convertedJarUrl;
        this.mFileName = name;
        this.mCookie = this.mInternalCookie = newCookie(this);
    }

    /** AOSP (API 27+): a DexFile over DEX images in memory, as
     *  DexPathList.makeInMemoryDexElements opens them (ART: openInMemoryDexFiles).
     *  The buffers are kept, not copied: see {@link #lazy}. Classes are defined
     *  in the loader that asks (loadClassBinaryName), as ART's are. */
    DexFile(java.nio.ByteBuffer[] bufs, ClassLoader loader, DexPathList.Element[] elements) throws IOException {
        List<java.nio.ByteBuffer> held = new ArrayList<>();
        List<java.nio.ByteBuffer> own = new ArrayList<>();
        for (java.nio.ByteBuffer b : bufs) {
            if (b == null) continue;
            if (b.remaining() < 0x70) throw new IOException("in-memory DEX too short: " + b.remaining() + " bytes");
            held.add(b.duplicate());
            // ART's openInMemoryDexFiles copies the buffer into memory of its own.
            java.nio.ByteBuffer c = java.nio.ByteBuffer.allocateDirect(b.remaining());
            c.put(b.duplicate());
            c.clear();
            own.add(c);
        }
        if (held.isEmpty()) throw new IOException("no in-memory DEX");
        this.name = "[" + held.size() + " in-memory dex file(s)]";
        this.convertedJarUrl = null;
        this.buffers = held;
        this.copies = own;
        this.mFileName = null;  // ART: an in-memory DexFile has no file name
        this.mCookie = this.mInternalCookie = newCookie(this);
    }

    /** An in-memory DexFile's images, read at its first use (not when it is made),
     *  then converted one class at a time. Protectors that extract method
     *  bodies put them back after the hand-over, one of two ways:
     *  <ul>
     *  <li>from a hook on ART's class loading (ijiami: an inline hook on
     *  {@code ClassLinker::LoadClass} that writes each method's code into ART's
     *  copy of the DEX before the original runs; its own buffers are unmapped
     *  or reused once ART has copied them). When the app has hooked the
     *  LoadClass of Win.apk's libart.so stand-in, every DEX is read from the
     *  copy made when this DexFile was, as ART reads its own, and before a class
     *  is converted the hooked function is called for it
     *  ({@link com.macapk.loader.NativeLinker#loadClassHook}) and the class's
     *  code items are read back from the copy. Once per class and only for a
     *  class that is loaded, as ART does: the protector may stop restoring when
     *  classes are loaded that an app never loads (an unpacker's sweep);</li>
     *  <li>into the buffers they handed over (NetEase, with no libart.so to hook):
     *  a buffer that is still mapped is read as it is at the first use; one
     *  that is gone, from the copy.</li>
     *  </ul> */
    private List<java.nio.ByteBuffer> buffers;
    private List<java.nio.ByteBuffer> copies;  // ART's copies, made in the constructor
    private volatile LazyDexSource lazy;
    /** The images the converter reads, and where each class of a DEX read from its copy is
     *  when LoadClass is hooked. */
    private List<byte[]> hookedImages;
    private java.util.Map<String, Long> classDefs;  // "a/b/C" -> dex index << 32 | class_def index
    private final java.util.Set<String> loadedThroughHook = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private LazyDexSource lazy() {
        LazyDexSource l = lazy;
        if (l != null || buffers == null) return l;
        synchronized (this) {
            if (lazy == null) {
                List<byte[]> images = new ArrayList<>();
                java.util.BitSet fromCopy = new java.util.BitSet();
                boolean hooked = classLoadingHooked();
                for (int i = 0; i < buffers.size(); i++) {
                    java.nio.ByteBuffer b = buffers.get(i), c = copies.get(i);
                    java.nio.ByteBuffer src = b;
                    if (hooked || !stillThere(b)) {
                        src = c;
                        fromCopy.set(i);
                    }
                    java.nio.ByteBuffer d = src.duplicate();
                    byte[] a = new byte[d.remaining()];
                    d.get(a);
                    images.add(a);
                }
                if (hooked) {
                    System.err.println("[macapk] in-memory DEX: ART's LoadClass is hooked (libart stand-in): "
                            + buffers.size() + " DEX read from ART's copy, each class loaded through the hook"
                            + " before it is converted");
                } else if (!fromCopy.isEmpty()) {
                    System.err.println("[macapk] in-memory DEX: " + fromCopy.cardinality() + " of " + buffers.size()
                            + " buffer(s) gone since the hand-over; read from ART's copy");
                }
                if (hooked) {
                    hookedImages = images;
                    classDefs = indexClassDefs(images, fromCopy);
                } else {
                    copies = null;
                }
                lazy = LazyDexSource.open(images);
                if (lazy == null) buffers = null;  // nothing to retry
            }
            return lazy;
        }
    }

    private static boolean classLoadingHooked() {
        try {
            return com.macapk.loader.NativeLinker.isClassLoadingHooked();
        } catch (UnsatisfiedLinkError | NoClassDefFoundError e) {
            return false;  // a runtime without the stand-in
        }
    }

    /** ART's LoadClass for {@code slashName}, once, through the protector's hook,
     *  and its code items copied from ART's copy into the image the converter
     *  reads. */
    private void loadThroughHook(String slashName) {
        if (classDefs == null || !loadedThroughHook.add(slashName)) return;
        Long at = classDefs.get(slashName);
        if (at == null) return;
        int dex = (int) (at >>> 32), index = (int) (long) at;
        synchronized (this) {
            java.nio.ByteBuffer copy = copies.get(dex);
            if (!com.macapk.loader.NativeLinker.loadClassHook(copy, index)) return;
            byte[] image = hookedImages.get(dex);
            for (int off : codeItems(image, index)) {
                int len = codeItemLength(copy, off);
                if (len > 0 && off + len <= image.length) copy.get(off, image, off, len);
            }
            LazyDexSource l = lazy;
            if (l != null) l.reread(slashName);
        }
    }

    private static int u16(byte[] b, int o) { return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8; }
    private static int u32(byte[] b, int o) { return u16(b, o) | u16(b, o + 2) << 16; }
    private static int u16(java.nio.ByteBuffer b, int o) { return (b.get(o) & 0xff) | (b.get(o + 1) & 0xff) << 8; }
    private static int u32(java.nio.ByteBuffer b, int o) { return u16(b, o) | u16(b, o + 2) << 16; }

    /** A uleb128 (or, signed, an sleb128) at pos[0], advancing it. */
    private static int leb(byte[] b, int[] pos, boolean signed) {
        int r = 0, shift = 0, x;
        do {
            x = b[pos[0]++] & 0xff;
            r |= (x & 0x7f) << shift;
            shift += 7;
        } while (x >= 0x80 && shift < 35);
        if (signed && shift < 32 && (x & 0x40) != 0) r |= -1 << shift;
        return r;
    }
    private static int leb(java.nio.ByteBuffer b, int[] pos, boolean signed) {
        int r = 0, shift = 0, x;
        do {
            x = b.get(pos[0]++) & 0xff;
            r |= (x & 0x7f) << shift;
            shift += 7;
        } while (x >= 0x80 && shift < 35);
        if (signed && shift < 32 && (x & 0x40) != 0) r |= -1 << shift;
        return r;
    }

    /** "a/b/C" -> dex index << 32 | class_def index for the classes of the DEX in {@code only},
     *  the first definition winning as in the converter. */
    private static java.util.Map<String, Long> indexClassDefs(List<byte[]> images, java.util.BitSet only) {
        java.util.Map<String, Long> out = new java.util.HashMap<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int d = 0; d < images.size(); d++) {
            byte[] b = images.get(d);
            try {
                int stringIdsOff = u32(b, 0x3c), typeIdsOff = u32(b, 0x44);
                int classDefsSize = u32(b, 0x60), classDefsOff = u32(b, 0x64);
                for (int i = 0; i < classDefsSize; i++) {
                    int type = u32(b, classDefsOff + 32 * i);
                    int str = u32(b, typeIdsOff + 4 * type);
                    int[] pos = { u32(b, stringIdsOff + 4 * str) };
                    leb(b, pos, false);  // its length in UTF-16 units
                    int end = pos[0];
                    while (b[end] != 0) end++;
                    String desc = new String(b, pos[0], end - pos[0], java.nio.charset.StandardCharsets.UTF_8);
                    // The first definition is the one converted; only a DEX read from its copy is hooked.
                    if (desc.startsWith("L") && desc.endsWith(";") && seen.add(desc) && only.get(d)) {
                        out.put(desc.substring(1, desc.length() - 1), ((long) d << 32) | i);
                    }
                }
            } catch (RuntimeException e) {
                System.err.println("[macapk] in-memory DEX " + d + ": class index unreadable: " + e);
            }
        }
        return out;
    }

    /** The code_off of every method of class_def {@code index} that has code. */
    private static List<Integer> codeItems(byte[] b, int index) {
        List<Integer> out = new ArrayList<>();
        int classData = u32(b, u32(b, 0x64) + 32 * index + 24);
        if (classData == 0 || classData >= b.length) return out;
        int[] pos = { classData };
        int sf = leb(b, pos, false), inf = leb(b, pos, false), dm = leb(b, pos, false), vm = leb(b, pos, false);
        for (int k = 0; k < sf + inf; k++) { leb(b, pos, false); leb(b, pos, false); }
        for (int k = 0; k < dm + vm; k++) {
            leb(b, pos, false);
            leb(b, pos, false);
            int codeOff = leb(b, pos, false);
            if (codeOff != 0) out.add(codeOff);
        }
        return out;
    }

    /** A code item's size in bytes as it now stands in {@code b}: the header,
     *  the instructions, and the tries and handlers when it has any; -1 when
     *  it runs past the buffer. */
    private static int codeItemLength(java.nio.ByteBuffer b, int off) {
        try {
            int tries = u16(b, off + 6);
            long insns = u32(b, off + 12) & 0xffffffffL;
            long end = off + 16L + 2L * insns;
            if (end > b.capacity()) return -1;
            if (tries == 0) return (int) (end - off);
            if ((end & 3) != 0) end += 2;  // padding to 4
            end += 8L * tries;
            int[] pos = { (int) end };
            int handlers = leb(b, pos, false);
            for (int h = 0; h < handlers; h++) {
                int size = leb(b, pos, true);
                for (int k = 0; k < Math.abs(size); k++) { leb(b, pos, false); leb(b, pos, false); }
                if (size <= 0) leb(b, pos, false);
            }
            return pos[0] - off;
        } catch (IndexOutOfBoundsException e) {
            return -1;
        }
    }

    /** Whether the buffer handed over is still there to read: a heap buffer
     *  always; a direct one when all of its memory is still mapped readable. */
    private static boolean stillThere(java.nio.ByteBuffer live) {
        if (!live.isDirect()) return true;
        try {
            return com.macapk.loader.NativeLinker.isReadable(live);
        } catch (UnsatisfiedLinkError | NoClassDefFoundError e) {
            return true;  // no way to ask: read it, as before
        }
    }

    private static long[] newCookie(DexFile f) {
        long id = NEXT_COOKIE.getAndIncrement();
        COOKIES.put(id, f);
        // ART: slot 0 is the oat file (none for an in-memory dex), then one per dex file.
        return new long[] { 0L, id };
    }

    private static DexFile ofCookie(Object cookie) {
        if (!(cookie instanceof long[])) return null;
        long[] c = (long[]) cookie;
        return c.length > 1 ? COOKIES.get(c[1]) : null;
    }

    /** ART's native, reached by name from native code (JNI GetStaticMethodID):
     *  the classes of the DexFile a cookie names, as binary ("a.b.C") names. */
    private static String[] getClassNameList(Object cookie) {
        DexFile f = ofCookie(cookie);
        if (f == null) return new String[0];
        List<String> out = new ArrayList<>();
        for (Enumeration<String> e = f.entries(); e.hasMoreElements();) out.add(e.nextElement().replace('/', '.'));
        return out.toArray(new String[0]);
    }

    /** ART's native behind loadClassBinaryName: define {@code name} ("a/b/C")
     *  from the DexFile the cookie names into {@code loader}; null when it has
     *  no such class. */
    private static Class<?> defineClassNative(String name, ClassLoader loader, Object cookie, DexFile dexFile)
            throws ClassNotFoundException, NoClassDefFoundError {
        DexFile f = ofCookie(cookie);
        if (f == null) f = dexFile;
        return f == null ? null : f.loadClassBinaryName(name, loader, null);
    }

    /** AOSP: open a DEX file, applying optimizations to outputPathName. The
     *  output path / flags are device-optimization details with no analogue
     *  here; we ignore them and convert the source. */
    public static DexFile loadDex(String sourcePathName, String outputPathName,
                                  int flags) throws IOException {
        File src = new File(sourcePathName);
        if (!src.isFile()) {
            throw new IOException("unable to open DEX file: " + sourcePathName);
        }
        URL u;
        try {
            u = MacApkDexConverter.convertFileToJarUrl(src);
        } catch (RuntimeException e) {
            throw new IOException("failed to load DEX file: " + sourcePathName, e);
        }
        return new DexFile(sourcePathName, u);
    }

    /** AOSP: the source path name of this DexFile. */
    public String getName() {
        return name;
    }

    @Override
    public String toString() {
        return getName();
    }

    /** AOSP: close the DexFile, releasing the mapped DEX. We close the backing
     *  URLClassLoader (best-effort). */
    public void close() throws IOException {
        closed = true;
        COOKIES.values().remove(this);
        ZipFile z = zip;
        zip = null;
        if (z != null) z.close();
        URLClassLoader l = loader;
        if (l != null) {
            l.close();
            loader = null;
        }
    }

    /** AOSP: load a class by name using {@code loader} as the defining loader.
     *  AOSP returns null (rather than throwing) when the class is not present in
     *  this DEX, so callers can probe. We mirror that: try our converted-jar
     *  loader first (parented to the caller's loader so dependencies resolve),
     *  return null on absence. */
    public Class<?> loadClass(String name, ClassLoader loader) {
        // AOSP: loadClass converts dotted to slash form then delegates to
        // loadClassBinaryName(slashName, loader, null).
        String slashName = name.replace('.', '/');
        return loadClassBinaryName(slashName, loader, null);
    }

    /** AOSP (@UnsupportedAppUsage but reached reflectively by androidx
     *  MultiDex.installSecondaryDexes): take a "binary"/slash-form class name,
     *  define it through this DEX, and on a NoClassDefFoundError /
     *  ClassNotFoundException record it in {@code suppressed} (when non-null)
     *  and return null instead of throwing -- exactly AOSP's defineClass
     *  contract. We resolve through the converted-jar loader; Class.forName
     *  accepts the dotted name, so we convert back from the slash form. */
    public Class<?> loadClassBinaryName(String name, ClassLoader loader,
                                        java.util.List<Throwable> suppressed) {
        if (closed) return null;
        String binary = name.replace('/', '.');
        if (loader != null
                && (loader instanceof BaseDexClassLoader || PlainDefiner.AVAILABLE)) {
            return defineInLoader(loader, binary, suppressed);
        }
        if (buffers != null) {
            // No jar to put a URLClassLoader on: define in the caller's loader as ART does.
            if (loader == null) return null;
            return defineInLoader(loader, binary, suppressed);
        }
        try {
            return Class.forName(binary, false, internalLoader(loader));
        } catch (ClassNotFoundException | NoClassDefFoundError notHere) {
            if (suppressed != null) suppressed.add(notHere);
            return null;
        } catch (LinkageError other) {
            // Other linkage failures mirror AOSP's silent-null path (the DEX is
            // present but the class could not be defined); record and return.
            if (suppressed != null) suppressed.add(other);
            return null;
        }
    }


    private Class<?> defineInLoader(ClassLoader loader, String binary,
                                    java.util.List<Throwable> suppressed) {
        byte[] bytes = classBytes(binary.replace('.', '/'));
        if (bytes == null) return null;      // AOSP: null when this dex has no such class
        try {
            Class<?> c = loader instanceof BaseDexClassLoader
                    ? ((BaseDexClassLoader) loader).defineClassFromDexFile(binary, bytes, this)
                    : PlainDefiner.define(loader, binary, bytes);
            // Every class of a file the app opened; the first only of an app's whole code
            // handed over in memory (a protector's: tens of thousands of classes).
            if (buffers == null || !definedOne) {
                definedOne = true;
                System.err.println("[macapk] DexFile " + name + ": defined " + binary + " in "
                        + loader.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(loader))
                        + (c.getClassLoader() == loader ? "" : " (class is held by " + c.getClassLoader() + ")")
                        + (buffers == null ? "" : ", and its other classes from now on"));
            }
            return c;
        } catch (LinkageError | SecurityException e) {
            // AOSP's silent-null path: the dex has the class but it could not be defined.
            System.err.println("[macapk] DexFile " + name + ": define " + binary + " failed: " + e);
            if (suppressed != null) suppressed.add(e);
            return null;
        }
    }

    /** Defining into a ClassLoader that is not one of ours: ClassLoader.defineClass /
     *  findLoadedClass / getClassLoadingLock are protected, reached reflectively
     *  (the runtime opens java.base/java.lang to the unnamed module). */
    private static final class PlainDefiner {
        private static final java.lang.reflect.Method DEFINE, FIND, LOCK;
        /** False in a JVM that does not open java.base/java.lang (an offline tool):
         *  the caller then keeps the old private-loader path instead of failing. */
        static final boolean AVAILABLE;
        static {
            java.lang.reflect.Method d = null, f = null, l = null;
            boolean ok = false;
            try {
                d = ClassLoader.class.getDeclaredMethod("defineClass",
                        String.class, byte[].class, int.class, int.class);
                f = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
                l = ClassLoader.class.getDeclaredMethod("getClassLoadingLock", String.class);
                d.setAccessible(true);
                f.setAccessible(true);
                l.setAccessible(true);
                ok = true;
            } catch (ReflectiveOperationException | RuntimeException e) {
                // fall through: AVAILABLE stays false
            }
            DEFINE = d; FIND = f; LOCK = l; AVAILABLE = ok;
        }

        static Class<?> define(ClassLoader loader, String binary, byte[] bytes) {
            try {
                Object lock = LOCK.invoke(loader, binary);
                synchronized (lock) {
                    Class<?> have = (Class<?>) FIND.invoke(loader, binary);
                    if (have != null) return have;   // ART: DefineClass returns the class already inserted
                    return (Class<?>) DEFINE.invoke(loader, binary, bytes, 0, bytes.length);
                }
            } catch (java.lang.reflect.InvocationTargetException ite) {
                Throwable t = ite.getCause();
                if (t instanceof LinkageError) throw (LinkageError) t;
                if (t instanceof SecurityException) throw (SecurityException) t;
                if (t instanceof RuntimeException) throw (RuntimeException) t;
                if (t instanceof Error) throw (Error) t;
                throw new LinkageError("defineClass " + binary + " failed: " + t, t);
            } catch (IllegalAccessException iae) {
                throw new LinkageError("defineClass " + binary + " not accessible: " + iae, iae);
            }
        }
    }

    /** {@link #classBytes} for BaseDexClassLoader.macapkClassBytes: the bytes a
     *  class this DexFile defined came from (UnresolvedCatchTypes). */
    byte[] macapkClassBytes(String slashName) {
        return classBytes(slashName);
    }

    /** The converted .class bytes for a slash-form name, or null. */
    private byte[] classBytes(String slashName) {
        if (buffers != null) {
            LazyDexSource l = lazy();
            if (l != null) loadThroughHook(slashName);
            return l == null ? null : l.classBytes(slashName);
        }
        if (convertedJarUrl == null) return null;
        try {
            ZipFile zf = zip;
            if (zf == null) {
                synchronized (this) {
                    zf = zip;
                    if (zf == null) zip = zf = new ZipFile(new File(convertedJarUrl.toURI()));
                }
            }
            ZipEntry ze = zf.getEntry(slashName + ".class");
            if (ze == null) return null;
            try (java.io.InputStream in = zf.getInputStream(ze)) {
                return in.readAllBytes();
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** AOSP: enumerate the class names contained in this DEX, as binary names
     *  with dots ("com.example.Foo"). The Javadoc says "the usual internal form
     *  (like java/lang/String)", but ART's native behind it,
     *  DexFile_getClassNameList (art/runtime/native/dalvik_system_DexFile.cc),
     *  returns each class_def's descriptor through DescriptorToDot, and what
     *  apps do with the names relies on that: ARouter's ClassUtils keeps the
     *  entries that start with "com.alibaba.android.arouter.routes" and
     *  Class.forName's them, so with slashes it found no route and every
     *  ARouter page an app builds was null (soundcore's home tabs: an empty
     *  page). androidx MultiDex and loadClass take either form. We read the
     *  converted jar's .class entries (slash-separated zip paths) and turn
     *  them into dotted names. */
    public Enumeration<String> entries() {
        if (buffers != null) {
            LazyDexSource l = lazy();
            return l == null ? Collections.emptyEnumeration() : Collections.enumeration(new ArrayList<>(l.classNames()));
        }
        if (convertedJarUrl == null) return Collections.emptyEnumeration();
        List<String> names = new ArrayList<>();
        File jar;
        try {
            jar = new File(convertedJarUrl.toURI());
        } catch (Exception e) {
            return Collections.enumeration(names);
        }
        try (ZipFile zf = new ZipFile(jar)) {
            Enumeration<? extends ZipEntry> e = zf.entries();
            while (e.hasMoreElements()) {
                String n = e.nextElement().getName();
                if (n.endsWith(".class")) {
                    // strip ".class"; ART gives the binary name with dots.
                    names.add(n.substring(0, n.length() - 6).replace('/', '.'));
                }
            }
        } catch (IOException ignore) {
            // best-effort; return what we have
        }
        return Collections.enumeration(names);
    }

    /** AOSP (deprecated): whether dexopt is needed for the given file. There is
     *  no on-device optimization here, so optimization is never "needed". */
    @Deprecated
    public static boolean isDexOptNeeded(String fileName) {
        return false;
    }

    @Override
    protected void finalize() throws Throwable {
        try {
            close();
        } finally {
            super.finalize();
        }
    }

    private URLClassLoader internalLoader(ClassLoader parent) {
        URLClassLoader l = loader;
        if (l == null) {
            synchronized (this) {
                l = loader;
                if (l == null) {
                    l = new URLClassLoader(new URL[] { convertedJarUrl }, parent);
                    loader = l;
                }
            }
        }
        return l;
    }

    /**
     * AOSP DexFile.OptimizationInfo (libcore DexFile.java): what ART reports about
     * a dex file's odex state. The predicates are ART's CompilerFilter rules
     * (libartbase/base/compiler_filter.cc), reached in AOSP through the
     * DexFile_is*CompilerFilter natives: a name ParseCompilerFilter does not know
     * (such as "unknown") answers false to every one of them.
     */
    public static final class OptimizationInfo {
        private final String status;
        private final String reason;

        OptimizationInfo(String status, String reason) {
            this.status = status;
            this.reason = reason;
        }

        /** @hide (SystemApi MODULE_LIBRARIES) */
        public String getStatus() { return status; }

        /** @hide (SystemApi MODULE_LIBRARIES) */
        public String getReason() { return reason; }

        public boolean isVerified() { return isVerifiedCompilerFilter(status); }

        public boolean isOptimized() { return isOptimizedCompilerFilter(status); }

        public boolean isFullyCompiled() {
            return isOptimizedCompilerFilter(status) && !isProfileGuidedCompilerFilter(status);
        }
    }

    /** ART CompilerFilter::ParseCompilerFilter, with the obsolete aliases it still
     *  maps. Returns the canonical filter name, or null when ART would fail to parse. */
    private static String parseCompilerFilter(String option) {
        if (option == null) return null;
        switch (option) {
            case "verify-none":
            case "assume-verified":   return "assume-verified";
            case "interpret-only":
            case "verify-profile":
            case "verify-at-runtime":
            case "extract":
            case "quicken":
            case "verify":            return "verify";
            case "balanced":
            case "speed":             return "speed";
            case "time":
            case "space":             return "space";
            case "space-profile":     return "space-profile";
            case "speed-profile":     return "speed-profile";
            case "everything":        return "everything";
            case "everything-profile": return "everything-profile";
            default:                  return null;
        }
    }

    /** AOSP: whether the given filter is a valid compiler filter name. */
    public static boolean isValidCompilerFilter(String filter) {
        return parseCompilerFilter(filter) != null;
    }

    /** AOSP (CompilerFilter::DependsOnProfile). */
    public static boolean isProfileGuidedCompilerFilter(String filter) {
        String f = parseCompilerFilter(filter);
        return f != null && f.endsWith("-profile");
    }

    /** AOSP (CompilerFilter::IsVerificationEnabled). @hide */
    public static boolean isVerifiedCompilerFilter(String filter) {
        String f = parseCompilerFilter(filter);
        return f != null && !f.equals("assume-verified");
    }

    /** AOSP (CompilerFilter::IsAotCompilationEnabled). @hide */
    public static boolean isOptimizedCompilerFilter(String filter) {
        String f = parseCompilerFilter(filter);
        return f != null && !f.equals("assume-verified") && !f.equals("verify");
    }
}
