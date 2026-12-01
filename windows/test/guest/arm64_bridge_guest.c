// arm64_bridge_guest.c -- the arm64 library test/arm64_test.cpp uses to check
// the guest <-> host boundary (arm64_guest.h).
//
// Built for aarch64-linux-android with plain clang and no NDK, like
// poc_guest.c: the libc functions are declared by hand and resolved by the
// loader against the Bionic shim, which is System V x86_64 code. Every call
// below therefore crosses from the interpreter into the host and, for the
// callbacks, back.

typedef unsigned long size_t;
typedef __builtin_va_list va_list;
#define va_start(ap, last) __builtin_va_start(ap, last)
#define va_end(ap) __builtin_va_end(ap)

void* malloc(size_t);
void free(void*);
void* memcpy(void*, const void*, size_t);
void* memset(void*, int, size_t);
size_t strlen(const char*);
int strcmp(const char*, const char*);
int snprintf(char*, size_t, const char*, ...);
int vsnprintf(char*, size_t, const char*, va_list);
void qsort(void*, size_t, size_t, int (*)(const void*, const void*));
void* bsearch(const void*, const void*, size_t, size_t, int (*)(const void*, const void*));
int* __errno(void);
int __android_log_write(int prio, const char* tag, const char* text);
int __android_log_print(int prio, const char* tag, const char* fmt, ...);
int __cxa_atexit(void (*)(void*), void*, void*);
typedef long pthread_t;
typedef long jmp_buf[32];
int setjmp(jmp_buf);
void longjmp(jmp_buf, int) __attribute__((noreturn));
int pthread_create(pthread_t*, const void*, void* (*)(void*), void*);
int pthread_join(pthread_t, void**);
long strtol(const char*, char**, int);
double strtod(const char*, char**);
int vasprintf(char**, const char*, va_list);
void android_set_abort_message(const char*);
void openlog(const char*, int, int);
void syslog(int, const char*, ...);
void vsyslog(int, const char*, va_list);
void closelog(void);

#define EXPORT __attribute__((visibility("default")))

// ---- constructors and the stack protector -----------------------------------
static volatile int g_ctor_value;

__attribute__((constructor)) static void arm64_ctor(void) {
    g_ctor_value = 0x5150;
    __android_log_write(3, "WinApkArm64", "constructor ran in the interpreter");
}

EXPORT int arm64_ctor_ran(void) { return g_ctor_value; }

// ---- mallinfo: a struct returned in memory ------------------------------------
// AAPCS64 returns a struct larger than 16 bytes through x8, the indirect result
// register; x0 is the first argument, which mallinfo has none of. A caller's x0
// pointing at something it owns (here a canary) must come out untouched, and
// the result must be the shim's (zeros: the CRT's heap keeps no totals).
struct mallinfo_a64 { unsigned long f[10]; };
struct mallinfo_a64 mallinfo(void);
static volatile unsigned char g_mallinfo_canary[80];

__attribute__((noinline)) static struct mallinfo_a64 call_mallinfo_with_x0(volatile unsigned char* p) {
    register volatile unsigned char* x0 __asm__("x0") = p;
    __asm__ volatile("" : "+r"(x0));
    return mallinfo();
}

EXPORT int arm64_mallinfo(void) {
    for (int i = 0; i < 80; ++i) g_mallinfo_canary[i] = 0x5a;
    struct mallinfo_a64 r;
    for (int i = 0; i < 10; ++i) r.f[i] = ~0ul;
    r = call_mallinfo_with_x0(g_mallinfo_canary);
    int zeros = 1, canary = 1;
    for (int i = 0; i < 10; ++i) zeros &= r.f[i] == 0;
    for (int i = 0; i < 80; ++i) canary &= g_mallinfo_canary[i] == 0x5a;
    return zeros | canary << 1;
}

// Built with -fstack-protector-all: every function here reads the guard from
// TPIDR_EL0 slot 5. A local array keeps the check meaningful.
EXPORT int arm64_stack_guard(int seed) {
    volatile char buf[100];
    for (int i = 0; i < 100; ++i) buf[i] = (char)(seed + i);
    int sum = 0;
    for (int i = 0; i < 100; ++i) sum += buf[i];
    return sum;
}

// ---- plain libc calls ---------------------------------------------------------
EXPORT int arm64_libc(void) {
    const char* src = "hello from an Android arm64 library";
    size_t n = strlen(src) + 1;
    char* copy = (char*)malloc(n);
    if (!copy) return -1;
    memcpy(copy, src, n);
    int ok = strcmp(copy, src) == 0;
    free(copy);
    *__errno() = 34;
    ok = ok && *__errno() == 34;
    return ok ? (int)n : -2;
}

// ---- variadic calls and va_list -------------------------------------------------
// Ten integer-class arguments and doubles: under System V the 7th and later
// integer ones go on the stack, under AAPCS64 the 9th and later.
EXPORT int arm64_snprintf(char* out, int cap) {
    return snprintf(out, (size_t)cap, "%d %s %ld %.2f %c %u %x %lld %.1f %d %s %d", 1, "two", 3L, 4.5, '5', 6u, 0x7f,
                    8LL, 9.3, 10, "eleven", 12);
}

