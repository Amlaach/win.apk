// UnresolvedCatchTypeTest -- a catch clause whose exception class does not exist
// never matches, as on ART (art_method.cc FindCatchBlock: "Ignore in case the
// exception class was removed by a pro-guard like tool"), instead of HotSpot's
// NoClassDefFoundError out of the exception dispatch (Dreamehome: Aliyun IoT's
// catch (JAQException) around the stripped Alibaba Security Guard SDK).
// dalvik.system.UnresolvedCatchTypes explains the placeholder it checks.
//
// The DEX is d8 --release --min-api 21 of (compiled against stubs of Missing and
// MissingException, which are NOT in the DEX):
//
//   public class Catcher {
//       public static String guarded() {
//           try { return Missing.probe(); }
//           catch (MissingException e) { return "wrong clause"; }
//           catch (Throwable t) { return "caught " + t.getClass().getName(); }
//       }
//       public static String present() {
//           try { throw new Present(); }
//           catch (MissingException e) { return "wrong clause"; }
//           catch (Present p) { return "present"; }
//       }
//   }
//   class Present extends RuntimeException {}
//   class Maker {
//       public static String instantiate() {
//           try { return new MissingException().toString(); }
//           catch (Throwable t) { return t.getClass().getName(); }
//       }
//   }
//
// (Maker is a class of its own because the JVM records a failed resolution in
// the constant pool entry (JVMS 5.4.3): once a class's reference to
// MissingException has failed, every later use of that entry -- its catch
// clauses included -- fails the same way, with or without the placeholder.)
//
// Each check runs in a fresh loader of each kind an app's code comes through:
// a converted jar (classes.jar, an InMemoryDexClassLoader's buffers) and a
// DexFile defining into a loader (DexFile.loadClass, the lazy/in-memory path).
// Run with verification off, as the runtime does (-Xverify:none): a verifier
// resolves catch types at link time, and a missing one fails the whole class.
//
//   javac -cp "macapk-loader.jar;android-framework.jar" -d out UnresolvedCatchTypeTest.java
//   java -XX:-BytecodeVerificationRemote -cp "macapk-loader.jar;android-framework.jar;out" UnresolvedCatchTypeTest
//
// Prints ALL PASSED and exits 0 when every check passes.

import dalvik.system.DexFile;
import dalvik.system.InMemoryDexClassLoader;
import dalvik.system.PathClassLoader;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;

public final class UnresolvedCatchTypeTest {
    static final String CATCHER_DEX = "ZGV4CjAzNQD51XMOvy3k7d+GSppjvFRe5jSFRwO6pdoMBgAAcAAAAHhWNBIAAAAAAAAAAHgFAAAbAAAAcAAAAAsAAADcAAAABQAAAAgBAAAAAAAAAAAAABAAAABEAQAAAwAAAMQBAADoAwAAJAIAAHIDAAB6AwAAiAMAAIsDAACWAwAAmgMAAKMDAACuAwAAwgMAAM0DAADgAwAA9AMAABIEAAAmBAAAQQQAAEQEAABIBAAAUAQAAFkEAABjBAAAbAQAAHUEAACCBAAAiwQAAJIEAACcBAAAqgQAAAMAAAAFAAAABgAAAAcAAAAIAAAACQAAAAoAAAALAAAADAAAAA0AAAAOAAAAAgAAAAUAAAAAAAAAAgAAAAgAAAAAAAAABAAAAAkAAABsAwAADgAAAAoAAAAAAAAADwAAAAoAAABsAwAAAAADAAAAAAAAAAEAFAAAAAAAAQAWAAAAAQADAAAAAAABAAEAFQAAAAIAAQAXAAAAAwADAAAAAAADAAEAGAAAAAQAAwAAAAAABQABABMAAAAGAAMAAAAAAAYAAAASAAAABwADAAAAAAAJAAQAAAAAAAkAAgAQAAAACQABABgAAAAAAAAAAQAAAAYAAAAAAAAAAQAAAAAAAABLBQAAAAAAAAEAAAAAAAAABgAAAAAAAAABAAAAAAAAAF0FAAAAAAAABAAAAAAAAAAHAAAAAAAAAAEAAAAAAAAAawUAAAAAAAADAAAAAgABAEwDAAAhAAAAcQAFAAAADAARAA0AbhALAAAADABuEAkAAAAMACIBCQAaAhEAcCANACEAbiAOAAEADABuEA8AAAAMABEAGgAZABEAAAAAAAAABAABAAF/Ax4FAAAAAQAAAAEAAQBUAwAADAAAACIABABwEAgAAAAnABoAFgARABoAGQARAAAAAAAGAAEAAQIDCQQGAAABAAEAAQAAAFoDAAAEAAAAcBAKAAAADgABAAAAAQABAF4DAAAUAAAAIgADAHAQBgAAAG4QBwAAAAwAEQANAG4QCwAAAAwAbhAJAAAADAARAAAAAAAJAAEAAQAKAAEAAQABAAAAYwMAAAQAAABwEAoAAAAOAAEAAQABAAAAZwMAAAQAAABwEAwAAAAOAAUADmwBGAwADwAObDkAAQAOABwADrUAGAAOABcADgAAAQAAAAgABjxpbml0PgAMQ2F0Y2hlci5qYXZhAAFMAAlMQ2F0Y2hlcjsAAkxMAAdMTWFrZXI7AAlMTWlzc2luZzsAEkxNaXNzaW5nRXhjZXB0aW9uOwAJTFByZXNlbnQ7ABFMamF2YS9sYW5nL0NsYXNzOwASTGphdmEvbGFuZy9PYmplY3Q7ABxMamF2YS9sYW5nL1J1bnRpbWVFeGNlcHRpb247ABJMamF2YS9sYW5nL1N0cmluZzsAGUxqYXZhL2xhbmcvU3RyaW5nQnVpbGRlcjsAAVYAAlZMAAZhcHBlbmQAB2NhdWdodCAACGdldENsYXNzAAdnZXROYW1lAAdndWFyZGVkAAtpbnN0YW50aWF0ZQAHcHJlc2VudAAFcHJvYmUACHRvU3RyaW5nAAx3cm9uZyBjbGF1c2UAngF+fkQ4eyJiYWNrZW5kIjoiZGV4IiwiY29tcGlsYXRpb24tbW9kZSI6InJlbGVhc2UiLCJoYXMtY2hlY2tzdW1zIjpmYWxzZSwibWluLWFwaSI6MjEsInNoYS0xIjoiNzUwYTIxYjRmNDI4MWIxZjQ1M2I2NDllMGI4NGYxYmE5YzA0ZjRmYyIsInZlcnNpb24iOiI5LjAuMy1kZXYifQAAAAMAAIGABMAFAQmkBAEJiAUAAAIAA4CABJwGAQnYBQAAAQAIgIAEtAYAAAAMAAAAAAAAAAEAAAAAAAAAAQAAABsAAABwAAAAAgAAAAsAAADcAAAAAwAAAAUAAAAIAQAABQAAABAAAABEAQAABgAAAAMAAADEAQAAASAAAAYAAAAkAgAAAyAAAAYAAABMAwAAARAAAAEAAABsAwAAAiAAABsAAAByAwAAACAAAAMAAABLBQAAABAAAAEAAAB4BQAA";

