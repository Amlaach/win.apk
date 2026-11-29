// binder_test.cpp -- winapk-binder-test, the cross-process Binder test on a
// real JVM: android.os.MacApkBinderTransport over host/binder_win.cpp between
// two (and, for the broker checks, three) processes.
//
// It creates a HotSpot JVM with the runtime's framework and loader jars plus
// the test classes, binds the transport's natives (and the few NativeOs ones
// ParcelFileDescriptor needs, and java.io's opens) as winapk-runtime does, and
// calls the Java test's main; FileShareDeleteTest runs in it too. The Java side (test/java/BinderTransportTest.java) starts more copies
// of this program for its other processes: the transport only talks to a peer
// that runs the same executable as this user.
//
//   winapk-binder-test <classpath> <main class> [args...]
//   winapk-binder-test --notify <name> <op> <package> <apk> <data removed 0|1> <server image>
//
// --notify is the launcher's call to the system broker at an install's commit
// (winapk/package_events.h, the very code Win.apk.exe runs), with no JVM: the
// Java test runs a copy of this program named Win.apk.exe above a bin\ folder
// to be the launcher, and this program from elsewhere to be anyone else. Exit
// code 0 told, 1 refused, 2 no broker, 3 failed.
//
// jvm.dll is found on PATH or under JAVA_HOME\bin\server. Exit code: what the
// Java main passes to System.exit (0 = every check passed).

#include "host_natives.h"
#include "java_io_open.h"
#include "winapk/guest_abi.h"
#include "winapk/mini_bionic.h"
#include "winapk/package_events.h"

#include <cstdio>
#include <string>
#include <vector>

#include <fcntl.h>
#include <io.h>
#include <jni.h>
#include <windows.h>

namespace {

int fail(const char* msg) {
    std::fprintf(stderr, "FAIL: %s\n", msg);
    return 1;
}

std::string utf8(const std::wstring& w) {
    if (w.empty()) return {};
    const int n = WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()), nullptr, 0, nullptr, nullptr);
    std::string s(static_cast<size_t>(n), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()), &s[0], n, nullptr, nullptr);
    return s;
}

std::wstring env_var(const wchar_t* name) {
    wchar_t buf[32768];
    const DWORD n = GetEnvironmentVariableW(name, buf, 32768);
    return (n > 0 && n < 32768) ? std::wstring(buf, n) : std::wstring();
}

// The NativeOs natives ParcelFileDescriptor and NativeOs.wrap use, as
// host/native_os.cpp has them.
jint JNICALL Os_fdForHandle(JNIEnv*, jclass, jlong handle) {
    HANDLE copy = nullptr;
    if (!DuplicateHandle(GetCurrentProcess(), reinterpret_cast<HANDLE>(handle), GetCurrentProcess(), &copy, 0, FALSE,
                         DUPLICATE_SAME_ACCESS))
        return -9;
    const int fd = _open_osfhandle(reinterpret_cast<intptr_t>(copy), _O_BINARY);
    if (fd < 0) CloseHandle(copy);
    return fd < 0 ? -24 : fd;
}
jlong JNICALL Os_handleForFd(JNIEnv*, jclass, jint fd) {
    const HANDLE h = reinterpret_cast<HANDLE>(_get_osfhandle(fd));
    HANDLE copy = nullptr;
    if (h == INVALID_HANDLE_VALUE ||
        !DuplicateHandle(GetCurrentProcess(), h, GetCurrentProcess(), &copy, 0, FALSE, DUPLICATE_SAME_ACCESS))
        return -1;
    return reinterpret_cast<jlong>(copy);
}
void JNICALL Os_closeHandle(JNIEnv*, jclass, jlong handle) { CloseHandle(reinterpret_cast<HANDLE>(handle)); }
// A shim function by name, as guest code binds it (host/native_os.cpp does the same).
template <typename F>
F shim(const char* name) {
    return reinterpret_cast<F>(winapk::mini_bionic_resolve(name));
}
int guest_errno() { return *shim<int*(WINAPK_GUEST_ABI*)()>("__errno")(); }
// close and dup through the Bionic shim, as the runtime's: a descriptor may be one of its objects (a
// socketpair end), which the CRT does not know.
jint JNICALL Os_close(JNIEnv*, jclass, jint fd) {
    return shim<int(WINAPK_GUEST_ABI*)(int)>("close")(fd) == 0 ? 0 : -guest_errno();
}
jint JNICALL Os_dup(JNIEnv*, jclass, jint fd) {
    const int r = shim<int(WINAPK_GUEST_ABI*)(int)>("dup")(fd);
    return r < 0 ? -guest_errno() : r;
}

