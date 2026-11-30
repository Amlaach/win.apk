// dalvik.system.VMDebug -- ART's debugging and profiling API
// (AOSP libcore/dalvik/src/main/java/dalvik/system/VMDebug.java, Android 14),
// answered as an app process with no debugger, tracer or agent attached.
//
// android.os.Debug is the public face of this class; native code reaches it
// directly. Appdome's libloader.so (Clalit) looks it up from JNI right after
// the first frame and calls its static methods (isDebuggerConnected and the
// like) with whatever GetStaticMethodID gave it: with the class missing that
// was a null jmethodID, and the variadic CallStatic*Method aborted the process.
// The names and descriptors are AOSP's, so a lookup by either finds them.
package dalvik.system;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.Collections;
import java.util.Map;

public final class VMDebug {
    public static final int TRACE_COUNT_ALLOCS = 1;

    public static final int KIND_GLOBAL_ALLOCATED_OBJECTS = 1 << 0;
    public static final int KIND_GLOBAL_ALLOCATED_BYTES = 1 << 1;
    public static final int KIND_GLOBAL_FREED_OBJECTS = 1 << 2;
    public static final int KIND_GLOBAL_FREED_BYTES = 1 << 3;
    public static final int KIND_GLOBAL_GC_INVOCATIONS = 1 << 4;
    public static final int KIND_GLOBAL_CLASS_INIT_COUNT = 1 << 5;
    public static final int KIND_GLOBAL_CLASS_INIT_TIME = 1 << 6;
    public static final int KIND_THREAD_ALLOCATED_OBJECTS = 1 << 16;
    public static final int KIND_THREAD_ALLOCATED_BYTES = 1 << 17;
    public static final int KIND_THREAD_GC_INVOCATIONS = 1 << 20;
    public static final int KIND_ALL_COUNTS = 0xffffffff;

    private VMDebug() {}

    /** No debugger: -1, "the time since the last debugger activity" when none is connected. */
    public static long lastDebuggerActivity() { return -1; }

    public static boolean isDebuggingEnabled() { return false; }

    public static boolean isDebuggerConnected() { return false; }

    public static String[] getVmFeatureList() {
        return new String[] {"method-trace-profiling", "method-trace-profiling-streaming",
                             "method-sample-profiling", "hprof-heap-dump", "hprof-heap-dump-streaming"};
    }

    public static void startClassPrep() {}
    public static void stopClassPrep() {}

    public static void startAllocCounting() {}
    public static void stopAllocCounting() {}
    public static int getAllocCount(int kind) { return 0; }
    public static void resetAllocCount(int kinds) {}

    public static void startMethodTracing(String traceFileName, int bufferSize, int flags, boolean samplingEnabled,
                                          int intervalUs) {}
    public static void startMethodTracing(String traceFileName, FileDescriptor fd, int bufferSize, int flags,
                                          boolean samplingEnabled, int intervalUs) {}
    public static void startMethodTracing(String traceFileName, FileDescriptor fd, int bufferSize, int flags,
                                          boolean samplingEnabled, int intervalUs, boolean streamingOutput) {}
    public static void startMethodTracingDdms(int bufferSize, int flags, boolean samplingEnabled, int intervalUs) {}
    public static int getMethodTracingMode() { return 0; }  // TracingMode.TRACING_INACTIVE
    public static void stopMethodTracing() {}

    public static void startEmulatorTracing() {}
    public static void stopEmulatorTracing() {}

    public static long threadCpuTimeNanos() {
        java.lang.management.ThreadMXBean bean = java.lang.management.ManagementFactory.getThreadMXBean();
        return bean.isCurrentThreadCpuTimeSupported() ? bean.getCurrentThreadCpuTime() : -1;
    }

    public static void startInstructionCounting() {}
    public static void stopInstructionCounting() {}
    public static void getInstructionCount(int[] counts) {
        if (counts != null) java.util.Arrays.fill(counts, 0);
    }
    public static void resetInstructionCount() {}

    public static void printLoadedClasses(int flags) {}
    public static int getLoadedClassCount() { return android.os.Debug.getLoadedClassCount(); }

    public static void dumpHprofData(String filename) throws IOException {
        dumpHprofData(filename, null);
    }
    public static void dumpHprofData(String fileName, FileDescriptor fd) throws IOException {
        throw new UnsupportedOperationException("heap dumps are not supported");
    }
    public static void dumpHprofDataDdms() {}
    public static void dumpReferenceTables() {}

    public static void crash() { throw new RuntimeException("VMDebug.crash()"); }
    public static void infopoint(int id) {}

    public static long countInstancesOfClass(Class<?> klass, boolean assignable) { return 0; }
    public static long[] countInstancesOfClasses(Class<?>[] classes, boolean assignable) {
        return new long[classes == null ? 0 : classes.length];
    }

    public static String getRuntimeStat(String statName) { return android.os.Debug.getRuntimeStat(statName); }
    public static Map<String, String> getRuntimeStats() { return Collections.emptyMap(); }

    public static void attachAgent(String agent, ClassLoader classLoader) throws IOException {
        throw new IOException("agents are not supported");
    }
    public static void allowHiddenApiReflectionFrom(Class<?> klass) {}
    public static void setAllocTrackerStackDepth(int stackDepth) {}

    public static void setCurrentProcessName(String processName) {}
    public static void addApplication(String packageName) {}
    public static void removeApplication(String packageName) {}
    public static void setUserId(int userId) {}
    public static void setWaitingForDebugger(boolean waiting) {}
}
