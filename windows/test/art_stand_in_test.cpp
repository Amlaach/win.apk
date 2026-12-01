// art_stand_in_test.cpp -- winapk-art-stand-in-test: the libart.so stand-in
// (include/winapk/art_stand_in.h) as a protector meets it, and the hook site.
//
//   winapk-art-stand-in-test
//
// The image loads as a platform library: /proc/self/maps names it at
// /apex/com.android.art/lib64/libart.so, its file there holds the same bytes,
// its section headers name .dynsym, and its LoadClass is found through the
// library but not by dlopen("libart.so") or RTLD_DEFAULT (Android's
// namespaces). Unhooked, art_load_class calls nothing. Then the function is
// inline-hooked as a protector does it (movabs rax, handler; jmp rax over its
// first 12 bytes, the moved instructions run from a trampoline before it jumps
// back): art_load_class calls the handler for a class of a DEX, with ART's
// argument layout, and what the handler writes into the DEX stays there.
//
// Then the libc.so stand-in (include/winapk/libc_stand_in.h): an arm64 image at the runtime APEX's
// path, whose exports start as ordinary code and each forward through its table slot.
//
// Exit code: the number of failed checks.

#include "winapk/art_stand_in.h"
#include "winapk/elf64_defs.h"
#include "winapk/guest_abi.h"
#include "winapk/libc_stand_in.h"
#include "winapk/linker.h"
#include "winapk/mini_bionic.h"

#include <cstdio>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <string>
#include <vector>

#include <windows.h>

