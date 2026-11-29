// dalvik.system.UnresolvedCatchTypes -- ART's rule for a catch clause whose
// exception class does not exist: the clause never matches, and the search goes
// on to the next one. HotSpot instead throws NoClassDefFoundError out of the
// exception dispatch itself.
//
// ART (art/runtime/art_method.cc, ArtMethod::FindCatchBlock) resolves each
// catch type in order and, when one does not resolve, clears the
// NoClassDefFoundError, logs "Unresolved exception class when finding catch
// block" and continues with the next clause -- "Ignore in case the exception
// class was removed by a pro-guard like tool. Note: this is not RI behavior."
//
// HotSpot (Method::fast_exception_handler_bci_for) resolves the catch type of
// every exception-table row that covers the throwing bci, in table order; a
// failed resolution REPLACES the exception being dispatched with the
// NoClassDefFoundError and leaves the method. Apps ship this shape whenever
// R8/ProGuard stripped an optional SDK but kept the code that guards calls into
// it: Dreamehome's Aliyun IoT SDK does
//
//     try { SecurityInit.Initialize(ctx); }          // Alibaba Security Guard,
//     catch (JAQException e) { ... }                 // stripped from the APK
//     catch (Throwable t) { ... }
//
// on a background thread. On a device the NoClassDefFoundError for
// SecurityInit lands in catch (Throwable) and the app goes on; here the
// dispatch threw NoClassDefFoundError for JAQException and the thread's death
// killed the process.
//
// THE MATCH. When every lookup a BaseDexClassLoader makes for a name has failed
// (parent, its own code, every fallback: BaseDexClassLoader.loadClass(String),
// the form the JVM resolves through, calls this after loadClass(name, false)
// threw; delegation from a child loader uses the two-argument form and never
// gets here), the class is a "catch-only" missing class -- and this loader
// answers with a PLACEHOLDER instead of ClassNotFoundException -- exactly when
//
//   1. the request comes straight from the JVM resolving a class reference of
//      a method: the first stack frame below the class loaders' own frames is
//      an app method, of a class THIS loader defined (Class.forName,
//      loadClass called by code, a JNI FindClass all have a java.lang.Class /
//      ClassLoader / no frame there instead), and
//   2. that method's exception table has a row whose catch type is this name
//      and whose range covers the frame's current bci -- the row HotSpot is
//      resolving during dispatch. A `new X` or `X.foo()` in the same method
//      does not qualify unless it also sits inside a `catch (X)` of its own.
//
// The placeholder is `public final synthetic class X extends Throwable` with no
// constructors and no members: no code can create an instance (new X fails
// with NoSuchMethodError at <init>, reflection finds no constructor), so the
// row resolves and can never match -- ART's semantics, with no change to the
// app's bytecode. Throwable makes the row legal for any verifier; it is not
// verified anyway (the runtime runs with -Xverify:none, and with verification
// on a missing catch type fails the method's class at link time, before any
// dispatch could reach here).
//
// Class.forName. Before the clause is ever reached, Class.forName("X", ...)
// throws ClassNotFoundException as on a device (condition 1). Once the
// placeholder exists the JVM has recorded it for this loader, so a later
// Class.forName("X", false, thisLoader) or loadClass("X") returns the
// placeholder instead of throwing -- the one place this differs from ART, where
// FindCatchBlock defines nothing. Apps probe optional SDKs by their entry
// classes (SecurityInit here, which stays missing), not by exception classes
// they only catch, and the placeholder is a final Throwable with no
// constructors, so such a probe learns nothing it could act on. For the same
// reason a later `new X` elsewhere fails with NoSuchMethodError (<init>), not
// NoClassDefFoundError.
//
// What this cannot change: the JVM records a failed resolution in the constant
// pool entry (JVMS 5.4.3). A class whose reference to X already failed through
// some other use (a `new X`, an instanceof) keeps failing on that entry, its
// catch clauses included, as before. On ART that class's catch clauses would
// still be skipped.
//
// Cost: nothing on any lookup that succeeds; on a failed lookup one stack walk,
// and only when the frame qualifies, a re-read and scan of that class's bytes.
package dalvik.system;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

final class UnresolvedCatchTypes {
    private UnresolvedCatchTypes() {}

    private static final StackWalker WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    /** The placeholder for {@code binaryName} if the failed lookup is the JVM
     *  resolving a catch type (see the file comment), defined in
     *  {@code loader}; null otherwise, and the caller throws its
     *  ClassNotFoundException as before. Never throws. */
    static Class<?> placeholderFor(BaseDexClassLoader loader, String binaryName) {
        try {
            if (binaryName == null || binaryName.isEmpty() || binaryName.charAt(0) == '['
                    || binaryName.startsWith("java.")) {
                return null;
            }
            Optional<StackWalker.StackFrame> top = WALKER.walk(s -> s
                    .filter(f -> f.getDeclaringClass() != UnresolvedCatchTypes.class
                            && !ClassLoader.class.isAssignableFrom(f.getDeclaringClass()))
                    .findFirst());
            if (top.isEmpty()) return null;
            StackWalker.StackFrame f = top.get();
            Class<?> caller = f.getDeclaringClass();
            if (caller.getClassLoader() != loader) return null;
            int bci = f.getByteCodeIndex();
            if (bci < 0) return null;
            byte[] bytes = loader.macapkClassBytes(caller.getName());
            if (bytes == null) return null;
            String internal = binaryName.replace('.', '/');
            if (!catchesAt(bytes, f.getMethodName(), f.getDescriptor(), bci, internal)) {
                return null;
            }
            Class<?> p = loader.macapkDefinePlaceholder(binaryName, placeholderBytes(internal));
            System.err.println("[macapk] catch type " + binaryName + " does not exist: its catch"
                    + " clause in " + caller.getName() + "." + f.getMethodName()
                    + " never matches (ART: \"Unresolved exception class when finding catch"
                    + " block\")");
            return p;
        } catch (Throwable t) {
            return null;
        }
    }

