// linker.cpp -- see linker.h.

#include "winapk/linker.h"

#include "winapk/arm64_guest.h"
#include "winapk/elf_tls.h"
#include "winapk/guest_abi.h"
#include "winapk/long_path.h"
#include "winapk/mini_bionic.h"
#include "winapk/process_image.h"

#include "bionic/bionic_internal.h"

#include <algorithm>
#include <array>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <intrin.h>
#include <mutex>
#include <unordered_set>

#include <windows.h>
#include <bcrypt.h>
// windows.h defines these; the library search below names a variable `near`.
#undef near
#undef far

#include <windows.h>

namespace winapk {

struct GuestLibrary {
    std::unique_ptr<ElfImage> image;  // null for the system and main handles
    std::string name;                 // soname, else the file name
    std::string file;                 // UTF-8 path, for matching, dir resolution and error messages
    // The path a device shows for this library -- in /proc/self/maps, dladdr, dl_iterate_phdr and
    // r_debug's r_map. For an app's own library it is the Android path, not the Windows file it was
    // loaded from (`file`), which no device's procfs or linker names and which a path-checking
    // protector reads as proof of a redirected or virtualized environment. For a platform library it
    // equals `file` (already an Android path).
    std::string report_path;
    std::filesystem::path path;
    std::vector<GuestLibrary*> needed;  // direct DT_NEEDED, in order
    bool global = false;
    bool nodelete = false;      // RTLD_NODELETE: sticks, as in bionic
    int ref_count = 0;          // dlopen handles out, plus thread_local destructors pending
    bool init_started = false;  // guards constructor recursion on cycles
    bool platform = false;      // open_platform: not the app's, not found by name
    LinkMap debug_map{};        // its entry in r_debug.r_map (process_image.h)
};

namespace {

GuestLinker* g_process_linker = nullptr;

void debug_map_add(GuestLibrary* lib);
void debug_map_remove(GuestLibrary* lib);

// The libraries an app can link against without shipping them: the NDK's
// stable APIs plus the rest of /system/etc/public.libraries.txt. Same list as
// upstream's is_system_lib (runtime/translator/src/bionic_shim_arm32_link.cpp).
bool is_system_library(const std::string& file_name) {
    static const std::unordered_set<std::string> k = {
        "libc.so", "libm.so", "libdl.so", "liblog.so", "libz.so",
        "libandroid.so", "libEGL.so", "libGLESv1_CM.so", "libGLESv2.so",
        "libGLESv3.so", "libOpenSLES.so", "libOpenMAXAL.so", "libmediandk.so",
        "libjnigraphics.so", "libvulkan.so", "libaaudio.so", "libamidi.so",
        "libnativewindow.so", "libstdc++.so", "libcamera2ndk.so",
        "libneuralnetworks.so", "libsync.so", "libbinder_ndk.so", "libicu.so",
    };
    return k.count(file_name) != 0;
}

bool has_separator(const std::string& name) {
    return name.find('/') != std::string::npos || name.find('\\') != std::string::npos;
}

std::string file_name_of(const std::string& name) {
    const size_t slash = name.find_last_of("/\\");
    return slash == std::string::npos ? name : name.substr(slash + 1);
}

// Paths from guest code are UTF-8. A plain std::string would be read in the
// ANSI code page on Windows.
std::filesystem::path utf8_path(const std::string& s) { return std::filesystem::u8path(s); }

// A library's path as an app gives it to dlopen or System.load: a host path, or
// one of Android's own ("/data/user/0/<package>/files/libx.so" for a library the
// app unpacked, "/data/app/.../lib/x86_64/libx.so" for what findLibrary answers),
// which names a host file as it does for open() (bionic/paths.cpp).
std::filesystem::path guest_path(const std::string& s) { return std::filesystem::path(android_host_path(s.c_str())); }

std::string machine_name(uint16_t machine) {
    switch (machine) {
        case elf::kEmX86_64: return "EM_X86_64 (62)";
        case elf::kEmAarch64: return "EM_AARCH64 (183)";
        default: return "e_machine " + std::to_string(machine);
    }
}

// Whether `p` names a file, by its long-path form: an app's library directory passes MAX_PATH
// with a long user name or package, and without Windows' long-path policy a plain lookup of
// anything in it says "no such file" (long_path.h). The path the linker keeps (dladdr's name,
// dl_iterate_phdr's, the messages) stays the plain one; ElfImage::map opens it the same way.
bool is_file(const std::filesystem::path& p) {
    const DWORD attrs = GetFileAttributesW(long_path(p.wstring()).c_str());
    return attrs != INVALID_FILE_ATTRIBUTES && !(attrs & FILE_ATTRIBUTE_DIRECTORY);
}

std::string normalized(const std::filesystem::path& p) {
    std::error_code ec;
    std::filesystem::path c = std::filesystem::weakly_canonical(std::filesystem::path(long_path(p.wstring())), ec);
    return std::filesystem::path(plain_path((ec ? p : c).wstring())).lexically_normal().u8string();
}

// The size of the file at `p`, or -1.
int64_t file_size_of(const std::filesystem::path& p) {
    WIN32_FILE_ATTRIBUTE_DATA a;
    if (!GetFileAttributesExW(long_path(p.wstring()).c_str(), GetFileExInfoStandard, &a)) return -1;
    return static_cast<int64_t>(static_cast<uint64_t>(a.nFileSizeHigh) << 32 | a.nFileSizeLow);
}

uint32_t le16(const uint8_t* p) { return p[0] | p[1] << 8; }
uint32_t le32(const uint8_t* p) { return le16(p) | static_cast<uint32_t>(le16(p + 2)) << 16; }

// The name of the zip entry stored uncompressed whose data starts `offset`
// bytes into `file` (an APK's "lib/<abi>/libx.so", which a library loader
// hands to android_dlopen_ext as the APK's descriptor and that offset), or
// "" when there is none: `file` is not a zip, or the offset is not an entry's.
std::string stored_zip_entry_at(const std::filesystem::path& file, uint64_t offset) {
    std::ifstream f(std::filesystem::path(long_path(file.wstring())), std::ios::binary | std::ios::ate);
    if (!f) return {};
    const uint64_t size = static_cast<uint64_t>(f.tellg());
    // The end of central directory record: 22 bytes and a comment of up to 64 KiB.
    const uint64_t tail_size = std::min<uint64_t>(size, 22 + 0xffff);
    std::vector<uint8_t> tail(static_cast<size_t>(tail_size));
    f.seekg(static_cast<std::streamoff>(size - tail_size));
    if (tail.size() < 22 || !f.read(reinterpret_cast<char*>(tail.data()), static_cast<std::streamsize>(tail.size()))) {
        return {};
    }
    size_t eocd = tail.size() - 22;
    while (le32(&tail[eocd]) != 0x06054b50) {
        if (eocd == 0) return {};
        --eocd;
    }
    const uint64_t cd_size = le32(&tail[eocd + 12]), cd_offset = le32(&tail[eocd + 16]);
    if (cd_offset > size || cd_size > size - cd_offset) return {};
    std::vector<uint8_t> cd(static_cast<size_t>(cd_size));
    f.seekg(static_cast<std::streamoff>(cd_offset));
    if (!f.read(reinterpret_cast<char*>(cd.data()), static_cast<std::streamsize>(cd.size()))) return {};
    for (size_t at = 0; at + 46 <= cd.size() && le32(&cd[at]) == 0x02014b50;) {
        const uint32_t method = le16(&cd[at + 10]), name_len = le16(&cd[at + 28]);
        const size_t next = at + 46 + name_len + le16(&cd[at + 30]) + le16(&cd[at + 32]);
        if (next > cd.size()) break;
        const uint64_t local = le32(&cd[at + 42]);
        uint8_t lh[30];
        if (method == 0 && local + sizeof(lh) <= size && f.seekg(static_cast<std::streamoff>(local)) &&
            f.read(reinterpret_cast<char*>(lh), sizeof(lh)) && le32(lh) == 0x04034b50 &&
            local + sizeof(lh) + le16(lh + 26) + le16(lh + 28) == offset) {
            return std::string(reinterpret_cast<const char*>(&cd[at + 46]), name_len);
        }
        at = next;
    }
    return {};
}

// ANDROID_DLEXT_WRITE_RELRO: the library's GNU RELRO pages, relocated, written
// to `fd` from its current position, as bionic's phdr_table_serialize_gnu_relro
// writes them (each PT_GNU_RELRO segment from its first page to the end of
// its last). Bionic then maps the file over those pages; here they stay the
// library's own, which hold the same bytes.
bool write_relro(const ElfImage& image, int fd, std::string* error) {
    constexpr uintptr_t kPage = 4096;
    for (const elf::Phdr& ph : image.phdrs()) {
        if (ph.p_type != elf::kPtGnuRelro) continue;
        const uintptr_t start = (image.load_bias() + ph.p_vaddr) & ~(kPage - 1);
        const uintptr_t end = (image.load_bias() + ph.p_vaddr + ph.p_memsz + kPage - 1) & ~(kPage - 1);
        const auto* p = reinterpret_cast<const uint8_t*>(start);
        for (size_t left = end - start; left > 0;) {
            const int64_t n = bionic::fd_write(fd, p, left);
            if (n <= 0) {
                *error = bionic::errno_text(*bionic::guest_errno());
                return false;
            }
            p += n;
            left -= static_cast<size_t>(n);
        }
    }
    return true;
}

}  // namespace

GuestLinker::GuestLinker(LinkerConfig config)
    : config_(std::move(config)), system_(new GuestLibrary()), main_(new GuestLibrary()) {
    system_->name = "<system>";
    main_->name = "<main>";
    g_process_linker = this;
    guest_signals_install();
    tls_set_dso_hooks(&on_thread_dtor_added, &on_thread_dtor_removed);
}

GuestLinker::~GuestLinker() {
    std::lock_guard<std::recursive_mutex> hold(lock_);
    tls_set_dso_hooks(nullptr, nullptr);
    for (auto it = init_order_.rbegin(); it != init_order_.rend(); ++it) (*it)->image.reset();
    for (const auto& l : libs_) debug_map_remove(l.get());
    libs_.clear();
    if (g_process_linker == this) g_process_linker = nullptr;
}

void GuestLinker::add_unload_hook(UnloadHook hook, void* context) {
    std::lock_guard<std::recursive_mutex> hold(lock_);
    unload_hooks_.push_back({hook, context});
}

GuestLinker* GuestLinker::process() { return g_process_linker; }

const ElfImage* GuestLinker::image_of(const GuestLibrary* lib) { return lib ? lib->image.get() : nullptr; }

GuestLibrary* GuestLinker::find_loaded(const std::string& name, uint16_t machine) const {
    const auto fits = [machine](const GuestLibrary& l) {
        return machine == 0 || (l.image && l.image->machine() == machine);
    };
    if (has_separator(name)) {
        const std::string want = normalized(guest_path(name));
        for (const auto& l : libs_) {
            if (normalized(l->path) == want && fits(*l)) return l.get();
        }
        return nullptr;
    }
    for (const auto& l : libs_) {
        if (!l->platform && (l->name == name || file_name_of(l->file) == name) && fits(*l)) return l.get();
    }
    return nullptr;
}

GuestLibrary* GuestLinker::open_platform(const std::string& android_path, const std::filesystem::path& host_file,
                                         std::string* error) {
    std::lock_guard<std::recursive_mutex> hold(lock_);
    for (const auto& l : libs_) {
        if (l->platform && l->file == android_path) return l.get();
    }
    std::string why;
    std::unique_ptr<ElfImage> img = ElfImage::map(host_file, &why, config_.load);
    if (!img) {
        *error = "cannot load \"" + android_path + "\": " + why;
        return nullptr;
    }
    SymbolResolver scope = [&](const char* sym) -> void* { return resolve_host(sym); };
    TlsSymbolResolver no_tls = [](const char*, size_t*, uint64_t*) { return false; };
    if (!img->link(scope, &why, no_tls)) {
        *error = "cannot link \"" + android_path + "\": " + why;
        return nullptr;
    }
    auto lib = std::make_unique<GuestLibrary>();
    lib->path = host_file;
    lib->file = android_path;
    lib->report_path = android_path;
    lib->name = img->soname().empty() ? file_name_of(android_path) : img->soname();
    lib->image = std::move(img);
    lib->platform = true;
    lib->nodelete = true;
    lib->ref_count = 1;
    libs_.push_back(std::move(lib));
    debug_map_add(libs_.back().get());
    run_constructors(libs_.back().get());
    return libs_.back().get();
}

bool GuestLinker::has_library(const char* file_name, uint16_t machine) const {
    std::lock_guard<std::recursive_mutex> hold(lock_);
    for (const auto& l : libs_) {
        if (!l->platform && l->image && l->image->machine() == machine && file_name_of(l->file) == file_name) {
            return true;
        }
    }
    return false;
}

std::filesystem::path GuestLinker::locate(const std::string& name, const std::filesystem::path& needer_dir) const {
    if (has_separator(name)) {
        std::filesystem::path p = guest_path(name);
        return is_file(p) ? p : std::filesystem::path();
    }
    const std::filesystem::path file = utf8_path(name);
    for (const auto& dir : config_.search_paths) {
        if (is_file(dir / file)) return dir / file;
    }
    if (!needer_dir.empty() && is_file(needer_dir / file)) return needer_dir / file;
    // An app's libraries find each other by bare name: on Android they share
    // the app namespace, whose search path is the app's library directory.
    for (const auto& l : libs_) {
        const std::filesystem::path dir = utf8_path(l->file).parent_path();
        if (!dir.empty() && is_file(dir / file)) return dir / file;
    }
    return {};
}

std::vector<GuestLibrary*> GuestLinker::local_group(GuestLibrary* root) const {
    std::vector<GuestLibrary*> order{root};
    std::unordered_set<GuestLibrary*> seen{root};
    for (size_t i = 0; i < order.size(); ++i) {
        for (GuestLibrary* dep : order[i]->needed) {
            if (seen.insert(dep).second) order.push_back(dep);
        }
    }
    return order;
}

void* GuestLinker::resolve_host(const char* name) const {
    if (void* p = guest_libdl_resolve(name)) return p;
    return config_.host ? config_.host(name) : nullptr;
}

// The few names that are this linker's whatever a guest library exports, so
// they are answered before any library is asked. Everything else follows
// Bionic's order (see open()), where libc is one DT_NEEDED entry among the
// others. Each name here is one whose guest copy could not work on this
// linker; the list is not a place for names a guest merely happens to define.
//   * dlopen, dlsym, dladdr, dl_iterate_phdr, ... and their __loader_* forms
//     (kLibdl): they read this linker's registry. A guest's own copy would
//     walk Bionic's soinfo list, which does not exist here; a bundled
//     unwinder asking it would find no .eh_frame_hdr and every C++ throw
//     would end in std::terminate.
//   * __tls_get_addr: the module ids in a library's TLS relocations are the
//     ones ElfImage assigned (elf_tls.h); only our function knows them.
void* GuestLinker::resolve_linker_owned(const char* name) const {
    if (void* p = guest_libdl_resolve(name)) return p;
    if (std::strcmp(name, "__tls_get_addr") == 0 && config_.host) return config_.host(name);
    return nullptr;
}

// A symbol as seen from inside one library of a tree: the system node stands
// for every system library, so it answers from the host.
void* GuestLinker::find_in(GuestLibrary* lib, const char* name) const {
    if (lib == system_.get()) return resolve_host(name);
    return lib->image ? lib->image->dlsym(name) : nullptr;
}

// Java code that builds a library's file name with System.mapLibraryName
// (Chromium's linker, SoLoader) gets the host's "X.dll" where Android gives
// "libX.so". No guest library is named *.dll, so the Android name is meant.
static std::string android_library_name(const std::string& name) {
    const size_t slash = name.find_last_of("/\\");
    const size_t start = slash == std::string::npos ? 0 : slash + 1;
    const std::string file = name.substr(start);
    if (file.size() <= 4 || _stricmp(file.c_str() + file.size() - 4, ".dll") != 0) return name;
    return name.substr(0, start) + "lib" + file.substr(0, file.size() - 4) + ".so";
}

GuestLibrary* GuestLinker::open(const std::string& requested, int flags, std::string* error,
                                const Placement* placement) {
    std::lock_guard<std::recursive_mutex> hold(lock_);
    const std::string name = android_library_name(requested);

    if (GuestLibrary* l = find_loaded(name)) {
        if (flags & kRtldGlobal) l->global = true;
        if (flags & kRtldNoDelete) l->nodelete = true;
        ++l->ref_count;
        return l;
    }
    if (is_system_library(file_name_of(name))) return system_.get();
    if (flags & kRtldNoLoad) {
        *error = "library \"" + name + "\" wasn't loaded and RTLD_NOLOAD prevented it";
        return nullptr;
    }

    // Phase 1: map the new part of the tree, breadth-first. Nothing is linked
    // yet, so on failure the new images are simply dropped.
    std::vector<std::unique_ptr<GuestLibrary>> fresh;
    auto map_one = [&](const std::string& want, const GuestLibrary* needed_by) -> GuestLibrary* {
        const std::filesystem::path needer_dir = needed_by ? needed_by->path.parent_path() : std::filesystem::path();
        const bool placed_here = !needed_by && placement;
        // A library read from a descriptor's file (android_dlopen_ext) is named
        // as bionic names it; the file is only read.
        const bool from_file = placed_here && !placement->file.empty();
        if (from_file) {
            const int64_t size = file_size_of(placement->file);
            if (size >= 0 && placement->file_offset >= static_cast<uint64_t>(size)) {
                char text[96];
                std::snprintf(text, sizeof(text), " >= file size: %llu >= %lld",
                              static_cast<unsigned long long>(placement->file_offset), static_cast<long long>(size));
                *error = "file offset for the library \"" + want + "\"" + text;
                return nullptr;
            }
        }
        std::filesystem::path path = from_file ? placement->library_name : locate(want, needer_dir);
        if (path.empty()) {
            *error = "library \"" + want + "\" not found";
            if (needed_by) *error += ": needed by " + needed_by->file;
            return nullptr;
        }
        std::string why;
        std::unique_ptr<ElfImage> img;
        if (placed_here) {
            LoadOptions own = config_.load;
            if (from_file) {
                own.file_offset = placement->file_offset;
                own.name = path;
            }
            LoadOptions placed = own;
            placed.reserved_address = placement->address;
            placed.reserved_size = placement->size;
            const std::filesystem::path& source = from_file ? placement->file : path;
            img = ElfImage::map(source, &why, placement->address ? placed : own);
            if (!img && placement->address && placement->hint) img = ElfImage::map(source, &why, own);
        } else {
            img = ElfImage::map(path, &why, config_.load);
        }
        if (!img) {
            *error = "cannot load \"" + path.u8string() + "\": " + why;
            return nullptr;
        }
        // A dependency of the other ABI found first (a search path, the app's
        // x86_64 directory) while one of the right ABI is next to the library
        // that needs it (an arm64 library an x86_64 app lacks, installed with
        // its arm64 dependencies in lib/arm64): that one.
        if (needed_by && img->machine() != needed_by->image->machine() && !needer_dir.empty() && !has_separator(want)) {
            const std::filesystem::path beside = needer_dir / utf8_path(want);
            if (beside != path && is_file(beside)) {
                std::string why_beside;
                if (auto other = ElfImage::map(beside, &why_beside, config_.load)) {
                    if (other->machine() == needed_by->image->machine()) {
                        img = std::move(other);
                        path = beside;
                    }
                }
            }
        }
        // bionic's check: a dependency has to be built for the same ABI.
        if (needed_by && img->machine() != needed_by->image->machine()) {
            *error = "\"" + path.u8string() + "\" is for " + machine_name(img->machine()) + " instead of " +
                     machine_name(needed_by->image->machine()) + ": needed by " + needed_by->file;
            return nullptr;
        }
        auto lib = std::make_unique<GuestLibrary>();
        lib->path = path;
        lib->file = path.u8string();
        // The Android path for the device-facing views; the host `file` stays for matching, sibling
        // library resolution and messages. An app library is under the Android data root, so
        // android_path_of converts it; a library not under the root keeps its `file`.
        lib->report_path = bionic::android_path_of(path.wstring());
        if (lib->report_path.empty()) lib->report_path = lib->file;
        lib->name = img->soname().empty() ? file_name_of(lib->file) : img->soname();
        lib->image = std::move(img);
        fresh.push_back(std::move(lib));
        return fresh.back().get();
    };
    auto find_fresh = [&](const std::string& want) -> GuestLibrary* {
        for (const auto& l : fresh) {
            if (l->name == want || file_name_of(l->file) == file_name_of(want)) return l.get();
        }
        return nullptr;
    };

    GuestLibrary* root = map_one(name, nullptr);
    if (!root) return nullptr;
    for (size_t i = 0; i < fresh.size(); ++i) {
        GuestLibrary* lib = fresh[i].get();
        for (const std::string& dep : lib->image->needed()) {
            GuestLibrary* d = nullptr;
            if (is_system_library(file_name_of(dep))) {
                d = system_.get();
            } else if (!(d = find_loaded(dep, lib->image->machine())) && !(d = find_fresh(dep))) {
                // A loaded library of the other ABI with this name is not the
                // dependency (bionic's check below): an arm64 library an
                // x86_64 app lacks (AppInstall installs its arm64 set beside
                // the x86_64 one) takes the arm64 copy next to it, while the
                // x86_64 one the rest of the app loaded stays as it is.
                d = map_one(dep, lib);
                if (!d) return nullptr;
            }
            lib->needed.push_back(d);
        }
    }

    // Phase 2: link. Every new library resolves against the same scope, in
    // Bionic's order (soinfo_do_lookup): the global group, then the root's
    // tree breadth-first in DT_NEEDED order. Global libraries of the other ABI
    // (an x86_64 and an arm64 library in one process) are not visible.
    //
    // The host shim is not asked first: on Android libc.so is one DT_NEEDED
    // entry of the tree and is searched at its position, so a library listed
    // before it interposes. Firefox's libxul.so needs libmozglue.so before
    // libc.so and takes malloc, free and operator new/delete from it
    // (mozjemalloc); bound to the host's instead, its first delete of a block
    // mozglue allocated freed a pointer the host heap never gave out. The
    // shim's tables are not split by library, so the one system node stands
    // for all of them at the place the walk first meets a system library. A
    // library with no system DT_NEEDED at all still gets libc: the shim is
    // asked once more at the end.
    std::vector<GuestLibrary*> globals;
    for (const auto& l : libs_) {
        if (l->global && l->image->machine() == root->image->machine()) globals.push_back(l.get());
    }
    const std::vector<GuestLibrary*> group = local_group(root);
    SymbolResolver scope = [&](const char* sym) -> void* {
        if (void* p = resolve_linker_owned(sym)) return p;
        for (GuestLibrary* l : globals) {
            if (void* p = l->image->dlsym(sym)) return p;
        }
        for (GuestLibrary* l : group) {
            if (void* p = find_in(l, sym)) return p;
        }
        return resolve_host(sym);
    };
    TlsSymbolResolver tls_scope = [&](const char* sym, size_t* module, uint64_t* offset) -> bool {
        auto find = [&](GuestLibrary* l) {
            if (l == system_.get() || !l->image->tls_symbol(sym, offset)) return false;
            *module = l->image->tls_module();
            return true;
        };
        for (GuestLibrary* l : globals) {
            if (find(l)) return true;
        }
        for (GuestLibrary* l : group) {
            if (find(l)) return true;
        }
        return false;
    };
    for (const auto& l : fresh) {
        std::string why;
        if (!l->image->link(scope, &why, tls_scope)) {
            *error = "cannot link \"" + l->file + "\": " + why;
            return nullptr;
        }
    }
    // ANDROID_DLEXT_WRITE_RELRO, as bionic's link_image: the new root's RELRO,
    // relocated, before any constructor runs; a failure drops the tree.
    if (placement && placement->relro_fd >= 0) {
        std::string why;
        if (!write_relro(*root->image, placement->relro_fd, &why)) {
            *error = "failed serializing GNU RELRO section for \"" + root->file + "\": " + why;
            return nullptr;
        }
    }

    // Phase 3: register, then run constructors. Registration comes first so a
    // constructor that calls dlopen or dladdr on its own library sees it.
    if (flags & kRtldGlobal) root->global = true;
    if (flags & kRtldNoDelete) root->nodelete = true;
    root->ref_count = 1;  // the dependencies are held by root's DT_NEEDED alone
    for (auto& l : fresh) {
        debug_map_add(l.get());
        libs_.push_back(std::move(l));
    }
    run_constructors(root);
    return root;
}

// ---- unloading -----------------------------------------------------------------

GuestLibrary* GuestLinker::library_containing(const void* addr) const {
    for (const auto& l : libs_) {
        if (l->image->contains(addr)) return l.get();
    }
    return nullptr;
}

// The libraries something keeps alive: every one with a handle out or
// RTLD_NODELETE, and what those need, transitively. Anything else is only
// held by libraries that are themselves going (a DT_NEEDED cycle, for one).
std::unordered_set<GuestLibrary*> GuestLinker::alive() const {
    std::unordered_set<GuestLibrary*> out;
    std::vector<GuestLibrary*> todo;
    for (const auto& l : libs_) {
        if ((l->ref_count > 0 || l->nodelete) && out.insert(l.get()).second) todo.push_back(l.get());
    }
    while (!todo.empty()) {
        GuestLibrary* l = todo.back();
        todo.pop_back();
        for (GuestLibrary* dep : l->needed) {
            if (dep != system_.get() && out.insert(dep).second) todo.push_back(dep);
        }
    }
    return out;
}

void GuestLinker::unload_if_unreferenced(GuestLibrary* lib) {
    if (lib->ref_count > 0 || lib->nodelete) return;
    const std::unordered_set<GuestLibrary*> kept = alive();
    if (!kept.count(lib)) unload(lib, kept);
}

// Unloads `root` and, with it, every dependency that is held by nothing else:
// no handle, no RTLD_NODELETE, no DT_NEEDED from a library that stays
// (bionic's soinfo_unload). Destructors run with the lock held, as
// constructors do; a destructor that calls dlopen is fine (the lock is
// recursive), one that waits on another thread's dlopen is not, on Android
// either.
void GuestLinker::unload(GuestLibrary* root, const std::unordered_set<GuestLibrary*>& kept) {
    std::vector<GuestLibrary*> gone{root};
    auto in_gone = [&](const GuestLibrary* l) { return std::find(gone.begin(), gone.end(), l) != gone.end(); };
    for (size_t i = 0; i < gone.size(); ++i) {
        for (GuestLibrary* dep : gone[i]->needed) {
            if (dep == system_.get() || in_gone(dep) || kept.count(dep)) continue;
            gone.push_back(dep);
        }
    }
    // Finalizers, the last initialized first; then whatever __cxa_atexit
    // still holds for the image, and the caches that point into it.
    for (auto it = init_order_.rbegin(); it != init_order_.rend(); ++it) {
        if (in_gone(*it)) (*it)->image->finalize();
    }
    for (GuestLibrary* l : gone) {
        mini_bionic_run_atexit_in(l->image->base(), l->image->mapped_size());
        for (const Hook& h : unload_hooks_) h.fn(l->image.get(), h.context);
        std::fprintf(stderr, "[win.apk] dlclose: unloaded %s\n", l->name.c_str());
    }
    init_order_.erase(std::remove_if(init_order_.begin(), init_order_.end(), in_gone), init_order_.end());
    for (GuestLibrary* l : gone) debug_map_remove(l);
    // Dropping the GuestLibrary unmaps the image and frees its TLS on every
    // thread (ElfImage's destructor).
    libs_.erase(std::remove_if(libs_.begin(), libs_.end(),
                               [&](const std::unique_ptr<GuestLibrary>& l) { return in_gone(l.get()); }),
                libs_.end());
}

int GuestLinker::close(void* handle, std::string* error) {
    std::lock_guard<std::recursive_mutex> hold(lock_);
    if (handle == system_.get() || handle == main_.get()) return 0;
    if (!is_handle(handle)) {
        if (error) *error = "invalid handle";
        return -1;
    }
    auto* lib = static_cast<GuestLibrary*>(handle);
    if (lib->ref_count > 0) --lib->ref_count;  // bionic tolerates one dlclose too many
    unload_if_unreferenced(lib);
    return 0;
}

// A thread_local destructor registered from a library holds it: the thread
// that runs the destructor later needs the code. Both run on whichever thread
// registers or exits, with the lock taken here.
void GuestLinker::on_thread_dtor_added(const void* dso) {
    GuestLinker* linker = process();
    if (!linker) return;
    std::lock_guard<std::recursive_mutex> hold(linker->lock_);
    if (GuestLibrary* lib = linker->library_containing(dso)) ++lib->ref_count;
}

void GuestLinker::on_thread_dtor_removed(const void* dso) {
    GuestLinker* linker = process();
    if (!linker) return;
    std::lock_guard<std::recursive_mutex> hold(linker->lock_);
    GuestLibrary* lib = linker->library_containing(dso);
    if (!lib) return;
    if (lib->ref_count > 0) --lib->ref_count;
    linker->unload_if_unreferenced(lib);
}

void GuestLinker::run_constructors(GuestLibrary* lib) {
    if (!lib->image || lib->init_started) return;
    lib->init_started = true;
    for (GuestLibrary* dep : lib->needed) run_constructors(dep);
    if (!lib->image->initialized()) {
        lib->image->initialize();
        init_order_.push_back(lib);
    }
}

bool GuestLinker::is_handle(const void* handle) const {
    if (handle == system_.get() || handle == main_.get()) return true;
    for (const auto& l : libs_) {
        if (l.get() == handle) return true;
    }
    return false;
}

void* GuestLinker::lookup(void* handle, const char* name, const void* caller, std::string* error) {
    std::lock_guard<std::recursive_mutex> hold(lock_);
    void* found = nullptr;
    // An arm64 caller gets what its imports of the name bind to (ElfImage's
    // relocation order): the bridge's intrinsics and the arm64 wrappers of the
    // shim functions whose structs differ from x86_64's. A library that looks
    // stat up with dlsym and gets the x86_64 function has 144 bytes written
    // into its 128-byte struct, over the registers its frame saved above it
    // (Alibaba's SecurityGuard, libsgmainso).
    const ElfImage* from = caller ? image_containing(caller) : nullptr;
    const bool arm64_caller = from && from->is_arm64();
    auto host_for_caller = [&](const char* sym) -> void* {
        if (arm64_caller) {
            if (void* p = arm64::guest_intrinsic(sym)) return p;
            if (void* p = arm64::abi_override(sym)) return p;
        }
        return resolve_host(sym);
    };
    auto find_for_caller = [&](GuestLibrary* l, const char* sym) -> void* {
        return l == system_.get() ? host_for_caller(sym) : find_in(l, sym);
    };
    if (handle == nullptr || handle == main_.get()) {
        // RTLD_DEFAULT and the main-program handle: the global group in load
        // order, then libc and the other system libraries. (Bionic goes on to
        // the caller's own local group, where it finds libc; an interposer
        // there that is not RTLD_GLOBAL is not seen here.)
        found = resolve_linker_owned(name);
        for (size_t i = 0; !found && i < libs_.size(); ++i) {
            if (libs_[i]->global && !libs_[i]->platform) found = libs_[i]->image->dlsym(name);
        }
        if (!found) found = host_for_caller(name);
    } else if (handle == reinterpret_cast<void*>(-1)) {
        // RTLD_NEXT: libraries loaded after the caller's, then the host. The
        // usual user is a wrapper that wants the libc function it shadows.
        size_t i = 0;
        while (i < libs_.size() && !libs_[i]->image->contains(caller)) ++i;
        for (++i; !found && i < libs_.size(); ++i) {
            if (!libs_[i]->platform) found = libs_[i]->image->dlsym(name);
        }
        if (!found) found = host_for_caller(name);
    } else if (!is_handle(handle)) {
        *error = "invalid handle";
        return nullptr;
    } else {
        for (GuestLibrary* l : local_group(static_cast<GuestLibrary*>(handle))) {
            if ((found = find_for_caller(l, name))) break;
        }
    }
    if (!found) *error = std::string("undefined symbol: ") + name;
    return found;
}

const ElfImage* GuestLinker::image_containing(const void* addr) const {
    std::lock_guard<std::recursive_mutex> hold(lock_);
    for (const auto& l : libs_) {
        if (l->image->contains(addr)) return l->image.get();
    }
    return nullptr;
}

std::vector<const ElfImage*> GuestLinker::images() const {
    std::lock_guard<std::recursive_mutex> hold(lock_);
    std::vector<const ElfImage*> out;
    for (const auto& l : libs_) out.push_back(l->image.get());
    return out;
}

std::vector<std::pair<uintptr_t, uintptr_t>> GuestLinker::x86_64_ranges() const {
    std::lock_guard<std::recursive_mutex> hold(lock_);
    std::vector<std::pair<uintptr_t, uintptr_t>> out;
    for (const auto& l : libs_) {
        const ElfImage* img = l->image.get();
        if (!img || img->is_arm64()) continue;
        const auto lo = reinterpret_cast<uintptr_t>(img->base());
        out.emplace_back(lo, lo + img->mapped_size());
    }
    return out;
}

std::vector<GuestLinker::PhdrView> GuestLinker::phdr_views() const {
    std::lock_guard<std::recursive_mutex> hold(lock_);
    std::vector<PhdrView> out;
    for (const auto& l : libs_) {
        const ElfImage* img = l->image.get();
        if (!img || img->phdrs().empty()) continue;
        out.push_back({img->load_bias(), l->report_path.c_str(), img->phdrs().data(),
                       static_cast<uint16_t>(img->phdrs().size()), img->tls_module()});
    }
    return out;
}

namespace {

// The process's program and linker as /proc/self/maps names them
// (process_image.h): the bytes their files hold, made once, so a reader of the
// address finds what the file has. The program's DT_DEBUG holds r_debug's
// address, as the linker writes it at start; the linker's second page is
// rtld_db_dlactivity, r_debug.r_brk.
struct ProcessImage {
    const char* path;
    uintptr_t at;
};

RDebug g_r_debug{};
LinkMap g_program_map{}, g_linker_map{};  // r_map's first two, as bionic lists them

const std::array<ProcessImage, 2>& process_images() {
    static const std::array<ProcessImage, 2> images = [] {
        std::array<ProcessImage, 2> out{{{kAppProcessPath, 0}, {kRuntimeLinkerPath, 0}}};
        DWORD old;
        if (void* p = VirtualAlloc(nullptr, 0x1000, MEM_RESERVE | MEM_COMMIT, PAGE_READWRITE)) {
            const std::string bytes = program_image();
            std::memcpy(p, bytes.data(), bytes.size());
            const uint64_t debug = reinterpret_cast<uint64_t>(&g_r_debug);
            std::memcpy(static_cast<char*>(p) + kProgramDebugValueOffset, &debug, sizeof debug);
            VirtualProtect(p, 0x1000, PAGE_READONLY, &old);
            out[0].at = reinterpret_cast<uintptr_t>(p);
        }
        if (void* p = VirtualAlloc(nullptr, 0x2000, MEM_RESERVE | MEM_COMMIT, PAGE_READWRITE)) {
            const std::string bytes = linker_image();
            std::memcpy(p, bytes.data(), bytes.size());
            VirtualProtect(p, 0x1000, PAGE_READONLY, &old);
            VirtualProtect(static_cast<char*>(p) + kLinkerDebugHookOffset, 0x1000, PAGE_EXECUTE_READ, &old);
            FlushInstructionCache(GetCurrentProcess(), static_cast<char*>(p) + kLinkerDebugHookOffset, 1);
            out[1].at = reinterpret_cast<uintptr_t>(p);
        }
        g_program_map = {out[0].at, kAppProcessPath, out[0].at ? out[0].at + kProgramDynamicOffset : 0, nullptr,
                         nullptr};
        g_linker_map = {out[1].at, kRuntimeLinkerPath, 0, nullptr, &g_program_map};
        g_program_map.l_next = &g_linker_map;
        g_r_debug.r_map = &g_program_map;
        g_r_debug.r_brk = out[1].at ? out[1].at + kLinkerDebugHookOffset : 0;
        g_r_debug.r_state = 0;  // RT_CONSISTENT
        g_r_debug.r_ldbase = out[1].at;
        g_r_debug.r_version = 1;
        return out;
    }();
    return images;
}

// The process image (the program or the linker) whose pages hold `addr`, or nullptr. They are
// one page (the program) and two (the linker) as process_images maps them.
const ProcessImage* process_image_at(const void* addr) {
    const auto a = reinterpret_cast<uintptr_t>(addr);
    for (const ProcessImage& image : process_images()) {
        const uintptr_t size = image.path == kRuntimeLinkerPath ? 0x2000 : 0x1000;
        if (image.at && a >= image.at && a - image.at < size) return &image;
    }
    return nullptr;
}

// r_map as bionic keeps it (insert_link_map_into_debug_map, remove_link_map_from_debug_map):
// a library joins at the end once loaded and leaves as it is unloaded, r_state RT_ADD or
// RT_DELETE while the list changes. The caller holds the linker's lock.
void debug_map_add(GuestLibrary* lib) {
    process_images();
    const ElfImage* img = lib->image.get();
    if (!img) return;
    LinkMap* map = &lib->debug_map;
    *map = {img->load_bias(), lib->report_path.c_str(), 0, nullptr, nullptr};
    for (const elf::Phdr& ph : img->phdrs()) {
        if (ph.p_type == elf::kPtDynamic) map->l_ld = img->load_bias() + ph.p_vaddr;
    }
    LinkMap* tail = &g_linker_map;
    while (tail->l_next) tail = tail->l_next;
    g_r_debug.r_state = 1;  // RT_ADD
    map->l_prev = tail;
    tail->l_next = map;
    g_r_debug.r_state = 0;
}

void debug_map_remove(GuestLibrary* lib) {
    LinkMap* map = &lib->debug_map;
    if (!map->l_prev) return;  // never added
    g_r_debug.r_state = 2;  // RT_DELETE
    map->l_prev->l_next = map->l_next;
    if (map->l_next) map->l_next->l_prev = map->l_prev;
    map->l_prev = map->l_next = nullptr;
    g_r_debug.r_state = 0;
}

// One line as fs/proc/task_mmu.c show_map_vma prints it: the path at column 73,
// a stable stand-in inode so file-backed lines look file-backed.
void append_maps_line(std::string* out, uint64_t start, uint64_t end, uint32_t flags, uint64_t offset,
                      const std::string& file) {
    uint32_t inode = 2166136261u;
    for (const unsigned char c : file) inode = (inode ^ c) * 16777619u;
    inode = (inode & 0x7fffffffu) | 1u;
    char line[128];
    const int n = std::snprintf(line, sizeof line, "%llx-%llx %c%c%cp %08llx fd:01 %u",
                                static_cast<unsigned long long>(start), static_cast<unsigned long long>(end),
                                (flags & 4) ? 'r' : '-', (flags & 2) ? 'w' : '-', (flags & 1) ? 'x' : '-',
                                static_cast<unsigned long long>(offset), inode);
    if (n <= 0) return;
    out->append(line, static_cast<size_t>(n));
    out->append(n < 73 ? static_cast<size_t>(73 - n) : 1, ' ');
    *out += file;
    *out += '\n';
}

}  // namespace

// /proc/self/maps as Linux prints it (fs/proc/task_mmu.c show_map_vma): the
// process's program and linker first, as every app process on a 64-bit
// device has them (process_image.h), then one line per PT_LOAD of every
// loaded guest library, page-aligned, with its permissions, file offset and
// path. Native code that locates itself or its neighbours through this file
// (Facebook's MobileConfig in WhatsApp opens it right after boot and threw
// "fopen(/proc/self/maps): No such file or directory") gets the same library
// set and the same path dladdr and dl_iterate_phdr report; Java code reads the
// same text (paths.cpp). Host modules and anonymous memory are not listed: they
// are not part of the guest's address space as Bionic would describe it.
std::string GuestLinker::proc_maps() const {
    std::string out;
    for (const ProcessImage& image : process_images()) {
        if (image.at) append_maps_line(&out, image.at, image.at + 0x1000, 4, 0, image.path);
        // The linker's code: rtld_db_dlactivity, r_debug.r_brk.
        if (image.at && image.path == kRuntimeLinkerPath) {
            append_maps_line(&out, image.at + kLinkerDebugHookOffset, image.at + kLinkerDebugHookOffset + 0x1000,
                             4 | 1, kLinkerDebugHookOffset, image.path);
        }
    }
    std::lock_guard<std::recursive_mutex> hold(lock_);
    for (const auto& l : libs_) {
        const ElfImage* img = l->image.get();
        if (!img) continue;
        const uint64_t bias = img->load_bias();
        constexpr uint64_t kPage = 0x1000;
        for (const elf::Phdr& ph : img->phdrs()) {
            if (ph.p_type != elf::kPtLoad || ph.p_memsz == 0) continue;
            const uint64_t start = (bias + ph.p_vaddr) & ~(kPage - 1);
            const uint64_t end = (bias + ph.p_vaddr + ph.p_memsz + kPage - 1) & ~(kPage - 1);
            // report_path, not l->file: an app library's file is the Windows path it was loaded
            // from, which no device names here.
            append_maps_line(&out, start, end, ph.p_flags, ph.p_offset & ~(kPage - 1), l->report_path);
        }
    }
    return out;
}

namespace {

// One process, one vector, but what the CPU and its platform are depends on whose code asks: an arm64
// library runs on the translator, which has no x86_64 features and only the arm64 ones it implements.
std::string make_auxv(bool arm64) {
    enum : uint64_t {
        kAtNull = 0, kAtPhdr = 3, kAtPhent = 4, kAtPhnum = 5, kAtPagesz = 6, kAtBase = 7, kAtFlags = 8,
        kAtEntry = 9, kAtUid = 11, kAtEuid = 12, kAtGid = 13, kAtEgid = 14, kAtPlatform = 15, kAtHwcap = 16,
        kAtClktck = 17, kAtSecure = 23, kAtRandom = 25, kAtHwcap2 = 26, kAtExecfn = 31,
    };
    // AT_RANDOM's bytes are the process's: the same 16 for either view.
    static uint8_t random[16];
    static std::once_flag once;
    std::call_once(once, [] { BCryptGenRandom(nullptr, random, sizeof random, BCRYPT_USE_SYSTEM_PREFERRED_RNG); });
    static const char x86_platform[] = "x86_64";
    static const char arm64_platform[] = "aarch64";
    int cpu[4] = {};
    __cpuid(cpu, 1);
    using Id = unsigned(WINAPK_GUEST_ABI*)();
    auto id = [](const char* name) -> uint64_t {
        const auto fn = reinterpret_cast<Id>(mini_bionic_resolve(name));
        return fn ? fn() : 0;
    };
    const auto& images = process_images();
    const uint64_t program = images[0].at, linker = images[1].at;
    const uint64_t pairs[][2] = {
        {kAtHwcap, arm64 ? arm64::kHwcap : static_cast<uint32_t>(cpu[3])},
        {kAtPagesz, 4096},
        {kAtClktck, 100},
        {kAtPhdr, program ? program + kProgramPhdrOffset : 0},  // the program header table follows the ELF header
        {kAtPhent, 56},
        {kAtPhnum, program ? uint64_t{kProgramPhnum} : 0},
        {kAtBase, linker},
        {kAtFlags, 0},
        {kAtEntry, program},
        {kAtUid, id("getuid")},
        {kAtEuid, id("geteuid")},
        {kAtGid, id("getgid")},
        {kAtEgid, id("getegid")},
        {kAtSecure, 0},
        {kAtRandom, reinterpret_cast<uint64_t>(random)},
        {kAtHwcap2, arm64 ? arm64::kHwcap2 : 0},
        {kAtExecfn, reinterpret_cast<uint64_t>(kAppProcessPath)},
        {kAtPlatform, reinterpret_cast<uint64_t>(arm64 ? arm64_platform : x86_platform)},
        {kAtNull, 0},
    };
    return std::string(reinterpret_cast<const char*>(pairs), sizeof pairs);
}

}  // namespace

std::string process_auxv(bool arm64) {
    static const std::string x86 = make_auxv(false);
    static const std::string a64 = make_auxv(true);
    return arm64 ? a64 : x86;
}

bool auxv_value(const std::string& auxv, uint64_t type, uint64_t* value) {
    const size_t n = auxv.size() / sizeof(uint64_t);
    for (size_t i = 0; i + 1 < n; i += 2) {
        uint64_t pair[2];
        std::memcpy(pair, auxv.data() + i * sizeof(uint64_t), sizeof pair);
        if (pair[0] == 0) break;  // AT_NULL
        if (pair[0] == type) return *value = pair[1], true;
    }
    return false;
}

bool GuestLinker::describe(const void* addr, AddrInfo* info) const {
    std::lock_guard<std::recursive_mutex> hold(lock_);
    for (const auto& l : libs_) {
        if (!l->image->contains(addr)) continue;
        info->file = l->report_path.c_str();
        info->base = l->image->base();
        info->symbol = nullptr;
        info->symbol_addr = nullptr;
        l->image->symbol_at(addr, &info->symbol, &info->symbol_addr);
        return true;
    }
    return false;
}

// ---- the guest's libdl ------------------------------------------------------

namespace {

// dlerror() returns the last error once, then nullptr, per thread.
thread_local std::string t_dlerror;
thread_local bool t_dlerror_set = false;

void set_dlerror(const std::string& what, const std::string& detail) {
    t_dlerror = what + " failed: " + detail;
    t_dlerror_set = true;
}

// Bionic's Dl_info; the same layout as glibc's.
struct GuestDlInfo {
    const char* dli_fname;
    void* dli_fbase;
    const char* dli_sname;
    void* dli_saddr;
};

WINAPK_GUEST_ABI void* g_dlopen(const char* name, int flags) {
    GuestLinker* linker = GuestLinker::process();
    if (!linker) {
        set_dlerror("dlopen", "no guest linker");
        return nullptr;
    }
    if (!name) return linker->main_handle();
    std::string error;
    GuestLibrary* lib = linker->open(name, flags, &error);
    if (!lib) set_dlerror("dlopen", error);
    return lib;
}

// bionic's android_dlextinfo (android/dlext.h), LP64.
struct DlextInfo {
    uint64_t flags;
    void* reserved_addr;
    size_t reserved_size;
    int relro_fd;
    int library_fd;
    int64_t library_fd_offset;
    void* library_namespace;
};
// android/dlext.h's flags.
constexpr uint64_t kDlextReservedAddress = 0x1, kDlextReservedAddressHint = 0x2, kDlextWriteRelro = 0x4,
                   kDlextUseRelro = 0x8, kDlextUseLibraryFd = 0x10, kDlextUseLibraryFdOffset = 0x20,
                   kDlextForceLoad = 0x40, kDlextUseNamespace = 0x200, kDlextReservedAddressRecursive = 0x400;
constexpr uint64_t kDlextValidFlags = kDlextReservedAddress | kDlextReservedAddressHint | kDlextWriteRelro |
                                      kDlextUseRelro | kDlextUseLibraryFd | kDlextUseLibraryFdOffset |
                                      kDlextForceLoad | kDlextUseNamespace | kDlextReservedAddressRecursive;
constexpr uint64_t kPageSize = 4096;

// The extinfo as bionic's do_dlopen takes it: the flags are checked first.
// Honoured: the reserved address (Chromium's linker loads its library into a
// range it reserved, then reads it there), loading from a file descriptor at
// an offset (a library stored uncompressed in an APK), and writing the RELRO
// pages to a file. ANDROID_DLEXT_USE_RELRO keeps the library's own RELRO,
// whose bytes are the file's; there is one linker namespace, so a namespace
// is checked and not used; FORCE_LOAD changes nothing more here. Unlike
// bionic, ANDROID_DLEXT_RESERVED_ADDRESS_RECURSIVE places only the library
// itself in the range, not its dependencies.
WINAPK_GUEST_ABI void* g_android_dlopen_ext(const char* name, int flags, const void* extinfo) {
    const auto* info = static_cast<const DlextInfo*>(extinfo);
    if (!info || !name) return g_dlopen(name, flags);
    char text[160];
    if (info->flags & ~kDlextValidFlags) {
        std::snprintf(text, sizeof(text), "invalid extended flags to android_dlopen_ext: 0x%llx",
                      static_cast<unsigned long long>(info->flags));
        set_dlerror("dlopen", text);
        return nullptr;
    }
    if ((info->flags & kDlextUseLibraryFdOffset) && !(info->flags & kDlextUseLibraryFd)) {
        std::snprintf(text, sizeof(text),
                      "invalid extended flag combination (ANDROID_DLEXT_USE_LIBRARY_FD_OFFSET without "
                      "ANDROID_DLEXT_USE_LIBRARY_FD): 0x%llx",
                      static_cast<unsigned long long>(info->flags));
        set_dlerror("dlopen", text);
        return nullptr;
    }
    if ((info->flags & kDlextUseNamespace) && !info->library_namespace) {
        set_dlerror("dlopen", "ANDROID_DLEXT_USE_NAMESPACE is set but extinfo->library_namespace is null");
        return nullptr;
    }
    GuestLinker* linker = GuestLinker::process();
    if (!linker) {
        set_dlerror("android_dlopen_ext", "no guest linker");
        return nullptr;
    }
    GuestLinker::Placement placement;
    if (info->flags & (kDlextReservedAddress | kDlextReservedAddressHint)) {
        placement.address = info->reserved_addr;
        placement.size = info->reserved_size;
        placement.hint = !(info->flags & kDlextReservedAddress);
    }
    if (info->flags & kDlextUseLibraryFd) {
        const int64_t offset = (info->flags & kDlextUseLibraryFdOffset) ? info->library_fd_offset : 0;
        if (offset < 0 || offset % static_cast<int64_t>(kPageSize) != 0) {
            std::snprintf(text, sizeof(text), "file offset for the library \"%s\" is %s: %lld", name,
                          offset < 0 ? "negative" : "not page-aligned", static_cast<long long>(offset));
            set_dlerror("dlopen", text);
            return nullptr;
        }
        std::wstring host;
        if (!bionic::host_path_of_fd(info->library_fd, &host)) {
            std::snprintf(text, sizeof(text), "library \"%s\": file descriptor %d is not a file's", name,
                          info->library_fd);
            set_dlerror("dlopen", text);
            return nullptr;
        }
        placement.file = std::filesystem::path(host);
        placement.file_offset = static_cast<uint64_t>(offset);
        // The library's name is not its container's: an entry stored in an
        // APK is "<apk>!/<entry>", as bionic names a library it loads from
        // inside an APK; anything else is the name asked for.
        const std::string entry = offset != 0 ? stored_zip_entry_at(placement.file, placement.file_offset) : "";
        if (!entry.empty()) {
            placement.library_name = std::filesystem::u8path(placement.file.u8string() + "!/" + entry);
        } else {
            const std::string asked = android_library_name(name);
            placement.library_name = has_separator(asked) ? guest_path(asked) : utf8_path(asked);
        }
    }
    if (info->flags & kDlextWriteRelro) placement.relro_fd = info->relro_fd;
    std::string error;
    GuestLibrary* lib = linker->open(name, flags, &error, &placement);
    if (!lib) set_dlerror("dlopen", error);
    return lib;
}

WINAPK_GUEST_ABI void* g_dlsym(void* handle, const char* name) {
    GuestLinker* linker = GuestLinker::process();
    if (!linker || !name) {
        set_dlerror("dlsym", linker ? "symbol name is null" : "no guest linker");
        return nullptr;
    }
    std::string error;
    // Called from arm64 code, the return address is the bridge's; the guest's
    // own is the one that names the calling library (for the arm64 wrappers
    // above, and for RTLD_NEXT, which starts after the caller's library).
    const void* caller = __builtin_return_address(0);
    if (const uint64_t guest = arm64::guest_return_address()) caller = reinterpret_cast<const void*>(guest);
    void* p = linker->lookup(handle, name, caller, &error);
    if (!p) set_dlerror("dlsym", error);
    return p;
}

WINAPK_GUEST_ABI int g_dlclose(void* handle) {
    GuestLinker* linker = GuestLinker::process();
    if (!linker) {
        set_dlerror("dlclose", "no guest linker");
        return -1;
    }
    std::string error;
    if (linker->close(handle, &error) != 0) {
        set_dlerror("dlclose", error);
        return -1;
    }
    return 0;
}

WINAPK_GUEST_ABI char* g_dlerror() {
    if (!t_dlerror_set) return nullptr;
    t_dlerror_set = false;
    return &t_dlerror[0];
}

WINAPK_GUEST_ABI int g_dladdr(const void* addr, GuestDlInfo* info) {
    GuestLinker* linker = GuestLinker::process();
    GuestLinker::AddrInfo a;
    // The program and the linker are in r_debug's r_map, and bionic's dladdr knows them as it
    // knows any library (they have a soinfo each). Appdome's libloader.so (Clalit) walks r_map
    // and asks dladdr for each entry's l_ld, then reads the ELF header at dli_fbase without
    // looking at the result: with 0 for the program it read whatever its Dl_info held and
    // faulted at address -1.
    if (const ProcessImage* image = info ? process_image_at(addr) : nullptr) {
        info->dli_fname = image->path;
        info->dli_fbase = reinterpret_cast<void*>(image->at);
        info->dli_sname = nullptr;
        info->dli_saddr = nullptr;
        return 1;
    }
    if (!linker || !info || !linker->describe(addr, &a)) return 0;
    info->dli_fname = a.file;
    info->dli_fbase = const_cast<void*>(a.base);
    info->dli_sname = a.symbol;
    info->dli_saddr = a.symbol_addr;
    return 1;
}

// Bionic's struct dl_phdr_info (LP64, API 30+ layout); the size argument
// tells the callback which fields are there.
struct GuestDlPhdrInfo {
    uint64_t dlpi_addr;
    const char* dlpi_name;
    const void* dlpi_phdr;
    uint16_t dlpi_phnum;
    unsigned long long dlpi_adds;
    unsigned long long dlpi_subs;
    size_t dlpi_tls_modid;
    void* dlpi_tls_data;
};
using DlIterateCallback = int(WINAPK_GUEST_ABI*)(GuestDlPhdrInfo*, size_t, void*);

// libunwind finds a frame's .eh_frame_hdr through dl_iterate_phdr, so
// without it every C++ throw in guest code ends in std::terminate.
WINAPK_GUEST_ABI int g_dl_iterate_phdr(DlIterateCallback cb, void* data) {
    GuestLinker* linker = GuestLinker::process();
    if (!linker || !cb) return 0;
    const std::vector<GuestLinker::PhdrView> views = linker->phdr_views();
    for (const GuestLinker::PhdrView& v : views) {
        GuestDlPhdrInfo info{};
        info.dlpi_addr = v.bias;
        info.dlpi_name = v.file;
        info.dlpi_phdr = v.phdr;
        info.dlpi_phnum = v.phnum;
        info.dlpi_adds = views.size();
        info.dlpi_subs = 0;
        info.dlpi_tls_modid = v.tls_module;
        info.dlpi_tls_data = nullptr;
        if (int r = cb(&info, sizeof(info), data)) return r;
    }
    return 0;
}

// ---- the linker's own entry points ------------------------------------------
//
// Bionic's libdl.so is a thin layer over the linker's __loader_* functions,
// each taking the caller's address as its last argument (the linker picks
// the caller's namespace by it); libdl exports them too. Facebook's
// force_dlopen (WhatsApp, Instagram, Messenger, fbjni apps) looks
// __loader_dlopen up with dlsym and calls it with an address inside libc, to
// load past the app's namespace. There are no namespaces here, so the
// caller only matters for RTLD_NEXT.

WINAPK_GUEST_ABI void* g_loader_dlopen(const char* name, int flags, const void*) { return g_dlopen(name, flags); }

WINAPK_GUEST_ABI void* g_loader_android_dlopen_ext(const char* name, int flags, const void* extinfo, const void*) {
    return g_android_dlopen_ext(name, flags, extinfo);
}

WINAPK_GUEST_ABI void* g_loader_dlsym(void* handle, const char* name, const void* caller) {
    GuestLinker* linker = GuestLinker::process();
    if (!linker || !name) {
        set_dlerror("dlsym", linker ? "symbol name is null" : "no guest linker");
        return nullptr;
    }
    std::string error;
    void* p = linker->lookup(handle, name, caller, &error);
    if (!p) set_dlerror("dlsym", error);
    return p;
}

// Symbol versions are not tracked: the default version is the one there is.
WINAPK_GUEST_ABI void* g_dlvsym(void* handle, const char* name, const char*) { return g_dlsym(handle, name); }
WINAPK_GUEST_ABI void* g_loader_dlvsym(void* handle, const char* name, const char*, const void* caller) {
    return g_loader_dlsym(handle, name, caller);
}

struct LibdlSymbol {
    const char* name;
    void* addr;
};

#define WINAPK_LIBDL(name, fn) {name, reinterpret_cast<void*>(&fn)}

const LibdlSymbol kLibdl[] = {
    WINAPK_LIBDL("dlopen", g_dlopen),
    WINAPK_LIBDL("android_dlopen_ext", g_android_dlopen_ext),
    WINAPK_LIBDL("dlsym", g_dlsym),
    WINAPK_LIBDL("dlclose", g_dlclose),
    WINAPK_LIBDL("dlerror", g_dlerror),
    WINAPK_LIBDL("dladdr", g_dladdr),
    WINAPK_LIBDL("dl_iterate_phdr", g_dl_iterate_phdr),
    WINAPK_LIBDL("dlvsym", g_dlvsym),
    WINAPK_LIBDL("__loader_dlopen", g_loader_dlopen),
    WINAPK_LIBDL("__loader_android_dlopen_ext", g_loader_android_dlopen_ext),
    WINAPK_LIBDL("__loader_dlsym", g_loader_dlsym),
    WINAPK_LIBDL("__loader_dlvsym", g_loader_dlvsym),
    WINAPK_LIBDL("__loader_dlclose", g_dlclose),
    WINAPK_LIBDL("__loader_dlerror", g_dlerror),
    WINAPK_LIBDL("__loader_dladdr", g_dladdr),
    WINAPK_LIBDL("__loader_dl_iterate_phdr", g_dl_iterate_phdr),
};

#undef WINAPK_LIBDL

}  // namespace

void* guest_libdl_resolve(const char* name) {
    for (const LibdlSymbol& s : kLibdl) {
        if (std::strcmp(s.name, name) == 0) return s.addr;
    }
    return nullptr;
}

}  // namespace winapk