static int my_format(char* out, size_t cap, const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(out, cap, fmt, ap);
    va_end(ap);
    return n;
}

// The guest's own va_list (AAPCS64) handed to the host's vsnprintf.
EXPORT int arm64_vsnprintf(char* out, int cap) {
    return my_format(out, (size_t)cap, "%s|%d|%.3f|%ld|%d|%d|%d|%d|%d|%.1f|%s", "va", 1, 2.5, 3L, 4, 5, 6, 7, 8, 9.5,
                     "end");
}

EXPORT int arm64_log_print(void) {
    return __android_log_print(4, "WinApkArm64", "log line with %d and %s from the interpreter", 42, "args");
}

// ---- host -> guest callbacks ---------------------------------------------------------
static int compare_ints(const void* a, const void* b) {
    int x = *(const int*)a, y = *(const int*)b;
    return (x > y) - (x < y);
}

EXPORT int arm64_qsort(void) {
    int v[] = {42, 7, 19, 3, 88, 21, 1, 56, -4, 13};
    qsort(v, 10, sizeof(int), compare_ints);
    for (int i = 1; i < 10; ++i) {
        if (v[i - 1] > v[i]) return 0;
    }
    return v[0] * 1000 + v[9];  // -4 * 1000 + 88 = -3912
}

// bsearch with a guest comparator, for every key from -5 to 90: each of the
// ten values found at its index, nothing else found.
EXPORT int arm64_bsearch(void) {
    static const int v[] = {-4, 1, 3, 7, 13, 19, 21, 42, 56, 88};
    int r = 0;
    for (int key = -5; key <= 90; ++key) {
        const int* hit = bsearch(&key, v, 10, sizeof(int), compare_ints);
        if (hit && *hit != key) return -1;
        if (hit) r += (int)(hit - v) * 7 + 1;
    }
    return r;  // 7 * (0 + 1 + ... + 9) + 10 = 325
}

// A comparator that itself calls the host: guest -> host -> guest -> host.
static int compare_by_text(const void* a, const void* b) {
    char x[16], y[16];
    snprintf(x, sizeof x, "%05d", *(const int*)a);
    snprintf(y, sizeof y, "%05d", *(const int*)b);
    return strcmp(x, y);
}

EXPORT int arm64_nested(void) {
    int v[] = {300, 20, 1000, 4, 55};
    qsort(v, 5, sizeof(int), compare_by_text);
    return v[0] + v[4] * 10;  // 4 + 1000 * 10 = 10004
}

static void* thread_main(void* arg) {
    long n = (long)arg;
    long sum = 0;
    for (long i = 1; i <= n; ++i) sum += i * i;
    char buf[32];
    snprintf(buf, sizeof buf, "%ld", sum);  // the new thread calls the host too
    return (void*)strtol(buf, 0, 10);
}

EXPORT long arm64_threads(void) {
    pthread_t t[4];
    for (long i = 0; i < 4; ++i) {
        if (pthread_create(&t[i], 0, thread_main, (void*)(100 + i)) != 0) return -1;
    }
    long total = 0;
    for (int i = 0; i < 4; ++i) {
        void* r = 0;
        if (pthread_join(t[i], &r) != 0) return -2;
        total += (long)r;
    }
    return total;
}

static int g_exit_count;
static void on_exit_handler(void* arg) { g_exit_count += (int)(long)arg; }

EXPORT int arm64_register_atexit(void) { return __cxa_atexit(on_exit_handler, (void*)7, 0); }
EXPORT int arm64_exit_count(void) { return g_exit_count; }

// ---- arguments and results across the boundary, both ways ---------------------------
// Called by the host as a System V function pointer (through the execute-fault
// path or host_callable()).
EXPORT long arm64_many_args(long a, long b, long c, long d, long e, long f, long g, long h, long i, long j,
                            double x, double y) {
    return a + 2 * b + 3 * c + 4 * d + 5 * e + 6 * f + 7 * g + 8 * h + 9 * i + 10 * j + (long)(x * 100 + y * 1000);
}

// As many integer arguments as Flutter's FlutterJNI.nativeSetViewportMetrics
// (29: 21 of them on the stack), the last ones pointers like its int[].
EXPORT long arm64_jni_sized(long a0, long a1, long a2, long a3, long a4, long a5, long a6, long a7, long a8, long a9,
                            long a10, long a11, long a12, long a13, long a14, long a15, long a16, long a17, long a18,
                            long a19, long a20, long a21, long a22, long a23, long a24, long a25, long a26,
                            const long* p27, const long* p28) {
    long r = a0 + 2 * a1 + 3 * a2 + 4 * a3 + 5 * a4 + 6 * a5 + 7 * a6 + 8 * a7 + 9 * a8 + 10 * a9;
    r += 11 * a10 + 12 * a11 + 13 * a12 + 14 * a13 + 15 * a14 + 16 * a15 + 17 * a16 + 18 * a17 + 19 * a18;
    r += 20 * a19 + 21 * a20 + 22 * a21 + 23 * a22 + 24 * a23 + 25 * a24 + 26 * a25 + 27 * a26;
    return r + 28 * *p27 + 29 * *p28;
}