    static int failures;

    static void check(String what, boolean ok, Object detail) {
        System.out.println((ok ? "ok   " : "FAIL ") + what + (detail == null ? "" : ": " + detail));
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        byte[] dex = java.util.Base64.getDecoder().decode(CATCHER_DEX);
        Path dir = Files.createTempDirectory("unresolved-catch");
        // Where the dynamic-DEX converter puts its jars (an app's code_cache).
        dalvik.system.VMRuntime.setProcessDataDirectory(dir.resolve("data").toString());
        try {
            Path jar = dir.resolve("catcher.jar");
            java.util.Map<String, String> errors = new java.util.HashMap<>();
            int n = com.macapk.dex.Main.run(java.util.List.of(dex), jar, errors);
            check("the fixture converts", n == 3 && errors.isEmpty(), n + " " + errors);
            URL jarUrl = jar.toUri().toURL();
            Path dexPath = dir.resolve("catcher.dex");
            Files.write(dexPath, dex);
            ClassLoader parent = UnresolvedCatchTypeTest.class.getClassLoader();

            run("converted jar", () -> new PathClassLoader(new URL[] {jarUrl}, parent) {}, null);
            run("in-memory DEX", () -> new InMemoryDexClassLoader(ByteBuffer.wrap(dex), parent), null);
            run("DexFile.loadClass", () -> new PathClassLoader(new URL[0], parent) {}, dexPath);
        } finally {
            try (var s = Files.walk(dir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void run(String kind, Supplier<ClassLoader> loaders, Path dexFile) throws Exception {
        ClassLoader l = loaders.get();
        Class<?> catcher;
        if (dexFile != null) {
            @SuppressWarnings("deprecation")
            DexFile d = new DexFile(dexFile.toFile());
            catcher = d.loadClass("Catcher", l);
            d.loadClass("Present", l);
            d.loadClass("Maker", l);
        } else {
            catcher = Class.forName("Catcher", false, l);
        }
        check(kind + ": Catcher loads", catcher != null && catcher.getClassLoader() == l, catcher);
        if (catcher == null) return;

        check(kind + ": Class.forName of the catch-only class before the clause is reached",
                notFound("MissingException", l), null);
        Object made = call(Class.forName("Maker", false, l), "instantiate");
        check(kind + ": new MissingException() outside a catch (MissingException) is NoClassDefFoundError",
                "java.lang.NoClassDefFoundError".equals(made), made);
        Object guarded = call(catcher, "guarded");
        check(kind + ": the error passes the missing clause to catch (Throwable)",
                "caught java.lang.NoClassDefFoundError".equals(guarded), guarded);
        Object present = call(catcher, "present");
        check(kind + ": a clause after the missing one still catches its type",
                "present".equals(present), present);
        check(kind + ": the class that is called stays not found", notFound("Missing", l), null);

        Class<?> p;
        try {
            p = Class.forName("MissingException", false, l);
        } catch (ClassNotFoundException e) {
            check(kind + ": the placeholder exists once the clause was reached", false, e);
            return;
        }
        check(kind + ": the placeholder is a final synthetic Throwable with no constructor",
                Throwable.class.isAssignableFrom(p) && Modifier.isFinal(p.getModifiers()) && p.isSynthetic()
                        && p.getDeclaredConstructors().length == 0 && p.getClassLoader() == l, p);
    }

    static boolean notFound(String name, ClassLoader l) {
        try {
            Class.forName(name, false, l);
            return false;
        } catch (ClassNotFoundException expected) {
            return true;
        }
    }

    static Object call(Class<?> c, String method) {
        try {
            Method m = c.getMethod(method);
            m.setAccessible(true);
            return m.invoke(null);
        } catch (java.lang.reflect.InvocationTargetException e) {
            return "threw " + e.getCause();
        } catch (ReflectiveOperationException e) {
            return "reflection: " + e;
        }
    }
}