// BinderTransportTest's descriptors that are not files, made and used as guest code does through the
// shim: a socketpair, an ASharedMemory region, SCM_RIGHTS (winapk/fd_transfer.h across processes).
struct GuestIovec {
    void* base;
    size_t len;
};
struct GuestMsghdr {
    void* name;
    uint32_t namelen;
    GuestIovec* iov;
    size_t iovlen;
    void* control;
    size_t controllen;
    int flags;
};
struct GuestCmsgFd {
    size_t len;
    int level, type;
    int fd, pad;
};
std::string jutf(JNIEnv* env, jstring s) {
    const char* c = s ? env->GetStringUTFChars(s, nullptr) : nullptr;
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}
jintArray JNICALL Shim_socketPair(JNIEnv* env, jclass) {
    int sv[2] = {-1, -1};
    shim<int(WINAPK_GUEST_ABI*)(int, int, int, int*)>("socketpair")(1, 1, 0, sv);  // AF_UNIX, SOCK_STREAM
    jintArray a = env->NewIntArray(2);
    env->SetIntArrayRegion(a, 0, 2, sv);
    return a;
}
// A 4096-byte region holding `text`, its protection narrowed to `prot`.
jint JNICALL Shim_region(JNIEnv* env, jclass, jstring text, jint prot) {
    const std::string t = jutf(env, text);
    const int fd = shim<int(WINAPK_GUEST_ABI*)(const char*, size_t)>("ASharedMemory_create")("test", 4096);
    if (fd < 0) return -1;
    shim<int64_t(WINAPK_GUEST_ABI*)(int, const void*, size_t)>("write")(fd, t.c_str(), t.size() + 1);
    shim<int(WINAPK_GUEST_ABI*)(int, int)>("ASharedMemory_setProt")(fd, prot);
    return fd;
}
// What a region holds, mapped (MAP_SHARED, PROT_READ), and its protection mask: "<text>|prot=<mask>".
jstring JNICALL Shim_regionText(JNIEnv* env, jclass, jint fd) {
    auto* mmap = shim<void*(WINAPK_GUEST_ABI*)(void*, size_t, int, int, int, int64_t)>("mmap");
    auto* munmap = shim<int(WINAPK_GUEST_ABI*)(void*, size_t)>("munmap");
    const int prot = shim<int(WINAPK_GUEST_ABI*)(int, int, void*)>("ioctl")(fd, 0x7706, nullptr);  // ASHMEM_GET_PROT_MASK
    void* p = mmap(nullptr, 4096, 1, 1, fd, 0);
    std::string out = p != reinterpret_cast<void*>(-1) ? static_cast<const char*>(p) : "(no mapping)";
    if (p != reinterpret_cast<void*>(-1)) munmap(p, 4096);
    out += "|prot=" + std::to_string(prot);
    return env->NewStringUTF(out.c_str());
}
jint JNICALL Shim_sendWithFd(JNIEnv* env, jclass, jint sock, jstring bytes, jint fd) {
    const std::string b = jutf(env, bytes);
    GuestIovec v{const_cast<char*>(b.data()), b.size()};
    GuestCmsgFd c{sizeof(size_t) + 3 * sizeof(int), 1, 1, fd, 0};  // SOL_SOCKET, SCM_RIGHTS
    GuestMsghdr m{nullptr, 0, &v, 1, fd >= 0 ? &c : nullptr, fd >= 0 ? sizeof(c) : 0, 0};
    const int64_t r = shim<int64_t(WINAPK_GUEST_ABI*)(int, const GuestMsghdr*, int)>("sendmsg")(sock, &m, 0);
    return static_cast<jint>(r < 0 ? -guest_errno() : r);
}
// One recvmsg: the bytes, and with a descriptor "|" and what Shim_regionText says of it.
jstring JNICALL Shim_recvWithFd(JNIEnv* env, jclass cls, jint sock) {
    char buf[256] = {0};
    GuestIovec v{buf, sizeof(buf) - 1};
    GuestCmsgFd c{0, 0, 0, -1, 0};
    GuestMsghdr m{nullptr, 0, &v, 1, &c, sizeof(c), 0};
    const int64_t r = shim<int64_t(WINAPK_GUEST_ABI*)(int, GuestMsghdr*, int)>("recvmsg")(sock, &m, 0);
    if (r < 0) return env->NewStringUTF(("errno " + std::to_string(guest_errno())).c_str());
    std::string out(buf, static_cast<size_t>(r));
    if (m.controllen >= sizeof(size_t) + 3 * sizeof(int) && c.type == 1 && c.fd >= 0) {
        jstring t = Shim_regionText(env, cls, c.fd);
        out += "|" + jutf(env, t);
        shim<int(WINAPK_GUEST_ABI*)(int)>("close")(c.fd);
    }
    return env->NewStringUTF(out.c_str());
}
// NativeLog.print, which the framework's logging ends in: to stderr.
void JNICALL Log_print(JNIEnv* env, jclass, jint, jstring tag, jstring msg) {
    const char* t = tag ? env->GetStringUTFChars(tag, nullptr) : nullptr;
    const char* m = msg ? env->GetStringUTFChars(msg, nullptr) : nullptr;
    std::fprintf(stderr, "[%s] %s\n", t ? t : "", m ? m : "");
    if (t) env->ReleaseStringUTFChars(tag, t);
    if (m) env->ReleaseStringUTFChars(msg, m);
}

