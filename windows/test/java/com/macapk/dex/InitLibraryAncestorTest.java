// InitLibraryAncestorTest -- a constructor call naming a LIBRARY class that does not declare that
// constructor runs the nearest ancestor's, as on ART (ClassLinker::ResolveMethod ->
// Class::FindClassMethod walks the superclasses; the JVM throws NoSuchMethodError instead).
//
// Mi Fitness (com.mi.health) died as its welcome screen opened: Xiaomi's miuix has
// miuix.appcompat.internal.view.menu.c extends com.android.internal.view.menu.MenuBuilder call
// super(), a constructor only MIUI's framework has. AOSP's MenuBuilder has only (Context), so a
// phone runs Object.<init>() and leaves MenuBuilder's fields unset.
//
// The DEX is d8 --release --min-api 21 of these classes, compiled against stubs of winapk.vendor's
// classes that HAVE Base() and Mid() (the real ones in windows/test/java/winapk/vendor do not):
//
//   public class Child extends Base {               // super(): ART runs Object.<init>()
//       public Child() { super(); }
//       public String probe() { return "tag=" + tag; }
//   }
//   public class MidChild extends Mid {             // super(): Mid has no (), Top() runs
//       public MidChild() { super(); }
//       public String probe() { return "top=" + topRan + " mid=" + midRan; }
//   }
//   public class Normal extends Base {              // a constructor that exists: unchanged
//       public Normal() { super("given"); }
//       public String probe() { return "tag=" + tag; }
//   }
//   public class Maker {                            // new of the library class itself
//       public static Object base() { return new Base(); }
//       public static Object mid() { return new Mid(); }
//   }
//
// Run with verification off, as the runtime does:
//
//   javac -cp "macapk-loader.jar;android-framework.jar" -d out InitLibraryAncestorTest.java winapk/vendor/*.java
//   java -XX:-BytecodeVerificationRemote -cp "macapk-loader.jar;android-framework.jar;out" com.macapk.dex.InitLibraryAncestorTest
//
// Prints ALL PASSED and exits 0 when every check passes.
package com.macapk.dex;

import dalvik.system.InMemoryDexClassLoader;
import dalvik.system.PathClassLoader;

import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;

public final class InitLibraryAncestorTest {
    static final String DEX = "ZGV4CjAzNQDe7bikg4y3XoteFAp+FEHzYk1TQFoq1dvcBgAAcAAAAHhWNBIAAAAAAAAAADwGAAAhAAAAcAAAAAsAAAD0AAAABgAAACABAAAEAAAAaAEAABEAAACIAQAABAAAABACAABMBAAAkAIAAPYDAAD9AwAABQQAABEEAAAUBAAAGAQAABwEAAAwBAAARAQAAF8EAABzBAAAhwQAAJ4EAACzBAAAyQQAAN4EAADqBAAA+QQAAAYFAAAJBQAADQUAABAFAAAYBQAAHgUAACUFAAAqBQAAMgUAADkFAAA+BQAARAUAAE4FAABUBQAAXAUAAAYAAAAHAAAACAAAAAkAAAAKAAAACwAAAAwAAAANAAAADgAAABIAAAAUAAAAAwAAAAAAAAAAAAAAAwAAAAEAAAAAAAAABAAAAAIAAADoAwAABQAAAAIAAADwAwAAEgAAAAkAAAAAAAAAEwAAAAkAAADoAwAAAwABABsAAAAFAAoAGQAAAAUACgAfAAAABgABABsAAAAAAAQAAQAAAAIABQABAAAAAgACABUAAAACAAMAFQAAAAIAAQAdAAAAAwAEAAEAAAADAAEAGgAAAAQABAABAAAABAAAABYAAAAEAAAAGAAAAAUABAABAAAABQABABoAAAAGAAQAAQAAAAYAAQAaAAAABwAEAAEAAAAHAAUAAQAAAAgABAABAAAAAwAAAAEAAAAHAAAAAAAAAAIAAAAAAAAA/QUAAAAAAAAEAAAAAQAAAAAAAAAAAAAADwAAAAAAAAALBgAAAAAAAAUAAAABAAAACAAAAAAAAAAQAAAAAAAAAB0GAAAAAAAABgAAAAEAAAAHAAAAAAAAABEAAAAAAAAAKwYAAAAAAAAEAAEAAgAAANwDAAARAAAAVDAAACIBAgAaAhwAcCABACEAbiACAAEAbhAEAAEADAARAAAAAQABAAEAAADgAwAABAAAAHAQDgAAAA4AAQAAAAEAAADgAwAABgAAACIABwBwEA4AAAARAAEAAAABAAAA3AMAAAYAAAAiAAgAcBAQAAAAEQABAAEAAQAAAOQDAAAEAAAAcBAAAAAADgAFAAEAAgAAANwDAAAbAAAAVUACAFVBAQAiAgIAGgMeAHAgAQAyAG4gAwACABoAAABuIAIAAgBuIAMAEgBuEAQAAgAMABEAAAABAAEAAQAAAOADAAAEAAAAcBAQAAAADgAEAAEAAgAAANwDAAARAAAAVDADACIBAgAaAhwAcCABACEAbiACAAEAbhAEAAEADAARAAAAAgABAAIAAADgAwAABgAAABoAFwBwIA8AAQAOAAQADgADAA4AAgAOAAEAAAABAAAAAQAAAAoABSBtaWQ9AAY8aW5pdD4ACkNoaWxkLmphdmEAAUwAAkxMAAJMWgASTGphdmEvbGFuZy9PYmplY3Q7ABJMamF2YS9sYW5nL1N0cmluZzsAGUxqYXZhL2xhbmcvU3RyaW5nQnVpbGRlcjsAEkx3aW5hcGsvYXBwL0NoaWxkOwASTHdpbmFway9hcHAvTWFrZXI7ABVMd2luYXBrL2FwcC9NaWRDaGlsZDsAE0x3aW5hcGsvYXBwL05vcm1hbDsAFEx3aW5hcGsvdmVuZG9yL0Jhc2U7ABNMd2luYXBrL3ZlbmRvci9NaWQ7AApNYWtlci5qYXZhAA1NaWRDaGlsZC5qYXZhAAtOb3JtYWwuamF2YQABVgACVkwAAVoABmFwcGVuZAAEYmFzZQAFZ2l2ZW4AA21pZAAGbWlkUmFuAAVwcm9iZQADdGFnAAR0YWc9AAh0b1N0cmluZwAEdG9wPQAGdG9wUmFuAJ4Bfn5EOHsiYmFja2VuZCI6ImRleCIsImNvbXBpbGF0aW9uLW1vZGUiOiJyZWxlYXNlIiwiaGFzLWNoZWNrc3VtcyI6ZmFsc2UsIm1pbi1hcGkiOjIxLCJzaGEtMSI6Ijc1MGEyMWI0ZjQyODFiMWY0NTNiNjQ5ZTBiODRmMWJhOWMwNGY0ZmMiLCJ2ZXJzaW9uIjoiOS4wLjMtZGV2In0AAAABAQWBgATEBQYBkAUAAAMAB4GABJQGAQncBQEJ+AUAAAEBCoGABPQGCwGsBgAAAQEMgYAEwAcNAYwHAAAADQAAAAAAAAABAAAAAAAAAAEAAAAhAAAAcAAAAAIAAAALAAAA9AAAAAMAAAAGAAAAIAEAAAQAAAAEAAAAaAEAAAUAAAARAAAAiAEAAAYAAAAEAAAAEAIAAAEgAAAJAAAAkAIAAAMgAAADAAAA3AMAAAEQAAACAAAA6AMAAAIgAAAhAAAA9gMAAAAgAAAEAAAA/QUAAAAQAAABAAAAPAYAAA==";