EXPORT double arm64_scale(double x, float y, int n) { return x * y * n; }

// Calls a host function pointer with the same shape.
EXPORT long arm64_call_host(long (*fn)(long, long, long, long, long, long, long, long, long, long, double, double)) {
    return fn(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 0.5, 0.25);
}

EXPORT double arm64_parse(const char* s) { return strtod(s, 0) * 2; }

// ---- setjmp/longjmp, as libpng and Lua use them for errors -----------------------------
static jmp_buf g_jmp;

static __attribute__((noinline)) void deep(int depth, volatile int* trail) {
    *trail = *trail * 10 + depth;
    if (depth == 3) longjmp(g_jmp, 42);
    deep(depth + 1, trail);
    *trail = -1;  // never reached
}

EXPORT int arm64_setjmp(void) {
    volatile int trail = 0;
    volatile long kept = 7;  // callee-saved across the jump
    int r = setjmp(g_jmp);
    if (r == 0) {
        kept = 9;
        deep(1, &trail);
        return -1;
    }
    char buf[16];
    snprintf(buf, sizeof buf, "%d", r);  // the stack is usable after the jump
    return (int)strtol(buf, 0, 10) * 10000 + trail * 10 + (int)kept;  // 42 * 10000 + 123 * 10 + 9
}

// ---- arm64 layouts the shim converts: fts's struct stat; and cleanup handlers ----------
struct a64_stat {  // Bionic arm64 (asm-generic): 128 bytes, st_size at 48
    unsigned long dev, ino;
    unsigned mode, nlink, uid, gid;
    unsigned long rdev, pad1;
    long size;
    int blksize, pad2;
    long blocks, times[6];
    unsigned unused[2];
};
int stat(const char*, struct a64_stat*);
typedef struct FTSENT {
    struct FTSENT *cycle, *parent, *link;
    long number;
    void* pointer;
    char *accpath, *path;
    int err, symfd;
    size_t pathlen, namelen;
    unsigned long ino, dev;
    unsigned nlink;
    short level;
    unsigned short info, flags, instr;
    struct a64_stat* statp;
    char name[1];
} FTSENT;
typedef struct FTS FTS;
FTS* fts_open(char* const*, int, int (*)(const FTSENT**, const FTSENT**));
FTSENT* fts_read(FTS*);
int fts_close(FTS*);

static int g_fts_compares;
static int fts_by_name(const FTSENT** a, const FTSENT** b) {
    ++g_fts_compares;
    return strcmp((*a)->name, (*b)->name);
}

// Walks `dir` (FTS_PHYSICAL, sorted by a guest comparator) and returns 1 when
// `name` was found with the size stat() gives it, in arm64's struct stat.
EXPORT int arm64_fts(const char* dir, const char* name) {
    char* roots[] = {(char*)dir, 0};
    FTS* fts = fts_open(roots, 0x10, fts_by_name);
    if (!fts) return -1;
    int found = 0;
    for (FTSENT* e; (e = fts_read(fts));) {
        if (e->level != 1 || strcmp(e->name, name) != 0) continue;
        struct a64_stat st;
        found = e->info == 8 && stat(e->path, &st) == 0 && st.size > 0 && e->statp->size == st.size &&
                (e->statp->mode & 0170000) == 0100000;
    }
    fts_close(fts);
    return found && g_fts_compares > 0;
}

// stat looked up with dlsym, as libraries that avoid import hooks do (Alibaba's SecurityGuard): it must
// be the same arm64 wrapper the import binds to, which writes 128 bytes, not the shim's x86_64 one (144).
void* dlsym(void*, const char*);
void* dlopen(const char*, int);
EXPORT int arm64_dlsym_stat(const char* path) {
    void* handles[2] = {0, dlopen("libc.so", 0)};
    int ok = 0;
    for (int i = 0; i < 2; ++i) {
        int (*fn)(const char*, struct a64_stat*) = (int (*)(const char*, struct a64_stat*))dlsym(handles[i], "stat");
        struct { struct a64_stat st; unsigned long canary[4]; } buf;
        memset(&buf, 0x5a, sizeof buf);
        if (!fn || fn(path, &buf.st) != 0) return -1 - i;
        int intact = 1;
        for (int k = 0; k < 4; ++k) intact &= buf.canary[k] == 0x5a5a5a5a5a5a5a5aul;
        ok += intact && buf.st.size > 0 && (buf.st.mode & 0170000) == 0100000;
    }
    return ok;
}