const winapk::host::HostMethod kOs[] = {
    WINAPK_HOST_NATIVE("com.macapk.loader.NativeOs", "fdForHandle", "(J)I", Os_fdForHandle),
    WINAPK_HOST_NATIVE("com.macapk.loader.NativeOs", "handleForFd", "(I)J", Os_handleForFd),
    WINAPK_HOST_NATIVE("com.macapk.loader.NativeOs", "closeHandle", "(J)V", Os_closeHandle),
    WINAPK_HOST_NATIVE("com.macapk.loader.NativeOs", "close", "(I)I", Os_close),
    WINAPK_HOST_NATIVE("com.macapk.loader.NativeOs", "dup", "(I)I", Os_dup),
    WINAPK_HOST_NATIVE("com.macapk.loader.NativeLog", "print", "(ILjava/lang/String;Ljava/lang/String;)V",
                       Log_print),
};

const winapk::host::HostMethod kShimTest[] = {
    WINAPK_HOST_NATIVE("com.macapk.loader.BinderTransportTest", "socketPair", "()[I", Shim_socketPair),
    WINAPK_HOST_NATIVE("com.macapk.loader.BinderTransportTest", "region", "(Ljava/lang/String;I)I", Shim_region),
    WINAPK_HOST_NATIVE("com.macapk.loader.BinderTransportTest", "regionText", "(I)Ljava/lang/String;", Shim_regionText),
    WINAPK_HOST_NATIVE("com.macapk.loader.BinderTransportTest", "sendWithFd", "(ILjava/lang/String;I)I",
                       Shim_sendWithFd),
    WINAPK_HOST_NATIVE("com.macapk.loader.BinderTransportTest", "recvWithFd", "(I)Ljava/lang/String;", Shim_recvWithFd),
};

bool bind(JNIEnv* env, const winapk::host::HostMethod* m, size_t n) {
    for (size_t i = 0; i < n; ++i) {
        std::string cls = m[i].clazz;
        for (char& c : cls)
            if (c == '.') c = '/';
        jclass k = env->FindClass(cls.c_str());
        if (!k || env->RegisterNatives(k, &m[i].method, 1) != JNI_OK) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            std::fprintf(stderr, "cannot bind %s.%s\n", m[i].clazz, m[i].method.name);
            return false;
        }
    }
    return true;
}

}  // namespace

