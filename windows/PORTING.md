# Win.apk porting notes and roadmap

This document records what has been learned while porting Mac.apk to Windows
x64, the decisions that follow from it, the state of the code under `windows/`,
and the work that remains before a production release. It is meant for whoever
continues the work, so it prefers concrete facts and file names over narrative.
`windows/README.md` covers building and running, `docs/ARCHITECTURE.md` is
the current overview of how the port works; this file covers the why and the
what next.

How to read it: sections 1 to 3, 5, 6 and 10 are reference and stay valid.
Section 4 was written as the first components landed and is kept as that
record; its inventory tables say which Mac pieces have a Windows counterpart
today. Section 7 is the current list of gaps. Each milestone in section 8
starts with a **Status** line saying what is done and what is still planned.

Contents

1. Goal and scope
2. How Mac.apk works and what changes on Windows x64
3. Decisions
4. Current state
5. Technical findings
6. Upstream behavior the port has to preserve
7. Known gaps and risks
8. Roadmap to production
9. Development workflow
10. Reference

---

## 1. Goal and scope

The goal is to run Android apps on Windows 10 and 11 on x64 (Intel and AMD) as
ordinary Windows processes, with no emulator and no virtual machine, by porting
the Mac.apk runtime. Win.apk is unofficial and is not affiliated with the
Mac.apk project. It is licensed under AGPL-3.0, like upstream.

Not in scope for now:

- Windows on ARM. It would be closer to the Mac model, since arm64 app code
  could run natively there, but the target hardware is x64.
- 32-bit Windows and 32-bit (x86) Android libraries.

## 2. How Mac.apk works and what changes on Windows x64