// fdsan's error level through dlsym(dlopen("libc.so")), as Provision Home's liba4xsignal does on
// API 30+ (#360): it calls android_fdsan_set_error_level without checking the pointer. 3 when the
// level starts DISABLED and set returns the previous one.
EXPORT int arm64_fdsan(void) {
    void* libc = dlopen("libc.so", 1);  // RTLD_LAZY, as liba4xsignal
    int (*get_level)(void) = (int (*)(void))dlsym(libc, "android_fdsan_get_error_level");
    int (*set_level)(int) = (int (*)(int))dlsym(libc, "android_fdsan_set_error_level");
    if (!get_level || !set_level) return -1;
    int ok = 0;
    ok |= (get_level() == 0 && set_level(1) == 0) << 0;
    ok |= (get_level() == 1 && set_level(0) == 1) << 1;
    return ok;
}

// WebRTC's interface listing on Android (rtc::getifaddrs, ifaddrs_android.cc), as Provision Home's
// libjingle_peerconnection_so does it (#360): an RTM_GETADDR dump sent with send() over a
// NETLINK_ROUTE socket and read with recv() in 4096-byte reads, then if_indextoname and SIOCGIFFLAGS
// for each address. Returns the number of addresses when every step worked, each name resolved, each
// interface is up and running and the count is libc getifaddrs' count; a negative step number
// otherwise. *unsupported is 1 when another request got NLMSG_ERROR EOPNOTSUPP.
typedef long ssize_t;
int socket(int, int, int);
ssize_t send(int, const void*, size_t, int);
ssize_t recv(int, void*, size_t, int);
int ioctl(int, int, ...);
int close(int);
char* if_indextoname(unsigned, char*);
struct a64_ifaddrs {
    struct a64_ifaddrs* next;
    char* name;
    unsigned flags;
    struct { unsigned short family; } *addr;
    void *netmask, *broadaddr, *data;
};
int getifaddrs(struct a64_ifaddrs**);
void freeifaddrs(struct a64_ifaddrs*);
struct nl_hdr { unsigned len; unsigned short type, flags; unsigned seq, pid; };
struct nl_req { struct nl_hdr h; unsigned char family, prefixlen, flags, scope; unsigned index; };

static int one_address(const struct nl_hdr* h) {
    const unsigned char* m = (const unsigned char*)(h + 1);  // ifaddrmsg
    const unsigned family = m[0], index = *(const unsigned*)(m + 4);
    int found = 0;
    for (unsigned at = sizeof *h + 8; at + 4 <= h->len;) {
        const unsigned short* rta = (const unsigned short*)((const char*)h + at);
        if (rta[0] < 4) return -7;
        // What WebRTC takes: IFA_LOCAL for IPv4, IFA_ADDRESS for IPv6.
        if ((family == 2 && rta[1] == 2 && rta[0] == 8) || (family == 10 && rta[1] == 1 && rta[0] == 20)) found = 1;
        at += (rta[0] + 3) & ~3u;
    }
    if (!found) return -14;
    char name[16];
    if (!if_indextoname(index, name)) return -8;
    struct { char name[16]; short flags; char pad[22]; } ifr;
    memset(&ifr, 0, sizeof ifr);
    memcpy(ifr.name, name, sizeof name);
    const int s = socket(2, 2, 0);
    const int r = s < 0 ? -1 : ioctl(s, 0x8913, &ifr);  // SIOCGIFFLAGS
    close(s);
    if (r != 0) return -9;
    return (ifr.flags & 0x41) == 0x41 ? 1 : -10;  // IFF_UP | IFF_RUNNING: WebRTC skips the others
}

EXPORT int arm64_netlink_ifaddrs(int* unsupported) {
    const int fd = socket(16, 3, 0);  // AF_NETLINK, SOCK_RAW, NETLINK_ROUTE
    if (fd < 0) return -1;
    struct nl_req req;
    memset(&req, 0, sizeof req);
    req.h.len = sizeof req;
    req.h.type = 22;      // RTM_GETADDR
    req.h.flags = 0x301;  // NLM_F_REQUEST | NLM_F_ROOT | NLM_F_MATCH, as WebRTC asks
    req.h.seq = 1;
    if (send(fd, &req, req.h.len, 0) != (ssize_t)req.h.len) return -2;
    static char buf[4096];
    int addresses = 0, done = 0;
    while (!done) {
        const ssize_t n = recv(fd, buf, sizeof buf, 0);
        if (n <= 0) return -3;
        for (ssize_t at = 0; at + (ssize_t)sizeof(struct nl_hdr) <= n && !done;) {
            const struct nl_hdr* h = (const struct nl_hdr*)(buf + at);
            if (h->len < sizeof *h || at + h->len > (unsigned long)n) return -4;
            if (h->seq != 1) return -5;
            if (h->type == 3) {  // NLMSG_DONE
                done = 1;
            } else if (h->type == 2) {  // NLMSG_ERROR
                return -6;
            } else if (h->type == 20) {  // RTM_NEWADDR
                const int r = one_address(h);
                if (r < 0) return r;
                addresses += r;
            }
            at += (h->len + 3) & ~3u;
        }
    }
    memset(&req, 0, sizeof req);
    req.h.len = sizeof req;
    req.h.type = 26;  // RTM_GETROUTE without NLM_F_DUMP: not answered here, an error must come back
    req.h.flags = 1;
    req.h.seq = 2;
    char small[256];
    *unsupported = send(fd, &req, req.h.len, 0) == (ssize_t)req.h.len && recv(fd, small, sizeof small, 0) >= 36 &&
                   ((struct nl_hdr*)small)->type == 2 && *(int*)(small + 16) == -95;
    close(fd);
    struct a64_ifaddrs* list = 0;
    if (getifaddrs(&list) != 0) return -12;
    int expected = 0;
    for (struct a64_ifaddrs* i = list; i; i = i->next) expected += i->addr && (i->addr->family == 2 || i->addr->family == 10);
    freeifaddrs(list);
    return addresses == expected ? addresses : -13;
}

