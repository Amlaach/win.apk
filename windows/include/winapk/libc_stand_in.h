// libc_stand_in.h -- a libc.so in /proc/self/maps for protectors that
// inline-hook libc's network functions.
//
// Appdome's libloader.so (Clalit) hooks connect, getaddrinfo, gethostbyname,
// gethostbyname2, android_getaddrinfofornet, android_gethostbynamefornet and
// sigaction in libc.so: it finds libc's mapping in /proc/self/maps, looks the
// functions up in that ELF's symbol table, disassembles their first 16 bytes
// (Capstone) and writes a branch to its handler over them. On Win.apk libc is
// the shim's x86_64 code, which no maps line names, so it found none of them,
// sized its trampoline pool at 0 bytes, and with mmap's MAP_FAILED for the
// pool ran __clear_cache(-1, -1) over the whole address space: the app hung
// in System.loadLibrary("loader") before its first window.
//
// This is the hook site without bionic: an arm64 ELF named libc.so, loaded
// into the guest linker as a platform library when such a protector is loaded
// and before /proc/self/maps is read (so the maps, dl_iterate_phdr, r_map and
// dladdr name it at /apex/com.android.runtime/lib64/bionic/libc.so, and the
// file at that path is the same bytes; dlopen does not find it, its name
// stays the shim's). Each export is a stub: a frame set up and torn down, then
// a jump through a pointer table in its writable segment (as a call through
// a GOT), to what an arm64 library's import of that name binds to (an
// intrinsic, an ABI wrapper or the shim's function). The first 16 bytes, which
// a hooker moves into its trampoline, are ordinary code, and the code in
// memory is the file's: a jump at a function's start, or code that differs
// from the file, is what Appdome takes for a Frida hook ("FridaDetected").
// Other libraries' imports keep binding to the shim directly: as on a device
// where a hook in libc is not in their GOT, they do not go through it.

#pragma once

#include <cstdint>
#include <vector>

namespace winapk {

// Where the stand-in lives, as an Android 10+ device has libc.
constexpr const char* kLibcLibraryPath = "/apex/com.android.runtime/lib64/bionic/libc.so";
// And where /system/lib64/libc.so points on Android 10+: the same file is written there.
constexpr const char* kLibcSystemPath = "/system/lib64/libc.so";

// The ELF file's bytes (deterministic: the same every time; the stubs' targets are 0 in the file).
std::vector<uint8_t> libc_stand_in_image();

// Offset of an exported function in the image (st_value); 0 for a name it does not export.
uint64_t libc_stand_in_symbol(const char* name);

class GuestLinker;

// Whether the app's protector is one the stand-in serves, by the library it loaded:
// Appdome's arm64 libloader.so.
bool libc_stand_in_wanted(const GuestLinker& linker);

// Loads the stand-in into `linker` as a platform library (GuestLinker::open_platform), once,
// writing its file first, and points each stub at its target. Called before /proc/self/maps is
// read, which is where the protector looks for libc.
void libc_stand_in_load(GuestLinker* linker);

// For an app that does not want the stand-in: removes the files an earlier app's stand-in left at the Android
// paths (they are shared by every app), so its readers of /system/lib64/libc.so find no file, as before. Only
// a file that holds the stand-in's image is removed; one mapped by a running app stays. Once per process.
void libc_stand_in_remove_files();

}  // namespace winapk