    static int failures;

    static void check(String what, Object got, Object want) {
        boolean ok = want.equals(got);
        System.out.println((ok ? "ok   " : "FAIL ") + what + (ok ? "" : ": got <" + got + "> want <" + want + ">"));
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        byte[] dex = java.util.Base64.getDecoder().decode(DEX);
        Path dir = Files.createTempDirectory("init-ancestor");
        dalvik.system.VMRuntime.setProcessDataDirectory(dir.resolve("data").toString());
        try {
            Path jar = dir.resolve("app.jar");
            java.util.Map<String, String> errors = new java.util.HashMap<>();
            int n = Main.run(java.util.List.of(dex), jar, errors);
            check("the fixture converts", n + " " + errors, "4 {}");
            URL jarUrl = jar.toUri().toURL();
            ClassLoader parent = InitLibraryAncestorTest.class.getClassLoader();
            run("converted jar", () -> new PathClassLoader(new URL[] {jarUrl}, parent) {});
            run("in-memory DEX", () -> new InMemoryDexClassLoader(ByteBuffer.wrap(dex), parent));
        } finally {
            try (var s = Files.walk(dir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void run(String kind, Supplier<ClassLoader> loaders) {
        ClassLoader l = loaders.get();
        check(kind + ": super() to a library class without it runs Object.<init>",
                probe(l, "winapk.app.Child"), "tag=null");
        check(kind + ": super() past a library class without it runs the nearest ancestor's",
                probe(l, "winapk.app.MidChild"), "top=true mid=false");
        check(kind + ": a constructor the library class has is called as before",
                probe(l, "winapk.app.Normal"), "tag=given");
        check(kind + ": new of a library class without the constructor",
                field(call(l, "base"), "tag"), "null");
        check(kind + ": new of a library class whose ancestor has it",
                field(call(l, "mid"), "topRan") + " " + field(call(l, "mid"), "midRan"), "true false");
    }

    static Object probe(ClassLoader l, String name) {
        try {
            Object o = Class.forName(name, true, l).getConstructor().newInstance();
            return o.getClass().getMethod("probe").invoke(o);
        } catch (java.lang.reflect.InvocationTargetException e) {
            return e.getCause().toString();
        } catch (Throwable t) {
            return t.toString();
        }
    }

    static Object call(ClassLoader l, String method) {
        try {
            return Class.forName("winapk.app.Maker", true, l).getMethod(method).invoke(null);
        } catch (java.lang.reflect.InvocationTargetException e) {
            return e.getCause();
        } catch (Throwable t) {
            return t;
        }
    }

    static String field(Object o, String name) {
        if (o instanceof Throwable) return o.toString();
        try {
            return String.valueOf(o.getClass().getField(name).get(o));
        } catch (Throwable t) {
            return t.toString();
        }
    }
}
