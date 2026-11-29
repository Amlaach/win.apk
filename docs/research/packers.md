# Packed and protected apps: what works, what does not, and why

Some apps ship their code packed or protected. Two kinds matter here:

- **Self-unpacking native libraries.** A library whose code is compressed or
  encrypted in the file and restored by a small loader stub when the library
  is loaded (UPX's `--android-shlib` is the common tool). The stub runs before
  any libc call and talks to the kernel itself.
- **App protectors.** A stub `Application` in Java loads a native library that
  decrypts the app's real DEX code (and often more native code) at run time,
  inspects the process (`/proc/self/maps`, `/proc/self/status`, the linker's
  and `app_process64`'s files, the auxiliary vector), and then hands the
  decrypted code to the runtime. Names seen in Win.apk's logs: `libjiagu*.so`,
  `libDexHelper*.so`, `libexec*.so`, `libshell*.so`, `libnesec.so`,
  `libsecexe.so`.

Win.apk's goal is that such an app runs as it would on a phone. It does not
defeat checks an app makes in order to refuse running; where the app's checks
see something a phone would not show, that is listed below as a difference.

## What a packed app meets first, in order

| Step | On a device | In Win.apk |
|---|---|---|
| The Java stub's `attachBaseContext` loads the protector's library | `System.loadLibrary` | Works (the loader picks the x86_64 build, else arm64) |
| The library decrypts its own `.text`, `.dynstr` and symbols in its constructors, with `mprotect` | Plain `mprotect` | Works: `dlsym` reads the symbol tables as the constructors left them (`windows/PORTING.md`, "linker"); a stack-guard load in decrypted code is patched as it faults (`fs_tls_patch.h`) |
| Raw system calls (`syscall` on x86_64, `svc #0` on arm64) instead of libc: `openat`/`read` of `/proc`, `mmap`/`mprotect`/`munmap`, `memfd_create`, `getpid` | The kernel answers | Works. **arm64**: answered by the bridge (`arm64_abi.cpp`). **x86_64**: each `SYSCALL` found is made `UD2` and answered by a handler (below) |
| `/proc/self/auxv`, `getauxval` | The kernel's auxiliary vector | Works: `/proc/self/auxv` holds the vector `getauxval` answers from, with the caller's CPU (below) |
| `/proc/self/maps`, `/proc/self/exe`, `/system/bin/linker64`, `/system/bin/app_process64` | The process's mappings and files; `/proc/self/exe` links to `app_process64` | Works: synthesized (`include/winapk/process_image.h`, `GuestLinker::proc_maps`), the guest libraries by their `/data/app/...` paths; `readlink` of `/proc/self/exe` is `/system/bin/app_process64` and opening it opens that file |
| The program's `DT_DEBUG`: the linker's `r_debug` (`r_map`, `r_brk`) | The linker writes `&_r_debug` into `app_process64`'s dynamic section | Works: `app_process64`'s image has `PT_DYNAMIC` with `DT_DEBUG`, `r_debug` lists the program, the linker and every guest library, `r_brk` is a `ret` in `linker64`'s mapping (below, DexProtector) |
| `ptrace(PTRACE_TRACEME)`, `/proc/self/status` `TracerPid` | Refused / 0 on a device with no debugger | Works as on a device |
| The decrypted DEX goes to the runtime | ART: `DexFile`, `InMemoryDexClassLoader`, or ART's internal structures (`ArtMethod`, `DexFile` cookies, `libart.so` symbols found through `/proc/self/maps` and the file on disk) | **Public APIs work**: `DexClassLoader`, `PathClassLoader`, `InMemoryDexClassLoader`, `DexFile.loadDex`, `BaseDexClassLoader.addDexPath` convert the DEX to class files and load it; so do `DexPathList.makeInMemoryDexElements` and its elements put into a loader's `pathList.dexElements` (NetEase, below). **ART's internals do not exist**: Win.apk runs Java on HotSpot, so there is no `libart.so` and no `ArtMethod`; a `DexFile`'s `mCookie` is a handle only Win.apk's own `DexFile` methods read |

## Raw system calls in x86_64 code (`include/winapk/x86_syscall.h`)

On Windows, the `SYSCALL` instruction enters the Windows kernel, whose service
numbers are not Linux's. So the loader finds the `SYSCALL` instructions of
every x86_64 library and turns each into `UD2` (two bytes, as `SYSCALL`); a
vectored exception handler answers the illegal instruction at those sites as
the Linux kernel would: the result (`-errno` on failure) in `rax`, the return
address in `rcx`, the flags in `r11`, `errno` untouched. The calls are the
Bionic shim's functions under x86_64's numbering
(`windows/src/x86_syscall.cpp`, the table also behind the shim's `syscall()`). A number the shim does not have is
`-ENOSYS` and one log line:
`[win.apk] raw system call <n> (x86_64) at <address>: not implemented, -ENOSYS`.

How the instructions are found, without taking data for code:

- **At load**: by decoding instructions (prefixes, REX, VEX, EVEX, the one-,
  two- and three-byte maps, ModRM, SIB, displacements, immediates) from every
  entry point the library names: `DT_INIT`, `DT_INIT_ARRAY`, `DT_FINI(_ARRAY)`,
  its defined function symbols in `.dynsym` and `.symtab`, `e_entry`; and
  following direct jumps, branches and calls. Only bytes decoded as `SYSCALL`
  on such a path change.
- **Code written at run time** (a decrypted `.text`, an unpacked next stage),
  once a loaded library has been found to contain a `SYSCALL`: a guest `mmap` or `mprotect`
  asking for `PROT_EXEC` on private memory gets everything it asked for but
  execution. Its first run faults; the handler decodes from the faulting
  instruction, patches what it finds and makes the pages it decoded
  executable. Making the memory executable again after rewriting it starts
  that over. An instruction that starts on a page already run and ends on one
  not run yet faults with the second page named, not the instruction's: that
  page is the one opened (an ijiami-packed library's unpacked code looped on
  such a fault).
- **libc's stubs on a page opened at run time**: when a page is opened by
  its first run, the pages it opens are also searched for the shape of
  bionic's (and glibc's) system call stubs, `mov eax, <number below 512>;
  syscall; cmp rax, -4095`, and each match is decoded from its `mov` like an
  entry. A protector that carries its own copy of bionic's stubs and calls
  them through a table of function pointers it fills at run time reaches
  them by no direct jump: NetEase's `libnesec` called `faccessat` that way,
  its `SYSCALL` entered the Windows kernel (`0xc0000005` came back as the
  result) and the protector stopped before reading its APK. Only pages
  opened at run time are searched, not a library's file at load: there,
  read-only data shares the executable segment (`.rodata` in lld's
  default layout) and a table of stub bytes would be taken for code.
- **Functions reached only through a pointer**: much of an unpacked or
  decrypted library is reached only indirectly (a thread's start routine, a
  callback, a table of functions), which a walk from the faulting instruction
  never meets, while the pages that walk opens run them without another fault.
  So the walk also starts from every function the library's unwind table
  (`.eh_frame_hdr`, its `PT_GNU_EH_FRAME` segment, which NDK builds have)
  lists on a page about to be opened, until the pages opened hold no function
  not walked; a function on a page left closed is walked when it first runs
  there. The table is read then, as the library has written it, and never at
  load: a packed library's table may already be whole while the code it lists
  is still packed (soundcore's was, and walking it found a `0f 05` in the
  packed bytes). soundcore's unpacked `libexec.so` had 179 `SYSCALL`s, of
  which the walk from the faulting instruction found 3; its watchdog thread's
  raw `getpid` and `kill` then entered the Windows kernel (`kill` with the
  pid `0xc0000003`, an NTSTATUS), and reached its `UD2` after them.
- **A copy of patched code**: a stub that moves itself into memory it maps
  (UPX's decompressor does) copies the `UD2` the scan made of its `SYSCALL`s,
  which the copy's first run can no longer find. The bytes around each patched
  site (16 before it, 8 from it) are kept; a `UD2` that is not a site but sits
  in the same bytes as one is taken as that site's copy, and answered.

Apps that never load a library with a `SYSCALL` are not changed at all: a
library with none loads byte for byte as in its file (the stack-guard patch
aside), no handler is installed, and memory a JIT makes executable is
executable at once. Only once a library with a `SYSCALL` is loaded
does the run-time scan start, and from then on each page a guest makes
executable takes one fault at its first run: about 5 microseconds a page
under Wine (`winapk-syscall-test` prints it: 2000 rounds of two fresh pages
made read-execute cost 4.1 microseconds a round with the scan off and 14.1
with it on). A JIT that toggles W^X on every write pays that per page per
toggle; one that keeps a writable and an executable mapping of one anonymous
file does not (shared file views are not scanned). The reverse is a limit: a
protector whose `SYSCALL`s are all in code it decrypts later, with none in
the file, is not scanned at run time.

An anonymous file (`memfd_create`) mapped `MAP_SHARED` with `PROT_EXEC` is
a view of the file, as on Linux, so code written through a second, writable
mapping of it runs.

Each x86_64 library in which the scan finds a `SYSCALL` logs one line at its load (a library with none logs nothing),
`[win.apk] <library>: SYSCALL scan <ms> ms, <n> instructions from <n> entries, <n> site(s)`.
Which addresses were decoded is one bit per byte of the code, so the scan
needs an eighth of the code's size and time linear in it.

What differs from a device:

- Code that reads its own instructions back (a checksum over `.text`) sees
  `0f 0b` where the file has `0f 05`, as it already saw `gs:` for `fs:` at the
  stack-guard loads.
- A `SYSCALL` that is not in a libc stub's shape and is reached only through an
  indirect jump (a jump table, a function pointer) into a page that is already
  executable, in code no unwind table lists (hand-written assembly without CFI,
  a library without `.eh_frame_hdr`, code a JIT wrote, a static function of a
  library's file at load), is not found, and still enters the Windows kernel.
- Windows writes the exception record just below the stack pointer, where the
  System V ABI lets a leaf function keep up to 128 bytes (the red zone). A leaf
  that keeps locals there across an inline `SYSCALL` loses them. Moving `rsp`
  past the red zone before the fault would need the site's bytes rewritten as
  a jump to a thunk of its own (a `call` would itself write its return
  address into the red zone), placed within 2 GiB of each site, and it would
  still leave out sites whose call number is not set by the instruction just
  before them; not done.
- Every raw call costs an exception (microseconds); libc's functions do not.

Tested by `winapk-syscall-test` (`windows/test/x86_syscall_test.cpp`,
`windows/test/guest/syscall_guest.c`, `jit_guest.c`): the decoder against known encodings;
ordinary compiled code with no `SYSCALL` loaded byte for byte as in its file
with the run-time scan left off; JIT-style code (W^X rounds, a dual-mapped
anonymous file) before and after the scan is on; `0f 05` bytes that are no
instruction (jumped over, inside an immediate) left alone; then raw calls from a constructor, the kernel's register and error
conventions, raw `mmap`/`mprotect`/`munmap`, code written at run time,
across a page boundary, rewritten and made executable again, two libc
stubs written at run time on one page and called through a table of
pointers, and `/proc/self/auxv`. Under Wine a
`SYSCALL` that was not patched reaches the Linux kernel itself, so the test's
`getpid` and `getuid` checks compare with the shim's answers (Windows' process
id), which only a patched site gives.

## The auxiliary vector (`winapk::process_auxv`)

`/proc/self/auxv` (also `/proc/thread-self/auxv` and `/proc/<pid>/auxv`) and
`getauxval` give the same vector: `AT_PAGESZ` 4096, `AT_CLKTCK` 100,
`AT_PHDR`, `AT_PHENT`, `AT_PHNUM`, `AT_BASE`, `AT_ENTRY`, `AT_FLAGS`, the user
and group ids, `AT_SECURE` 0, `AT_RANDOM` (16 random bytes, made once),
`AT_HWCAP`, `AT_HWCAP2`, `AT_EXECFN` (`/system/bin/app_process64`),
`AT_PLATFORM`, and `AT_NULL` last. `getauxval` of a type it lacks is 0 with
`ENOENT`, as bionic's. The CPU entries are the caller's:

- x86_64 code: `AT_HWCAP` is CPUID leaf 1's EDX, as Linux reports it,
  `AT_HWCAP2` 0, `AT_PLATFORM` `x86_64`.
- arm64 code (its `getauxval`, `open`, `openat` and `fopen` imports and its raw
  `openat` bind to `arm64_abi.cpp`): `AT_HWCAP` `HWCAP_FP | HWCAP_ASIMD`,
  `AT_HWCAP2` 0, `AT_PLATFORM` `aarch64` (`arm64::kHwcap`), what a phone with
  no optional feature reports. The translator has no AES, PMULL or SHA
  instructions, and CRC32 and the LSE atomics, which it executes, are not
  claimed, so code choosing by them takes its plain ARMv8.0 path. An arm64
  library's IFUNC resolvers are given the same bits.

How it differs from a device:

- `AT_PHDR`, `AT_BASE` and `AT_ENTRY` name the `app_process64` and `linker64`
  images that `/proc/self/maps` lists (`include/winapk/process_image.h`):
  `app_process64`'s has three program headers (`PT_PHDR`, one `PT_LOAD`,
  `PT_DYNAMIC`) and `AT_PHNUM` is 3, but no code: `AT_ENTRY` is the image's
  base. `linker64`'s is its ELF header and one page of code,
  `rtld_db_dlactivity`.
- There is no `AT_SYSINFO_EHDR`: Win.apk has no vDSO, and libc's clock
  functions are the shim's.
- No `AT_MINSIGSTKSZ` or `AT_HWCAP3`.

Tested by `winapk-syscall-test` (x86_64: the file read by raw calls, `AT_NULL`
last, `AT_PAGESZ`, `AT_RANDOM`'s 16 bytes, `AT_PLATFORM`, every value the same
as `getauxval`'s) and `winapk-arm64-test` (arm64: the CPU entries, the file by
raw `openat` and by `fopen`, the values `getauxval` gives).

## DexProtector (`libdpboot.so`, `libdexprotector.so`)

Seen in HebDate (`com.lionscribe.hebdate` 8.40). The stub `Application`
(`o.ProtectedbWt`) loads `libdpboot.so`, whose strings are encrypted (a small
XOR keystream). Its native method, called from `attachBaseContext`:

1. opens `/proc/self/exe` and reads its ELF header's `e_machine` (`0x1f42` in
   its log when the open fails);
2. logs `I/Fingerprint: [<build dates> <e_machine>:<e_machine> <sdk>
   <ro.build.fingerprint> blocked]`. The word `blocked` is part of the format
   string, there on every device: it is no verdict;
3. unless `/proc/self/cmdline` holds the protector's own process suffix,
   calls `System.loadLibrary` with `"dexprotector"` when `e_machine` is
   `EM_X86_64` (62), else `"dexprotector_h"` (the build for a translated
   process, which the app does not ship).

`libdexprotector.so` (soname `liblinker.so`) is a loader: an encrypted image in
a writable segment, unpacked with raw system calls. To make its key it calls
`readlinkat("/proc/self/exe")`, opens the target, reads its program headers
for `PT_LOAD` and `PT_DYNAMIC`, finds the file's line in `/proc/self/maps`,
walks the dynamic section in memory to `DT_DEBUG`, checks `r_version == 1`,
and takes the first byte of `r_brk` (`rtld_db_dlactivity`, `0xc3` on a device;
`0xcc` under a debugger's breakpoint) into the key.

What Win.apk gives for these, as a phone does (`include/winapk/process_image.h`):
`/proc/self/exe` reads as `/system/bin/app_process64` by `readlink` and by
`open`; that image has program headers and `DT_DEBUG`, which in memory holds the
linker's `r_debug` (`GuestLinker`: `r_map` the program, the linker and every
guest library in load order, kept as libraries load and unload); `r_brk` is a
`ret` on `linker64`'s second page, mapped `r-xp`. Before, the first step read
no file and asked for `dexprotector_h`; then the loader found a Windows
executable behind the link and read through a null `r_debug`.

With these, `libdexprotector.so`'s `JNI_OnLoad` succeeds and the app's
decrypted code runs. Its payload then asks JNI for
`java.lang.reflect.Executable.artMethod` (`J`), ART's pointer to its internal
`ArtMethod`: on HotSpot there is no such field (`NoSuchFieldError`, rethrown by
the stub as `MessageGuardException_<base64 of the field name and the
fingerprint line>`). That is ART's memory layout, below.

## UPX-packed libraries

Checked under Wine with a test library packed by UPX 4.2.2
(`upx --android-shlib`): the stub's raw calls are all answered
(`memfd_create`, `write`, `ftruncate`, `mmap` of the descriptor, `MAP_FIXED`
over the library's own range, `munmap`, `openat`/`read` of
`/proc/self/auxv`), its second stage is found and patched when it first runs,
and the library's code it restores is byte for byte the unpacked file's. The
library then still crashes when the stub hands over to it; the cause is not
found yet, so UPX-packed libraries are **not** listed as working. The packed
copy is not part of CI's tests.

On Windows (November 2026), soundcore's ijiami `libexec.so` (UPX-packed) runs
its stub, its copy of the stub and its unpacked library, which loads
`libexecmain.so` (packed the same way). Its `UD2` at `libexec.so+0x86b85` was
the end of a watchdog: `kill(getpid(), SIGABRT)`, a sleep, `kill(getpid(),
SIGKILL)`, then `ud2`, all by raw `SYSCALL`s the run-time scan had not found
(functions reached only through a pointer, above), so they went to the Windows
kernel. With them found, both libraries run to the end (about 500 raw calls:
`/proc/self/maps`, `/proc/self/status`, the APK, `linker64`; a `clone`, 56,
answered `-ENOSYS`), the shell looks for hooking frameworks by class name and
hands its decrypted DEX to `DexPathList.makeInMemoryDexElements` (23 buffers).
Their classes are hollow: about 51,000 of 82,000 have a class-data offset
past the buffer's end (`0x4000000` counting down, one per class), which the
protector fills in through ART's internals on a device, so the app's
`Application` class is not among those converted and the app stops there.

## Dynamically loaded DEX

`DexClassLoader`, `PathClassLoader`, `DelegateLastClassLoader`,
`InMemoryDexClassLoader`, `DexFile`/`DexFile.loadDex` and
`BaseDexClassLoader.addDexPath` convert the DEX to class files on the spot
(`runtime/java/dalvik/system/MacApkDexConverter.java`) and load them, so a
protector that decrypts the app's DEX and gives it to one of these works.
`DexFile.entries()` names the classes as ART does, with dots
(`com.alibaba.android.arouter.routes.ARouter$$Root$$app`): ARouter's route
scan opens the app's APK with `new DexFile(sourceDir)`, keeps the names under
its `routes` package and `Class.forName`s them (`windows/test/java/DexFileEntriesTest.java`).

`DexPathList.makeInMemoryDexElements(ByteBuffer[], List)` (API 27+, what
`InMemoryDexClassLoader` uses inside ART) gives one `Element` per buffer, each
with a `DexFile` over the buffers; `pathList.dexElements` is AOSP's
`Element[]`, so native code finds it by its JNI type; and a loader's
`findClass` asks the elements that carry a `DexFile` once its own class path
has no such class, as ART's `pathList.findClass` does. Such a `DexFile` keeps
the buffers and reads them at its first class, then converts one class at a
time (`LazyDexSource`, as the app's own DEX): ART reads a DEX in place, and a
protector writes the method bodies it extracted back into its buffers after
handing them over. `DexFile` has ART's `mCookie` (a `long[]` naming the
`DexFile`), `getClassNameList(cookie)` and `defineClassNative`, which native
code reaches by name. `windows/test/java/InMemoryDexElementsTest.java`.

A protector's DEX may carry broken debug info: ijiami's in-memory DEX for
soundcore points the `debug_info_off` of every method in 1,233 classes of one
file past its end (`0x4000000` minus a running count). ART never reads debug
info to load or run a class, so the converter treats such a method as having
none (no line numbers) instead of losing its class
(`windows/test/java/com/macapk/dex/BadDebugInfoTest.java`).

Not yet: the elements of a new `DexClassLoader`, or of
`DexPathList.makeDexElements`/`makePathElements`, moved into the app's
`PathClassLoader` (a hot-fix framework's way): those elements name a path but
carry no `DexFile` here, so their classes are not found.

## NetEase (Yidun) `libnesec`

Dreamehome 2.6.7.0 (`com.dreame.smartlife`, issue #182) is wrapped by it: the
manifest's application is `com.netease.nis.wrapper.MyApplication`, the APK's
`classes.dex` holds only the wrapper's 30 classes, and the app's code is
`assets/nedata.db` (29 MB, encrypted). In Win.apk, traced through the JNI and
libc calls it makes (November 2026), the library (`libnesec-x86.so`, x86_64)
does this:

1. Its constructors decrypt its first executable segment in place.
   `JNI_OnLoad` registers `MyJni`'s natives and looks up
   `Executable.artMethod`, `DexFile.getClassNameList` and
   `com.android.internal.os.ZygoteInit`; none is required.
2. `MyJni.load` reads `ApplicationInfo.publicSourceDir` and `dataDir`, looks
   for its own `classes.dex` mapped in memory (`/proc/self/maps` lines with
   `classes*.dex` and `.apk`, or `base.odex`), and when there is none opens
   `base.apk` and reads `classes.dex` from it, through its own copy of
   bionic's system call stubs (above).
3. It checks for root, emulators, hooking frameworks and unpackers (files,
   classes, `/proc/self/maps`), reads the APK's signature through
   `PackageManager`, `dlopen`s `libart.so` and `libart-compiler.so` (not
   found here; it goes on), and decrypts `nedata.db` into 11 DEX images.
4. It calls `DexPathList.makeInMemoryDexElements` with 11 direct
   `ByteBuffer`s over them, puts the elements in front of the app loader's
   `pathList.dexElements` (`GetFieldID(..., "[Ldalvik/system/DexPathList$Element;")`,
   `SetObjectField`), and sets `MyApplication.strAppName` to the app's real
   application (`com.dreame.smartlife.MainApplication`), which the wrapper
   then creates and attaches.
5. About 1300 classes (the manifest's components among them) have methods
   whose code is empty in the images when they are handed over; their
   bodies are in the buffers by the time the first class is read.

With both fixes above, Dreamehome draws its splash screen.

## What cannot work

Protectors that hand the decrypted code to ART's internals instead of its
public classes, with no other way: they look up `libart.so` (in
`/proc/self/maps` and on disk) and call its functions, fill in an `ArtMethod`,
or replace a `DexFile`'s cookie with native `DexFile` pointers. NetEase's
tries `libart.so` and goes on without it (above).
None of these exist on HotSpot. Such an app stops right after its protector's
library loads, with a `ClassNotFoundException` for its own classes
(`docs/APPS.md`, "Known issues"). Nothing in Win.apk can stand in for ART's
memory layout, and Win.apk does not try to bypass the protector instead. A
build of the app without the protector, where its maker offers one, runs.