struct cleanup_t { struct cleanup_t* prev; void (*routine)(void*); void* arg; };
void __pthread_cleanup_push(struct cleanup_t*, void (*)(void*), void*);
void __pthread_cleanup_pop(struct cleanup_t*, int);
void pthread_exit(void*) __attribute__((noreturn));
static int g_cleanup_sum;
static void cleanup_add(void* arg) { g_cleanup_sum = g_cleanup_sum * 10 + (int)(long)arg; }
static void* cleanup_thread(void* arg) {
    (void)arg;
    struct cleanup_t a, b;
    __pthread_cleanup_push(&a, cleanup_add, (void*)1);
    __pthread_cleanup_push(&b, cleanup_add, (void*)2);
    __pthread_cleanup_pop(&b, 1);
    pthread_exit((void*)3);
}
// 2 (popped with execute), then 1 (run by pthread_exit), then 3 joined: 213.
EXPORT int arm64_cleanup(void) {
    pthread_t t;
    void* r = 0;
    g_cleanup_sum = 0;
    if (pthread_create(&t, 0, cleanup_thread, 0) || pthread_join(t, &r)) return -1;
    return g_cleanup_sum * 10 + (int)(long)r;
}

// ---- libc++abi's abort_message, short of the abort ---------------------------------
// What NDK libc++abi does before abort() when a C++ exception goes uncaught:
// format the message, hand it to android_set_abort_message, then
// openlog("libc++abi", 0, 0), syslog, closelog. The shim's no-op stood for
// vsyslog too, so the bridge took openlog's third argument (0) for a va_list
// and the host crashed reading 0x18 (Bank Leumi, under Bugsnag).
static int abort_tail(const char* fmt, ...) {
    char* buffer = 0;
    va_list ap;
    va_start(ap, fmt);
    int n = vasprintf(&buffer, fmt, ap);
    va_end(ap);
    if (n < 0 || !buffer) return -1;
    android_set_abort_message(buffer);
    openlog("libc++abi", 0, 0);
    syslog(2, "%s", buffer);
    va_start(ap, fmt);
    vsyslog(2, fmt, ap);
    va_end(ap);
    closelog();
    int ok = strcmp(buffer, "terminating due to uncaught exception of type E: what") == 0;
    free(buffer);
    return ok ? 1 : -2;
}

EXPORT int arm64_abort_tail(void) {
    return abort_tail("terminating due to uncaught exception of type %s: %s", "E", "what");
}

// ---- raw system calls -------------------------------------------------------------
// Protection libraries (Leumi's libe689.so) make their calls as raw SVCs, by
// arm64's numbers, so that nothing hooking libc sees them; others go through
// syscall(). Each check is one bit of the result, so the test names a failure.
long syscall(long, ...);
int getpid(void);
int gettid(void);
int getuid(void);
struct a64_timespec { long tv_sec, tv_nsec; };
struct a64_utsname { char sysname[65], nodename[65], release[65], version[65], machine[65], domainname[65]; };

static long svc6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a0;
    register long x1 __asm__("x1") = a1;
    register long x2 __asm__("x2") = a2;
    register long x3 __asm__("x3") = a3;
    register long x4 __asm__("x4") = a4;
    register long x5 __asm__("x5") = a5;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory");
    return x0;
}

EXPORT int arm64_raw_syscalls(void) {
    int bits = 0;
    // SVC 222 mmap (1 MB, read/write, MAP_PRIVATE | MAP_ANONYMOUS), 226 mprotect, 215 munmap.
    char* p = (char*)svc6(222, 0, 1 << 20, 3, 0x22, -1, 0);
    if (p && (unsigned long)p < (unsigned long)-4096L) {
        p[0] = 1;
        p[(1 << 20) - 1] = 2;
        if (p[1 << 19] == 0) bits |= 1;
        if (svc6(226, (long)p, 65536, 1, 0, 0, 0) == 0) bits |= 2;
        if (svc6(215, (long)p, 1 << 20, 0, 0, 0, 0) == 0) bits |= 4;
    }
    // The same three through the syscall() import: six arguments, the sixth on the bridge's stack.
    char* q = (char*)syscall(222, 0L, 65536L, 3L, 0x22L, -1L, 0L);
    if (q && q != (char*)-1) {
        q[65535] = 5;
        if (syscall(226, q, 65536L, 1L) == 0 && syscall(215, q, 65536L) == 0) bits |= 8;
    }
    if (svc6(172, 0, 0, 0, 0, 0, 0) == getpid() && svc6(178, 0, 0, 0, 0, 0, 0) == gettid()) bits |= 16;
    if (svc6(174, 0, 0, 0, 0, 0, 0) == getuid()) bits |= 32;
    struct a64_timespec ts = {0, 1000000};
    if (svc6(101, (long)&ts, 0, 0, 0, 0, 0) == 0) bits |= 64;
    struct a64_utsname u;
    if (svc6(160, (long)&u, 0, 0, 0, 0, 0) == 0 && strcmp(u.sysname, "Linux") == 0) bits |= 128;
    // A call the shim does not have: -ENOSYS in x0, as a kernel without it answers.
    if (svc6(9999, 0, 0, 0, 0, 0, 0) == -38) bits |= 256;
    return bits;
}

