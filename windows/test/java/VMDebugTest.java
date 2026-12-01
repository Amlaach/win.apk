// VMDebugTest -- dalvik.system.VMDebug (runtime/java/dalvik/system/VMDebug.java) has ART's static
// methods under AOSP's names and descriptors, as native code finds them with GetStaticMethodID,
// and answers as an app process with no debugger attached. Without the class, Appdome's
// libloader.so (clalit.android) called a null jmethodID and the process aborted.
// Prints ALL PASSED when every check holds.
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

public class VMDebugTest {
    static int failures = 0;

    static void check(String what, boolean ok, String detail) {
        System.out.println("  [" + (ok ? "PASS" : "FAIL") + "] " + what + (ok ? "" : ": " + detail));
        if (!ok) failures++;
    }

    // name, return type, parameter types: AOSP libcore dalvik/system/VMDebug.java (Android 14).
    static void hasStatic(Class<?> c, String name, Class<?> ret, Class<?>... params) {
        try {
            Method m = c.getMethod(name, params);
            check(name, Modifier.isStatic(m.getModifiers()) && m.getReturnType() == ret, m.toString());
        } catch (NoSuchMethodException e) {
            check(name, false, "missing");
        }
    }

    public static void main(String[] args) throws Exception {
        Class<?> c = Class.forName("dalvik.system.VMDebug");
        hasStatic(c, "isDebuggerConnected", boolean.class);
        hasStatic(c, "isDebuggingEnabled", boolean.class);
        hasStatic(c, "lastDebuggerActivity", long.class);
        hasStatic(c, "getVmFeatureList", String[].class);
        hasStatic(c, "threadCpuTimeNanos", long.class);
        hasStatic(c, "getMethodTracingMode", int.class);
        hasStatic(c, "getLoadedClassCount", int.class);
        hasStatic(c, "countInstancesOfClass", long.class, Class.class, boolean.class);
        hasStatic(c, "getRuntimeStat", String.class, String.class);

        check("no debugger connected", !(Boolean) c.getMethod("isDebuggerConnected").invoke(null), "true");
        check("debugging not enabled", !(Boolean) c.getMethod("isDebuggingEnabled").invoke(null), "true");
        check("no debugger activity: -1", (Long) c.getMethod("lastDebuggerActivity").invoke(null) == -1L, "not -1");
        check("method tracing inactive", (Integer) c.getMethod("getMethodTracingMode").invoke(null) == 0, "not 0");
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " failure(s)");
        System.exit(failures == 0 ? 0 : 1);
    }
}
