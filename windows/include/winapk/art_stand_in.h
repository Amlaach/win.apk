// art_stand_in.h -- a libart.so for app protectors that restore their code
// through ART's class loading.
//
// Method-extraction protectors (ijiami, and the same design in Bangcle, Legu,
// 360 Jiagu) hand the app's DEX over with most method bodies replaced by
// stubs, and put the real code back only when ART loads a class: they
// inline-hook art::ClassLinker::LoadClass (or LoadMethod) in libart.so and,
// before the original runs, write each method's instructions back into the
// DEX in memory. Win.apk runs the app's Java on HotSpot, so there is no
// libart.so to hook and the code never comes back (soundcore: 63% of its
// 474,561 methods are `return-void` / `return null` stubs).
//
// This is the hook site without the VM: an x86_64 ELF named libart.so, loaded
// into the guest linker when a protector it serves is loaded and reads
// /proc/self/maps (so the maps, dl_iterate_phdr and dladdr name it at
// /apex/com.android.art/lib64/libart.so, and the file at that path is the same
// bytes, for a protector that reads the symbol table from the file; dlopen
// does not find it, as an app's linker namespace does not on Android). It exports ClassLinker's class-loading
// functions with real, relocatable prologues and empty bodies, so an inline
// hooker can patch them, and a few data symbols protectors read.
//
// After a protector has hooked LoadClass, Win.apk calls it for a class of an
// in-memory DEX before converting that class (art_load_class), with the arguments
// laid out as ART's: a DexFile whose begin_/size_ are the buffer, the
// dex::ClassDef in the buffer. Whatever the hook writes into the buffer is
// what the converter reads. When nothing hooked the function, the call is
// not made: an unhooked stand-in never changes anything.

#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace winapk {

// Where the stand-in lives, as an Android 10+ device has it.
constexpr const char* kArtLibraryPath = "/apex/com.android.art/lib64/libart.so";

// The ELF file's bytes (deterministic: the same every time).
std::vector<uint8_t> art_stand_in_image();

// Offsets of the stand-in's exported functions in the image (st_value), by
// name; 0 for a name it does not export.
uint64_t art_stand_in_symbol(const char* name);

// Whether `code` (the loaded function) is not what the image has there: an
// inline hook was written over its first bytes.
bool art_stand_in_patched(const void* code, const char* name);

class GuestLinker;

// Whether the app's protector is one the stand-in serves, by the library it
// loaded: ijiami's x86_64 libexec.so or libexecmain.so. Others are not shown a
// libart.so: NetEase's libnesec, for one, hooks LoadClass too but restores the
// code from ART's mirror::Class after the original has run, which the stand-in
// does not have, and without a libart.so it writes the code into the buffers
// it handed over, which works (Dreamehome).
bool art_stand_in_wanted(const GuestLinker& linker);

// Loads the stand-in into `linker` as a platform library (GuestLinker::
// open_platform), once, writing its file first. Called before
// /proc/self/maps is read, which is where protectors look for libart, when
// the app has x86_64 code (the stand-in's only ABI).
void art_stand_in_load(GuestLinker* linker);

// Whether the app's code has inline-hooked the stand-in's LoadClass.
bool art_class_loading_hooked();

// The hook site: ART's LoadClass, as the app's code hooked it, run for class
// `class_def_index` of the DEX at `begin` (`size` bytes, in memory the hook
// may write: ART's own copy). False, with nothing called, when nothing hooked
// LoadClass or the DEX has no such class. Called once per class, when the
// class is first loaded, as ART does: a protector may count the classes it
// restores and stop on a pattern only an unpacker makes (ijiami stops after
// a few classes once one of its decoy classes has been loaded).
bool art_load_class(uint8_t* begin, size_t size, uint32_t class_def_index);

}  // namespace winapk
