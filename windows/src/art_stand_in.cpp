// art_stand_in.cpp -- the libart.so of art_stand_in.h, written as an ELF image.

#include "winapk/art_stand_in.h"

#include <cstdio>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <mutex>

#include "winapk/elf64_defs.h"
#include "winapk/guest_abi.h"
#include "winapk/linker.h"
#include "winapk/long_path.h"
#include "winapk/mini_bionic.h"

namespace winapk {

namespace {

enum class Kind { kFunction, kObject };

struct Export {
    const char* name;
    Kind kind;
};

// What protectors resolve in libart to restore extracted code (ijiami's
// libexec.so tries these, newest first, and hooks the first it finds).
// LoadClass(Thread*, const DexFile&, const dex::ClassDef&, Handle<mirror::Class>)
// is ART's since Android 10; the protector writes the class's code back in a
// handler that runs before the original.
const Export kExports[] = {
    {"_ZN3art11ClassLinker9LoadClassEPNS_6ThreadERKNS_7DexFileERKNS_3dex8ClassDefENS_6HandleINS_6mirror5ClassEEE",
     Kind::kFunction},
};

// A function that does nothing, with the prologue and epilogue a compiler
// gives one that saves registers: every instruction position-independent, so
// an inline hooker can move the first 5 to 14 bytes into its trampoline.
constexpr uint8_t kBody[] = {
    0x55,                    // push rbp
    0x48, 0x89, 0xe5,        // mov rbp, rsp
    0x41, 0x57,              // push r15
    0x41, 0x56,              // push r14
    0x53,                    // push rbx
    0x48, 0x83, 0xec, 0x08,  // sub rsp, 8
    0x48, 0x83, 0xc4, 0x08,  // add rsp, 8
    0x5b,                    // pop rbx
    0x41, 0x5e,              // pop r14
    0x41, 0x5f,              // pop r15
    0x5d,                    // pop rbp
    0xc3,                    // ret
};
constexpr size_t kSlot = 64;     // bytes per function, the rest int3
constexpr size_t kObjSize = 64;  // bytes per data object, zero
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

template <typename T>
void put(std::vector<uint8_t>* out, size_t at, const T& v) {
    if (out->size() < at + sizeof v) out->resize(at + sizeof v);
    std::memcpy(out->data() + at, &v, sizeof v);
}

size_t align(size_t v, size_t a) { return (v + a - 1) & ~(a - 1); }

struct Layout {
    std::vector<uint8_t> image;
    std::vector<uint64_t> values;  // per export, its st_value
};

Layout build() {
    constexpr size_t n = sizeof kExports / sizeof kExports[0];
    Layout out;
    std::vector<uint8_t>& img = out.image;

    // .dynstr: "", the soname, the names.
    std::string dynstr(1, '\0');
    const uint32_t soname = static_cast<uint32_t>(dynstr.size());
    dynstr += "libart.so";
    dynstr += '\0';
    std::vector<uint32_t> name_at;
    for (const Export& e : kExports) {
        name_at.push_back(static_cast<uint32_t>(dynstr.size()));
        dynstr += e.name;
        dynstr += '\0';
    }
    const std::string shstrtab = std::string("\0.hash\0.dynsym\0.dynstr\0.text\0.dynamic\0.data\0.shstrtab\0", 55);
    auto sh_name = [&](const char* s) {
        return static_cast<uint32_t>(shstrtab.find(std::string(s) + '\0'));
    };

    // Read-only part, after the ELF and program headers: .hash, .dynsym, .dynstr.
    constexpr size_t kPhnum = 3;
    const size_t hash_off = align(sizeof(elf::Ehdr) + kPhnum * sizeof(elf::Phdr), 8);
    const uint32_t nbucket = static_cast<uint32_t>(n | 1), nchain = static_cast<uint32_t>(n + 1);
    const size_t hash_size = (2 + nbucket + nchain) * 4;
    const size_t dynsym_off = align(hash_off + hash_size, 8);
    const size_t dynsym_size = (n + 1) * sizeof(elf::Sym);
    const size_t dynstr_off = dynsym_off + dynsym_size;
    const size_t text_off = align(dynstr_off + dynstr.size(), kPage);
    size_t text_size = 0, data_size = 0;
    for (const Export& e : kExports) (e.kind == Kind::kFunction ? text_size : data_size) += 64;
    const size_t rw_off = align(text_off + text_size, kPage);
    const size_t dynamic_off = rw_off;
    constexpr size_t kDynCount = 7;
    const size_t data_off = align(dynamic_off + kDynCount * sizeof(elf::Dyn), 16);
    const size_t rw_end = data_off + data_size;
    const size_t shstr_off = rw_end;
    const size_t shdr_off = align(shstr_off + shstrtab.size(), 8);
    constexpr size_t kShnum = 8;
    img.assign(shdr_off + kShnum * sizeof(elf::Shdr), 0);

    // Symbols and their code or data.
    std::vector<uint32_t> buckets(nbucket, 0), chains(nchain, 0);
    size_t text_at = text_off, data_at = data_off;
    for (size_t i = 0; i < n; ++i) {
        elf::Sym s{};
        s.st_name = name_at[i];
        const bool fn = kExports[i].kind == Kind::kFunction;
        s.st_info = static_cast<uint8_t>((elf::kStbGlobal << 4) | (fn ? elf::kSttFunc : elf::kSttObject));
        s.st_shndx = fn ? 4 : 6;  // .text, .data
        if (fn) {
            s.st_value = text_at;
            s.st_size = sizeof kBody;
            std::memset(img.data() + text_at, 0xcc, kSlot);
            std::memcpy(img.data() + text_at, kBody, sizeof kBody);
            text_at += kSlot;
        } else {
            s.st_value = data_at;
            s.st_size = kObjSize;
            data_at += kObjSize;
        }
        out.values.push_back(s.st_value);
        put(&img, dynsym_off + (i + 1) * sizeof(elf::Sym), s);
        const uint32_t b = elf_hash(kExports[i].name) % nbucket;
        chains[i + 1] = buckets[b];
        buckets[b] = static_cast<uint32_t>(i + 1);
    }
    put(&img, hash_off, nbucket);
    put(&img, hash_off + 4, nchain);
    for (uint32_t i = 0; i < nbucket; ++i) put(&img, hash_off + 8 + i * 4, buckets[i]);
    for (uint32_t i = 0; i < nchain; ++i) put(&img, hash_off + 8 + (nbucket + i) * 4, chains[i]);
    std::memcpy(img.data() + dynstr_off, dynstr.data(), dynstr.size());
    std::memcpy(img.data() + shstr_off, shstrtab.data(), shstrtab.size());

    const elf::Dyn dyn[kDynCount] = {
        {elf::kDtSoname, {soname}},
        {elf::kDtHash, {hash_off}},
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
    eh.e_machine = elf::kEmX86_64;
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
        shdr(".hash", 5 /* SHT_HASH */, 2, hash_off, hash_size, 2, 0, 8, 4),
        shdr(".dynsym", 11 /* SHT_DYNSYM */, 2, dynsym_off, dynsym_size, 3, 1, 8, sizeof(elf::Sym)),
        shdr(".dynstr", 3 /* SHT_STRTAB */, 2, dynstr_off, dynstr.size(), 0, 0, 1, 0),
        shdr(".text", 1 /* SHT_PROGBITS */, 2 | 4 /* SHF_EXECINSTR */, text_off, text_size, 0, 0, 16, 0),
        shdr(".dynamic", 6 /* SHT_DYNAMIC */, 2 | 1 /* SHF_WRITE */, dynamic_off, kDynCount * sizeof(elf::Dyn), 3,
             0, 8, sizeof(elf::Dyn)),
        shdr(".data", 1, 2 | 1, data_off, data_size, 0, 0, 16, 0),
        shdr(".shstrtab", 3, 0, shstr_off, shstrtab.size(), 0, 0, 1, 0),
    };
    for (size_t i = 0; i < kShnum; ++i) put(&img, shdr_off + i * sizeof(elf::Shdr), sh[i]);
    return out;
}

const Layout& layout() {
    static const Layout l = build();
    return l;
}

}  // namespace

std::vector<uint8_t> art_stand_in_image() { return layout().image; }

uint64_t art_stand_in_symbol(const char* name) {
    for (size_t i = 0; i < sizeof kExports / sizeof kExports[0]; ++i) {
        if (std::strcmp(kExports[i].name, name) == 0) return layout().values[i];
    }
    return 0;
}

bool art_stand_in_patched(const void* code, const char* name) {
    return art_stand_in_symbol(name) != 0 && std::memcmp(code, kBody, 13) != 0;
}

namespace {

constexpr const char* kLoadClass =
    "_ZN3art11ClassLinker9LoadClassEPNS_6ThreadERKNS_7DexFileERKNS_3dex8ClassDefENS_6HandleINS_6mirror5ClassEEE";

std::mutex g_load_lock;
bool g_load_tried = false;
void* g_load_class = nullptr;  // the stand-in's LoadClass, once loaded

uint32_t le32(const uint8_t* p) {
    return p[0] | p[1] << 8 | p[2] << 16 | static_cast<uint32_t>(p[3]) << 24;
}

}  // namespace

bool art_stand_in_wanted(const GuestLinker& linker) {
    for (const char* name : {"libexec.so", "libexecmain.so"}) {  // ijiami
        if (linker.has_library(name, elf::kEmX86_64)) return true;
    }
    return false;
}

void art_stand_in_load(GuestLinker* linker) {
    std::lock_guard<std::mutex> hold(g_load_lock);
    if (g_load_tried || !linker) return;
    g_load_tried = true;
    const std::vector<uint8_t> image = art_stand_in_image();
    const std::filesystem::path host(android_host_path(kArtLibraryPath));
    const std::filesystem::path file(long_path(host.wstring()));
    std::error_code ec;
    std::filesystem::create_directories(file.parent_path(), ec);
    // Rewritten only when it differs, so a second process of the app maps the same file.
    bool same = false;
    {
        std::ifstream in(file, std::ios::binary);
        std::vector<uint8_t> have((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
        same = have == image;
    }
    if (!same) {
        const std::filesystem::path tmp = file.wstring() + L".tmp";
        {
            std::ofstream out(tmp, std::ios::binary | std::ios::trunc);
            out.write(reinterpret_cast<const char*>(image.data()), static_cast<std::streamsize>(image.size()));
        }
        std::filesystem::rename(tmp, file, ec);
    }
    std::string error;
    GuestLibrary* lib = linker->open_platform(kArtLibraryPath, host, &error);
    if (!lib) {
        std::fprintf(stderr, "[win.apk] libart stand-in: %s\n", error.c_str());
        return;
    }
    g_load_class = linker->lookup(lib, kLoadClass, nullptr, &error);
}

bool art_class_loading_hooked() {
    std::lock_guard<std::mutex> hold(g_load_lock);
    const bool hooked = g_load_class && art_stand_in_patched(g_load_class, kLoadClass);
    static bool told = false;
    if (hooked && !told) {
        told = true;
        const auto* p = static_cast<const uint8_t*>(g_load_class);
        char bytes[3 * 16 + 1] = {};
        for (int i = 0; i < 16; ++i) std::snprintf(bytes + 3 * i, 4, "%02x ", p[i]);
        std::fprintf(stderr, "[win.apk] libart stand-in: the app hooked ClassLinker::LoadClass (its first bytes now %s)\n",
                     bytes);
    }
    return hooked;
}

bool art_load_class(uint8_t* begin, size_t size, uint32_t class_def_index) {
    void* fn;
    {
        std::lock_guard<std::mutex> hold(g_load_lock);
        fn = g_load_class;
    }
    if (!fn || !art_stand_in_patched(fn, kLoadClass) || !begin || size < 0x70) return false;
    if (std::memcmp(begin, "dex\n", 4) != 0) return false;
    const uint32_t file_size = le32(begin + 0x20);
    const uint32_t class_defs_size = le32(begin + 0x60), class_defs_off = le32(begin + 0x60 + 4);
    if (file_size > size || class_defs_off > size || class_defs_size > (size - class_defs_off) / 32 ||
        class_def_index >= class_defs_size) {
        return false;
    }
    // ART's objects as far as a hook reads them. art::DexFile (libdexfile/dex/dex_file.h,
    // Android 10 to 16, LP64): its vtable, then begin_, size_, the data section (data_begin_ and
    // data_size_; data_ since Android 14, the same two words), location_ (a libc++ std::string;
    // empty: in-memory), location_checksum_, header_ and the pointers to the id tables and the
    // class_defs the header gives. The same for a standard DEX, whose data is the whole file.
    // The class linker, the thread and the class are opaque here: zeroed blocks, a Handle naming
    // a null reference.
    alignas(16) static thread_local uint64_t vtable[32];
    alignas(16) static thread_local uint64_t linker_obj[128];
    alignas(16) static thread_local uint64_t thread_obj[512];
    alignas(16) static thread_local uint64_t dex_file[32];
    alignas(16) static thread_local uint32_t class_ref[2];
    std::memset(dex_file, 0, sizeof dex_file);
    const auto at = [begin](uint32_t header_offset) {
        const uint32_t off = le32(begin + header_offset);
        return off ? reinterpret_cast<uint64_t>(begin + off) : 0;
    };
    dex_file[0] = reinterpret_cast<uint64_t>(vtable);
    dex_file[1] = reinterpret_cast<uint64_t>(begin);  // begin_
    dex_file[2] = file_size;                          // size_
    dex_file[3] = reinterpret_cast<uint64_t>(begin);  // data_begin_
    dex_file[4] = file_size;                          // data_size_
    // [5..7] location_, [8] location_checksum_
    std::memcpy(&dex_file[8], begin + 8, 4);          // the header's checksum
    dex_file[9] = reinterpret_cast<uint64_t>(begin);  // header_
    dex_file[10] = at(0x3c);                          // string_ids_
    dex_file[11] = at(0x44);                          // type_ids_
    dex_file[12] = at(0x54);                          // field_ids_
    dex_file[13] = at(0x5c);                          // method_ids_
    dex_file[14] = at(0x4c);                          // proto_ids_
    dex_file[15] = at(0x64);                          // class_defs_
    class_ref[0] = class_ref[1] = 0;
    using LoadClass = void(WINAPK_GUEST_ABI*)(void* linker, void* self, const void* dex_file, const void* class_def,
                                              void* klass);
    reinterpret_cast<LoadClass>(fn)(linker_obj, thread_obj, dex_file, begin + class_defs_off + class_def_index * 32u,
                                    class_ref);
    return true;
}

}  // namespace winapk
