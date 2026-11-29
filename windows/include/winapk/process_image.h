// process_image.h -- the files an Android app's process is made of, as the
// process itself sees them: /proc/self/maps names its program and its linker,
// /proc/self/exe links to the program, and both are files a reader can open. On
// a 64-bit-only device (what Win.apk presents: Build.SUPPORTED_ABIS is x86_64 and
// arm64-v8a, no 32-bit ABI) they are /system/bin/app_process64 and
// /apex/com.android.runtime/bin/linker64, with /system/bin/linker64 the same
// file, and there is no /system/bin/linker.
//
// Code reads them to learn the process's architecture: app packers choose
// which build of their native loader to load by them (NetEase's reads
// app_process64's ELF header from the line /proc/self/maps names; ijiami's
// reads linker64's header and looks for "/bin/linker64" in /proc/self/maps;
// DexProtector's boot library reads e_machine through /proc/self/exe and loads
// "dexprotector" for EM_X86_64, else "dexprotector_h", a build no app ships).
// Without them each took a build Win.apk cannot load.
//
// Each is an ELF header of the host's machine (x86_64), the same bytes in the
// file and in the memory the maps lines name, with nothing to look up in it:
// no section headers, no symbols.
//
// The program has what a program the linker loaded has for a debugger: program
// headers (PT_PHDR, one PT_LOAD over the image, PT_DYNAMIC) and a dynamic
// section holding DT_DEBUG. In the file DT_DEBUG is 0; in memory it is the
// address of the linker's r_debug, which the linker writes there at start
// (bionic's linker_main: `d->d_un.d_val = &_r_debug`), as glibc's does.
// DexProtector's loader (its libdexprotector.so) follows readlink of
// /proc/self/exe to the program, finds PT_DYNAMIC and its mapping in
// /proc/self/maps, reads DT_DEBUG there, and takes r_debug.r_brk's first byte
// into the key it unpacks its code with; with no program headers it read
// through a null r_debug.
//
// The linker's image is two pages: its ELF header, and the code of
// rtld_db_dlactivity, the empty function a debugger puts its breakpoint on
// (r_brk): one `ret`, as bionic's compiles to.

#pragma once

#include <array>
#include <cstdint>
#include <cstring>
#include <string>