The fork was taken from upstream version 1.0.2238. Upstream has four parts (the
Mac-only native sources named in this section are no longer in this tree; they
are in Mac.apk's repository, and Win.apk keeps only the files it compiles):

| Part | Location | Approx. size | Role |
|---|---|---|---|
| Android framework reimplementation, DEX-to-JVM converter, boot loader | `runtime/java/` | 570K lines of Java | Runs app Java code on a stock HotSpot JVM |
| Native runtime | `runtime/src/` | 54K lines of C++ and Objective-C++ | JVM host, JNI implementations of framework natives (window, audio, media, camera, WebView), Cocoa window, ANGLE glue, APK reader |
| Native-code layer | `runtime/translator/` | 150K lines of C++ | arm64 ELF loader, Bionic libc shim (about 75K lines), ARM32-to-arm64 recompiler through LLVM IR |
| Launcher | `launcher/` | 18K lines of Swift | Control panel, per-app `.app` bundle generator, install helper |

On Apple Silicon an app's arm64 `.so` runs directly. Apple's arm64 calling
convention and Android's AAPCS64 agree on register arguments, so HotSpot calls
guest native methods through thin Mach-O trampolines, and guest code receives
HotSpot's own `JNIEnv`. The Bionic shim maps Android libc calls onto Darwin.

None of this carries over directly to x64:

1. An Intel or AMD CPU cannot execute arm64 code. Apps fall into three groups:
   - Apps with only Java or Kotlin code need nothing beyond the host side
     (window, input, graphics, audio).
   - Apps that ship `lib/x86_64/*.so` can run their native code directly,
     loaded by a new x86_64 ELF loader. Many games ship x86-64 builds because
     Google Play Games for PC prefers them.
   - Apps that ship only ARM libraries need binary translation. That is a
     separate research track (milestone M10). Its first stage, an
     interpreter for arm64-v8a code, is in place (section 4).
2. Android x86_64 code uses the System V AMD64 calling convention. Windows uses
   the Microsoft x64 convention. Every call between guest code and the host has
   to be bridged, including every JNI call in both directions.
3. The Bionic shim is written against POSIX and Darwin (kqueue, Mach, fork,
   signals, pthread). Windows needs its own implementation of most of it.
4. Mac services (Cocoa, Metal, AVFoundation, VideoToolbox, WKWebView,
   CoreLocation, GameController) need Windows equivalents.

What ports as is: almost all of `runtime/java`, including the DEX converter.
Only a small set of things there is Mac-specific: paths under `~/Library`, and
calls to macOS tools and APIs such as `plutil`, `lsregister`, `xattr`,
`NSWorkspace`, `open`, `pmset`, `lp` and `security`. Upstream's loader and shim
remain useful as a behavioral reference even where the code itself cannot be
reused.

## 3. Decisions

D1. Target Windows x64 with an x86_64 guest ABI. ARM-only apps come later, if
at all.

D2. Leave the upstream tree alone. All Windows code lives under `windows/`. The
upstream files changed so far are listed in `windows/README.md` ("Changes to
the upstream tree"): each is a hook Windows needs, or a framework fix that is
not Windows-specific and worth offering upstream. Every future change to an
upstream file must be listed there. This keeps `git merge upstream/main`
cheap.

D3. Use clang only. MSVC cannot emit System V calls. MinGW GCC 13 accepts
`__attribute__((sysv_abi))` but emits broken SEH unwind directives for such
functions (`.seh_handlerdata used outside of .seh_proc block`). CI uses MSYS2
CLANG64. On Linux the code is cross-compiled with clang, lld and the mingw-w64
headers, and tested under Wine.

D4. Bridge the calling conventions with one rule: every host function that
guest code can call is declared `WINAPK_GUEST_ABI` (`sysv_abi`), and every guest
function pointer the host calls has a `WINAPK_GUEST_ABI` type. Clang then emits
the right prologues, including saving rdi, rsi and xmm6 to xmm15 where needed.
Calls whose shape is only known at runtime go through generated thunks
(`src/abi_thunk.cpp`).

D5. Load ELF segments by copying them into one `VirtualAlloc` region.
`MapViewOfFile` cannot be used, because its file offsets must be multiples of
the 64 KiB allocation granularity while ELF segments are aligned to 4 KiB or
16 KiB. This costs some memory, which is acceptable.

D6. Give guest code its own `JNIEnv` and `JavaVM`. Upstream patches HotSpot's
JNI function table in place. That cannot work here, because HotSpot's entries
use the Microsoft convention while guest code calls them with System V. The
guest table is generated from `jni.h`.

D7. Ship in small pull requests, each one green on a real `windows-latest`
runner before it is merged. Merge with rebase to keep history linear.

D8. Get x86_64 apps working end to end first (Java-only, then apps with
x86_64 libraries); ARM support (M10) comes after that. To keep that door open
without building anything for it now, guest code enters the system in exactly
three places: the loader (`ElfImage`), the linker's image registry
(`GuestLinker`) and native-method binding (`jni_bind`). An ARM backend would
plug in there and nowhere else, so new code must not call guest functions or
inspect guest images around them. An APK that ships only ARM libraries the
port cannot run (32-bit armeabi-v7a) has to be reported as such to the user,
not fail somewhere later.

The arm64 backend (M10, stage 1) kept to this: `ElfImage` loads arm64
libraries and registers their text with the interpreter, `jni_bind` asks it
for an entry point, and everything else still sees System V functions. Host
code that calls an arm64 function pointer it was handed (a callback) needs no
change at all: arm64 text is never mapped executable, and the execute fault
is turned into a call through the interpreter (`src/arm64/arm64_guest.cpp`).

## 4. Current state

Everything in this section is merged on `main` and tested in CI on
`windows-latest`. Paths are relative to `windows/`.

### Components

| File | What it does |
|---|---|
| `include/winapk/elf64_defs.h` | ELF64 and x86-64 psABI structures and constants (Windows has no `<elf.h>`) |
| `include/winapk/guest_abi.h` | `WINAPK_GUEST_ABI` and a table of System V versus Microsoft x64 differences |
| `src/elf_loader.cpp` | Loads Android x86_64 shared objects: copies PT_LOAD segments; applies RELA, RELR (`DT_RELR` and `DT_ANDROID_RELR`) and Android APS2 packed relocations; sets per-page protections; resolves IRELATIVE; seals PT_GNU_RELRO; runs `DT_INIT` and `DT_INIT_ARRAY`; looks up exports and the symbol covering an address. The map, link and initialize phases can run separately |
| `src/linker.cpp` | The guest linker: loads a library with its `DT_NEEDED` tree in bionic's order (map all, link all, constructors dependencies first), answers system libraries from the shim, keeps the registry of loaded images, and provides the guest's `dlopen`, `android_dlopen_ext`, `dlsym` (with `RTLD_DEFAULT` and `RTLD_NEXT`), `dlclose`, `dlerror` and `dladdr` |
| `src/fs_tls_patch.cpp` | Rewrites Bionic stack-guard loads (`%fs:0x28`) to `%gs:0x28` |
| `src/mini_bionic.cpp`, `src/bionic/` | The Windows Bionic shim. `mini_bionic.cpp` holds the core (malloc family, `__stack_chk_fail`, `__cxa_atexit`, `qsort` with a guest comparator, Linux `errno` translation from the UCRT and Win32) and merges the module tables: `string.cpp` (string.h, ctype, 32-bit `wchar_t`, `strto*`, FORTIFY `_chk`), `printf.cpp` (a printf engine reading the System V `va_list`, the printf family and liblog's variadic calls), `pthread.cpp` (futex-style mutexes, condition variables, rwlocks, once, keys and threads on `WaitOnAddress` over bionic's struct layouts, plus semaphores), `stdio.cpp` (file descriptors, `stat` and `statfs` in bionic's layouts, directories, `FILE`), `paths.cpp` (Android's absolute paths under the android root, `/system/fonts`, `/dev/null`), `cpuinfo.cpp` (`/proc/cpuinfo` from CPUID and `/sys/devices/system/cpu/{possible,present,online}`, as an x86_64 device's kernel shows them), `fd.cpp` (descriptors that are not files: pipes, eventfd, epoll and `mkfifo`'s named pipes as objects with one readiness counter; `poll`, `select`, `epoll_wait` over all descriptors, asleep in `WSAPoll` when sockets are among them, with edge-triggered and one-shot epoll interest), `socket.cpp` (BSD sockets on Winsock with Linux's constants and socket options translated, multicast membership included, `getaddrinfo`, `inet_*`, `getifaddrs` and the `if_*` name and index functions), `looper.cpp` (the NDK's `ALooper`), `zlib.cpp` (`libz.so` on the real zlib, linked statically: each guest `z_stream`, 112 bytes on LP64, gets an 88-byte host one, with the fields copied in and out on every call, 64-bit totals, and guest `zalloc`/`zfree`), `locale.cpp` (the C and C.UTF-8 locales libc++ builds on, UTF-8 conversion, `<wctype.h>`, more `<wchar.h>`; the `*_l` functions are aliases) and `misc.cpp` (clocks and time, `mmap` on `VirtualAlloc` with `PROT_NONE` as a reservation and shared or read-only file mappings as views of the file, system properties, the guest environment and `environ`, `syscall` for futex and friends and for raw `mmap`, `mprotect` and `munmap`, `sysconf`, `uname`, `getauxval`, `arc4random`, the rand48 family, `getopt` on the CRT's own, libm) |
| `src/jnigraphics.cpp` | libjnigraphics (`AndroidBitmap_getInfo`, `lockPixels`, `unlockPixels`): upstream's section of `bionic_shim.cpp` on its `android.graphics.Bitmap`, cut out at build time (`cmake/extract_bitmap.cmake`) behind System V entry points |
| `src/abi_thunk.cpp` | Small x86-64 code emitter. Produces native-method thunks (Microsoft x64 caller to System V guest, built from a Java signature, swapping in the guest `JNIEnv*`) and System V variadic entry stubs |
| `tools/gen_jni_slots.py`, `src/jni_slots.inc` | Generated list of the 235 `JNINativeInterface_` slots, each tagged as plain, variadic or `va_list`, with the matching `...A` slot for the variadic ones |
| `src/guest_jni.cpp` | Guest `JNIEnv` and `JavaVM`: one shared System V table that forwards into HotSpot, a guest env per thread, and `GetEnv`, `AttachCurrentThread` and `DetachCurrentThread` |
| `src/jni_variadic.cpp` | The `Call<T>Method`, `Call<T>MethodV` and `NewObject` families. Reads the argument stream against the method signature and calls HotSpot's `Call<T>MethodA` form |
| `src/jni_bind.cpp` | Binds guest natives into HotSpot: the guest `RegisterNatives` slot wraps each function in a thunk, and a JVMTI `NativeMethodBind` hook swaps guest addresses for thunks. Thunks are cached per function and signature. Also the cached JVMTI signature provider |
| `include/winapk/arm64_cpu.h`, `src/arm64/arm64_cpu.cpp`, `src/arm64/arm64_simd.cpp` | M10, stage 1: an AArch64 (A64) interpreter. The base integer ISA, branches (PAC and BTI hints as no-ops), every load/store form, exclusives as compare-and-swap, acquire/release, the LSE atomics, scalar FP with Arm's saturating conversions, and the Advanced SIMD forms compilers emit for C and C++. Unimplemented encodings stop the guest with their address |
| `include/winapk/arm64_guest.h`, `src/arm64/arm64_guest.cpp` | The arm64 bridge: per-thread CPU state, a guest stack (4 MiB, or `pthread_create`'s size when larger, up to 64 MiB; what `pthread_getattr_np` reports to guest code) and bionic's TLS slots; guest calls to host (System V) functions with AAPCS64 arguments moved to System V registers and stack, and AAPCS64 `va_list`s rewritten for the functions that take one (the printf family, the JNI `...V` forms); host calls into guest code through an execute-fault handler, or `host_callable()` thunks |
| `java/com/winapk/tools/AppInstall.java` | `winapk-tools.jar`: installs an APK or a split bundle (`.apkm`, `.xapk`, `.apks`) in the device layout upstream reads, `data/app/~~<nonce>/<package>-<nonce>/` with `base.apk` (a hard link for a plain APK), `split_<name>.apk` (chosen as upstream's `SelectBundleApks` does) and the host ABI's libraries in `lib/<isa>/` |
| `host/guest_libs.cpp`, `host/guest_stub.cpp`, `host/translator_main.cpp` | An app's x86_64 native libraries (M4): `macapk-translator.exe` copies `winapk-guest-stub.dll` per library, the stub's `JNI_OnLoad` loads the ELF through the linker, `NativeLibrary.findEntry0` resolves natives by name, missing system functions become reporting stubs |
| `host/runtime_main.cpp` | `winapk-runtime`, the host that runs an APK: installs the app first (above, once per input file), converts its DEX with upstream's converter (cached), creates the JVM in-process with upstream's options, binds the host natives and calls `Boot.run` |
| `host/host_natives.cpp` | Binds every native method of upstream's 39 host classes: the Windows implementation where there is one, otherwise a stub that returns zero and logs its name on first call |
| `host/native_log.cpp`, `host/native_cocoa.cpp` | `NativeLog`, and `NativeCocoa`: screen metrics, a 60 Hz render tick driving the app's renderer, presents, input delivery to `TouchDispatcher`, and headless mode (frames optionally written to a BMP) |
| `compat/CoreFoundation/CoreFoundation.h`, upstream `runtime/src/native_sqlite.cpp` | SQLite for apps: upstream's `NativeSqlite` bridge compiled unchanged, with the few CoreFoundation string calls it makes implemented on Win32. SQLite is the official amalgamation, downloaded and hash-checked at configure time |
| `host/win32_window.cpp` | The app's Win32 window on its own UI thread: frames painted with GDI and scaled to the per-monitor-DPI client area; mouse to `MotionEvent`, wheel to a short drag, keyboard to `KeyEvent` (Escape is BACK); minimize and restore for `moveTaskToBack`/`Front`; the app's launcher icon (Boot's `icon.png`, decoded with WIC) as the window and taskbar icon |
| `scripts/build_java.sh`, `scripts/stage_runtime.sh` | Build upstream's Java runtime with a stock JDK and stage `bin/` and `lib/` into a runnable folder (the platform resource APK came from upstream's `scripts/build_framework_res.sh` then; now from android-all, `scripts/build_aosp_res.sh`) |
| `tools/elfrun_main.cpp` | `winapk-elfrun`, the loader and ABI test runner |
| `tools/jvmrun_main.cpp` | `winapk-jvm-run`, the real-JVM end-to-end test |

### Tests

| Binary | What it shows |
|---|---|
| `winapk-elfrun` | Two builds of an Android test library (plain RELA, and APS2 plus RELR) load and run: int, double and stack-passed arguments; RELATIVE and `R_X86_64_64` relocations; constructors; shim calls; stack-protected code on the main thread and on new threads; a guest comparator called from host `qsort`; a host callback called from guest code; and the `gs:[0x28]` alias |
| `winapk-thunk-test` | The native-method thunk handles mixed, stack-overflowing and narrow arguments and swaps the env; the variadic entry stub builds a correct `va_list`; the tagged stub returns zero for any return type |
| `winapk-jni-test` | The guest `JNIEnv` forwards correctly against a mock JVM, for several return types and argument shapes, and `JavaVM::GetEnv` hands back a guest env |
| `winapk-jni-variadic-test` | The variadic bridge works for all four call kinds (virtual, static, nonvirtual, `NewObject`), for int, long, object, float and double arguments, through both `...` and `va_list` |
| `winapk-linker-test` | A four-library tree (root, a `DT_NEEDED` cycle between two libraries, and a plugin opened at runtime) loads through the linker: constructors run dependencies first, symbols resolve across the cycle and in bionic's order (a library listed before `libc.so` interposes libc's names, one listed after does not, an `RTLD_GLOBAL` library comes first), `dlsym` on a library finds its dependencies' symbols, `dlsym` reads the symbol tables as a packed library's constructors left them, the registry tells guest from host addresses, and the guest's `dlopen`, `dlsym`, `dlerror` and `dladdr` behave like bionic's |
| `winapk-bionic-test` | `test/guest/bionic_guest.c` exercises the shim from guest code: string and ctype functions, `strerror` with Linux numbering, `snprintf` through the System V `va_list` (integers, floats, strings, `%n`, `*` widths), `sscanf` (64-bit `%ld`, sets, skips), mutexes, condition variables and threads, keys with destructors, files and `stat`, directories, `FILE` I/O, ELF TLS across threads (`.tdata` and `.tbss`, local- and general-dynamic), system properties, UTF-8 conversion and locales, `syscall` (futex wait, wake and timeout), an 8 GiB `PROT_NONE` reservation opened by `mprotect`, V8's page permissions (guard pages over reserved pages, ranges across two mappings), `environ`, Android paths under the android root, pipes and eventfd with `poll` and `epoll` across threads, loopback TCP sockets, `socketpair`, `getaddrinfo`, `ALooper` callbacks and wakes, `setenv`/`getenv`, clocks, `mmap` and `sysconf` |
| `winapk-jvm-run` | With a real HotSpot JVM: a library loaded through the linker runs its `JNI_OnLoad`, which registers `nativeMix` through the guest `RegisterNatives`; `nativeAdd` is handed to HotSpot as a raw guest address and the `NativeMethodBind` hook has to replace it. Both are called from Java, and `nativeAdd` calls back into Java through a variadic `CallStaticIntMethod` and through `CallStaticIntMethodV` with its own `va_list`. `nativeAdd(3, 4)` must return 19. CI runs it twice: with the x86_64 build of the library and with the arm64 build, through the interpreter |
| `winapk-arm64-test` | The arm64 interpreter against the host: `test/guest/arm64_isa.c` (integer, bitfield, division, 128-bit, atomics with and without LSE, scalar FP and conversions, half precision, auto-vectorized NEON loops) is built into the test and into three arm64 libraries (-O2, -O3, -O3 with ARMv8.1), and every function must return the same bits both ways. Then `test/guest/arm64_bridge_guest.c`: constructors, the stack protector, libc calls, variadic `snprintf` with stack arguments, the guest's `va_list` given to `vsnprintf`, a guest comparator in host `qsort` (also nested), four `pthread_create` threads, `__cxa_atexit`, and calls with ten integer and two double arguments in both directions. Every check runs on the interpreter and on the JIT. Last, `test/guest/arm64_bench.c` (compute, float/NEON, indirect calls, a memory chase, small libc calls, a guest `qsort` comparator) natively and on the JIT: the ratio, the JIT's first-call translation cost, and the share of time in host functions with the transitions per run |
| `winapk-gl-test` | ANGLE (WARP or SwiftShader on CI) opens the app's display through `gl_surface`, a context of the test's clears and scissor-clears a pbuffer, and the frame `gl_read_current` reads back has the right colors, top row first; then two threads with a context each on the app's display draw a buffer object's strip, one after the other made its context current and then both at once, and each reads back its own colour (`host/gl/gl_turn.h`) |
| `winapk-gl-turn-test` | The GL turns (`host/gl/gl_turn.h`) against a fake renderer that, like ANGLE's `StateManager11`, holds the state of the context made current last: a thread's call always finds its own context's state, a displaced context is made current again once, EGL calls re-bind nothing, a release ends a thread's turns, and 4 threads' 80,000 calls never overlap |
| Headless boot (CI) | `winapk-runtime` boots the F-Droid Sudoku APK on `windows-latest`: DEX conversion, `Application.onCreate`, the first activity resumed, and 30 frames presented. The log and the last frame are a CI artifact |

### Not there yet

The component table above predates most of the host: `docs/ARCHITECTURE.md`
is the current description of what works, and `windows/host/` the current
set of natives (one file per Java class, named in `host_natives.h`). What is
still missing, as of 2026-11: video playback (MediaPlayer's video and the NDK
media API), OpenSL ES, Vulkan, sensors, W^X thunks with unwind tables, code signing,
32-bit `armeabi-v7a`, and the Play Store features Google Play services
cannot stand in for (purchases, Play Integrity, the Maps SDK's map). Section 7
has the finer gaps.

### Mac code inventory

Every part of upstream that is Mac-specific, with its Windows counterpart and
status. The Java framework (`runtime/java`, about 570,000 lines) is not listed:
it runs on Windows as it is, apart from the small changes listed in
`README.md`. Priority: **1** blocks most apps, **2** many apps, **3** some
apps, **later** belongs to a later milestone, **n/a** not needed for x86_64.

**Host natives** (the Java classes whose native methods the Mac host
implements in `runtime/src`; on Windows `windows/host/native_*.cpp`):

| Java class | Natives | Mac source | Windows | Status | Priority |
|---|---|---|---|---|---|
| `NativeCocoa` | 54 | `cocoa_bridge.mm`, `native_methods.cpp` | Win32 window, input, overlay layer, orientation, `ShellExecute` for links, `WDA_EXCLUDEFROMCAPTURE` for FLAG_SECURE | 50 done (left: `presentSurfaceBitmap`, custom URL schemes, the test harness hooks) | 1 |
| `NativeLog` | 5 | `native_methods.cpp` | `native_log.cpp` | done (the JNI tracer and pairip gate answer "not here") | - |
| `NativeSqlite` | 26 | `native_sqlite.cpp` | upstream file + CoreFoundation shim | done | - |
| `NativeOs` | 18 | `native_os.cpp` | `host/native_os.cpp`, through the shim (one descriptor table, Linux errno); `fdForHandle`/`handleForFd` bridge Windows' handle-based `FileDescriptor` | done (no `.xz`) | - |
| `NativeLooper` | 7 | `native_methods.cpp` | `host/native_looper.cpp` on the shim's `ALooper`: Java loopers block in the native poll | done (no native vsync) | - |
| `NativeLinker` | 3 | `native_linker.cpp` | `host/guest_libs.cpp` | done | - |
| `NativeAudio` | 41 | `audio_backend.mm` | `host/native_audio.cpp`, `audio_engine.cpp` (a WASAPI mixer, a silent clock without a device), `audio_decode.cpp` (WAV, Ogg Vorbis with stb_vorbis, Media Foundation for the rest) | done (speed and pitch move together) | - |
| `NativeMedia` | 38 | `media_decode.mm`, `video_toolbox.mm`, `video_vp8/vp9_decode.mm` | Media Foundation, libvpx | not started | 2 |
| `NativeImageCodec` | 1 | `native_methods.cpp` | `host/native_image.cpp`: libwebp for WebP, WIC for the rest | done | - |
| `NativeGles`, `GLES10`-`GLES32`, `GLUtils` | 3 + 637 + 2 | `native_methods.cpp`, `gles*_bridges.inc`, `angle_glue.cpp` | `host/gl/`: upstream's bindings compiled unchanged (`gl_bridges.cpp`), `gl*` forwarders into ANGLE's DLLs (`gl_stubs.inc`), the app's display, and a window surface's frame read back at each swap (`gl_surface.cpp`) | done for Java GL (`GLSurfaceView`, libGDX) and guest `libGLESv1_CM`/`libGLESv2`/`libGLESv3` (`host/gl/guest_gl.cpp`) | - |
| `EGL14`, `EGL15`, `EGLExt`, `MacApkEGL10` | 52 | `native_methods.cpp`, `egl14_bridges.inc`, `angle_glue.cpp` | `host/gl/gl_bridges.cpp` (upstream's `egl14_bridges.inc`) on ANGLE | done for Java and guest `libEGL` (window surfaces are pbuffers, see "OpenGL") | - |
| `ClipboardManager` | 7 | `clipboard_bridge.mm` | `host/native_clipboard.cpp`: text, CF_HTML, URL, the concealed and history-exclusion formats for sensitive clips | done | - |
| `DocumentPickerHandler` | 2 | `document_picker.mm` | `host/native_picker.cpp`: `IFileOpenDialog`/`IFileSaveDialog`, folder mode, MIME filters | done | - |
| `HostIcu` | 2 | `icu_host_bridge.cpp` | none: removed with Win.apk's own `android.icu` (AOSP's ICU4J, in `aosp-graphics.jar`, needs no host natives) | gone | - |
| `HostWallpaper` | 2 | `wallpaper_bridge.mm` | `host/native_wallpaper.cpp`: the desktop wallpaper and its placement style, through WIC | done | - |
| `AudioInputBridge` | 10 | `audio_input.mm` | `host/native_audio_input.cpp`: WASAPI capture resampled to the app's format; the privacy switch is the permission | done | - |
| `LocationBridge` | 12 | `location_bridge.mm` | `host/native_location.cpp`: `Windows.Devices.Geolocation` through its ABI; Windows' privacy settings (the consent store) are the host authorization | done | - |
| `GamepadBridge` | 1 | `gamecontroller_bridge.mm` | `host/native_gamepad.cpp`: XInput controllers, polled | done (no rumble or player LED) | - |
| `CameraBridge` | 30 | `camera_capture.mm` | `host/native_camera.cpp`: Media Foundation capture, each webcam as a back and a front camera; a virtual camera from `CameraBridge.java` when there is none | done | - |
| `MediaStoreProvider` | 7 | `photos_bridge.mm` | `host/native_photos.cpp`: the Pictures and Videos folders, shell thumbnails | done | - |
| `MacApkWebViewBridge` | 29 | `webview_bridge.mm` | WebView2 | done (`native_webview.cpp`; Custom Tabs: `HostBrowserTab`) | 2 |
| `NativeSignIn` | 2 | `gms_signin.mm` | `host/native_signin.cpp`: Google's EmbeddedSetup page in a WebView2 window with an in-private profile, the `oauth_token` cookie read back | done (needs the WebView2 Runtime) | - |
| `NativeActivity`, `InputQueue` | 22 + 5 | `bionic_shim_nativeactivity.cpp` | `host/native_activity.cpp`: the activity callbacks, the NDK input queue and `AConfiguration` over the guest linker and the shim's `ALooper` | done | - |
| Firebase C++ helpers (4 classes) | 4 | the app's own native code | with M4 | - | - |

**Other host code** (`runtime/src`):

| Mac source | Lines | What it does | Windows | Status |
|---|---|---|---|---|
| `main.cpp` | 3,890 | launcher entry: install, convert, start the JVM, `--gms` | `host/runtime_main.cpp` (`--gms` too) | done for Java apps |
| `jvm_loader.cpp` | 792 | in-process HotSpot | `host/runtime_main.cpp` | done |
| `apk_unpacker.cpp` | 4,473 | install layout, split bundles, DEX conversion | `java/.../AppInstall.java` + the upstream converter | done |
| `window_policy.cpp`, `window_traits.cpp` | 3,009 | window shape per activity, orientation, resize | `win32_window.cpp`, `DisplayConfig` (section 7, "Display") | resizing, orientation and the letterbox done; no per-activity window shape |
| `apk_native_exec.cpp` | 509 | APK-shipped executables | later (M5) | not started |
| `app_process_group.cpp` | 66 | child processes die with the app | a job object with `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE` the app's process holds (`src/bionic/process.cpp`, `app_process_group`): every `--exec` program joins it before it runs (`host/exec_main.cpp`, `--app-job`), its own programs are born in it, and all end when the app's process ends, as Android's process group | done |
| `app_native_stub.cpp` | 19 | no-op library for unloadable `.so` | not needed: a library that cannot load fails as on Android | - |
| `host_keymap.h` | 157 | host keys to Android keys | `android_key_code` in `win32_window.cpp` | done |

**Native code support** (`runtime/translator/src`):

| Mac source | Lines | What it does | Windows | Status |
|---|---|---|---|---|
| `arm64_native.cpp`, `arm64_pack.cpp`, `arm64_macho_emit.cpp` | 17,585 | load arm64 `.so` on Apple Silicon | `src/elf_loader.cpp`, `src/linker.cpp`, `host/guest_libs.cpp` (x86_64) | done; dynamic ELF TLS done, static TLS missing |
| `main.cpp` (translator CLI) | 9,744 | `.so` to a host library | `host/translator_main.cpp` + `host/guest_stub.cpp` | done |
| `bionic_shim.cpp` | 66,962 | Android's libc, libdl, liblog, libm, libandroid... on Darwin | `src/mini_bionic.cpp` and `src/bionic/` on the Windows CRT and Win32 (M5) | about 520 functions |
| `bionic_shim_jni_bare.cpp`, `_jni_cxxwrap.cpp` | 1,119 | variadic JNI calls | `src/jni_variadic.cpp` | done |
| `bionic_shim_sigchain.cpp`, `_signal.cpp` | 1,913 | signals and chaining with the JVM | `src/bionic/signal.cpp`: delivery on vectored exception handling, injection for pthread_kill into a thread in guest code, a posted signal that ends a shim wait for one that is not (M5) | done for x86_64 guests; handlers in arm64 libraries are not called |
| `bionic_shim_sensors.cpp` | 540 | NDK sensors | port as is (M5) | not started |
| `bionic_shim_vulkan.cpp` | 401 | Vulkan over MoltenVK | the system Vulkan loader (M6) | not started |
| `bionic_shim_cacerts.cpp` | 218 | CA store from the Mac's roots | `src/bionic/cacerts.cpp`: the roots Windows trusts (user, machine, policy; less Disallowed and expired) plus the JDK's | done |
| `bionic_shim_forkwatch.cpp`, `_elfexec.cpp`, `elfexec_main.cpp` | 1,471 | forked and shipped executables | later (M5) | not started |
| `media_ndk.cpp` | 701 | NDK `AMediaCodec` | `host/ndk_media_codec.cpp`: decoders and encoders, extractor and data source on `video_decode.h` and `media_encode.h`, with no JVM; `host/ndk_media_muxer.cpp`: the muxer on `mp4_writer.h` and `webm_writer.h`; `host/native_media.cpp` has `AMediaFormat`, the keys and the crypto answers | done but DRM and an encoder's input surface |
| `bionic_shim.cpp`: `ANativeWindow_*`, `AAssetManager_*` | - | libandroid's native window and assets | `host/native_window.cpp`, `host/native_asset.cpp` (assets through Java's AssetManager; no native APK index yet) | done |
| `bionic_shim.cpp`: OpenSL ES | - | libOpenSLES on the audio mixer | `host/native_opensles.cpp`: Win.apk's own instead, from the 1.0.1 spec and AOSP's behaviour (players pulled by the mixer, file and http players, decoding to a queue, recorders), on `audio_engine.h`, `audio_pcm.h` and `audio_capture.h` | done |
| `bionic_shim.cpp`: libjnigraphics | - | `AndroidBitmap_*` | `src/jnigraphics.cpp`: upstream's section, extracted at build time | done |
| `pairip_*`, `art_jni_offsets.h` | 5,286 | an anti-tamper check's expectations | not ported: out of scope | - |
| `arm32_lifter.cpp`, `bionic_shim_arm32*.cpp`, `bionic_shim_gles1.cpp`, `elf_reader.cpp`, `elf64_reader.cpp` | 19,296 | ARM translation | n/a (D8: the ARM stage) | - |

**Launcher** (`launcher/*.swift`, 17,851 lines): the Mac app library, install
UI and per-app bundles. Windows: `launcher/launcher_main.cpp` (`Win.apk.exe`),
an app library that installs APKs (`winapk-runtime --install-only` renders the
icon and name, as upstream's `--extract-only` does) and gives each app a Start
menu and desktop shortcut, plus an Inno Setup installer (`package/winapk.iss`).
Still to come from upstream's launcher: updates, per-app settings, app data
management.

## 5. Technical findings

These were measured or discovered during the work. They are written down so
nobody has to find them again.

### Loader and ABI

- The Android x86_64 stack protector loads its guard with
  `mov rax, qword ptr fs:[0x28]` (`64 48 8b 04 25 28 00 00 00`). 64-bit
  Windows gives user mode no way to set the FS base. Replacing the FS prefix
  (0x64) with the GS prefix (0x65) keeps the instruction length and makes the
  load read `NT_TIB.ArbitraryUserPointer` (TEB offset 0x28). The value only has
  to stay constant between a function's prologue and epilogue on one thread.
  This was verified on real Windows, including threads where the slot was never
  written. On the test library, the 28 patched sites matched the count reported
  by `objdump` exactly.
- Some libraries write their code after loading. IBM Trusteer's
  `libtaz_full.*.so` (Mercantile and other banking apps) keeps `.text`
  encrypted on disk; its first `DT_INIT_ARRAY` entry, in a `.tsotext`
  section, `mprotect`s `.text` writable, decrypts it and makes it
  read-execute again. The load-time scan saw ciphertext, so the first
  decrypted function crashed reading address 0x28 (`fs:[0x28]` on a zero FS
  base). `fs_tls_patch.cpp` now also installs a first vectored exception
  handler that, for an access violation whose instruction is a stack-guard
  read, swaps its prefix to GS (opening the page for that byte) and resumes.
  Each such site faults once.
- x64 `NT_TIB` layout: 0x00 ExceptionList, 0x08 StackBase, 0x10 StackLimit,
  0x18 SubSystemTib, 0x20 FiberData, 0x28 ArbitraryUserPointer, 0x30 Self.
- Code built for Linux does not probe its stack a page at a time, as Windows
  code must (`__chkstk`): a function with a frame over 4 KB (FreeType's
  rasterizer keeps 16 KB on the stack) writes below the guard page into
  stack that is only reserved. Windows cannot deliver that fault, having no
  stack to deliver it on, so the process ends with 0xC0000005 and no handler
  runs: no crash line, no minidump (Pixel Wheels, at its third font). A
  Linux thread's stack is mapped whole. `commit_guest_stack_for_current_thread`
  (`fs_tls_patch.cpp`) commits up to 1 MB below the part in use, once per
  thread, from `wrap_host_env` (every Java call into a guest native) and the
  shim's `pthread_create`, and moves the guard region to the bottom of it. It
  costs commit charge, not memory: the pages stay untouched until used. The
  guard region is one page under Wine but several on x64 Windows: the first
  version took it for exactly one page, found no reserved run below it on
  Windows and committed nothing, so Pixel Wheels died the same way. It now
  takes the PAGE_GUARD region that ends at StackLimit, whatever its size;
  `winapk-elfrun` checks a 1- and a 3-page guard and the system's own layout,
  and a layout it does not know is said once in the log ("stack: thread ...
  is not laid out as expected"). Wine commits a thread's whole stack, so
  there it has nothing to do.
- lld emits Android APS2 relocations with `--pack-dyn-relocs=android+relr`.
  With `--use-android-relr-tags` it writes `DT_ANDROID_RELR` (0x6fffe000)
  instead of `DT_RELR`. The loader handles both. APS2 decoding mirrors bionic's
  `packed_reloc_iterator`.
- IRELATIVE resolvers are guest code. They can only run after the text segment
  is executable, and must run before RELRO is sealed.
- Test libraries can be built without the NDK:
  `clang --target=x86_64-linux-android24 -nostdlib -shared -fuse-ld=lld`, with
  libc functions declared by hand. LLVM evaluates simple constructors at compile
  time and deletes them, so a test that depends on `DT_INIT_ARRAY` needs a
  constructor that calls an external function.

### Toolchain

- clang rejects `va_start` in a `sysv_abi` function on Windows targets
  (`'va_start' used in System V ABI function`). Variadic entry points that
  guest code calls need a machine-code stub that builds the `va_list` block
  itself (`make_sysv_variadic_entry`).
- `std::call_once` does not link with `-static` on the mingw-w64 setup used
  here (undefined `std::__once_callable`). One-time initialization at startup
  uses a plain flag instead.
- A template parameter pack followed by more parameters is a non-deduced
  context. To deduce from a field of type `R(JNIEnv*, Args..., const jvalue*)`,
  the template deduces the whole tail as `Args...` and splits off the last
  element with an index sequence (`VarBridge` in `src/jni_variadic.cpp`).

### JNI

- JDK 21's `JNINativeInterface_` has 235 slots: 4 reserved, 169 with fixed
  arguments, 31 C-variadic and 31 taking a `va_list`. The table only ever grows
  at the end across JDK versions.
- The Windows `jni_md.h` defines `JNICALL` as `__stdcall` (ignored on x64),
  `jint` as `int` and `jlong` as `long long`.
- Guest code compiled against the JDK's `jni.h` needs an Android `jni_md.h`
  (empty `JNICALL`, visibility-default `JNIEXPORT`) and a stub `stdio.h`,
  because `jni.h` includes `<stdio.h>` and there is no Android sysroot without
  the NDK. `test/build_e2e.sh` sets this up.
- Variadic JNI arguments follow C promotion rules. `boolean`, `byte`, `char`
  and `short` arrive as `int` in an integer register slot. `float` arrives as
  `double` in an SSE slot.
- JNI has no call that returns a method's signature from a `jmethodID`. JVMTI
  `GetMethodName` does. Its name and generic-signature outputs may be null
  when only the signature is wanted.
- JVMTI `NativeMethodBind` also fires for `RegisterNatives`, with the address
  being registered. The hook therefore has to recognize addresses that are
  already thunks; checking "is this inside a guest image" does that for free.
- A raw System V guest address bound in HotSpot crashes on the first call
  (`EXCEPTION_ACCESS_VIOLATION` in the guest), so a binding path that skips
  the thunk fails loudly rather than returning wrong values.

### Linker

- Bionic's dlopen flag values on LP64: `RTLD_LAZY` 1, `RTLD_NOW` 2,
  `RTLD_NOLOAD` 4, `RTLD_GLOBAL` 0x100, `RTLD_NODELETE` 0x1000;
  `RTLD_DEFAULT` is 0 and `RTLD_NEXT` is -1. `Dl_info` has the glibc layout.
- When a library is linked, bionic searches the global group (the
  executable, `LD_PRELOAD`s and `RTLD_GLOBAL` libraries; in an app's
  namespace nothing of libc's) before the local group (the dlopen'ed root and
  its tree, breadth-first in `DT_NEEDED` order). `libc.so` is one entry of
  that tree and is searched at its position, so a library listed before it
  interposes libc's names for the libraries that need it: Firefox's
  `libxul.so` needs `libmozglue.so` before `libc.so` and takes `malloc`,
  `free`, `operator new`/`delete`, `strdup`, `getenv` and `abort` from it.
  The guest linker does the same. The shim's tables are not split by
  library, so the shim as a whole is searched where the walk first meets a
  system library, and once more at the end for a tree that names none. Only
  the linker's own functions are answered before any library: libdl's
  (`dlopen`, `dlsym`, `dladdr`, `dl_iterate_phdr`, the `__loader_*` forms)
  and `__tls_get_addr`, because a guest's copy of those would read Bionic's
  linker structures. `dlsym` on a handle searches that handle's tree only,
  in the same order; `RTLD_DEFAULT` searches the `RTLD_GLOBAL` libraries,
  then the shim. Each library is searched as bionic's `find_symbol_by_name`
  does, through its `DT_GNU_HASH` or `DT_HASH` table in memory at the call,
  not a copy of the names taken at load: NetEase's packer (`libsecexe.so`,
  Dreamehome's `libnesec.so`) ships `.dynstr` and the symbols' values
  encrypted and decrypts them in its `init_array`, and only then is its
  `JNI_OnLoad` there.
- Bionic's `dladdr` only names a symbol whose `[value, value + size)` covers
  the address. A symbol of size 0 is never reported.
- Guest paths are UTF-8. On Windows a `std::filesystem::path` built from a
  `std::string` is read in the ANSI code page, so the linker uses `u8path`.
  This matters for user names outside ASCII, which end up in
  `%LOCALAPPDATA%`.

### JVM hosting

- A Windows HotSpot (Temurin 21) runs in-process under Wine.
  `JNI_CreateJavaVM`, `FindClass`, the `CallStatic*` functions and
  `RegisterNatives` all work. Wine prints harmless
  `Attempt to get process group affinity failed` warnings.
- `winapk-jvm-run` loads `jvm.dll` from `PATH`. CI puts `$JAVA_HOME/bin/server`
  and `$JAVA_HOME/bin` in front. `winapk-runtime` instead calls
  `SetDllDirectory` on the JDK's `bin` (jvm.dll needs the VC runtime there)
  and loads `bin\server\jvm.dll` by full path.
- HotSpot reads JVM option strings in the ANSI code page, so a classpath under
  a user name in, say, Hebrew would break. The host passes such paths in their
  8.3 short form, which is ASCII.
- Under Wine 9, `java.net.NetworkInterface.getAll` dies with `0xc06d007f` (a
  delay-loaded function Wine lacks). The JDK's default `SecureRandom` seeds
  itself through it, so the first `Files.createTempFile` kills the JVM. Real
  Windows is fine. `test/run_app_wine.sh` puts the SunMSCAPI provider first,
  which avoids the path.

### Upstream's Java runtime on Windows

- `runtime/java` (3,000 files) compiles unchanged with a stock JDK 21 on Linux
  and Windows in under 30 seconds. The DEX converter (`com.macapk.dex.Main`)
  also runs unchanged: the Sudoku APK converts 7,723 classes in about 5 s.
- `Boot.run` reaches `Activity.onResume` with almost every host native
  stubbed. What it really needs from the host before that: `NativeLog.print`,
  `NativeCocoa.init` returning true, the phone size, and a renderer tick for
  anything to be drawn.
- The renderer contract (`cocoa_bridge.mm`): once a window registers a
  `MetalSurfaceCallbacks` with `setRenderer`, the host calls
  `macapkSurfaceChanged(w, h)` once with the size in pixels (phone points
  times `DisplayMetrics.macapkDeviceDensity()`), then `macapkDrawFrame()` every
  vsync. Frames come back through `presentFrame` (the default) or
  `presentBitmap`.
- The platform resource APK is required: without it every `@android:`
  reference fails. Upstream's `scripts/build_framework_res.sh` (since removed
  from this tree) built it on Linux and Windows unchanged given `aapt2` 9.x; 8.x rejects
  `--feature-flags`. Without apktool's table as a reference, internal
  resource ids are assigned by `aapt2` rather than matching upstream's.
- The runtime finds jars and the resource APK relative to each other
  (`<lib>/../bin/tools/framework-res.apk`; since November 2026 android-14's
  own, `bin/aosp/framework-res-34.apk`, which the host passes to AOSP's
  resources), and the Android file system under
  the `macapk.android.root` property, which the host points at
  `%LOCALAPPDATA%\Win.apk\android`.
- `TouchDispatcher.dispatch(action, x, y, viewW, viewH)` takes AppKit view
  coordinates: points, with the origin at the bottom left. It multiplies them
  by `NativeCocoa.backingScale()`, so on Windows that has to be the device
  density (surface pixels per point), not the monitor's scale.
- A single synthesized DOWN, MOVE, UP (upstream's mouse-wheel scroll) does not
  scroll a `RecyclerView` here: the first move past the touch slop only makes
  the view take the gesture over, and only later moves scroll. The wheel drag
  therefore steps just past the slop first.
- Upstream's `ViewPropertyAnimator` only ran on an explicit `start()`, while
  Android starts it on the next frame by itself. Fixed here (listed in
  `README.md`): a fade-in written as `view.animate().alpha(1f)` left a whole
  screen invisible.
- Upstream's `RatingBar` read none of its XML attributes and had no
  `onMeasure`, so it drew as a grid of stars filling its box. Fixed here
  (listed in `README.md`). The rating bar style's `maxHeight` is not read
  yet, so the height is the star drawable's own.
- Upstream's `SQLiteDatabase.execSQL` passed `BEGIN` and `COMMIT` straight to
  SQLite. AOSP maps them onto its own transaction stack, so they nest. Loop
  Habits runs a migration script that opens its own transaction inside the one
  `SQLiteOpenHelper` holds around `onCreate`, and its `Application.onCreate`
  died with "cannot start a transaction within a transaction". Fixed here
  (listed in `README.md`).
- Upstream's inflater built every child of a `<merge>` layout inflated without
  a parent and then dropped them all, returning an empty `FrameLayout`.
  `Activity.setContentView` inflates that way, so any activity whose layout is
  a `<merge>` (Vanilla Music, Diary) showed nothing and every `findViewById` in
  its `onCreate` returned null. On Android the window's content frame is the
  parent. Fixed here by merging into a `FrameLayout` (listed in `README.md`).
- Upstream's `Activity.finish()` ran the whole teardown on the spot, also
  from inside the activity's own `onCreate`. AOSP only marks the activity and
  destroys it once `onCreate` has returned. Retro Music finishes in `onCreate`
  and then goes on inflating fragments, so its `FragmentManager` was already
  destroyed under it. Fixed here (listed in `README.md`).
- Upstream's `FragmentInflaterFactory` found the hosting activity on the host
  stack, which does not hold the first activity yet while its `onCreate` runs.
  A `FragmentContainerView` with `android:name` in that activity's layout then
  fell to its two-argument constructor, which throws. It now uses the
  inflater's own activity, as AOSP does (listed in `README.md`).
- `AndroidKeyStoreKeyFactorySpi` handed key generation back to
  `KeyFactory.getInstance(alg)`. When the real provider rejects a spec,
  `KeyFactory` fails over to the next provider, which ends at AndroidKeyStore
  again, so a bad spec was a `StackOverflowError` instead of an
  `InvalidKeySpecException` (Noice). Fixed here (listed in `README.md`).
- `Context.getDatabasePath` took a name as absolute only when it starts with
  the separator, and a Windows path starts with a drive. On Windows a database
  opened by its full path (WorkManager's, To-Do List's) landed at
  `databases\D:\...` and failed to open. Fixed with `File.isAbsolute()`
  (listed in `README.md`). Wine did not show it; the sweep on a Windows runner
  did.
- HotSpot finds a native method by name through `ClassLoader.findNative`,
  which ends in the static native `jdk.internal.loader.NativeLibrary.findEntry0`
  (`java.dll`). Replacing that one method with `RegisterNatives` lets a guest
  library answer the lookup with its ELF symbols, and the existing
  `NativeMethodBind` hook then puts a signature-correct thunk in place of the
  raw address. HotSpot logs one warning for it ("Re-registering of platform
  native method"); it is expected.
- A catch-all for missing system functions cannot live in the shim: the
  linker searches the shim at libc's place among the guest libraries, so it
  would shadow calls between the app's own libraries that come after. It is
  the ELF loader's last resort instead (`LoadOptions::unresolved`), for
  non-weak symbols only.
- Chrome 155's small `libchromium_android_linker.so` was the first real app
  library to load and run its `JNI_OnLoad`. With dynamic TLS, `libchrome.so`
  (231 MB mapped) loads and initializes too. What it needed after that is
  typical of large native code: `syscall(SYS_futex)` for its own locks, an
  8 GiB `PROT_NONE` reservation for PartitionAlloc (committed piecewise by
  `mprotect`, so `mmap` must only reserve), the libc++ locale functions, a
  real `environ`, and `android_dlopen_ext`'s reserved address (Chromium's
  linker asks for 192 MB, less than the library needs, so it falls back to
  `System.loadLibrary`, as on a device). The ICU data file descriptor Java
  hands to native code was the last step: once Java's descriptors and the
  shim's are one table, Chrome reaches `ChromeTabbedActivity` and presents
  its first frame.
- A `java.io.FileDescriptor` on Windows holds a HANDLE; its `fd` field stays
  -1, so every descriptor Java gave native code (`ParcelFileDescriptor.getFd`,
  `AssetFileDescriptor`) was -1. `NativeOs.fdOf` turns the handle into a CRT
  descriptor (a duplicate, owned by the native side) and caches it in the
  `fd` field, which the JDK does not use for I/O on Windows.
- Java's `System.mapLibraryName` gives "X.dll" on Windows; code that builds
  library names with it (Chromium's linker, SoLoader) then asks the guest
  `dlopen` for "X.dll". The linker reads that as "libX.so".
- A missing system *variable* must not get the reporting code stub: guest
  code reads through it (SDL walks `environ`) and gets machine code as data.
  Missing `STT_OBJECT` imports are bound to zeroed memory and logged.
- Under Wine, a window needs an X display. `Xvfb :99` plus `xdotool` (clicks,
  keys) and ImageMagick's `import -window root` (screenshots) are enough to
  drive an app from a script.
- Upstream gap, not Windows-specific, fixed here (listed in `README.md`):
  `Resources.getIntArray` on an `<array>` whose items are color references
  returned an empty array, which crashed the Sudoku tutorial's `onCreate`
  before its buttons got listeners. It now resolves each item like AOSP's
  `AssetManager.getResourceIntArray`.

### Android paths (WSL-style)

- An Android app assumes a POSIX filesystem: it hard-codes or builds absolute
  paths like `/data/user/0/<pkg>/files`, `/storage/emulated/0/Download`,
  `/system/fonts/Roboto-Regular.ttf`, splits them on `/`, and walks a path up to
  `/`. Handing it a Windows path (`C:\Users\...\files`) breaks that: on Windows a
  path that starts with one `/` means the root of the current drive, and code
  that walks up never reaches `/`. Google Maps' native recursive `mkdir` split
  `C:\...` on `/`, built a bad parent, and recursed until its 16 MB thread stack
  overflowed. So, like WSL, the app sees Android paths and the host translates on
  every access.
- One table decides where a guest path lives: `windows/src/bionic/paths.cpp`
  (`host_path`), set up by the runtime (`set_android_root`, `set_app_data`,
  `set_system_fonts_dir`). The Bionic shim (`stdio.cpp` and friends) routes
  every `open`/`fopen`/`stat`/`mkdir`/`opendir`/`rename` through it, so BOTH
  x86_64 guest code and translated arm64 guest code get the mapping for free —
  there is no separate arm64 path remap on Windows (unlike Mac.apk's
  `runtime/translator/.../macapk_arm64_remap_path`, which Win.apk does not
  compile). The framework's SQLite goes through the same table via a thin VFS
  (`host/sqlite_paths.cpp`).
- Android file names may hold what NTFS forbids. YouTube opened its per-account
  database `/data/user/0/<pkg>/databases/<account>||.entitystore` 46 times and
  every `sqlite3_open_v2` failed, leaving much of its UI empty. The table stores
  such names as WSL's DrvFs and Cygwin do: in the Android part of a mapped path
  (never the host prefix, never a host path, so a drive colon is safe) each of
  `< > : " | ? *`, the control characters 0x01-0x1F, and a name's final dot or
  space becomes U+F000 + the character; `.` and `..` stay, and `\` stays a
  separator because Java code joins Android paths with `File.separator`. One
  function each way (`host_names`, `android_name` in `paths.cpp`); a plain name
  pays one scan. Listings turn names back only where the guest named the
  directory by an Android path (or a descriptor): `readdir`/`scandir`/`fts` in
  the shim, `WinNTFileSystem.list` and a `DirectoryStream`'s entries in the
  overlay (`WinApkPaths.androidName`). The `*at()` calls map the name they join
  onto the directory's host path. `java.nio` takes such a name as well:
  `WindowsPath.parse` keeps an Android path out of `WindowsPathParser` (not
  overlaid), whose `InvalidPathException` on `:` in `File.toPath` stopped every
  app with Firebase (`shared_prefs/frc_1:<app id>:...xml` through AOSP's
  `SharedPreferencesImpl` and `Os.stat`), and `resolve(String)` joins a name onto
  an Android path by its text. Not done: `realpath`/`getcwd` answer host paths,
  which keep the private-use characters and open as they are; a relative path
  with no Android directory (`Paths.get("a:b")`) is still Windows' to parse.
- java.io and java.nio keep the Android form in the overlay
  (`jdk.internal.util.WinApkPaths`, `WinNTFileSystem`, `File`, `WindowsPath`):
  `isAndroid(p)` is "one leading `/`, not `//` (UNC) and not `/C:` (a file URL's
  drive path)". A `File`/`Path` keeps that string (forward slashes, no drive,
  absolute, `.`/`..` folded by text); every native call that reaches Win32 maps
  it to the host file through the same `host_path` table (`host0`, bound in
  `host/java_io_open.cpp`). `WindowsPath` keeps the host `\`-form internally
  (type `DIRECTORY_RELATIVE`), so `getName`/`getParent`/`resolve`/offsets stay
  the JDK's; only `toString`, `isAbsolute` and `toRealPath` flip to the `/`-form.
  `file.separator` stays `\` — flipping the whole JVM breaks HotSpot and the
  loader, which consume host paths.
- `ApplicationInfo.sourceDir`/`publicSourceDir`/`splitSourceDirs`/
  `splitPublicSourceDirs` are Android names, `/data/app/~~<nonce>/<pkg>-<nonce>/
  base.apk` (`InstalledSplits.androidPath`): their readers are java.io, java.nio
  and the shim, which all map them. Deliberately kept as host paths (consumed by
  code that knows a file by its host path): `nativeLibraryDir` (the class
  loader's stub per ELF and HotSpot's `System.load`), and the loader's,
  installer's, run-lock and AOT-cmdline plumbing. A `/C:/x` file-URL path is the
  drive path, not an Android one. Gated by `-Dwinapk.android.root`, set only by
  winapk-runtime, so a plain JVM is unchanged. Tests: `winapk-paths-test`
  (the C++ table) and `AndroidPathsTest` (the java.io/java.nio string form).

### GitHub

- On a new fork, Actions stay disabled until they are enabled in the Actions
  tab.
- Workflows triggered by `pull_request_target` run the workflow file from the
  base branch. A fix to such a workflow takes effect only after it is merged.

## 6. Upstream behavior the port has to preserve

This comes from a read-through of upstream's library-loading and JNI code.
Classes and functions are named rather than line numbers, so the references
stay valid after upstream merges.

### Library loading and native binding

- An app's `System.loadLibrary` goes through stock JDK code to
  `com.macapk.loader.AppClassLoader.findLibrary`. That method is the single
  funnel for native libraries. It returns null when the APK does not ship the
  library, so the app gets `UnsatisfiedLinkError` just as on Android.
- HotSpot loads whatever `findLibrary` returns and calls `JNI_OnLoad` itself,
  passing its own `JavaVM`. On Windows HotSpot calls `LoadLibraryW`, so
  `findLibrary` has to return a real DLL. The plan is one small stub DLL per
  guest library, each at its own path (HotSpot keys loaded libraries by path,
  and a second load of the same path skips `JNI_OnLoad`). The stub's exported
  `JNI_OnLoad` loads the ELF image and calls the guest `JNI_OnLoad` with the
  guest `JavaVM`. Because this happens inside HotSpot's own library-load call,
  the class context for `FindClass` stays correct.
- HotSpot finds both `JNI_OnLoad` and lazily bound `Java_*` natives with
  `GetProcAddress` on that DLL (`ClassLoader.findNative` ->
  `NativeLibraries.findEntry0` -> `os::dll_lookup`). A fixed stub that only
  exports `JNI_OnLoad` is therefore not enough: name-bound natives would never
  be found. Either the stub is generated per library at install time with one
  export per guest `Java_*` symbol (each a tiny forwarder whose target is
  filled in at load time; `NativeMethodBind` then swaps in the real thunk), or
  the stub's `JNI_OnLoad` registers every `Java_*` export eagerly, which needs
  each method's signature from reflection and can run class initializers
  earlier than Android does. The generated export table looks like the safer
  choice and is the open design question for the next step.
- `Java_*` natives are bound lazily. HotSpot looks them up through
  `ClassLoader.findNative`, which only searches libraries registered with the
  declaring class's loader. Upstream registers libraries with the app class
  loader (`NativeLoaderShim`) and orders the search by path, like ART
  (`dalvik.system.ArtJniLibraryOrder`, which needs
  `--add-opens java.base/jdk.internal.loader`).
- The signature of a name-bound `Java_*` native is only known in the JVMTI
  `NativeMethodBind` callback (upstream: `macapk_NativeMethodBind` in
  `bionic_shim.cpp`). The Windows port should always replace the bound address
  there with a `make_jni_native_thunk` built from that signature.
- Guest `RegisterNatives` has to wrap every guest function pointer in a thunk
  before calling HotSpot's `RegisterNatives`. `NativeMethodBind` then has to
  skip addresses that are not guest code, which needs a registry of loaded
  images with an address lookup.

### JNI semantics where ART and HotSpot differ

- `FindClass` tries the app class loader without initializing the class, then
  the `JNI_OnLoad` context loader without initializing, then HotSpot's
  `FindClass`, then the app loader again. HotSpot's `FindClass` runs static
  initializers and ART's does not; upstream hit a real re-entrancy bug because
  of that difference.
- `Get*ID` with a null class returns null. A call with a null receiver
  returns 0.
- `Delete*Ref` on a detached thread is a no-op.
- `DT_NEEDED` dependencies: Android runs only their constructors, not their
  `JNI_OnLoad`. Upstream loads them through `System.load`, so their
  `JNI_OnLoad` does run. The Windows loader should follow Android.
- A dependency's `Java_*` symbols are found through the library that depends
  on it, because bionic's `dlsym` walks the `DT_NEEDED` tree.
- Guest `dlopen` and `NativeActivity` never run `JNI_OnLoad`. A guest
  `dlsym("JNI_OnLoad")` or `dlsym("Java_...")` must return the raw System V
  address, since some engines call another library's `JNI_OnLoad` directly
  (Unity's `libmain` does this with `libunity`).
- `NativeActivity` resolves its library through `findLibrary` and then calls
  `ANativeActivity_onCreate`. `ANativeActivity.vm` and `.env` must be the guest
  wrappers.
- Native threads created by guest code are not attached to the JVM
  automatically. Guest code attaches them itself.

### JVM startup

- Upstream's order (`runtime/src/main.cpp`, `jvm_loader.cpp`): create the JVM,
  register host natives, initialize the shim with the `JavaVM`, install
  `NativeMethodBind`, and only then allow the first `findLibrary`.
- Upstream's JVM options include SerialGC, `-Xss16m`, bytecode verification
  off, `--patch-module java.base` and
  `--add-opens java.base/jdk.internal.loader`.
- ART has no modules: an app reflects into any class of the core library and
  makes its private members accessible (the hidden-API lists aside), and
  libraries count on it (Gson on `java.lang.ref.Reference.referent`). Right after
  `JNI_CreateJavaVM`, `open_platform_packages` (`runtime_main.cpp`) opens every
  package of every module of the boot layer to the unnamed modules through
  `jdk.internal.module.Modules.addOpensToAllUnnamed` (what `--add-opens` does,
  with no list to keep in step with the JRE; ~10 ms for the 770 packages of a
  full JDK 21, fewer in the shipped JRE). The JVM options, and so the class-data
  sharing archive's key, do not change.
- Differences on Windows: the classpath separator is `;`, not `:`. `-Xss` does
  not apply to the thread that creates the VM, so the VM should be created on a
  thread with a large stack. Any vectored exception handler the port installs
  must pass on exceptions it does not own, so HotSpot's own handling keeps
  working. `System.mapLibraryName("x")` returns `x.dll`, which matters for
  apps that use SoLoader.

### Not yet confirmed

These came up once and should be checked when the related code is written:
whether an unsupported version returned by `JNI_OnLoad` should be replaced
with JNI 1.6, and whether upstream's `FileDescriptor` descriptor-to-fd alias
applies on Windows, where `FileDescriptor` holds a `handle`.

## 7. Known gaps and risks

### Loader and shim

- Dynamic ELF TLS works (`src/elf_tls.cpp`: `__tls_get_addr`, `DTPMOD64` and
  `DTPOFF64`, a lazily allocated block per thread and module). Static TLS
  (`TPOFF64`, the initial-exec model) is refused. `%fs:0` (`__get_tls`) and
  other FS-relative accesses are not rewritten. This needs a decoder-driven
  pass (Zydis, MIT license). The current scanner only matches the exact
  stack-guard encodings and could also match data bytes.
- `dlclose` never unloads; libraries stay mapped until exit, as if loaded
  with `RTLD_NODELETE`. Linker namespaces are checked and not used (there is
  one). `android_dlopen_ext`'s `extinfo` is honoured as bionic's: the reserved
  address, a library read from a file descriptor at an offset, the RELRO
  written to a file (for a newly loaded library, after relocation and before
  its constructors); `ANDROID_DLEXT_USE_RELRO` keeps the library's own RELRO,
  which holds the same bytes. A library read from a descriptor is named
  `<apk>!/<entry>` when the offset is a stored entry of a zip, else by the name
  asked for, never after the file (bionic names it after the file unless it
  found it in a zip itself); its arm64 translation's files are named after the
  file, the offset and the library. Differences:
  `ANDROID_DLEXT_RESERVED_ADDRESS_RECURSIVE` is accepted, but only the library
  itself goes into the reserved range, not its dependencies; the library's
  dependencies are not looked for inside the APK it came from.
- A library's references to symbols it defines itself are bound directly, so
  another library cannot interpose them. Bionic allows that unless the library
  was linked with `-Bsymbolic`.
- Constructors run with the linker lock held. Bionic does the same, so a
  constructor that waits on a thread calling `dlopen` deadlocks on both.
- Signals are recorded, not delivered: `src/bionic/signal.cpp` keeps what
  `sigaction`, `sigaltstack`, `sigprocmask` and the POSIX timers were given
  and answers from it, which is what crash reporters need at load. No handler
  ever runs. Delivering a fault to one means mapping a Windows exception to an
  Android `ucontext_t`, and that has to account for the System V red zone,
  because Windows does not preserve the 128 bytes below rsp when it
  dispatches an exception.
- Android code does not probe the stack, so guest threads need fully committed
  stacks.
- `errno` values are Linux numbers. Every shim function that sets `errno` has
  to translate.

### Thunks and JNI

- The thunk pool is mapped read-write-execute. It should move to a dual-mapped
  section so no page is writable and executable at once.
- Thunks have no unwind information. They should be registered with
  `RtlAddFunctionTable` so stack walks and crash dumps work through them.
- Guest `JNIEnv` forwarders take the host env from the guest env they were
  called through. Upstream's ARM32 path takes it from the calling thread
  instead, which tolerates engines that cache one env for all threads. Switch
  if such an app shows up.
- A thread's guest env is not cleaned up when the thread exits. This needs a
  fiber-local-storage callback.

### Display

How the display path works now, after a review of resizing and presentation
(`host/win32_window.cpp`, `host/native_cocoa.cpp`, `host/gl/guest_gl.cpp`):

- The pixels are the authority. The app's surface is the pixel size of the
  box the window shows it in (the client area, or the letterbox inside it);
  the dp are derived from it, as `DisplayConfig.compute` derives the
  Configuration's dp from the surface. Before, the window rounded the client
  area to dp and the render thread multiplied the dp back by the density, so
  after a drag the frame could be a pixel or two off the client area and GDI
  resampled it (a 452 px client at 1.25 px/dp made a 453 px frame): soft text
  after every resize. Now a frame at the surface's size is copied pixel for
  pixel; a frame from before a resize is shown unscaled at the top left, with
  the window background where it does not reach, until the app draws the new
  one (`window_frame_present`); a frame is scaled only when the app is meant to
  draw at another size (a density pinned by `WINAPK_DENSITY`, a test hook),
  or for the moments after a density change (below).
  Touch goes to Java as the surface in points (pixels over the density), so a
  click lands on the pixel it was made on.
- The app follows every step of a drag, as an Android freeform window does,
  not only the end; `DisplayConfig.macapkNoteSurfaceSize` serializes the
  commits (one at a time, the newest size wins), and the render thread's
  bound on waiting for a commit is per size, so a size announced before its
  configuration (the Unity-freeze order noted in `DisplayConfig`) needs a
  commit to take over half a second. A maximized window stays maximized when
  the app turns the phone or fixes its orientation: the box takes the new
  shape (a portrait column becomes the full width) and the app follows it;
  before, the fit was deferred to the next restore and then sized the window
  to the maximized dp. A window too big for another monitor's work area is
  made smaller and the app follows it, instead of being shown resampled.
- The density follows the scale the window shows the phone at, as an Android
  display's density changes (Settings > Display size, a desktop window moved
  to a display of another density). A drag keeps the scale (more or fewer dp,
  same density); maximizing (the phone turned: a turned phone's dp as large
  as the screen), restoring and a monitor with another scale
  (`WM_DPICHANGED`) change it, and the window then gives the app the density
  of the new scale (`window_density_for`, a whole dpi) with its new size
  (`WindowInput::resized`). The render thread sends both to
  `DisplayConfig.macapkNoteDisplay`, which commits them as one configuration
  change with the new `densityDpi` through AOSP's app layer
  (`Tasks.configurationChanged`): `ResourcesImpl.updateConfiguration` takes
  the DisplayMetrics' density from it and drops the density-dependent
  drawable caches, `ActivityThread` updates `DisplayMetrics.DENSITY_DEVICE`
  and Bitmap's default density, an activity that does not declare
  `configChanges="density"` is relaunched with its saved state and the
  others hear `onConfigurationChanged`; the in-process window manager reports
  the new density in its `DisplayInfo` and in every window's configuration
  (overlaid from the commit, so a window never applies the display it
  replaced) and resizes every window at it. `DENSITY_DEVICE_STABLE` and
  `macapkDeviceDensity()` stay the launch density, as the stable density stays
  the device's on Android; touch keeps its points at that unit, so it is
  unaffected. Until the app has drawn at the new density, its last frame is
  shown larger or smaller by the densities' ratio from the window's top
  left, then the new one pixel for pixel. Before this the density was fixed for the process
  and a maximized window or another monitor's frames were resampled until
  the next start: blurry text in a maximized window.
- The composite never stretches: the content GL view's frame and the view
  tree, or an app's native frames and the tree, are blended only when they
  agree on the size; one from before a resize goes out alone, unscaled, and
  the next frame of each brings them together. A native app that set its own
  buffer geometry (`ANativeWindow_setBuffersGeometry` with a size, a game
  rendering at a lower resolution) is still scaled to the window, as Android's
  compositor scales such a buffer; that scaling is nearest-neighbour.
- An app's EGL window surface grows with the window. It is a pbuffer as long
  as the window's longer side; a maximized window outgrew it and the frame
  was cut to the pbuffer's corner. Now `eglMakeCurrent` and `eglSwapBuffers`
  replace the pbuffer behind the app's handle with a larger one (in steps of
  256 px, never smaller), translating the handle in every EGL call that takes
  a surface; the first pbuffer stays alive so that ANGLE never hands its
  address out for another surface. The frame drawn as the window grew is cut
  once; the next is whole.
- The render tick is a steady 60 Hz on a high-resolution waitable timer.
  `Sleep(16)` ran at the scheduler's 15.6 ms granularity: 40 to 60 frames a
  second, uneven, and a GL game's `onDrawFrame` with it.
- `WINAPK_TEST_RESIZE=<w>x<h>` resizes the window to a client area of that
  many pixels a second after the first frame; CI's "Boot an APK in a window"
  uses it and requires the "resize: the app drew at 400x600 px" log line,
  which also times the app's re-layout. `winapk-window-test` checks the two
  pure decisions (the box, how a frame is shown) without a window.

Still open:

- A live density change is a relaunch for most activities, as on Android: an
  app that keeps state badly loses it as it would on a phone whose display
  size changed. Native engines (NativeActivity, a GL game's surface) are
  relaunched too unless they declare `density`; untried on a real GL game
  under Windows.
- The window is painted with GDI from a readback of every frame (the GL views
  and the app's native frames included) and DWM composites it: no tearing,
  but a copy per frame and no vsync. A DXGI swap chain on the window with
  ANGLE rendering into it would remove the copy; the letterbox, the overlay
  and the stale-frame rule would move into it.
- An invalidation costs a redraw, a copy and a blit of the whole window: one
  small animating view (a spinner, a caret, a pulsing hint) is a whole-window
  frame 60 times a second. Win.apk's own views had a partial redraw behind a
  switch, removed with them; AOSP's software renderer redraws its dirty area,
  but the frame is still read back and blitted whole.
- An app that fixed its orientation and runs in a maximized window gets a
  centred box; Android also offers a user-aspect-ratio override there, which
  the record's own orientation stands in for (`windowOverrideOrientation`).
- Scaled native buffers (a set buffer geometry) are sampled nearest-neighbour
  in the composite; bilinear would match Android for non-integer ratios.

### Product

- Many APKs ship only ARM libraries. arm64-v8a ones are translated ahead of
  time (`src/arm64/arm64_aot.cpp`, with clang) and run close to native speed;
  code the translation cannot follow runs on the JIT, 3 to 6 times slower. Two
  translation bugs are known and fall back to the JIT for the whole library
  (the `TODO(aot)` notes in `arm64_aot.cpp`: a variadic function in Waze's
  libcrashlytics-common.so, and an initializer in libwaze.so). The installer
  prefers an x86_64 build whenever the APK or bundle has one. 32-bit
  armeabi-v7a-only apps do not run.
- Windows Defender and SmartScreen may flag a process that writes and then runs
  code, and the installer is not signed: SmartScreen warns on every install.
  Builds need code signing and testing against Defender.
- There is no crash handler: a crash leaves `logs\last-run.log` and HotSpot's
  `hs_err` file, no minidump.
- Permissions (`launcher_main.cpp` `namespace appops`, `SpecialAccessStore`,
  `RuntimePermissionGroups`): every dangerous group and the four grantable
  special-access ops behave as on Android (ask, deny, deny for good, auto
  grant, revoke, reset, persistence, signing). What is not Android's yet:
  - The photo picker: "Select photos and videos" is not offered (upstream's
    `PHOTO_PICKER_PROMPT_ENABLED` is off until a picker exists); Allow means
    all photos.
  - Location has no "Only while using the app" versus "Allow all the time"
    three-way: Allow is a while-in-use grant, and the background permission
    is a second dialog of its own once the foreground is granted. On R+ a
    device sends the app to Settings for it instead; here the dialog shows
    even when the app asked for both in one request.
  - Notification access, accessibility services, usage access and Do Not
    Disturb access cannot be granted: Windows has no feed of other apps'
    notifications, no Android accessibility framework, one app per process
    and no DND. Their Settings screens open a dialog that says so and
    returns RESULT_CANCELED. Battery optimization, exact alarms and "modify
    system settings" are never restricted, and their screens say that.
  - The data behind contacts, calendar, phone, SMS, Bluetooth and sensors
    does not exist on Windows: a granted app finds no contacts, no SIM, no
    devices and no readings (the dialog says so). Those providers answer
    empty rather than throwing SecurityException for a denied caller.
  - A pre-M app's permissions cannot be toggled in App info (a device sets
    the app-op; here App info lists nothing for it).
  - Notifications themselves are not shown yet (`NotificationManager.notify`
    is a sink), so the Notifications grant decides only what the app is told.
- Google Play services are upstream's in-process stand-ins (section 4 names
  the host pieces; `docs/ARCHITECTURE.md`, "Google Play services", what
  works). Where Windows differs from the Mac, and why:
  - The sign-in window is WebView2 with an in-private profile where the Mac
    has a WKWebView with a non-persistent data store: the same page, user
    agent and cookie check. It needs the WebView2 Runtime, 2022 or later
    (private profiles); without it, or headless, `NativeSignIn` answers as
    cancelled, where the Mac always has a window. The Mac launcher's
    Accounts panel is the library's Settings > Google account.
  - The GMS state is a plain file under `%LOCALAPPDATA%\Win.apk\gms`
    (user-private by the profile's ACL), as the Mac's default is a 0600 file;
    the Mac's opt-in Keychain store has no counterpart (DPAPI would be the
    one, and is not worth it while the default is a file on both).
  - The sign-in round trip has been built against upstream's design and the
    CLI's `selftest` and `status` run in CI; a sign-in with a real Google
    account takes a person at a Windows PC and has not been part of CI.
  - The real Google apps (upstream's "Use Google GMS"): ported as
    "Use Google services (experimental)". Mach ports become named pipes
    (`host/binder_win.cpp`), launchd's on-demand start becomes the first app
    starting `winapk-runtime --system`, and the caller's identity comes from
    the OS (pipe client pid, the process's recorded command line) where
    upstream's phase 1 trusts the message. Tested between real JVMs
    (`winapk-binder-test`), and in November 2026 with Google's own Services
    Framework, Play services 26.43 and Play Store 52.9 on a Windows runner
    (a one-off workflow, not in CI): Play services checks in and keeps an
    MCS connection to mtalk.google.com:5228; Telegram, Moovit and the Play
    Store get FCM tokens from it; a test account signed in with
    `--gms signin-master` is the device's Google account (Play services
    resolves its id, the Play Store shows its picture and gets its
    googleplay tokens, opens "Welcome to Google Play" and an app's details
    page with Install). What it took: `Message.sendingUid` and a
    PendingIntent's creator uid (the GCM registrar's caller checks), fsync
    of a directory, `<permission-tree>`, a service started from its own
    attachBaseContext, java.io opens that share deletion with a POSIX
    replacing rename (Play services' Chimera config is written by renaming
    a file still open), and a user's start of an app the broker runs
    headless replacing that process. Installing an app from the Play Store
    (Google's Calculator, through its PackageInstaller session, the install
    helper and Play's own "state:INSTALLED", the Play Store recorded as the
    installer) then took: `addView(view, params)` in the inflater (Play's
    acquire sheet), account management by signature (`hasSignatureCapability`
    AUTH), the account's gaia id at a master-token sign-in (Play services'
    getToken refused every app without it), ContentObserver notifications
    across processes (the gservices change after a check-in), one
    `elapsedRealtime` for all processes (Play's gRPC between its two
    processes), `Uri.fromFile` of a drive path parsing back to it (Play's
    download destination), and a session's `.dm` kept out of the splits.
    `WINAPK_DUMP_VIEWS` (Compose included) lets the test press Play's
    buttons. Findings: before the first check-in completes the Play Store
    reads android_id 0 and may show "Server error" (Try again once it has);
    Play's image cache names files
    with `?`, which Windows refuses, so its images are not cached on disk;
    a GCM registration can take over 30 s on a loaded machine, past the
    client's timeout (it retries on its next start).
    Open: a SurfaceView window through EGL14 (upstream's native-EGL layer)
    still refuses on Windows; unbind accounting and Play Billing /
    Integrity, as upstream.
- Upstream commits almost daily. Merging at least monthly keeps conflicts
  small; `windows/README.md` lists every `runtime/` change to carry over and
  how to sync (the last sync: upstream 1500431, v1.0.2379).

## 8. Roadmap to production

Production here means a signed installer; Android apps installed as Windows
apps, each with a Start menu entry, its own window and a taskbar icon; the
Java-only and x86_64 apps on a published compatibility list working; logs that
users can attach to bug reports; and a source offer for every release, as the
AGPL requires.

The milestones are in the recommended order. Each has deliverables and an exit
criterion. The durations are rough estimates for one experienced developer and
will move as the work reveals more.

### M1. Windows host runtime (2 to 4 weeks)

Status: the exit criterion is met in CI (the Sudoku APK boots headless and
draws). Left over: the host-platform interface for the macOS tool calls in the
Java code (they fail harmlessly for now), and real `NativeOs` and
`NativeLooper` implementations, which move to M3 with the other services.

- Port `runtime/src/main.cpp` and `jvm_loader.cpp` into a Windows host
  executable that loads `jvm.dll`, creates the VM with upstream's options
  (adjusted per section 6), and runs upstream's boot code with an APK.
- Build the framework jars on Windows. Upstream's `runtime/scripts/build.sh`
  assumes macOS, so this needs either a portable script or a CMake/Java step.
- Add stub implementations of every host native class (`NativeCocoa`,
  `NativeAudio`, `NativeMedia`, `NativeOs` and the rest) so boot can run
  without a window.
- Put app data and caches under `%LOCALAPPDATA%\Win.apk`.
- Hide the macOS tool calls in the Java code behind one host-platform
  interface, with a Windows implementation.

Exit: a Java-only APK boots through `Application.onCreate` and
`Activity.onResume` without a window, with logs.

### M2. Window, input and rendering (4 to 8 weeks)

Status: the software path is done. A Java-only app draws into a Win32 window
and responds to the mouse, the wheel and the keyboard (checked with the F-Droid
Coffee app: toggle, navigation, a settings switch, Back). OpenGL from Java runs
on ANGLE, from Java and from an app's native code (see "OpenGL" below; checked
with Klooni, a libGDX game, and Tensy, an SDL 3 game). The display path is
per-monitor DPI aware (the density comes from the monitor's scale), the app
follows the window's size as an Android desktop window does, and frames are
shown pixel for pixel (section 7, "Display", for the model and what is left).
Remaining: dark mode, and vsync (a swap chain on the window) instead of the
60 Hz tick.

- Implement the 54 natives of `NativeCocoa` on Win32: window creation, DPI
  scaling, resizing and orientation, mouse, keyboard, touchpad and touch input,
  the back button, dark mode, vsync (DXGI waitable swap chain) and the present
  paths (`presentBitmap`, `presentFrame`).
- Build ANGLE for Windows with the D3D11 backend (Vulkan optional). Port the
  relevant patches from `thirdparty/angle-patches`. Patch 0003 is
  Metal-specific and does not apply.
- Create EGL surfaces on the Win32 window.

#### OpenGL

ANGLE is not built here: `scripts/fetch_angle.sh` takes Chromium's own
`libEGL.dll`, `libGLESv2.dll` and SwiftShader from a pinned Electron release
(checked against its SHA-256) and staging puts them next to the runtime. The
Java GL classes use upstream's bindings unchanged: CMake cuts the GL stretch
out of `runtime/src/native_methods.cpp` (`cmake/extract_gl_bridges.cmake`) and
compiles it with `egl14_bridges.inc` in `host/gl/gl_bridges.cpp`. Their `gl*`
and `egl*` calls land in forwarders generated from the Khronos headers
(`tools/gen_gl_stubs.py`, headers in `third_party/khronos`) that look ANGLE up
on first use, so the runtime still starts without it.

The framework context is ANGLE on Direct3D 11, falling back to WARP and then
to SwiftShader. Each GL
view renders into its own pbuffer; after a frame the pixels are read back and
shown, with the Java UI composited on top as the overlay layer. A swap chain
on the window would skip the copy; that is left for later.

An app's native code gets the same display (`host/gl/guest_gl.cpp`): every
GLES 1.1-3.2, GLES 2 extension and EGL 1.5 function wrapped for the System V
convention (`guest_gl.inc`, generated with the forwarders), GLES 1's extension
functions that ANGLE's GLES 1 front end has (`OES_draw_texture`,
`OES_framebuffer_object`, `OES_matrix_palette`, `OES_query_matrix`, texture
coordinate generation; `ANGLE_GLES1_EXT`: SDL 1.2's renderer draws with
`glDrawTexiOES`), and the EGL calls
that need a window by hand. Its `ANativeWindow` (`host/native_window.cpp`) is a
size and a format; a window surface on it is a square pbuffer as long as the
window's longer side, so the app can turn to landscape after making it, and
`eglSwapBuffers` reads the window's corner back and presents it as the guest
layer (`ANativeWindow_unlockAndPost` presents the same way for apps that draw
in software). The view tree goes over the guest layer through the hole the
owning SurfaceView punches (`SurfaceView.macapkNativeWindowLayerZ`), as
upstream composites its CAMetalLayer.

The read-back on a presenting swap is synchronous (`glReadPixels` into client
memory, as since the window surface was added): the GL thread stalls on the
GPU->CPU copy (~2.5-3 ms/frame on WARP at 474x630), but every app draws.

An asynchronous read through two pixel pack buffers (each swap issuing its
`glReadPixels` into one and presenting the previous frame from the other, one
frame late) was tried behind an opt-in switch, `WINAPK_GL_ASYNC_READBACK=1`,
and removed (November 2026: the project has no switches). The one-frame
pipeline is wrong for an app that renders on demand: a Flutter UI (Impeller on
OpenGL ES) draws a startup burst then idles, and its last, settled frame was
issued into a buffer but never mapped, there being no next swap to map it and
no later tick on the app's own GL thread, so the window stayed blank
(`org.localsend.localsend_app` in the sweep). The fix that removes the stall
for every app is a swap chain on the window that skips the CPU copy entirely,
a separate planned issue.
`winapk-gl-test` draws, reads back and checks a frame on CI's software backends.

Exit: Java-only apps from the compatibility list draw and respond to input
(for example a calculator, a sudoku game and the F-Droid client).

### M3. Audio, storage and basic services (3 to 5 weeks)

Status: done. `NativeAudio` on WASAPI (AudioTrack, SoundPool, MediaPlayer's
audio, recording), `NativeSqlite`, `NativeOs`, the clipboard, the document
picker, per-app logs. `NativeMedia`'s video side is not (M7).

- `NativeAudio` (40 natives) on WASAPI, `NativeSqlite`, `NativeOs`, clipboard,
  the document picker (`IFileOpenDialog`), and the basic parts of
  `NativeMedia`.
- Per-app log files.

Exit: Java-only apps play sound and keep their data across restarts. A first
public preview limited to Java-only apps is possible after this milestone.

### M4. Native library integration (4 to 6 weeks)

Done:

- A registry of loaded guest images with an address lookup (`GuestLinker`).
- JVMTI `NativeMethodBind` that installs thunks for `Java_*` natives.
- A guest `RegisterNatives` slot that wraps every function pointer in a thunk.
- `DT_NEEDED` loading (constructors only) and bionic's symbol scopes.
- Guest `dlopen`, `dlsym`, `dladdr` and `dlerror` backed by the registry.
- A JVMTI signature provider with a cache.
- The whole `System.loadLibrary` path, with upstream's class loader unchanged
  (`host/guest_libs.h`): `macapk-translator.exe` copies one stub DLL per app
  library, the stub's `JNI_OnLoad` has the runtime load the ELF through the
  linker and run the guest's `JNI_OnLoad`, and natives bound by name resolve
  through a replaced `NativeLibrary.findEntry0` plus the `NativeMethodBind`
  thunk. No per-symbol exports are needed.
- `System.load` of an ELF however it is called: a replaced
  `NativeLibraries.load` (and `unload`) opens it through the linker, so a
  reflective call, which the rewriter's Pattern N cannot see, works as on
  Android (issue #211: an obfuscated layer called a native its library would
  have registered, and the log showed no library loaded at all, as when such
  a load fails on the JDK's own path).
- `NativeLinker.nativeLinkOnly` (dependencies without `JNI_OnLoad`).
- System functions the shim lacks are bound to stubs that report their name
  on the first call, so libraries load and the sweep can rank the gaps.

Remaining:

- Static ELF TLS (`TPOFF64`). Dynamic TLS, which app libraries built for
  API 29+ use, is done.
- `FindClass` with the semantics from section 6 outside `JNI_OnLoad`. Inside
  it, done: the guest's `FindClass` loads the class with
  `Class.forName(name, false, loader)` and the loader of
  `NativeLibraries.getFromClass()` (`guest_find_class`), because HotSpot adds
  the library to its loader only after `JNI_OnLoad`, so an initializer that
  calls one of the library's own natives failed there (Realm's
  `NativeRealmAny`, which aborted Bit).

Exit: an app with small, self-contained x86_64 JNI libraries works through the
normal `System.loadLibrary` path.

### M5. Bionic shim (3 to 5 months; the largest milestone)

Status: mostly done (about 520 functions; section 4 lists the files). Still
planned: delivering signals to guest handlers, `fork` and shipped
executables, `/proc` emulation, static ELF TLS, FS-relative rewriting with a
decoder. Section 7, "Loader and shim", has the details.

- One file-descriptor table for files, sockets and pipes.
- File semantics: POSIX-style delete and rename of open files, path
  translation, case handling.
- Sockets on Winsock. `epoll`, `eventfd` and `timerfd` on IOCP or `WSAPoll`.
- pthread, including keys, thread-exit destructors and condition variables.
- `mmap`, `mprotect` and `madvise` on `VirtualAlloc` and friends.
- Time and clocks, `errno` translation, `dlopen` and `dlsym`.
- Signals on vectored exception handling (`sigaction`, the SIGSEGV handlers
  that Unity and Mono rely on, and chaining with HotSpot's handler).
- `fork` failing with `EAGAIN`.
- `/proc` emulation for the common reads (`self/maps`, `cpuinfo`; done: `stdio.cpp`,
  `cpuinfo.cpp`).
- Locale, liblog including its variadic functions, libm and libz (libz is
  done: `src/bionic/zlib.cpp`).
- FS-relative rewriting with a decoder (dynamic ELF TLS is done).

Upstream's `bionic_shim.cpp` is the behavioral reference. It records many
problems found in real apps as general fixes.

Exit: `libc++_shared.so` and real-world libraries, such as an x86_64 game
engine runtime, load and initialize.

### M6. Native graphics, audio and app types (6 to 10 weeks)

Status: guest EGL and GLES (`host/gl/guest_gl.cpp`), `NativeActivity`
(`host/native_activity.cpp`), AAudio (`host/native_aaudio.cpp`) and OpenSL ES
(`host/native_opensles.cpp`, Win.apk's own) are done.
Still planned: Vulkan, sensors, `GameActivity`.

- Guest EGL and GLES bridged to ANGLE, using upstream's generated GLES bridge
  tables as the starting point.
- Vulkan through `VK_KHR_win32_surface`.
- `NativeActivity` and `GameActivity`.
- OpenSL ES and AAudio on WASAPI.
- Sensors, including upstream's keyboard-driven tilt control.

Exit: x86_64 games from the compatibility list are playable.

### M7. System services (6 to 10 weeks, can overlap with M5 and M6)

Status: WebView2, the camera (Media Foundation capture), location, XInput
gamepads and Google sign-in are done. Still planned: video decoding (Media
Foundation, libvpx), the accent color.

- WebView2 behind `android.webkit`.
- Media Foundation for video decoding and the camera, libvpx for VP8 and VP9.
- `Windows.Devices.Geolocation` for location.
- GameInput or XInput for gamepads.
- Google sign-in: done, in a WebView2 window of its own (`native_signin.cpp`)
  rather than the system browser, which cannot serve Google's device flow
  nor hand back its cookie.
- Accent color for Material You theming.

Exit: apps that only partly work today reach parity with Mac.apk.

### M8. Packaging and Windows integration (4 to 6 weeks)

Status: done, differently from the plan below. The library is a Win32 and
GDI+ program (`launcher/launcher_main.cpp`), not WinUI or WPF; the installer
is Inno Setup (`package/winapk.iss`); each app gets Start menu and desktop
shortcuts that start it through `Win.apk.exe --run` (no stub executable per
app); the four file types are associated; apps can be updated from an APK,
reinstalled and removed, and the library has a Store (Win.apk's own store app, shown in the window). Still
planned: an update check for the runtime itself.

- A control panel (WinUI 3 or WPF).
- An installer (MSIX or Inno Setup).
- Each installed app gets a folder, a small stub executable and a Start menu
  shortcut with its own AppUserModelID and icon.
- App data lives in a separate per-app directory, so removing an app's
  shortcut never deletes its saved data.
- File associations for `.apk`, `.apkm`, `.xapk` and `.apks`, picking the
  x86_64 split from bundles.
- App updates, uninstall, and an update check for the runtime itself.

Exit: a user without technical knowledge installs Win.apk and then an APK by
double-clicking it.

### M9. Hardening and release (4 to 8 weeks)

Status: not started, apart from the compatibility corpus in CI
(`ci.yml`'s smoke test and sweep jobs, `test/compat/`) and the release pipeline
(`windows-release.yml`, unsigned pre-releases).

- W^X thunk pool and unwind tables (section 7).
- A crash handler that writes a minidump and the app log.
- Code signing and Defender/SmartScreen testing.
- A compatibility list and a regression corpus of open-source APKs run in CI.
- A security review. Apps run with the user's rights and without a sandbox,
  and that has to be stated clearly to users.
- A release pipeline that produces signed artifacts and the matching source
  archive.
- A fixed schedule for upstream merges.

Exit: version 1.0.

### M10. ARM-only apps (optional research, 6 to 12 months or more)

Stage 1 is done: arm64-v8a libraries load and run through an interpreter
(`src/arm64/`), with the host bridge generic enough that no host function
needs a hand-written wrapper (calls in both directions, callbacks, threads,
`va_list`, JNI). The installer falls back to an APK's arm64-v8a libraries
when it has no x86_64 ones, and `Build.SUPPORTED_ABIS` lists both. What is
left:

- Speed: done with a JIT behind the same `Cpu` state and hooks
  (`src/arm64/arm64_jit.cpp`, dynarmic from the azahar-emu fork, fastmem over
  the shared address space). On CI's benchmark: native 5.5 ms, interpreter
  450 ms (82x), JIT 14 ms (2.6x). Every differential and bridge check runs
  on both engines.
- Speed, second step: translation at install time (`tools/arm64_aot_main.cpp`,
  `src/arm64/arm64_aot.cpp`). Each guest function becomes a C function with
  the guest registers as locals, compiled by clang into `<lib>.so.aot.dll`;
  the JIT runs what the translation cannot follow (unknown branch targets,
  code without a translation, longjmp), and the interpreter the few
  instructions not translated natively. Calls into plain host functions go
  straight to them, cached per call site. Benchmark (local, ratio to native):
  compute 1.0x (JIT 2.9x), float/NEON 1.3x (6.5x), indirect calls 1.2x
  (2.9x), memory 0.9x (1.1x), small libc calls 2.0x (5.4x), qsort with a guest
  comparator 5.7x (17.9x). Every check runs on the three engines. The
  installer step is done (`winapk-runtime --aot-translate` in the background,
  with the clang the package ships; `include/winapk/arm64_aot.h`). Still
  open: jump tables (BR into the function now leaves it), exclusives and LSE
  atomics without the interpreter, and coverage on real apps' libraries.
- Signals (a guest `SIGSEGV` handler, Unity's and Mono's null checks). Raw
  `SVC` system calls are answered by arm64's numbers (`arm64_abi.cpp`'s
  `linux_syscall`: memory, futex, ids, clocks, files and the calls whose
  structs both ABIs share; the rest `-ENOSYS`, logged once each); not done:
  `clone`, `getdents64` and the socket calls. ELF TLS through TLSDESC (libraries built for API 29 or
  later that use `thread_local`) is done: `R_AARCH64_TLSDESC` points the
  descriptor at a bridge intrinsic that answers the offset from `TPIDR_EL0`
  through `elf_tls.cpp`'s blocks and changes only `x0`
  (`test/guest/arm64_tls_guest.c`). Google Maps' `libgoogle3.so` needs it.
- Structs larger than 16 bytes and floating-point aggregates passed by value
  across the boundary (no libc or JNI function has them; some NDK APIs do).
- A32/T32 for armeabi-v7a-only apps.

The original plan:

- dynarmic (0BSD license) for A64 and A32 code on x64, sharing the address
  space with the host.
- Generated host-call thunks per function signature for libc, GLES, EGL,
  Vulkan, JNI and the NDK libraries; host-to-guest callbacks.
- Code cache invalidation for guest code that generates code at runtime, and
  guest signal handling.
- QEMU and Unicorn are not options: they are GPLv2-only and cannot be combined
  with AGPLv3 code.

Exit: one ARM-only game is playable at an acceptable speed.

### M11. AOSP's resources and views (plan; after graphics milestone 2)

Replace the app-process framework's `android.content.res`, `android.view`,
`android.widget` and `android.text` with AOSP's own classes, layer by layer.
Win.apk's own code stays where Android talks to the system: windows, input,
files, Binder and services, Google services, ELF/ARM. The plan, the inventory
and the measurements are in `docs/research/aosp-views.md`. The spike is
`windows/test/aospviews/`. On a plain JDK 21, AOSP 14's resources resolve the
uiprobe app's themes 29 of 29 as the oracle does (Win.apk's own: 19), and its
LayoutInflater and widgets lay out 8 probe cases 44 of 44 lines exactly and
draw them pixel-identical.

- Step 0: seams (`ResBackend`, `ViewHost`) for the 574 call sites into
  Win.apk's own members of those packages, with nothing changed (as
  `GfxBackend` did for graphics). Done: `com.macapk.loader.res.ResBackend`
  (resources) and `com.macapk.loader.view.ViewHost` (views).
- R1: resources on AOSP over Robolectric's Java port of libandroidfw
  (built; the default, then the only resources, November 2026). R2: libandroidfw built for Windows. The port's 0.9 to 1.4 s
  cold load of the framework table is the reason.
- T: `android.text` with graphics.
- V1: views and the real `ViewRootImpl` over Win.apk's `IWindowSession` and
  in-process system services (built; the default, then the only views, November 2026).
- V2: input, IME and accessibility (built).
- V3: HWUI's pipeline.

Each step is gated by `uiprobe/regress.py` and the screens sweep: no line
further from Android.

Exit: the smoke apps and the screens sweep run with both switches on, with no
line further from Android than today, and start no slower. Met for R1, V1 and
V2 (November 2026: the ten smoke apps draw, the UI probe's 2104 lines equal
Android's, less memory): the switches are gone, Win.apk's own classes of
those packages and its API-36 platform table leave the package.

## 9. Development workflow

### Local setup on Linux

```sh
sudo apt install clang lld cmake ninja-build mingw-w64 libz-mingw-w64-dev wine64
```

You also need a Windows JDK (for example the Temurin 21 zip) for `jvm.dll`,
`jni.h` and `jvmti.h`, and any JDK 21 or later on the host for `javac`.

- Loader tests: `windows/test/run_poc_wine.sh`
- JNI targets: configure with
  `-DCMAKE_TOOLCHAIN_FILE=windows/cmake/clang-mingw-x86_64.cmake` and
  `-DWINAPK_JNI_INCLUDE=<windows-jdk>/include`, then run
  `winapk-thunk-test.exe`, `winapk-jni-test.exe` and
  `winapk-jni-variadic-test.exe` under Wine.
- Real-JVM test:
  `WINAPK_WIN_JDK=<windows-jdk> windows/test/run_e2e_wine.sh`
- Boot an APK headless:
  `WINAPK_WIN_JDK=<windows-jdk> windows/test/run_app_wine.sh app.apk`
  (also needs `curl` and `unzip` for the first resource build)
- Run an APK in a window: start `Xvfb :99`, then run `winapk-runtime.exe`
  under Wine with `DISPLAY=:99` and without `WINAPK_HEADLESS`; see the Wine
  note in section 5

### Local setup on Windows

Install MSYS2, open the CLANG64 shell, run
`pacman -S mingw-w64-clang-x86_64-{clang,cmake,ninja,zlib}`, and install a JDK.
Build with CMake as described in `windows/README.md`.

### CI

`.github/workflows/ci.yml` is one pipeline. Ubuntu jobs build the guest test
libraries and the end-to-end inputs, and compile the launcher with MinGW. One
Windows job builds everything with MSYS2 CLANG64 (through ccache) and Temurin
21 and stages the runtime; the unit tests, the runtime tests (an APK booted
headless and in a window), a smoke test of ten apps (`test/compat/smoke.txt`;
it fails when one no longer draws) and the packaging then run side by side on
its artifacts. The whole compatibility sweep runs only by hand, on four
machines. A first job skips what a
pull request cannot affect. The platform resource APK, ANGLE, the compile
cache and the sweep's APKs are cached between runs.

### Pull requests

One topic per pull request, CI green on Windows before merging, merged with
rebase. Commit messages are in English and explain why a change was made.

### Upstream sync

```sh
git remote add upstream https://github.com/kksimp/Mac.apk.git   # once
git fetch upstream
git merge upstream/main
```

Keep the list of changed upstream files in `windows/README.md` up to date.

### Code conventions

These follow upstream's `CONTRIBUTING.md`:

- Behave like Android, and check AOSP when in doubt.
- No app-specific code.
- Comments explain why. For ABI work, show the two layouts side by side.
- Prefer dependencies under BSD, MIT, Apache-2.0 or similar licenses. Upstream
  requires this so it can also sell commercial licenses. The fork only has to
  follow it if changes are ever meant to go back upstream.

### Licensing

The code is AGPL-3.0. Anyone who distributes a build, or offers a modified
version over a network, has to provide the complete corresponding source. The
Mac.apk name and logo belong to the upstream project, and Win.apk must not
present itself as official. Upstream's CLA only covers contributions sent to
upstream.

## 10. Reference

### Calling conventions

| | System V AMD64 (Android guest) | Microsoft x64 (Windows host) |
|---|---|---|
| Integer arguments | rdi, rsi, rdx, rcx, r8, r9 | rcx, rdx, r8, r9 |
| Floating-point arguments | xmm0 to xmm7, numbered separately | xmm0 to xmm3, sharing positions with the integer arguments |
| Shadow space | none | 32 bytes above the return address |
| Callee-saved registers | rbx, rbp, r12 to r15 | rbx, rbp, rdi, rsi, r12 to r15, xmm6 to xmm15 |
| Red zone | 128 bytes below rsp | none |
| `va_list` | 24-byte struct (gp_offset, fp_offset, overflow area, register save area) | `char*` |
| Return value | rax or xmm0 | rax or xmm0 |

### Terms

- Guest: Android code loaded from an APK (here, x86_64 `.so` files).
- Host: the Windows process, the JVM and the runtime around them.
- Shim: host functions that implement Android's libc (Bionic) for guest code.
- Thunk: generated code that converts a call from one calling convention to
  the other.
- Slot: one entry in the JNI function table.
- A-form: the JNI functions that take arguments as a `jvalue` array, such as
  `CallIntMethodA`.
