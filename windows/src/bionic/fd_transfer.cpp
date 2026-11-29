// fd_transfer.cpp -- guest descriptors that leave the process and arrive in another (fd_transfer.h).
//
// A file (a CRT descriptor) leaves as its handle, with the record the shim keeps for an anonymous
// memory region (stdio.cpp: protection mask, seals, name), so that a memfd or ASharedMemory region
// arrives as one: the same file, mapped coherently by both processes, answering the same
// ASHMEM_GET_PROT_MASK and F_GET_SEALS. A socket or a socketpair end leaves as its SOCKET (a Winsock
// handle another process of the user may use once it holds a duplicate, as an inherited socket is), with
// its O_NONBLOCK and, for a socketpair end, its framing and what it had buffered (socket.cpp). Objects
// that exist only in this process's memory cannot leave.

#include "winapk/fd_transfer.h"

#include "bionic_internal.h"

#include <cstring>

#include <fcntl.h>
#include <io.h>
#include <windows.h>

namespace winapk {

namespace bionic {

bool FdObject::export_to(FdTransfer*) {
    static std::atomic<bool> said{false};
    say_once(said, "passing a descriptor to another process",
             "a pipe, epoll or timerfd lives in this process only and cannot be sent (EBADF)");
    *guest_errno() = kEBADF;
    return false;
}

}  // namespace bionic

bool fd_export(int fd, FdTransfer* out) {
    *out = FdTransfer{};
    if (auto o = bionic::fd_object(fd)) return o->export_to(out);
    const HANDLE h = reinterpret_cast<HANDLE>(_get_osfhandle(fd));
    HANDLE copy = nullptr;
    if (h == INVALID_HANDLE_VALUE || !h ||
        !DuplicateHandle(GetCurrentProcess(), h, GetCurrentProcess(), &copy, 0, FALSE, DUPLICATE_SAME_ACCESS)) {
        *bionic::guest_errno() = bionic::kEBADF;
        return false;
    }
    out->kind = FdTransfer::kFile;
    out->handle = copy;
    out->state = bionic::anon_region_state(fd);
    return true;
}

int fd_import(const FdTransfer& t) {
    const HANDLE h = static_cast<HANDLE>(t.handle);
    if (!h || h == INVALID_HANDLE_VALUE) {
        *bionic::guest_errno() = bionic::kEBADF;
        return -1;
    }
    switch (t.kind) {
        case FdTransfer::kFile: {
            const int fd = _open_osfhandle(reinterpret_cast<intptr_t>(h), _O_BINARY);
            if (fd < 0) {
                CloseHandle(h);
                *bionic::guest_errno() = bionic::kEMFILE;
                return -1;
            }
            if (!t.state.empty()) bionic::anon_region_adopt(fd, t.state);
            return fd;
        }
        case FdTransfer::kSocket:
        case FdTransfer::kSocketPair:
            return bionic::socket_import(t);
        case FdTransfer::kEventFd:
            return bionic::eventfd_import(t);
        default:
            CloseHandle(h);
            *bionic::guest_errno() = bionic::kEBADF;
            return -1;
    }
}

void write_fd_transfer(const FdTransfer& t, std::string* out) {
    out->push_back(static_cast<char>(t.kind));
    const uint32_t n = static_cast<uint32_t>(t.state.size());
    out->append(reinterpret_cast<const char*>(&n), sizeof(n));
    out->append(t.state);
}

bool read_fd_transfer(const uint8_t** p, size_t* left, FdTransfer* t) {
    uint32_t n = 0;
    if (*left < 1 + sizeof(n)) return false;
    t->kind = (*p)[0];
    std::memcpy(&n, *p + 1, sizeof(n));
    if (*left - 1 - sizeof(n) < n) return false;
    t->state.assign(reinterpret_cast<const char*>(*p + 1 + sizeof(n)), n);
    *p += 1 + sizeof(n) + n;
    *left -= 1 + sizeof(n) + n;
    return true;
}

void fd_transfer_discard(FdTransfer* t) {
    // A SOCKET is a handle too: one that never became a socket of this process is closed as one.
    if (t->handle) CloseHandle(static_cast<HANDLE>(t->handle));
    t->handle = nullptr;
}

}  // namespace winapk
