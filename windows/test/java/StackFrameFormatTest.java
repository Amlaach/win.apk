// StackFrameFormatTest -- a stack frame prints as Android's libcore prints it
// (windows/java/java_base_patch/java/lang/StackTraceElement.java): "class.method(file:line)",
// with no "java.base/" or class-loader prefix, so code that takes the part before the method
// name for a class name gets one Class.forName can load. The module and class loader are still
// reported by their own getters. Prints ALL PASSED when every check holds.
public class StackFrameFormatTest {
    static int failures = 0;

    static void check(String what, boolean ok, String detail) {
        System.out.println("  [" + (ok ? "PASS" : "FAIL") + "] " + what + (ok ? "" : ": " + detail));
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        StackTraceElement jdk = null;
        StackTraceElement own = null;
        // The top frame is java.lang.Thread.getStackTrace, a java.base frame.
        for (StackTraceElement e : Thread.currentThread().getStackTrace()) {
            if (jdk == null && "java.base".equals(e.getModuleName())) jdk = e;
            if (own == null && e.getClassName().equals(StackFrameFormatTest.class.getName())) own = e;
        }
        check("a java.base frame on the stack", jdk != null, "none");
        check("this class's frame on the stack", own != null, "none");
        if (jdk == null || own == null) {
            System.out.println(failures + " failure(s)");
            System.exit(1);
        }
        String text = jdk.toString();
        check("no module prefix", !text.startsWith("java.base/"), text);
        String className = text.substring(0, text.lastIndexOf('.', text.indexOf('(')));
        check("the text before the method is the class name", className.equals(jdk.getClassName()), className);
        Class<?> loaded = null;
        try {
            loaded = Class.forName(className);
        } catch (ClassNotFoundException e) {
            // reported below
        }
        check("Class.forName of it loads the class", loaded != null, className);
        check("getModuleName still answers", "java.base".equals(jdk.getModuleName()), jdk.getModuleName());
        String mine = own.toString();
        check("an app frame has no class-loader prefix",
              mine.startsWith(StackFrameFormatTest.class.getName() + ".main("), mine);
        StackTraceElement built = new StackTraceElement("app", "m.n", "1.0", "a.B", "c", "B.java", 7);
        check("a constructed frame is class.method(file:line)", built.toString().equals("a.B.c(B.java:7)"),
              built.toString());
        check("its getters keep what it was built with", "app".equals(built.getClassLoaderName())
              && "m.n".equals(built.getModuleName()) && "1.0".equals(built.getModuleVersion()), built.toString());
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " failure(s)");
        System.exit(failures == 0 ? 0 : 1);
    }
}