namespace winapk {

constexpr const char* kAppProcessPath = "/system/bin/app_process64";
constexpr const char* kRuntimeLinkerPath = "/apex/com.android.runtime/bin/linker64";
constexpr const char* kSystemLinkerPath = "/system/bin/linker64";

// Whether `path` is one of the files above (exactly; no normalization).
inline bool is_process_image_path(const char* path) {
    return path && (std::strcmp(path, kAppProcessPath) == 0 || std::strcmp(path, kRuntimeLinkerPath) == 0 ||
                    std::strcmp(path, kSystemLinkerPath) == 0);
}

// An ELF64 header: little-endian, ET_DYN, EM_X86_64, current version, no
// program headers, no section headers.
inline std::array<uint8_t, 64> process_image_header() {
    std::array<uint8_t, 64> h{};
    const uint8_t ident[] = {0x7f, 'E', 'L', 'F', 2 /* ELFCLASS64 */, 1 /* ELFDATA2LSB */, 1 /* EV_CURRENT */};
    std::memcpy(h.data(), ident, sizeof ident);
    h[16] = 3;    // e_type ET_DYN
    h[18] = 62;   // e_machine EM_X86_64
    h[20] = 1;    // e_version
    h[52] = 64;   // e_ehsize
    h[54] = 56;   // e_phentsize
    h[58] = 64;   // e_shentsize
    return h;
}

// The program's layout: the header, kProgramPhnum program headers, then the
// dynamic section (DT_DEBUG, DT_NULL), all in one read-only page.
constexpr uint16_t kProgramPhnum = 3;
constexpr size_t kProgramPhdrOffset = 64;
constexpr size_t kProgramDynamicOffset = kProgramPhdrOffset + kProgramPhnum * 56;  // 232, 8-aligned
constexpr size_t kProgramDebugValueOffset = kProgramDynamicOffset + 8;            // DT_DEBUG's d_val
constexpr size_t kProgramImageSize = kProgramDynamicOffset + 2 * 16;

// The program's bytes, DT_DEBUG 0 as in the file; the process's copy in memory
// carries r_debug's address at kProgramDebugValueOffset.
inline std::string program_image() {
    std::string out(kProgramImageSize, '\0');
    const std::array<uint8_t, 64> h = process_image_header();
    std::memcpy(&out[0], h.data(), h.size());
    auto put16 = [&](size_t at, uint16_t v) { std::memcpy(&out[at], &v, sizeof v); };
    auto put32 = [&](size_t at, uint32_t v) { std::memcpy(&out[at], &v, sizeof v); };
    auto put64 = [&](size_t at, uint64_t v) { std::memcpy(&out[at], &v, sizeof v); };
    put64(32, kProgramPhdrOffset);  // e_phoff
    put16(56, kProgramPhnum);       // e_phnum
    auto phdr = [&](size_t i, uint32_t type, uint32_t flags, uint64_t offset, uint64_t size, uint64_t align) {
        const size_t at = kProgramPhdrOffset + i * 56;
        put32(at, type);
        put32(at + 4, flags);
        put64(at + 8, offset);   // p_offset
        put64(at + 16, offset);  // p_vaddr: the image is mapped as the file lies
        put64(at + 24, offset);  // p_paddr
        put64(at + 32, size);    // p_filesz
        put64(at + 40, size);    // p_memsz
        put64(at + 48, align);
    };
    constexpr uint32_t kPtLoad = 1, kPtDynamic = 2, kPtPhdr = 6, kPfW = 2, kPfR = 4;
    phdr(0, kPtPhdr, kPfR, kProgramPhdrOffset, kProgramPhnum * 56, 8);
    phdr(1, kPtLoad, kPfR, 0, kProgramImageSize, 0x1000);
    phdr(2, kPtDynamic, kPfR | kPfW, kProgramDynamicOffset, 2 * 16, 8);
    put64(kProgramDynamicOffset, 21);  // DT_DEBUG; DT_NULL follows, all zero
    return out;
}

// The linker's file: its header, then at kLinkerDebugHookOffset rtld_db_dlactivity's `ret`.
constexpr size_t kLinkerDebugHookOffset = 0x1000;
inline std::string linker_image() {
    std::string out(kLinkerDebugHookOffset + 1, '\0');
    const std::array<uint8_t, 64> h = process_image_header();
    std::memcpy(&out[0], h.data(), h.size());
    out[kLinkerDebugHookOffset] = static_cast<char>(0xc3);  // ret
    return out;
}

// The file one of the paths above holds.
inline std::string process_image_file(const char* path) {
    return path && std::strcmp(path, kAppProcessPath) == 0 ? program_image() : linker_image();
}

// The linker's debugger interface as <link.h> declares it (LP64), the layout
// gdb and lldb read: r_map lists the program, the linker and every library.
struct LinkMap {
    uint64_t l_addr;     // load bias
    const char* l_name;  // the file's path
    uint64_t l_ld;       // its dynamic section, or 0
    LinkMap* l_next;
    LinkMap* l_prev;
};
struct RDebug {
    int32_t r_version;  // 1
    LinkMap* r_map;
    uint64_t r_brk;     // rtld_db_dlactivity
    int32_t r_state;    // RT_CONSISTENT 0, RT_ADD 1, RT_DELETE 2
    uint64_t r_ldbase;  // the linker's base
};
static_assert(sizeof(RDebug) == 40 && sizeof(LinkMap) == 40, "<link.h>'s LP64 layout");

}  // namespace winapk
