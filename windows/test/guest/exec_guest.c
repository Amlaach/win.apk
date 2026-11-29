/*
 * exec_guest.c -- the Android program winapk-exec-test starts as a child process (an x86_64 PIE
 * executable, built by build_guest.sh with no NDK: its _start is crtbegin's, below, calling
 * __libc_init as Android's does).
 *
 * It writes "argc=<n>", each argument, and the variable WINAPK_EXEC_TEST to stdout, a line to
 * stderr, then copies stdin to stdout upper-cased, and exits with 7 (or with the number its first
 * argument after argv[0] gives, "exit=N").
 *
 * The process group test's programs: "spawn <path>" starts <path> "hold" (a daemon), writes
 * "daemon=<its pid>" and exits 0 at once; "hold" sleeps until it is ended.
 */
typedef unsigned long size_t;
typedef long ssize_t;

extern ssize_t write(int fd, const void* buf, size_t n);
extern ssize_t read(int fd, void* buf, size_t n);
extern char* getenv(const char* name);
extern size_t strlen(const char* s);
extern unsigned sleep(unsigned seconds);
extern int posix_spawn(int* pid, const char* path, const void* actions, const void* attrs, char* const* argv,
                       char* const* envp);
extern void __libc_init(void* raw_args, void (*onexit)(void), int (*slingshot)(int, char**, char**),
                        void* structors);

static void put(int fd, const char* s) { write(fd, s, strlen(s)); }

static int number(const char* s) {
    int n = 0;
    while (*s >= '0' && *s <= '9') n = n * 10 + (*s++ - '0');
    return n;
}

static int same(const char* a, const char* b) {
    while (*a && *a == *b) ++a, ++b;
    return *a == *b;
}

int main(int argc, char** argv, char** envp) {
    if (argc > 1 && same(argv[1], "hold")) {
        for (;;) sleep(60);
    }
    if (argc > 2 && same(argv[1], "spawn")) {
        char* args[] = {argv[2], (char*)"hold", 0};
        int pid = 0;
        if (posix_spawn(&pid, argv[2], 0, 0, args, envp) != 0) return 1;
        char digits[16];
        int n = 15;
        digits[n] = 0;
        do {
            digits[--n] = (char)('0' + pid % 10);
            pid /= 10;
        } while (pid && n);
        put(1, "daemon=");
        put(1, digits + n);
        put(1, "\n");
        return 0;
    }
    char digits[4] = {(char)('0' + argc % 10), '\n', 0, 0};
    put(1, "argc=");
    put(1, digits);
    for (int i = 0; i < argc; ++i) {
        put(1, "argv:");
        put(1, argv[i]);
        put(1, "\n");
    }
    const char* v = getenv("WINAPK_EXEC_TEST");
    put(1, "env:");
    put(1, v ? v : "(none)");
    put(1, "\n");
    put(2, "to stderr\n");
    char buf[256];
    ssize_t n;
    while ((n = read(0, buf, sizeof buf)) > 0) {
        for (ssize_t i = 0; i < n; ++i) {
            if (buf[i] >= 'a' && buf[i] <= 'z') buf[i] = (char)(buf[i] - 'a' + 'A');
        }
        write(1, buf, (size_t)n);
    }
    if (argc > 1 && argv[1][0] == 'e' && argv[1][1] == 'x' && argv[1][4] == '=') return number(argv[1] + 5);
    return 7;
}

static void* structors[3];

__attribute__((used)) static void start_main(void* raw_args) { __libc_init(raw_args, 0, main, structors); }

__asm__(
    ".text\n"
    ".globl _start\n"
    "_start:\n"
    "    xorl %ebp, %ebp\n"
    "    movq %rsp, %rdi\n"
    "    andq $-16, %rsp\n"
    "    call start_main\n"
    "    hlt\n");