// ---- code past what is code already -------------------------------------------------
// A self-unpacking library makes executable a range that starts in its own code and goes past it, and
// decompresses code there (ijiami's libijm-emulator.so). Two pages mapped read/write; the first made
// executable alone, then both: the second is code too. Returns the second page, for the host to ask.
EXPORT void* arm64_exec_past_code(void) {
    char* p = (char*)svc6(222, 0, 8192, 3, 0x22, -1, 0);
    if (!p || (unsigned long)p >= (unsigned long)-4096L) return 0;
    if (svc6(226, (long)p, 4096, 5, 0, 0, 0) != 0) return 0;
    if (svc6(226, (long)p, 8192, 5, 0, 0, 0) != 0) return 0;
    return p + 4096;
}

// ---- host code is not the guest's -------------------------------------------------
// On Android a library that hooks libc mprotects libc's text writable and executable. Here libc is the
// host's x86_64 code (arm64_abi.cpp, host_code.h), which the bridge must neither run as arm64 nor let be
// overwritten. `code` is a host function, `data` a string in the host's .rdata (Facebook's force_dlopen
// writes its trampoline over such a string, which must keep working). One bit per check.
int mprotect(void*, size_t, int);
void* mmap(void*, size_t, int, int, int, long);

EXPORT int arm64_host_code(void* code, void* data) {
    int bits = 0;
    char* page = (char*)((unsigned long)code & ~4095UL);
    *__errno() = 0;
    if (mprotect(page, 4096, 7) == -1 && *__errno() == 13) bits |= 1;  // RWX: EACCES
    *__errno() = 0;
    if (mprotect(page, 4096, 1) == -1 && *__errno() == 13) bits |= 2;  // PROT_READ: would stop the host
    if (svc6(226, (long)page, 4096, 7, 0, 0, 0) == -13) bits |= 4;      // the raw call: -EACCES
    if (mprotect(page, 4096, 5) == 0) bits |= 8;                         // PROT_READ | PROT_EXEC: what it is
    *__errno() = 0;
    if (mmap(page, 4096, 7, 0x32, -1, 0) == (void*)-1 && *__errno() == 13) bits |= 16;  // MAP_FIXED over it
    char* rdata = (char*)((unsigned long)data & ~4095UL);
    if (mprotect(rdata, 4096, 5) == 0 && mprotect(rdata, 4096, 1) == 0) bits |= 32;
    return bits;
}

// The raw table's further calls and the stubs that misreported, each by the kernel's convention as its man
// page gives it (getcwd(2), getpriority(2), clock_nanosleep(2), rt_sigaction(2), mremap(2), ptrace(2)...).
struct a64_ksigaction { void* handler; unsigned long flags; void* restorer; unsigned long mask; };
struct a64_epoll_event { unsigned events; unsigned long data; };  // 16 bytes on arm64
struct a64_rlimit { unsigned long cur, max; };
static void a64_handler(int sig) { (void)sig; }

