// fd_transfer.h -- a guest file descriptor as it travels to another process (src/bionic/fd_transfer.cpp).
//
// On Linux a descriptor crosses processes in two ways, and Android uses both: a Binder transaction
// (BINDER_TYPE_FD, a ParcelFileDescriptor in a Bundle) and a Unix socket's SCM_RIGHTS. The kernel then
// installs, in the receiver, a new descriptor for the same open file, socket or memory region, whatever
// it is. A guest descriptor here is one of several things (bionic_internal.h): a CRT file (a regular
// file, a memfd or ASharedMemory region), or an object of the shim's table (a socket, a socketpair end,
// a pipe, an eventfd...), and the receiver needs to know which, and the state the shim keeps for it
// that no handle carries (a region's protection mask and seals, a socket's O_NONBLOCK, a socketpair
// end's framing). So a descriptor leaves as a Transfer: the HANDLE that carries the open object, and
// the kind and state it is re-made from.
//
//   fd_export   the descriptor's handle duplicated within this process, its kind and state. The
//               descriptor itself stays open (the sender closes it when it wants, as after sendmsg).
//   fd_import   a new descriptor of this process for a Transfer whose handle is now this process's.
//
// Moving the handle is the carrier's business: Binder (host/binder_win.cpp) duplicates it into the
// receiving process it knows, closing the source; a socketpair end (src/bionic/socket.cpp, SCM_RIGHTS)
// leaves it in the sender, and the receiver takes it with DUPLICATE_CLOSE_SOURCE. In-memory objects
// (pipes, epoll, timerfds) have no handle another process could open and are refused (EBADF from
// fd_export, with a line in the app's log). An eventfd moves its counter into a section both processes
// map the first time it leaves (fd.cpp, SharedEvent): Chromium's mojo sends one with each channel it
// moves to shared memory.

#pragma once

#include <cstdint>
#include <string>

namespace winapk {

struct FdTransfer {
    enum Kind : uint8_t {
        kFile = 1,        // a CRT descriptor: a file, a memfd or ASharedMemory region
        kSocket = 2,      // a Winsock socket the guest made with socket() or accept()
        kSocketPair = 3,  // an end of socketpair() (AF_UNIX): framed, carries SCM_RIGHTS
        kEventFd = 4,     // an eventfd: its counter's shared section (fd.cpp, SharedEvent)
    };
    uint8_t kind = 0;
    void* handle = nullptr;  // a HANDLE (a SOCKET for the socket kinds)
    std::string state;       // the kind's own state, opaque to the carrier
};

// A Transfer for guest descriptor `fd`: true, or false with the guest's errno set (EBADF for a
// descriptor that is not open or cannot leave the process). The Transfer owns its handle.
bool fd_export(int fd, FdTransfer* out);

// A new guest descriptor for `t`, whose handle this process now owns (it is closed on failure);
// -1 with the guest's errno set.
int fd_import(const FdTransfer& t);

// Serialised form, for a carrier that writes the state next to the handle: kind (1 byte), state
// length (4 bytes, little-endian), state. read_fd_transfer advances `p`/`left`; false on a short or
// malformed buffer.
void write_fd_transfer(const FdTransfer& t, std::string* out);
bool read_fd_transfer(const uint8_t** p, size_t* left, FdTransfer* t);

// Closes a Transfer's handle (a send that failed).
void fd_transfer_discard(FdTransfer* t);

}  // namespace winapk