    /** True if method {@code name}{@code desc} of class file {@code cls} has an
     *  exception-table row covering {@code bci} whose catch type is the class
     *  {@code catchType} (internal form). */
    static boolean catchesAt(byte[] cls, String name, String desc, int bci, String catchType) {
        ByteBuffer b = ByteBuffer.wrap(cls);
        if (b.getInt() != 0xCAFEBABE) return false;
        b.getShort();
        b.getShort();
        int cpCount = b.getShort() & 0xffff;
        String[] utf8 = new String[cpCount];
        int[] classNameIdx = new int[cpCount];
        for (int i = 1; i < cpCount; i++) {
            int tag = b.get() & 0xff;
            switch (tag) {
                case 1: {
                    int len = b.getShort() & 0xffff;
                    utf8[i] = mutf8(cls, b.position(), len);
                    b.position(b.position() + len);
                    break;
                }
                case 7: classNameIdx[i] = b.getShort() & 0xffff; break;
                case 8: case 16: case 19: case 20: b.getShort(); break;
                case 15: b.get(); b.getShort(); break;
                case 3: case 4: case 9: case 10: case 11: case 12: case 17: case 18: b.getInt(); break;
                case 5: case 6: b.getLong(); i++; break;
                default: return false;
            }
        }
        b.getShort();                                   // access_flags
        b.getShort();                                   // this_class
        b.getShort();                                   // super_class
        int interfaces = b.getShort() & 0xffff;
        b.position(b.position() + 2 * interfaces);
        int fields = b.getShort() & 0xffff;
        for (int i = 0; i < fields; i++) {
            b.position(b.position() + 6);
            skipAttributes(b);
        }
        int methods = b.getShort() & 0xffff;
        for (int i = 0; i < methods; i++) {
            b.getShort();
            String mName = utf8[b.getShort() & 0xffff];
            String mDesc = utf8[b.getShort() & 0xffff];
            boolean target = name.equals(mName) && desc.equals(mDesc);
            int attrs = b.getShort() & 0xffff;
            for (int a = 0; a < attrs; a++) {
                String aName = utf8[b.getShort() & 0xffff];
                int len = b.getInt();
                int end = b.position() + len;
                if (target && "Code".equals(aName)) {
                    b.getShort();                       // max_stack
                    b.getShort();                       // max_locals
                    int codeLen = b.getInt();
                    b.position(b.position() + codeLen);
                    int rows = b.getShort() & 0xffff;
                    for (int r = 0; r < rows; r++) {
                        int start = b.getShort() & 0xffff;
                        int stop = b.getShort() & 0xffff;
                        b.getShort();                   // handler_pc
                        int type = b.getShort() & 0xffff;
                        if (type != 0 && start <= bci && bci < stop
                                && catchType.equals(utf8[classNameIdx[type]])) {
                            return true;
                        }
                    }
                    return false;
                }
                b.position(end);
            }
            if (target) return false;
        }
        return false;
    }

    private static void skipAttributes(ByteBuffer b) {
        int n = b.getShort() & 0xffff;
        for (int i = 0; i < n; i++) {
            b.getShort();
            int len = b.getInt();
            b.position(b.position() + len);
        }
    }

    /** A CONSTANT_Utf8 (modified UTF-8) as a String; class names never carry
     *  the two-byte NUL or surrogate pairs in a way that matters for equality
     *  with Class.getName(), so the decoder only has to be exact for them. */
    private static String mutf8(byte[] d, int off, int len) {
        boolean ascii = true;
        for (int i = 0; i < len; i++) if (d[off + i] < 0) { ascii = false; break; }
        if (ascii) return new String(d, off, len, StandardCharsets.ISO_8859_1);
        StringBuilder sb = new StringBuilder(len);
        int i = off, end = off + len;
        while (i < end) {
            int c = d[i++] & 0xff;
            if (c < 0x80) {
                sb.append((char) c);
            } else if ((c & 0xe0) == 0xc0 && i < end) {
                sb.append((char) (((c & 0x1f) << 6) | (d[i++] & 0x3f)));
            } else if (i + 1 < end) {
                sb.append((char) (((c & 0x0f) << 12) | ((d[i] & 0x3f) << 6) | (d[i + 1] & 0x3f)));
                i += 2;
            } else {
                break;
            }
        }
        return sb.toString();
    }

    /** {@code public final synthetic class <internal> extends java.lang.Throwable}
     *  with no members: class file version 52, constant pool of two classes. */
    static byte[] placeholderBytes(String internal) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(64 + internal.length());
        DataOutputStream o = new DataOutputStream(bos);
        o.writeInt(0xCAFEBABE);
        o.writeShort(0);
        o.writeShort(52);
        o.writeShort(5);                                // constant_pool_count
        o.writeByte(1); o.writeUTF(internal);           // #1
        o.writeByte(7); o.writeShort(1);                // #2 this
        o.writeByte(1); o.writeUTF("java/lang/Throwable");   // #3
        o.writeByte(7); o.writeShort(3);                // #4 super
        o.writeShort(0x0001 | 0x0010 | 0x0020 | 0x1000);   // public final super synthetic
        o.writeShort(2);
        o.writeShort(4);
        o.writeShort(0);                                // interfaces
        o.writeShort(0);                                // fields
        o.writeShort(0);                                // methods
        o.writeShort(0);                                // attributes
        o.flush();
        return bos.toByteArray();
    }
}
