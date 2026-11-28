// FinalFieldReflectionTest -- what Reanimated's reflection on ART's
// java.lang.reflect.Field.accessFlags comes to on Win.apk's HotSpot.
//
// Reanimated (ReanimatedUIManagerFactory.create, ReanimatedNativeHierarchyManager's
// constructor; Bank Leumi) replaces a React Native field by reflection:
//
//     Field f = Base.class.getDeclaredField("mUIImplementation");   // private final
//     f.setAccessible(true);
//     try {
//         Field flags = Field.class.getDeclaredField("accessFlags");  // ART's
//         flags.setAccessible(true);
//         flags.setInt(f, f.getModifiers() & ~Modifier.FINAL);
//     } catch (NoSuchFieldException | IllegalAccessException e) { e.printStackTrace(); }
//     f.set(this, replacement);
//
// HotSpot's Field has no accessFlags (its count is "modifiers", and every member of
// Field is hidden from reflection: Reflection.fieldFilterMap, kept in Win.apk's
// java_base_patch), so the middle step throws NoSuchFieldException, caught: a stack
// trace in the log. The step that matters, f.set on a private final INSTANCE field
// after setAccessible(true), succeeds on HotSpot without it (a final field of an
// ordinary class is not a trusted final), so the replacement is made. This test pins
// both halves, so that a JVM option or overlay change that makes the set fail shows
// here. Why Win.apk does not add an accessFlags field to Field: HotSpot finds Field's
// fields by name, so an added accessFlags would be a second int, not ART's alias of
// modifiers; making a write to it change getModifiers() would mislead the JDK's own
// field accessor factory. Apps (Reanimated) catch the NoSuchFieldException and call
// Field.set anyway, which works.
//
// A static final is the other half. ART writes any final field through a Field made
// accessible; HotSpot refuses a static final ("Can not set static final ... field"), and
// an app that replaces a framework constant at start (a repackaged app's Application
// setting PackageInfo.CREATOR to its own Creator) died in its static initializer.
// Win.apk's java_base_patch/jdk/internal/reflect/ReflectionFactory.java gives such a
// field a writable accessor, as ART; without setAccessible it still throws, as on ART.
//
//   javac -d out windows/test/java/FinalFieldReflectionTest.java
//   java --patch-module java.base=<runtime>/lib/java_base_patch -cp out FinalFieldReflectionTest

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

public final class FinalFieldReflectionTest {
    private static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + what);
        if (!ok) failures++;
    }

    static class Base {
        private final Object mUIImplementation = "framework's";
        Object get() { return mUIImplementation; }
    }

    static final class Sub extends Base { }

    // As PackageInfo.CREATOR: a public static final of a class already initialized.
    static final class Info {
        public static final Object CREATOR = "framework's";
        public static final int VERSION = 1;
    }

    public static void main(String[] args) throws Exception {
        Sub obj = new Sub();
        Field f = Sub.class.getSuperclass().getDeclaredField("mUIImplementation");
        f.setAccessible(true);
        check(Modifier.isFinal(f.getModifiers()), "the field is final");
        boolean noSuchField = false;
        try {
            Field flags = Field.class.getDeclaredField("accessFlags");
            flags.setAccessible(true);
            flags.setInt(f, f.getModifiers() & ~Modifier.FINAL);
        } catch (NoSuchFieldException e) {
            noSuchField = true;
        }
        check(noSuchField, "Field.accessFlags: NoSuchFieldException, as Reanimated catches");
        f.set(obj, "reanimated's");
        // Read through compiled code, not reflection: what the class itself sees.
        for (int i = 0; i < 20_000; i++) obj.get();
        check("reanimated's".equals(obj.get()), "Field.set on a private final instance field takes effect");

        check("framework's".equals(Info.CREATOR), "Info initialized");
        Field creator = Info.class.getDeclaredField("CREATOR");
        boolean refused = false;
        try {
            creator.set(null, "app's");
        } catch (IllegalAccessException e) {
            refused = true;
        }
        check(refused, "Field.set on a static final without setAccessible: IllegalAccessException, as ART");
        creator.setAccessible(true);
        creator.set(null, "app's");
        check("app's".equals(creator.get(null)), "Field.set on an accessible static final takes effect (reflection)");
        Field version = Info.class.getDeclaredField("VERSION");
        version.setAccessible(true);
        version.setInt(null, 2);
        check(version.getInt(null) == 2, "Field.setInt on an accessible static final int takes effect");

        if (failures != 0) {
            System.out.println(failures + " FAILED");
            System.exit(1);
        }
        System.out.println("ALL PASSED");
    }
}