EXPORT int arm64_raw_syscalls2(const char* dir) {
    int bits = 0;
    // getcwd 17: the length with its NUL, not the pointer.
    char cwd[1024];
    long n = svc6(17, (long)cwd, sizeof cwd, 0, 0, 0, 0);
    if (n > 1 && n == (long)strlen(cwd) + 1) bits |= 1;
    // rt_sigaction 134 / rt_sigprocmask 135: the kernel's struct, read back; a wrong sigsetsize is EINVAL.
    struct a64_ksigaction act = {(void*)a64_handler, 0x10000000 /* SA_RESTART */, 0, 1UL << 9};
    struct a64_ksigaction old = {0, 0, 0, 0};
    if (svc6(134, 10 /* SIGUSR1 */, (long)&act, 0, 8, 0, 0) == 0 &&
        svc6(134, 10, 0, (long)&old, 8, 0, 0) == 0 && old.handler == (void*)a64_handler &&
        old.flags == 0x10000000 && old.mask == (1UL << 9) && svc6(134, 10, 0, (long)&old, 4, 0, 0) == -22) {
        bits |= 2;
    }
    act.handler = 0;  // SIG_DFL again
    act.flags = 0;
    act.mask = 0;
    svc6(134, 10, (long)&act, 0, 8, 0, 0);
    unsigned long set = 1UL << 11, prev = 0, now = 0;  // SIGUSR2
    if (svc6(135, 0 /* SIG_BLOCK */, (long)&set, (long)&prev, 8, 0, 0) == 0 &&
        svc6(135, 0, 0, (long)&now, 8, 0, 0) == 0 && (now & (1UL << 11)) &&
        svc6(135, 2 /* SIG_SETMASK */, (long)&prev, 0, 8, 0, 0) == 0) {
        bits |= 4;
    }
    // getpriority 141 returns 20 - nice; setpriority 140 sets the calling thread's.
    if (svc6(140, 0, 0, 10, 0, 0, 0) == 0 && svc6(141, 0, 0, 0, 0, 0, 0) == 10 &&
        svc6(140, 0, 0, 0, 0, 0, 0) == 0 && svc6(141, 0, 0, 0, 0, 0, 0) == 20) {
        bits |= 8;
    }
    // clock_nanosleep 115 with a bad timespec: -EINVAL (it was +22).
    struct a64_timespec bad = {0, 2000000000L};
    if (svc6(115, 1, 0, (long)&bad, 0, 0, 0) == -22) bits |= 16;
    // openat 56 relative to a directory descriptor, O_DIRECTORY by arm64's value (040000).
    long dfd = svc6(56, -100, (long)dir, 040000, 0, 0, 0);
    if (dfd >= 0) {
        long fd = svc6(56, dfd, (long)"raw_openat.txt", 0101 /* O_WRONLY | O_CREAT */, 0644, 0, 0);
        if (fd >= 0 && svc6(64, fd, (long)"x", 1, 0, 0, 0) == 1 && svc6(83, fd, 0, 0, 0, 0, 0) == 0 &&
            svc6(32, fd, 2 /* LOCK_EX */, 0, 0, 0, 0) == 0 && svc6(32, fd, 8 /* LOCK_UN */, 0, 0, 0, 0) == 0 &&
            svc6(57, fd, 0, 0, 0, 0, 0) == 0 &&
            svc6(38, dfd, (long)"raw_openat.txt", dfd, (long)"raw_renamed.txt", 0, 0) == 0 &&
            svc6(35, dfd, (long)"raw_renamed.txt", 0, 0, 0, 0) == 0) {
            bits |= 32;
        }
        // O_DIRECTORY on a file is ENOTDIR (as x86_64's O_DIRECT it was ignored).
        long f2 = svc6(56, dfd, (long)"raw_file.txt", 0101, 0644, 0, 0);
        if (f2 >= 0) svc6(57, f2, 0, 0, 0, 0, 0);
        if (svc6(56, dfd, (long)"raw_file.txt", 040000, 0, 0, 0) == -20) bits |= 64;
        svc6(35, dfd, (long)"raw_file.txt", 0, 0, 0, 0);
        svc6(57, dfd, 0, 0, 0, 0, 0);
    }
    // epoll 20/21/22 with arm64's 16-byte event, on an eventfd 19 made readable.
    long ep = svc6(20, 0, 0, 0, 0, 0, 0), ev = svc6(19, 0, 0, 0, 0, 0, 0);
    if (ep >= 0 && ev >= 0) {
        struct a64_epoll_event in = {1 /* EPOLLIN */, 0x1122334455667788UL}, out[2] = {{0, 0}, {0, 0}};
        unsigned long one = 1;
        if (svc6(21, ep, 1 /* ADD */, ev, (long)&in, 0, 0) == 0 && svc6(64, ev, (long)&one, 8, 0, 0, 0) == 8 &&
            svc6(22, ep, (long)out, 2, 1000, 0, 8) == 1 && out[0].data == 0x1122334455667788UL) {
            bits |= 128;
        }
        svc6(57, ev, 0, 0, 0, 0, 0);
        svc6(57, ep, 0, 0, 0, 0, 0);
    }
    // getrlimit 163, getcpu 168, timerfd 85/87, memfd_create 279, mlock 228/229, mlockall 230 = ENOMEM.
    struct a64_rlimit rl = {0, 0};
    unsigned cpu = 0xffffffffu, node = 0xffffffffu;
    if (svc6(163, 7 /* RLIMIT_NOFILE */, (long)&rl, 0, 0, 0, 0) == 0 && rl.cur > 0 &&
        svc6(168, (long)&cpu, (long)&node, 0, 0, 0, 0) == 0 && cpu < 4096 && node < 64) {
        bits |= 256;
    }
    long tfd = svc6(85, 1 /* CLOCK_MONOTONIC */, 0, 0, 0, 0, 0);
    struct a64_timespec its[2];
    if (tfd >= 0 && svc6(87, tfd, (long)its, 0, 0, 0, 0) == 0) bits |= 512;
    if (tfd >= 0) svc6(57, tfd, 0, 0, 0, 0, 0);
    long mfd = svc6(279, (long)"raw", 0, 0, 0, 0, 0);
    if (mfd >= 0 && svc6(46, mfd, 8192, 0, 0, 0, 0) == 0) bits |= 1024;
    if (mfd >= 0) svc6(57, mfd, 0, 0, 0, 0, 0);
    char* page = (char*)svc6(222, 0, 65536, 3, 0x22, -1, 0);
    if ((unsigned long)page < (unsigned long)-4096L) {
        page[0] = 1;
        if (svc6(228, (long)page, 4096, 0, 0, 0, 0) == 0 && svc6(229, (long)page, 4096, 0, 0, 0, 0) == 0 &&
            svc6(284, (long)page, 4096, 2, 0, 0, 0) == -22 && svc6(230, 1, 0, 0, 0, 0, 0) == -12 &&
            svc6(231, 0, 0, 0, 0, 0, 0) == 0) {
            bits |= 2048;
        }
        // mincore 232: the touched page is resident; an address off a page is EINVAL.
        unsigned char vec[16];
        if (svc6(232, (long)page, 4096, (long)vec, 0, 0, 0) == 0 && vec[0] == 1 &&
            svc6(232, (long)page + 1, 4096, (long)vec, 0, 0, 0) == -22) {
            bits |= 4096;
        }
        // mremap 216: moved (MREMAP_MAYMOVE) with its bytes, the old range gone.
        page[4095] = 7;
        char* moved = (char*)svc6(216, (long)page, 65536, 4 * 65536 + 4096, 1, 0, 0);
        if ((unsigned long)moved < (unsigned long)-4096L && moved[0] == 1 && moved[4095] == 7) {
            moved[4 * 65536] = 9;
            bits |= 8192;
            svc6(215, (long)moved, 4 * 65536 + 4096, 0, 0, 0, 0);
        } else {
            svc6(215, (long)page, 65536, 0, 0, 0, 0);
        }
    }
    // ptrace 117: PTRACE_TRACEME is refused as on a device (EACCES), a tracee it does not have is ESRCH.
    if (svc6(117, 0, 0, 0, 0, 0, 0) == -13 && svc6(117, 2 /* PEEKDATA */, 12345, 0, 0, 0, 0) == -3) bits |= 16384;
    // xattrs 5-16: ENOTSUP from a file system without them, not ENOSYS.
    if (svc6(8, (long)dir, (long)"user.x", 0, 0, 0, 0) == -95) bits |= 32768;
    return bits;
}

