// libc_stand_in.cpp -- the libc.so of libc_stand_in.h, written as an arm64 ELF image.

#include "winapk/libc_stand_in.h"

#include <cstdio>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <mutex>
#include <string>

#include <windows.h>

#include "winapk/arm64_guest.h"
#include "winapk/elf64_defs.h"
#include "winapk/linker.h"
#include "winapk/long_path.h"
#include "winapk/mini_bionic.h"

namespace winapk {

namespace {

// What Appdome's libloader.so hooks in libc (Clalit 10.32).
const char* const kExports[] = {
    "connect",
    "getaddrinfo",
    "gethostbyname",
    "gethostbyname2",
    "android_getaddrinfofornet",
    "android_gethostbynamefornet",
    "sigaction",
};
constexpr size_t kCount = sizeof kExports / sizeof kExports[0];

// One function: a frame set up and torn down, then a jump through its slot in
// a pointer table in the writable segment, as a call through the GOT is:
//   stp x29, x30, [sp, #-16]!; mov x29, sp; ldp x29, x30, [sp], #16; nop
//   adrp x16, table; ldr x16, [x16, #slot]; br x16; nop
// The first 16 bytes, which an inline hooker reads and moves into its
// trampoline, are ordinary position-independent code, and the code is the
// file's bytes: Appdome's anti-Frida checks took a jump at a function's start
// (what Frida's interceptor writes) or code that differs from the file for a
// hook ("FridaDetected") and closed the app. The table is filled at load.
constexpr uint32_t kPrologue[] = {
    0xa9bf7bfd,  // stp x29, x30, [sp, #-16]!
    0x910003fd,  // mov x29, sp
    0xa8c17bfd,  // ldp x29, x30, [sp], #16
    0xd503201f,  // nop
};
constexpr uint32_t kBrX16 = 0xd61f0200;
constexpr uint32_t kNop = 0xd503201f;
constexpr size_t kSlot = 32;

// adrp x16, page(target) at `pc`.
uint32_t adrp_x16(uint64_t pc, uint64_t target) {
    const int64_t pages = static_cast<int64_t>(target >> 12) - static_cast<int64_t>(pc >> 12);
    const uint32_t imm = static_cast<uint32_t>(pages) & 0x1fffff;
    return 0x90000000u | ((imm & 3) << 29) | ((imm >> 2) << 5) | 16;
}
// ldr x16, [x16, #off] (off a multiple of 8, below 32 KiB).
uint32_t ldr_x16_x16(uint64_t off) { return 0xf9400000u | (static_cast<uint32_t>(off / 8) << 10) | (16 << 5) | 16; }
constexpr uint64_t kPage = 0x1000;

uint32_t elf_hash(const char* name) {
    uint32_t h = 0;
    for (const unsigned char* p = reinterpret_cast<const unsigned char*>(name); *p; ++p) {
        h = (h << 4) + *p;
        const uint32_t g = h & 0xf0000000u;
        if (g) h ^= g >> 24;
        h &= ~g;
    }
    return h;
}

uint32_t gnu_hash(const char* name) {
    uint32_t h = 5381;
    for (const unsigned char* p = reinterpret_cast<const unsigned char*>(name); *p; ++p) h = h * 33 + *p;
    return h;
}

template <typename T>
void put(std::vector<uint8_t>* out, size_t at, const T& v) {
    if (out->size() < at + sizeof v) out->resize(at + sizeof v);
    std::memcpy(out->data() + at, &v, sizeof v);
}

size_t align(size_t v, size_t a) { return (v + a - 1) & ~(a - 1); }

struct Layout {
    std::vector<uint8_t> image;
    uint64_t values[kCount];  // per export, its st_value
    uint64_t table_off = 0;   // the pointer table the stubs jump through
};

Layout build() {
    Layout out{};
    std::vector<uint8_t>& img = out.image;

    std::string dynstr(1, '\0');
    const uint32_t soname = static_cast<uint32_t>(dynstr.size());
    dynstr += "libc.so";
    dynstr += '\0';
    uint32_t name_at[kCount];
    for (size_t i = 0; i < kCount; ++i) {
        name_at[i] = static_cast<uint32_t>(dynstr.size());
        dynstr += kExports[i];
        dynstr += '\0';
    }
    const std::string shstrtab =
        std::string("\0.hash\0.gnu.hash\0.dynsym\0.dynstr\0.text\0.dynamic\0.shstrtab\0", 59);
    auto sh_name = [&](const char* s) { return static_cast<uint32_t>(shstrtab.find(std::string(s) + '\0')); };

    // Read-only and executable: the headers, .hash, .gnu.hash, .dynsym, .dynstr, .text.
    constexpr size_t kPhnum = 3;
    const size_t hash_off = align(sizeof(elf::Ehdr) + kPhnum * sizeof(elf::Phdr), 8);
    const uint32_t nbucket = static_cast<uint32_t>(kCount | 1), nchain = static_cast<uint32_t>(kCount + 1);
    const size_t hash_size = (2 + nbucket + nchain) * 4;
    // .gnu.hash: one bucket, one bloom word; every symbol after the null one is in the bucket.
    const size_t gnu_off = align(hash_off + hash_size, 8);
    const size_t gnu_size = 16 + 8 + 4 + kCount * 4;
    const size_t dynsym_off = align(gnu_off + gnu_size, 8);
    const size_t dynsym_size = (kCount + 1) * sizeof(elf::Sym);
    const size_t dynstr_off = dynsym_off + dynsym_size;
    const size_t text_off = align(dynstr_off + dynstr.size(), 16);
    const size_t text_size = kCount * kSlot;
    const size_t rw_off = align(text_off + text_size, kPage);
    constexpr size_t kDynCount = 8;
    const size_t dynamic_off = rw_off;
    const size_t table_off = align(dynamic_off + kDynCount * sizeof(elf::Dyn), 8);  // one pointer per export
    out.table_off = table_off;
    const size_t rw_end = table_off + kCount * 8;
    const size_t shstr_off = rw_end;
    const size_t shdr_off = align(shstr_off + shstrtab.size(), 8);
    constexpr size_t kShnum = 8;
    img.assign(shdr_off + kShnum * sizeof(elf::Shdr), 0);

    std::vector<uint32_t> buckets(nbucket, 0), chains(nchain, 0);
    uint64_t bloom = 0;
    for (size_t i = 0; i < kCount; ++i) {
        elf::Sym s{};
        s.st_name = name_at[i];
        s.st_info = static_cast<uint8_t>((elf::kStbGlobal << 4) | elf::kSttFunc);
        s.st_shndx = 5;  // .text
        s.st_value = text_off + i * kSlot;
        s.st_size = kSlot;
        out.values[i] = s.st_value;
        put(&img, dynsym_off + (i + 1) * sizeof(elf::Sym), s);
        for (size_t k = 0; k < 4; ++k) put(&img, s.st_value + 4 * k, kPrologue[k]);
        const uint64_t slot = table_off + i * 8;
        put(&img, s.st_value + 16, adrp_x16(s.st_value + 16, slot));
        put(&img, s.st_value + 20, ldr_x16_x16(slot & 0xfff));
        put(&img, s.st_value + 24, kBrX16);
        put(&img, s.st_value + 28, kNop);
        const uint32_t b = elf_hash(kExports[i]) % nbucket;
        chains[i + 1] = buckets[b];
        buckets[b] = static_cast<uint32_t>(i + 1);
        const uint32_t h = gnu_hash(kExports[i]);
        bloom |= uint64_t{1} << (h % 64);
        bloom |= uint64_t{1} << ((h >> 6) % 64);
        // The chain: each symbol's hash with the low bit cleared, set on the last.
        put(&img, gnu_off + 16 + 8 + 4 + i * 4, (h & ~1u) | (i + 1 == kCount ? 1u : 0u));
    }
    put(&img, hash_off, nbucket);
    put(&img, hash_off + 4, nchain);
    for (uint32_t i = 0; i < nbucket; ++i) put(&img, hash_off + 8 + i * 4, buckets[i]);
    for (uint32_t i = 0; i < nchain; ++i) put(&img, hash_off + 8 + (nbucket + i) * 4, chains[i]);
    put(&img, gnu_off, uint32_t{1});       // nbuckets
    put(&img, gnu_off + 4, uint32_t{1});   // symoffset: the null symbol is not hashed
    put(&img, gnu_off + 8, uint32_t{1});   // bloom_size
    put(&img, gnu_off + 12, uint32_t{6});  // bloom_shift
    put(&img, gnu_off + 16, bloom);
    put(&img, gnu_off + 24, uint32_t{1});  // bucket 0 starts at symbol 1
    std::memcpy(img.data() + dynstr_off, dynstr.data(), dynstr.size());
    std::memcpy(img.data() + shstr_off, shstrtab.data(), shstrtab.size());

    const elf::Dyn dyn[kDynCount] = {
        {elf::kDtSoname, {soname}},
        {elf::kDtHash, {hash_off}},
        {elf::kDtGnuHash, {gnu_off}},
        {elf::kDtSymTab, {dynsym_off}},
        {elf::kDtStrTab, {dynstr_off}},
        {elf::kDtStrSz, {dynstr.size()}},
        {11 /* DT_SYMENT */, {sizeof(elf::Sym)}},
        {elf::kDtNull, {0}},
    };
    for (size_t i = 0; i < kDynCount; ++i) put(&img, dynamic_off + i * sizeof(elf::Dyn), dyn[i]);

    elf::Ehdr eh{};
    const uint8_t ident[] = {elf::kMag0, elf::kMag1, elf::kMag2, elf::kMag3, elf::kClass64, elf::kData2Lsb, 1};
    std::memcpy(eh.e_ident, ident, sizeof ident);
    eh.e_type = elf::kEtDyn;
    eh.e_machine = elf::kEmAarch64;
    eh.e_version = 1;
    eh.e_phoff = sizeof(elf::Ehdr);
    eh.e_shoff = shdr_off;
    eh.e_ehsize = sizeof(elf::Ehdr);
    eh.e_phentsize = sizeof(elf::Phdr);
    eh.e_phnum = kPhnum;
    eh.e_shentsize = sizeof(elf::Shdr);
    eh.e_shnum = kShnum;
    eh.e_shstrndx = 7;
    put(&img, 0, eh);

    auto phdr = [](uint32_t type, uint32_t flags, uint64_t off, uint64_t size, uint64_t align_to) {
        elf::Phdr p{};
        p.p_type = type;
        p.p_flags = flags;
        p.p_offset = p.p_vaddr = p.p_paddr = off;
        p.p_filesz = p.p_memsz = size;
        p.p_align = align_to;
        return p;
    };
    put(&img, sizeof(elf::Ehdr), phdr(elf::kPtLoad, elf::kPfR | elf::kPfX, 0, text_off + text_size, kPage));
    put(&img, sizeof(elf::Ehdr) + sizeof(elf::Phdr),
        phdr(elf::kPtLoad, elf::kPfR | elf::kPfW, rw_off, rw_end - rw_off, kPage));
    put(&img, sizeof(elf::Ehdr) + 2 * sizeof(elf::Phdr),
        phdr(elf::kPtDynamic, elf::kPfR | elf::kPfW, dynamic_off, kDynCount * sizeof(elf::Dyn), 8));

    // Section headers, for readers that find .dynsym through them.
    auto shdr = [&](const char* nm, uint32_t type, uint64_t flags, uint64_t off, uint64_t size, uint32_t link,
                    uint32_t info, uint64_t align_to, uint64_t entsize) {
        elf::Shdr s{};
        s.sh_name = sh_name(nm);
        s.sh_type = type;
        s.sh_flags = flags;
        s.sh_addr = (flags & 2 /* SHF_ALLOC */) ? off : 0;
        s.sh_offset = off;
        s.sh_size = size;
        s.sh_link = link;
        s.sh_info = info;
        s.sh_addralign = align_to;
        s.sh_entsize = entsize;
        return s;
    };
    const elf::Shdr sh[kShnum] = {
        {},
        shdr(".hash", 5 /* SHT_HASH */, 2, hash_off, hash_size, 4, 0, 8, 4),
        shdr(".gnu.hash", 0x6ffffff6 /* SHT_GNU_HASH */, 2, gnu_off, gnu_size, 4, 0, 8, 0),
        shdr(".dynstr", 3 /* SHT_STRTAB */, 2, dynstr_off, dynstr.size(), 0, 0, 1, 0),
        shdr(".dynsym", 11 /* SHT_DYNSYM */, 2, dynsym_off, dynsym_size, 3, 1, 8, sizeof(elf::Sym)),
        shdr(".text", 1 /* SHT_PROGBITS */, 2 | 4 /* SHF_EXECINSTR */, text_off, text_size, 0, 0, 16, 0),
        shdr(".dynamic", 6 /* SHT_DYNAMIC */, 2 | 1 /* SHF_WRITE */, dynamic_off, kDynCount * sizeof(elf::Dyn), 3,
             0, 8, sizeof(elf::Dyn)),
        shdr(".shstrtab", 3, 0, shstr_off, shstrtab.size(), 0, 0, 1, 0),
    };
    for (size_t i = 0; i < kShnum; ++i) put(&img, shdr_off + i * sizeof(elf::Shdr), sh[i]);
    return out;
}

const Layout& layout() {
    static const Layout l = build();
    return l;
}

std::mutex g_load_lock;
bool g_load_tried = false;

}  // namespace

std::vector<uint8_t> libc_stand_in_image() { return layout().image; }

uint64_t libc_stand_in_symbol(const char* name) {
    for (size_t i = 0; i < kCount; ++i) {
        if (std::strcmp(kExports[i], name) == 0) return layout().values[i];
    }
    return 0;
}

bool libc_stand_in_wanted(const GuestLinker& linker) {
    return linker.has_library("libloader.so", elf::kEmAarch64);  // Appdome
}

// Writes `image` at the Android path `android` unless the file there already holds it (a second
// process of the app maps the same file).
static void write_image(const char* android, const std::vector<uint8_t>& image) {
    const std::filesystem::path file(long_path(android_host_path(android)));
    std::error_code ec;
    std::filesystem::create_directories(file.parent_path(), ec);
    {
        std::ifstream in(file, std::ios::binary);
        std::vector<uint8_t> have((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
        if (have == image) return;
    }
    const std::filesystem::path tmp = file.wstring() + L".tmp";
    {
        std::ofstream out(tmp, std::ios::binary | std::ios::trunc);
        out.write(reinterpret_cast<const char*>(image.data()), static_cast<std::streamsize>(image.size()));
    }
    std::filesystem::rename(tmp, file, ec);
}

void libc_stand_in_remove_files() {
    static std::once_flag once;
    std::call_once(once, [] {
        const std::vector<uint8_t> image = libc_stand_in_image();
        for (const char* android : {kLibcLibraryPath, kLibcSystemPath}) {
            const std::filesystem::path file(long_path(android_host_path(android)));
            std::vector<uint8_t> have;
            {
                std::ifstream in(file, std::ios::binary);
                if (!in) continue;
                have.assign(std::istreambuf_iterator<char>(in), std::istreambuf_iterator<char>());
            }
            std::error_code ec;
            if (have == image) std::filesystem::remove(file, ec);  // in use by a running app: stays, no harm
        }
    });
}

void libc_stand_in_load(GuestLinker* linker) {
    std::lock_guard<std::mutex> hold(g_load_lock);
    if (g_load_tried || !linker) return;
    g_load_tried = true;
    const std::vector<uint8_t> image = libc_stand_in_image();
    write_image(kLibcLibraryPath, image);
    // Android 10+ has /system/lib64/libc.so as a link to the runtime APEX's; a reader of the file
    // finds the same bytes there.
    write_image(kLibcSystemPath, image);
    std::string error;
    GuestLibrary* lib = linker->open_platform(kLibcLibraryPath, std::filesystem::path(android_host_path(kLibcLibraryPath)),
                                              &error);
    if (!lib) {
        std::fprintf(stderr, "[win.apk] libc stand-in: %s\n", error.c_str());
        return;
    }
    // Each stub's table slot: what an arm64 import of the name binds to (ElfImage's order).
    for (size_t i = 0; i < kCount; ++i) {
        const char* name = kExports[i];
        auto* stub = static_cast<uint8_t*>(linker->lookup(lib, name, nullptr, &error));
        if (!stub) continue;
        void* target = arm64::guest_intrinsic(name);
        if (!target) target = arm64::abi_override(name);
        if (!target) target = linker->resolve_host(name);
        if (!target) {
            std::fprintf(stderr, "[win.apk] libc stand-in: no %s to forward to\n", name);
            continue;
        }
        uint8_t* const base = stub - layout().values[i];
        const uint64_t at = reinterpret_cast<uint64_t>(target);
        std::memcpy(base + layout().table_off + i * 8, &at, sizeof at);
    }
}

}  // namespace winapk