int wmain(int argc, wchar_t** argv) {
    if (argc == 8 && std::wstring(argv[1]) == L"--notify") {
        namespace pe = winapk::package_events;
        const pe::Told told = pe::tell_broker(static_cast<pe::Change>(_wtoi(argv[3])), argv[4], argv[5],
                                              _wtoi(argv[6]) != 0, argv[7], argv[2]);
        return told == pe::Told::kDone ? 0 : told == pe::Told::kRefused ? 1 : told == pe::Told::kNoBroker ? 2 : 3;
    }
    if (argc < 3) return fail("usage: winapk-binder-test <classpath> <main class> [args...]");
    HMODULE jvm = LoadLibraryW(L"jvm.dll");
    if (!jvm && !env_var(L"JAVA_HOME").empty())
        jvm = LoadLibraryW((env_var(L"JAVA_HOME") + L"\\bin\\server\\jvm.dll").c_str());
    if (!jvm) return fail("LoadLibrary jvm.dll (is the JDK on PATH or JAVA_HOME set?)");
    auto create = reinterpret_cast<jint(JNICALL*)(JavaVM**, void**, void*)>(GetProcAddress(jvm, "JNI_CreateJavaVM"));
    if (!create) return fail("no JNI_CreateJavaVM");

    std::vector<std::string> opts = {
        "-Djava.class.path=" + utf8(argv[1]),
        "-Xss16m",
        "--add-opens=java.base/java.io=ALL-UNNAMED",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.util=ALL-UNNAMED",
    };
    // The broker checks keep the data folder (app_uids.properties) under a
    // scratch android root, as the runtime's -Dmacapk.android.root does.
    if (const std::wstring root = env_var(L"WINAPK_TEST_ANDROID_ROOT"); !root.empty())
        opts.push_back("-Dmacapk.android.root=" + utf8(root));
    // Win.apk's java.base overlay, as winapk-runtime runs with it.
    if (const std::wstring patch = env_var(L"WINAPK_TEST_JAVA_BASE_PATCH"); !patch.empty())
        opts.push_back("--patch-module=java.base=" + utf8(patch));
    std::vector<JavaVMOption> jopts(opts.size());
    for (size_t i = 0; i < opts.size(); ++i) {
        jopts[i].optionString = const_cast<char*>(opts[i].c_str());
        jopts[i].extraInfo = nullptr;
    }
    JavaVMInitArgs vm_args;
    vm_args.version = JNI_VERSION_1_8;
    vm_args.nOptions = static_cast<jint>(jopts.size());
    vm_args.options = jopts.data();
    vm_args.ignoreUnrecognized = JNI_FALSE;
    JavaVM* vm = nullptr;
    JNIEnv* env = nullptr;
    if (create(&vm, reinterpret_cast<void**>(&env), &vm_args) != JNI_OK) return fail("JNI_CreateJavaVM");

    const winapk::host::HostMethods binder = winapk::host::native_binder_methods();
    // DataProtection too: the Google account checks seal the token store as the runtime does.
    const winapk::host::HostMethods sealing = winapk::host::native_data_protection_methods();
    if (!bind(env, binder.methods, binder.count) || !bind(env, kOs, sizeof kOs / sizeof kOs[0]) ||
        !bind(env, sealing.methods, sealing.count))
        return fail("binding the natives");
    // java.io's opens as winapk-runtime binds them (FileShareDeleteTest).
    if (!winapk::host::java_io_open_init(env)) return fail("binding java.io's opens");

    std::string main_class = utf8(argv[2]);
    for (char& c : main_class)
        if (c == '.') c = '/';
    if (main_class == "com/macapk/loader/BinderTransportTest" && !bind(env, kShimTest, sizeof kShimTest / sizeof kShimTest[0]))
        return fail("binding the shim test natives");
    jclass k = env->FindClass(main_class.c_str());
    jmethodID main = k ? env->GetStaticMethodID(k, "main", "([Ljava/lang/String;)V") : nullptr;
    if (!main) {
        env->ExceptionDescribe();
        return fail("main class not found");
    }
    jobjectArray args = env->NewObjectArray(argc - 3, env->FindClass("java/lang/String"), nullptr);
    for (int i = 3; i < argc; ++i) {
        const std::wstring a = argv[i];
        env->SetObjectArrayElement(args, i - 3,
                                   env->NewString(reinterpret_cast<const jchar*>(a.data()), static_cast<jsize>(a.size())));
    }
    env->CallStaticVoidMethod(k, main, args);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        std::fflush(stderr);
        return 1;
    }
    // main returned without System.exit: wait for the VM's other threads.
    vm->DestroyJavaVM();
    return 0;
}