// set_tid_address 96: the word is cleared when the thread ends.
static volatile int g_clear_tid_word = 0;
static void* tid_thread(void* arg) {
    (void)arg;
    g_clear_tid_word = 1234;
    long tid = svc6(96, (long)&g_clear_tid_word, 0, 0, 0, 0, 0);
    return (void*)(tid > 0 ? 1L : 0L);
}
EXPORT int arm64_set_tid_address(void) {
    pthread_t t;
    void* r = 0;
    if (pthread_create(&t, 0, tid_thread, 0) || pthread_join(t, &r)) return -1;
    return (r == (void*)1L ? 1 : 0) + (g_clear_tid_word == 0 ? 2 : 0);
}

// The auxiliary vector arm64 code is given (arm64_abi.cpp's getauxval, /proc/self/auxv): the
// translator's CPU, not the host's -- AT_HWCAP HWCAP_FP | HWCAP_ASIMD, AT_HWCAP2 0, AT_PLATFORM
// "aarch64" -- the same by getauxval, by raw SVC openat/read and by fopen, AT_NULL last. One bit each.
unsigned long getauxval(unsigned long type);
typedef struct __sFILE FILE;
FILE* fopen(const char*, const char*);
size_t fread(void*, size_t, size_t, FILE*);
int fclose(FILE*);
int memcmp(const void*, const void*, size_t);

EXPORT int arm64_auxv(void) {
    int bits = 0;
    if (getauxval(16) == 3) bits |= 1;   // AT_HWCAP
    if (getauxval(26) == 0) bits |= 2;   // AT_HWCAP2
    const char* platform = (const char*)getauxval(15);
    if (platform && strcmp(platform, "aarch64") == 0) bits |= 4;
    if (getauxval(6) == 4096) bits |= 8;  // AT_PAGESZ
    unsigned long v[128];
    long fd = svc6(56, -100 /* AT_FDCWD */, (long)"/proc/self/auxv", 0, 0, 0, 0);
    long n = 0, r;
    if (fd >= 0) {
        while (n < (long)sizeof v && (r = svc6(63, fd, (long)v + n, (long)sizeof v - n, 0, 0, 0)) > 0) n += r;
        svc6(57, fd, 0, 0, 0, 0, 0);
    }
    if (n > 0 && n % 16 == 0) {
        const long pairs = n / 16;
        if (v[2 * (pairs - 1)] == 0) bits |= 16;  // AT_NULL last
        int same = 1;
        for (long i = 0; i + 1 < pairs; ++i) {
            if (getauxval(v[2 * i]) != v[2 * i + 1]) same = 0;
        }
        if (same) bits |= 32;
    }
    FILE* f = fopen("/proc/self/auxv", "r");
    if (f) {
        unsigned long w[128];
        const size_t got = fread(w, 1, sizeof w, f);
        fclose(f);
        if (got == (size_t)n && n > 0 && memcmp(w, v, got) == 0) bits |= 64;
    }
    return bits;
}