namespace {

int g_failures = 0;

void check(const char* what, bool ok, const std::string& detail = "") {
    std::printf("  [%s] %s%s%s\n", ok ? "PASS" : "FAIL", what, detail.empty() ? "" : ": ", detail.c_str());
    if (!ok) ++g_failures;
}

constexpr const char* kLoadClass =
    "_ZN3art11ClassLinker9LoadClassEPNS_6ThreadERKNS_7DexFileERKNS_3dex8ClassDefENS_6HandleINS_6mirror5ClassEEE";

// What the hook saw.
struct Seen {
    int calls = 0;
    const uint8_t* begin = nullptr;
    uint64_t size = 0;
    std::vector<const uint8_t*> class_defs;
    bool handle_null = true;
};
Seen g_seen;
void* g_trampoline = nullptr;  // the moved prologue, then a jump back

// The protector's handler: reads DexFile::begin_ (+8) and size_ (+16), writes
// a byte of the class's code (here: the class_def's first byte + 1 at offset
// 0x70 + index), then runs the original.
WINAPK_GUEST_ABI void hook(void* linker, void* self, const void* dex_file, const uint8_t* class_def, void* klass) {
    const auto* f = static_cast<const uint64_t*>(dex_file);
    g_seen.calls++;
    g_seen.begin = reinterpret_cast<const uint8_t*>(f[1]);
    g_seen.size = f[2];
    g_seen.class_defs.push_back(class_def);
    g_seen.handle_null = g_seen.handle_null && klass && *static_cast<const uint32_t*>(klass) == 0;
    const size_t index = (class_def - (g_seen.begin + 0x70)) / 32;
    const_cast<uint8_t*>(g_seen.begin)[0x200 + index] = 0xA0 + static_cast<uint8_t>(index);
    using Fn = void(WINAPK_GUEST_ABI*)(void*, void*, const void*, const uint8_t*, void*);
    reinterpret_cast<Fn>(g_trampoline)(linker, self, dex_file, class_def, klass);
}

void put32(std::vector<uint8_t>* d, size_t at, uint32_t v) { std::memcpy(d->data() + at, &v, 4); }

// The libc.so stand-in (include/winapk/libc_stand_in.h): an arm64 ELF that loads as a platform
// library at the runtime APEX's path, whose exports are ordinary code that jumps through a table
// filled at load with what an arm64 import of each name binds to.
const char* const kLibcExports[] = {"connect", "getaddrinfo", "gethostbyname", "gethostbyname2",
                                    "android_getaddrinfofornet", "android_gethostbynamefornet", "sigaction"};

// The 64-bit value the stub at `stub` jumps through: its `adrp x16; ldr x16, [x16, #off]` at +16.
uint64_t libc_stub_target(const uint8_t* stub) {
    uint32_t adrp, ldr;
    std::memcpy(&adrp, stub + 16, 4);
    std::memcpy(&ldr, stub + 20, 4);
    if ((adrp & 0x9f00001f) != 0x90000010 || (ldr & 0xffc003ff) != 0xf9400210) return 0;
    int64_t pages = static_cast<int64_t>(((adrp >> 5) & 0x7ffff) << 2 | ((adrp >> 29) & 3));
    if (pages & (int64_t{1} << 20)) pages -= int64_t{1} << 21;
    const uint64_t page = (reinterpret_cast<uint64_t>(stub + 16) & ~uint64_t{0xfff}) + (pages << 12);
    uint64_t target = 0;
    std::memcpy(&target, reinterpret_cast<const void*>(page + ((ldr >> 10) & 0xfff) * 8), 8);
    return target;
}

void libc_stand_in_checks(winapk::GuestLinker* linker) {
    std::printf("libc stand-in image\n");
    const std::vector<uint8_t> image = winapk::libc_stand_in_image();
    check("deterministic", image == winapk::libc_stand_in_image());
    check("ELF64 aarch64 ET_DYN", image.size() > 64 && std::memcmp(image.data(), "\x7f" "ELF", 4) == 0 &&
                                      image[4] == 2 && image[16] == 3 && image[18] == 183);
    bool all_exported = true;
    for (const char* name : kLibcExports) all_exported = winapk::libc_stand_in_symbol(name) != 0 && all_exported;
    check("every hooked function exported", all_exported);
    check("nothing else exported", winapk::libc_stand_in_symbol("malloc") == 0);
    // A hooker moves a function's first instructions into its trampoline: they are a frame set up
    // and torn down, not a branch, which is what an interceptor's hook looks like.
    bool prologue = true;
    for (const char* name : kLibcExports) {
        uint32_t first = 0;
        std::memcpy(&first, image.data() + winapk::libc_stand_in_symbol(name), 4);
        prologue = first == 0xa9bf7bfd && prologue;  // stp x29, x30, [sp, #-16]!
    }
    check("each function starts with stp x29, x30", prologue);

    std::printf("libc stand-in loaded\n");
    winapk::libc_stand_in_load(linker);
    const std::string maps = linker->proc_maps();
    check("in /proc/self/maps", maps.find(" /apex/com.android.runtime/lib64/bionic/libc.so\n") != std::string::npos,
          maps);
    for (const char* path : {winapk::kLibcLibraryPath, winapk::kLibcSystemPath}) {
        std::ifstream in(std::filesystem::path(winapk::android_host_path(path)), std::ios::binary);
        std::vector<uint8_t> file((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
        check(path, file == image, "the file there is the image");
    }
    uint64_t bias = 0;
    for (const auto& v : linker->phdr_views()) {
        if (std::strcmp(v.file, winapk::kLibcLibraryPath) == 0) bias = v.bias;
    }
    check("dl_iterate_phdr lists it", bias != 0);
    if (!bias) return;
    bool forwarded = true;
    std::string unforwarded;
    for (const char* name : kLibcExports) {
        if (libc_stub_target(reinterpret_cast<const uint8_t*>(bias + winapk::libc_stand_in_symbol(name))) == 0) {
            forwarded = false;
            unforwarded += std::string(unforwarded.empty() ? "" : ", ") + name;
        }
    }
    check("every function forwards somewhere", forwarded, unforwarded);
    // dlopen("libc.so") is the shim's libc, as an app's dlopen of libc is the one it links against:
    // its connect is not the stand-in's (Android's namespaces keep the platform copy private).
    std::string error;
    void* libc = linker->open("libc.so", winapk::GuestLinker::kRtldNow, &error);
    const void* via_dlsym = libc ? linker->lookup(libc, "connect", nullptr, &error) : nullptr;
    check("dlsym(dlopen(\"libc.so\"), \"connect\") is not the stand-in's",
          via_dlsym != reinterpret_cast<const void*>(bias + winapk::libc_stand_in_symbol("connect")));
    winapk::GuestLinker::AddrInfo info{};
    const void* connect = reinterpret_cast<const void*>(bias + winapk::libc_stand_in_symbol("connect"));
    check("dladdr names connect", linker->describe(connect, &info) && info.symbol &&
                                      std::strcmp(info.symbol, "connect") == 0 &&
                                      std::strcmp(info.file, winapk::kLibcLibraryPath) == 0);
}

}  // namespace

int main() {
    wchar_t tmp[MAX_PATH + 1];
    GetTempPathW(MAX_PATH, tmp);
    const std::filesystem::path root =
        std::filesystem::path(tmp) / ("winapk-art-test-" + std::to_string(GetCurrentProcessId()));
    std::filesystem::create_directories(root);
    winapk::set_android_root(root.u8string().c_str());

    winapk::LinkerConfig config;
    config.host = [](const char* name) { return winapk::mini_bionic_resolve(name); };
    winapk::GuestLinker linker(config);

    std::printf("image\n");
    const std::vector<uint8_t> image = winapk::art_stand_in_image();
    check("deterministic", image == winapk::art_stand_in_image());
    check("ELF64 x86_64 ET_DYN", image.size() > 64 && std::memcmp(image.data(), "\x7f" "ELF", 4) == 0 &&
                                     image[4] == 2 && image[16] == 3 && image[18] == 62);
    {
        winapk::elf::Ehdr eh;
        std::memcpy(&eh, image.data(), sizeof eh);
        bool dynsym = false;
        winapk::elf::Shdr strs;
        std::memcpy(&strs, image.data() + eh.e_shoff + eh.e_shstrndx * sizeof(winapk::elf::Shdr), sizeof strs);
        for (int i = 0; i < eh.e_shnum; ++i) {
            winapk::elf::Shdr sh;
            std::memcpy(&sh, image.data() + eh.e_shoff + i * sizeof(winapk::elf::Shdr), sizeof sh);
            const char* nm = reinterpret_cast<const char*>(image.data() + strs.sh_offset + sh.sh_name);
            if (std::strcmp(nm, ".dynsym") == 0 && sh.sh_type == 11) dynsym = true;
        }
        check("section headers name .dynsym", dynsym);
    }
    check("LoadClass exported", winapk::art_stand_in_symbol(kLoadClass) != 0);

    std::printf("loaded\n");
    winapk::art_stand_in_load(&linker);
    const std::string maps = linker.proc_maps();
    check("in /proc/self/maps", maps.find(" /apex/com.android.art/lib64/libart.so\n") != std::string::npos, maps);
    {
        std::ifstream in(std::filesystem::path(winapk::android_host_path(winapk::kArtLibraryPath)), std::ios::binary);
        std::vector<uint8_t> file((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
        check("the file at its path is the image", file == image);
    }
    std::string error;
    check("dlopen(\"libart.so\") does not find it",
          linker.open("libart.so", winapk::GuestLinker::kRtldNow | winapk::GuestLinker::kRtldNoLoad, &error) ==
              nullptr);
    check("RTLD_DEFAULT does not find LoadClass", linker.lookup(nullptr, kLoadClass, nullptr, &error) == nullptr);
    void* fn = nullptr;
    for (const auto& v : linker.phdr_views()) {
        if (std::strcmp(v.file, winapk::kArtLibraryPath) == 0) {
            fn = reinterpret_cast<void*>(v.bias + winapk::art_stand_in_symbol(kLoadClass));
        }
    }
    check("dl_iterate_phdr lists it", fn != nullptr);
    if (!fn) return g_failures;
    winapk::GuestLinker::AddrInfo info{};
    check("dladdr names LoadClass", linker.describe(fn, &info) && info.symbol &&
                                        std::strcmp(info.symbol, kLoadClass) == 0 &&
                                        std::strcmp(info.file, winapk::kArtLibraryPath) == 0);

    // A DEX with three class_defs at 0x70 and room after them.
    std::vector<uint8_t> dex(0x400, 0);
    std::memcpy(dex.data(), "dex\n035\0", 8);
    put32(&dex, 0x20, static_cast<uint32_t>(dex.size()));  // file_size
    put32(&dex, 0x60, 3);                                   // class_defs_size
    put32(&dex, 0x64, 0x70);                                // class_defs_off

    std::printf("unhooked\n");
    check("not hooked", !winapk::art_class_loading_hooked());
    check("art_load_class calls nothing", !winapk::art_load_class(dex.data(), dex.size(), 0) && g_seen.calls == 0);

    std::printf("hooked\n");
    // The trampoline: the 13 bytes of whole instructions the hook covers, then jmp back.
    auto* code = static_cast<uint8_t*>(fn);
    auto* tramp = static_cast<uint8_t*>(VirtualAlloc(nullptr, 64, MEM_COMMIT | MEM_RESERVE, PAGE_EXECUTE_READWRITE));
    std::memcpy(tramp, code, 13);
    const uint8_t back[] = {0x48, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xe0};  // movabs rax, imm64; jmp rax
    std::memcpy(tramp + 13, back, sizeof back);
    const uint64_t resume = reinterpret_cast<uint64_t>(code + 13);
    std::memcpy(tramp + 15, &resume, 8);
    g_trampoline = tramp;
    DWORD old;
    VirtualProtect(code, 16, PAGE_EXECUTE_READWRITE, &old);
    std::memcpy(code, back, sizeof back);
    const uint64_t to = reinterpret_cast<uint64_t>(&hook);
    std::memcpy(code + 2, &to, 8);
    VirtualProtect(code, 16, old, &old);
    FlushInstructionCache(GetCurrentProcess(), code, 16);

    check("hooked", winapk::art_class_loading_hooked());
    bool all = true;
    for (uint32_t i : {0u, 1u, 2u}) all = winapk::art_load_class(dex.data(), dex.size(), i) && all;
    check("one call per class", all && g_seen.calls == 3, std::to_string(g_seen.calls));
    check("DexFile::begin_ and size_", g_seen.begin == dex.data() && g_seen.size == dex.size());
    check("each dex::ClassDef in the DEX, in order",
          g_seen.class_defs.size() == 3 && g_seen.class_defs[0] == dex.data() + 0x70 &&
              g_seen.class_defs[1] == dex.data() + 0x90 && g_seen.class_defs[2] == dex.data() + 0xb0);
    check("Handle<Class> names a null reference", g_seen.handle_null);
    check("what the hook wrote stays", dex[0x200] == 0xA0 && dex[0x201] == 0xA1 && dex[0x202] == 0xA2);
    check("no such class: nothing called", !winapk::art_load_class(dex.data(), dex.size(), 3) && g_seen.calls == 3);
    check("not a DEX: nothing called", !winapk::art_load_class(dex.data() + 1, dex.size() - 1, 0) && g_seen.calls == 3);

    libc_stand_in_checks(&linker);

    std::error_code ec;
    std::filesystem::remove_all(root, ec);
    std::printf("%d failure(s)\n", g_failures);
    return g_failures;
}
