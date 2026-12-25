/* SPDX-License-Identifier: MIT */
/*
 * The marker library, and the native half of the measurement.
 *
 * Two jobs:
 *
 *  1. The APK needs a native library under lib/arm64-v8a/ so that installd
 *     picks arm64-v8a as the app's primary ABI: an APK with no native
 *     library is an x86_64 app on this port, and an x86_64 app never gets
 *     the native bridge (art/runtime/runtime.cc:1282), so it never gets
 *     os.arch from the bridge either.  A real game always has native
 *     libraries; this makes the probe the same shape as a game.
 *
 *  2. The native half reads and writes android.os.Build's static fields
 *     through JNI -- the way the detector reads them (ACE's own string
 *     table names "android/os/Build" together with the field names
 *     HARDWARE, CPU_ABI and CPU_ABI2 in one function).  Reading the fields
 *     from Java and from JNI in the same process is what shows whether a
 *     rewrite is visible to a native reader.
 *
 *     The names it reads are the ones the layered-spoofing plan's verdict
 *     table uses -- CPU_ABI, CPU_ABI2, HARDWARE, TYPE, FINGERPRINT and
 *     Build$VERSION's SDK_INT -- so a row of that table can be read off
 *     this reader without translating.
 *
 * It has no dependencies at all, so it links with -nostdlib and loads under
 * the translator without needing anything from the guest's libc.
 */
#include <jni.h>
#include <stddef.h>
#include <stdint.h>

#include <vulkan/vulkan.h>

/*
 * dlopen and dlsym, WEAK.
 *
 * This library has no dependency at all (-nostdlib), so these two are
 * resolved from the process's own libc when it is there and are simply
 * absent when it is not.  A weak symbol that is not found is a null
 * pointer, not a failed load, so the rest of the measurement still runs.
 */
extern void* dlopen(const char* filename, int flags) __attribute__((weak));
extern void* dlsym(void* handle, const char* symbol) __attribute__((weak));

#define AOPC_RTLD_NOW  2
#define AOPC_RTLD_LOCAL 0

/* The marker: the APK's reason to exist as an arm64 app. */
int aopc_osarch_probe_marker(void) {
    return 20261123;
}

/* ------------------------------------------------------------------ */
/* helpers                                                             */
/* ------------------------------------------------------------------ */

static void append(char* buf, int size, const char* text) {
    int used = 0;
    while (used < size && buf[used]) used++;
    int i = 0;
    while (text[i] && used + 1 < size) {
        buf[used++] = text[i++];
    }
    buf[used] = '\0';
}

/* An int, as text.  There is no libc here (-nostdlib), so the digits are
 * made by hand. */
static void append_int(char* buf, int size, int value) {
    char text[16];
    int n = 0;
    unsigned int digits;
    if (value < 0) {
        text[n++] = '-';
        digits = (unsigned int)(-(value + 1)) + 1u;
    } else {
        digits = (unsigned int)value;
    }
    if (digits == 0) {
        text[n++] = '0';
    } else {
        char reverse[12];
        int r = 0;
        while (digits > 0 && r < (int)sizeof(reverse)) {
            reverse[r++] = (char)('0' + (digits % 10));
            digits /= 10;
        }
        while (r > 0) text[n++] = reverse[--r];
    }
    text[n] = '\0';
    append(buf, size, text);
}

static jclass find_build(JNIEnv* env) {
    jclass build = (*env)->FindClass(env, "android/os/Build");
    if (build == NULL) {
        (*env)->ExceptionClear(env);
    }
    return build;
}

/* ------------------------------------------------------------------ */
/* the read: what a native reader sees                                  */
/* ------------------------------------------------------------------ */

JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeReadBuild(JNIEnv* env, jclass cls) {
    char buf[1024];
    buf[0] = '\0';

    jclass build = find_build(env);
    if (build == NULL) {
        return (*env)->NewStringUTF(env, "no android/os/Build");
    }

    /* The names are the spec's names, so a row of the verdict table can be
     * read off this line without translating. */
    static const char* names[] = {"CPU_ABI", "CPU_ABI2", "HARDWARE", "TYPE", "FINGERPRINT"};
    for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); i++) {
        jfieldID fid = (*env)->GetStaticFieldID(env, build, names[i], "Ljava/lang/String;");
        if (fid == NULL) {
            (*env)->ExceptionClear(env);
            append(buf, sizeof(buf), names[i]);
            append(buf, sizeof(buf), "=<no field> ");
            continue;
        }
        jstring value = (jstring)(*env)->GetStaticObjectField(env, build, fid);
        const char* text = "(null)";
        const char* chars = NULL;
        if (value != NULL) {
            chars = (*env)->GetStringUTFChars(env, value, NULL);
            if (chars != NULL) {
                text = chars;
            }
        }
        append(buf, sizeof(buf), names[i]);
        append(buf, sizeof(buf), "=");
        append(buf, sizeof(buf), text);
        append(buf, sizeof(buf), " ");
        if (chars != NULL) {
            (*env)->ReleaseStringUTFChars(env, value, chars);
        }
    }

    /* SDK_INT is an int, and it lives on Build$VERSION. */
    jclass version = (*env)->FindClass(env, "android/os/Build$VERSION");
    if (version == NULL) {
        (*env)->ExceptionClear(env);
        append(buf, sizeof(buf), "SDK_INT=<no class> ");
    } else {
        jfieldID sdk = (*env)->GetStaticFieldID(env, version, "SDK_INT", "I");
        if (sdk == NULL) {
            (*env)->ExceptionClear(env);
            append(buf, sizeof(buf), "SDK_INT=<no field> ");
        } else {
            append(buf, sizeof(buf), "SDK_INT=");
            append_int(buf, sizeof(buf), (int)(*env)->GetStaticIntField(env, version, sdk));
            append(buf, sizeof(buf), " ");
        }
    }

    /* SUPPORTED_ABIS is an array, not a string. */
    jfieldID abis = (*env)->GetStaticFieldID(env, build, "SUPPORTED_ABIS", "[Ljava/lang/String;");
    if (abis != NULL) {
        jobjectArray array = (jobjectArray)(*env)->GetStaticObjectField(env, build, abis);
        if (array != NULL) {
            append(buf, sizeof(buf), "SUPPORTED_ABIS=[");
            jsize n = (*env)->GetArrayLength(env, array);
            for (jsize i = 0; i < n; i++) {
                jstring item = (jstring)(*env)->GetObjectArrayElement(env, array, i);
                const char* chars = item ? (*env)->GetStringUTFChars(env, item, NULL) : NULL;
                if (i) append(buf, sizeof(buf), ",");
                append(buf, sizeof(buf), chars ? chars : "(null)");
                if (chars) (*env)->ReleaseStringUTFChars(env, item, chars);
            }
            append(buf, sizeof(buf), "] ");
        }
    } else {
        (*env)->ExceptionClear(env);
        append(buf, sizeof(buf), "SUPPORTED_ABIS=<no field> ");
    }

    return (*env)->NewStringUTF(env, buf);
}

/* ------------------------------------------------------------------ */
/* the maps: what the guest sees                                        */
/* ------------------------------------------------------------------ */

/* Linux syscall numbers, per ISA.  The library is built with -nostdlib, so
 * there is no libc to call and the syscalls are made directly.  That is the
 * point of this reader: the call goes through the translator's dispatcher,
 * which is where the module's guest filter sits -- the host's own libc
 * never sees it.
 *
 * The two ISAs disagree about the NUMBERS and about the registers, and the
 * arm64 set is out of bionic's own table
 * (bionic/libc/kernel/uapi/asm-arm64/asm/unistd_64.h).  The arm32 set is
 * the EABI table (asm-arm/unistd_oabi.h), where the numbers are the legacy
 * ones plus 0x400000 (so read is 3 and not 63) and the six-argument calls
 * still fit in r0-r5 with the number in r7.
 */
#if defined(__aarch64__)
#define AOPC_SYS_openat 56
#define AOPC_SYS_read   63
#define AOPC_SYS_close  57
#define AOPC_SYS_getdents64 61
/* The rest of the readers below: the numbers are the arm64 ones, out of
 * bionic's own table (bionic/libc/kernel/uapi/asm-arm64/asm/unistd_64.h).
 * arm64 has no access() syscall of its own: access() is faccessat(). */
#define AOPC_SYS_faccessat 48
#define AOPC_SYS_pipe2  59
#define AOPC_SYS_write  64
#define AOPC_SYS_exit_group 94
#define AOPC_SYS_kill   129
#define AOPC_SYS_clone  220
#define AOPC_SYS_execve 221
#define AOPC_SYS_wait4  260
/* arm64 has no dup2; dup3 is the same thing with a flags word. */
#define AOPC_SYS_dup3   24
#define AOPC_SYS_mmap   222
/* O_DIRECTORY on arm64 is 1<<16 (include/uapi/asm-generic/fcntl.h). */
#define AOPC_O_DIRECTORY (1 << 16)
#elif defined(__arm__)
#define AOPC_SYS_openat 322
#define AOPC_SYS_read   3
#define AOPC_SYS_close  6
#define AOPC_SYS_getdents64 217
#define AOPC_SYS_faccessat 325
#define AOPC_SYS_pipe2  293
#define AOPC_SYS_write  4
#define AOPC_SYS_exit_group 248
#define AOPC_SYS_kill   37
#define AOPC_SYS_clone  120
#define AOPC_SYS_execve 11
#define AOPC_SYS_wait4  260
#define AOPC_SYS_dup3   358
/* arm32's mmap is mmap2, and it takes the offset in pages. */
#define AOPC_SYS_mmap   192
/* O_DIRECTORY on arm32 is 0x4000 (include/uapi/asm-generic/fcntl.h). */
#define AOPC_O_DIRECTORY (1 << 14)
#else
#error "the probe is built for arm64 or arm32"
#endif
#define AOPC_AT_FDCWD    (-100)
#define AOPC_O_RDONLY    0
/* O_CLOEXEC: the pipe's write end has to close when the exec succeeds, so
 * that the parent's empty read means "it ran".  Both ISAs use 02000000. */
#define AOPC_O_CLOEXEC  02000000

static long aopc_syscall3(long number, long a, long b, long c) {
#if defined(__aarch64__)
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x8 __asm__("x8") = number;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x8) : "memory");
    return x0;
#else
    register long r0 __asm__("r0") = a;
    register long r1 __asm__("r1") = b;
    register long r2 __asm__("r2") = c;
    register long r7 __asm__("r7") = number;
    __asm__ volatile("svc #0" : "+r"(r0) : "r"(r1), "r"(r2), "r"(r7) : "memory");
    return r0;
#endif
}

/*
 * The process's own /proc/self/maps, read from the guest.
 *
 * The WHOLE file, not the first 40 lines.  A game reads this file from the
 * guest, so this is the reading that matters; the Java reader reads the same
 * path from the host, and the two are compared line by line on the Java side.
 *
 * The first 40 lines of a maps file are the anonymous mappings and the ART
 * cache: they name no library at all, and the measurement that matters -- the
 * translator, the native bridge and the x86_64 runtime -- is far below them.
 * So the whole file comes back, and the Java side does the comparing.
 */
JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeReadMaps(JNIEnv* env, jclass cls) {
    /* 512 KB is enough for the probe's own maps (about 250 KB); a file bigger
     * than that is cut short, and the Java side's reading -- which has no cap --
     * is then longer than this one.  The comparison shows that as a difference,
     * which is what it is. */
    static char buf[512 * 1024];
    long fd;
    long total = 0;

    fd = aopc_syscall3(AOPC_SYS_openat, AOPC_AT_FDCWD,
                       (long)"/proc/self/maps", AOPC_O_RDONLY);
    if (fd < 0) {
        return (*env)->NewStringUTF(env, "openat /proc/self/maps failed");
    }
    while (total < (long)sizeof(buf) - 1) {
        long n = aopc_syscall3(AOPC_SYS_read, fd, (long)(buf + total),
                               (long)(sizeof(buf) - 1 - total));
        if (n <= 0) break;
        total += n;
        buf[total] = '\0';
    }
    aopc_syscall3(AOPC_SYS_close, fd, 0, 0);

    return (*env)->NewStringUTF(env, buf);
}

/* ------------------------------------------------------------------ */
/* the guest's own cpuinfo                                              */
/* ------------------------------------------------------------------ */

/*
 * The guest's /proc/cpuinfo, read through the guest's own syscalls.
 *
 * The translator serves this file to the guest, and it builds it from the
 * HOST's topology: the number of processor blocks is the number of the
 * host's ONLINE cpus, and every block is a copy of the first one.  So the
 * count a guest sees is the port's own core count -- sixteen on this
 * machine -- while the identity claims a tablet with eight.
 *
 * The file is read here so that the number is the guest's own answer and
 * not the host's: the translator intercepts the guest's open, and the host's
 * open of the same path is the real file with the Intel model name in it.
 */
JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeGuestCpuinfo(JNIEnv* env, jclass cls) {
    static char buf[64 * 1024];
    long fd;
    long total = 0;

    fd = aopc_syscall3(AOPC_SYS_openat, AOPC_AT_FDCWD,
                       (long)"/proc/cpuinfo", AOPC_O_RDONLY);
    if (fd < 0) {
        return (*env)->NewStringUTF(env, "openat /proc/cpuinfo failed");
    }
    while (total < (long)sizeof(buf) - 1) {
        long n = aopc_syscall3(AOPC_SYS_read, fd, (long)(buf + total),
                               (long)(sizeof(buf) - 1 - total));
        if (n <= 0) break;
        total += n;
        buf[total] = '\0';
    }
    aopc_syscall3(AOPC_SYS_close, fd, 0, 0);

    return (*env)->NewStringUTF(env, buf);
}

/* ------------------------------------------------------------------ */
/* the port's own files: what the guest sees                            */
/* ------------------------------------------------------------------ */

/* A file, read through the GUEST's own syscalls.
 *
 * The Java side reads the same paths through libc, which is where the
 * module's HOST filter sits; this is the reading that comes through the
 * translator's dispatcher, which is where the GUEST filter sits.  The two
 * are separate answers to the same question, and the difference between
 * them is the measurement.
 *
 * The content comes back whole, but the caller is told how long it is: a
 * mounts table is sixteen kilobytes and the report wants the first lines
 * of it, not all of it. */
static long guest_read_file(const char* path, char* buf, long cap) {
    long fd = aopc_syscall3(AOPC_SYS_openat, AOPC_AT_FDCWD, (long)path, AOPC_O_RDONLY);
    if (fd < 0) return -1;
    long total = 0;
    while (total < cap - 1) {
        long n = aopc_syscall3(AOPC_SYS_read, fd, (long)(buf + total), cap - 1 - total);
        if (n <= 0) break;
        total += n;
        buf[total] = '\0';
    }
    aopc_syscall3(AOPC_SYS_close, fd, 0, 0);
    return total;
}

/* One file, as the guest sees it: the first bytes of it and its length.
 *
 * The format is one line per file: the path, a colon, the length, a
 * colon and the content -- the newlines in the content turned into spaces,
 * so one file is one line and the report stays a document. */
JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeGuestFiles(JNIEnv* env, jclass cls,
                                                      jobjectArray paths) {
    static char buf[8192];
    static char content[4096];
    buf[0] = '\0';

    jsize count = (*env)->GetArrayLength(env, paths);
    for (jsize i = 0; i < count; i++) {
        jstring item = (jstring)(*env)->GetObjectArrayElement(env, paths, i);
        const char* path = item ? (*env)->GetStringUTFChars(env, item, NULL) : NULL;
        if (path == NULL) continue;

        long n = guest_read_file(path, content, sizeof(content) - 1);
        append(buf, sizeof(buf), path);
        append(buf, sizeof(buf), ":");
        append_int(buf, sizeof(buf), (int)n);
        append(buf, sizeof(buf), ":");
        if (n < 0) {
            append(buf, sizeof(buf), "(the guest cannot read it)");
        } else {
            /* The content, with the newlines turned into spaces: one file
             * is one line of the report. */
            long used = 0;
            while (used < (long)n && content[used]) {
                char c = content[used++];
                char one[2];
                one[0] = (c == '\n') ? ' ' : c;
                one[1] = '\0';
                append(buf, sizeof(buf), one);
            }
        }
        append(buf, sizeof(buf), "\n");

        (*env)->ReleaseStringUTFChars(env, item, path);
    }

    return (*env)->NewStringUTF(env, buf);
}

/* The names of a directory, as the guest sees them.
 *
 * The listing is a question about a directory, and the question arrives
 * with a descriptor and not with a path -- so the directory is opened
 * first, and the getdents64 that follows is the one the module's guest
 * filter sits in front of.  The names come back one per line. */
JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeGuestList(JNIEnv* env, jclass cls,
                                                     jstring path) {
    static char buf[8192];
    static char entries[8192];
    buf[0] = '\0';

    const char* dir = path ? (*env)->GetStringUTFChars(env, path, NULL) : NULL;
    if (dir == NULL) return (*env)->NewStringUTF(env, "(no path)");

    /* The listing is a question about a directory, and the kernel's
     * answer does not need O_DIRECTORY: a directory opened read-only is
     * still a directory, and getdents64 works on it.
     *
     * O_DIRECTORY is not used because the translator's own openat refuses
     * it: the guest's open of a directory with the flag came back with
     * EINVAL (measured on the port, 2026-12-05), and a listing that was
     * never opened measures nothing. */
    long fd = aopc_syscall3(AOPC_SYS_openat, AOPC_AT_FDCWD, (long)dir,
                            AOPC_O_RDONLY);
    if (fd < 0) {
        /* The errno comes back with it: "cannot open it" and "cannot open
         * it, errno 13" are different answers, and a report that does not
         * say which one it got cannot be read. */
        append(buf, sizeof(buf), "(the guest cannot open it, errno ");
        append_int(buf, sizeof(buf), (int)-fd);
        append(buf, sizeof(buf), ")");
        (*env)->ReleaseStringUTFChars(env, path, dir);
        return (*env)->NewStringUTF(env, buf);
    }

    /* The dirent, as the kernel fills it: the inode, the offset, the
     * length of the record, the type and the name.  The length is what
     * says where the next record starts. */
    struct aopc_dirent {
        unsigned long d_ino;
        long d_off;
        unsigned short d_reclen;
        unsigned char d_type;
        char d_name[1];
    };

    for (;;) {
        long n = aopc_syscall3(AOPC_SYS_getdents64, fd, (long)entries,
                                (long)sizeof(entries));
        if (n <= 0) break;
        long i = 0;
        while (i < n) {
            struct aopc_dirent* d = (struct aopc_dirent*)(entries + i);
            if (d->d_reclen < 1 || i + (long)d->d_reclen > n) break;
            append(buf, sizeof(buf), d->d_name);
            append(buf, sizeof(buf), "\n");
            i += (long)d->d_reclen;
        }
    }
    aopc_syscall3(AOPC_SYS_close, fd, 0, 0);

    (*env)->ReleaseStringUTFChars(env, path, dir);
    return (*env)->NewStringUTF(env, buf);
}

/* ------------------------------------------------------------------ */
/* the blocker: what the guest must not see                            */
/* ------------------------------------------------------------------ */

/* Is a path there, as the GUEST sees it?
 *
 * The question is asked with faccessat(), which is what access() is on this
 * ABI (arm64 has no access() syscall of its own), and it goes through the
 * translator's dispatcher -- where the module's guest filter sits.
 *
 * The errno comes back with the answer: "not there" and "not there, errno
 * 13" are different answers, and a report that does not say which one it got
 * cannot be read. */
JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeGuestAccess(JNIEnv* env, jclass cls,
                                                        jobjectArray paths) {
    static char buf[4096];
    buf[0] = '\0';

    jsize count = (*env)->GetArrayLength(env, paths);
    for (jsize i = 0; i < count; i++) {
        jstring item = (jstring)(*env)->GetObjectArrayElement(env, paths, i);
        const char* path = item ? (*env)->GetStringUTFChars(env, item, NULL) : NULL;
        if (path == NULL) continue;

        /* faccessat(AT_FDCWD, path, F_OK, 0): the question "is it there?". */
        long rc = aopc_syscall3(AOPC_SYS_faccessat, AOPC_AT_FDCWD, (long)path, 0);
        append(buf, sizeof(buf), path);
        append(buf, sizeof(buf), "=");
        if (rc == 0) {
            append(buf, sizeof(buf), "present");
        } else {
            append(buf, sizeof(buf), "absent(errno ");
            append_int(buf, sizeof(buf), (int)-rc);
            append(buf, sizeof(buf), ")");
        }
        append(buf, sizeof(buf), "\n");

        (*env)->ReleaseStringUTFChars(env, item, path);
    }

    return (*env)->NewStringUTF(env, buf);
}

/* The argv and the envp of the exec below.  They are static because the
 * child needs them after the fork, and the fork child has no allocator of
 * its own to make them with. */
static const char* g_exec_argv[2];
static const char* g_exec_envp[1];

/* Can the guest RUN one of the port's own binaries?
 *
 * This is the hole a path rule does not close: execve() does not go through
 * libc's open(), so a path the module hides from a listing and from an open
 * can still be RUN.  /system/xbin/su is the one that matters -- it is the
 * root binary, and on a phone it is not there at all.
 *
 * The measurement is a fork and an exec: the child runs the binary and the
 * parent is told what happened.  The pipe's write end is close-on-exec, so
 * a successful exec closes it and the parent's read comes back empty --
 * that is how "it ran" is told from "it did not". */
JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeGuestExec(JNIEnv* env, jclass cls,
                                                     jstring path) {
    static char buf[256];
    buf[0] = '\0';

    const char* target = path ? (*env)->GetStringUTFChars(env, path, NULL) : NULL;
    if (target == NULL) return (*env)->NewStringUTF(env, "(no path)");

    int pipefd[2];
    if (aopc_syscall3(AOPC_SYS_pipe2, (long)pipefd, AOPC_O_CLOEXEC, 0) < 0) {
        append(buf, sizeof(buf), "pipe2 failed");
        (*env)->ReleaseStringUTFChars(env, path, target);
        return (*env)->NewStringUTF(env, buf);
    }

    g_exec_argv[0] = target;
    g_exec_argv[1] = NULL;

    /* clone(SIGCHLD): a fork.  The child returns 0, the parent the pid. */
    long child = aopc_syscall3(AOPC_SYS_clone, 17 /* SIGCHLD */, 0, 0);
    if (child < 0) {
        append(buf, sizeof(buf), "clone failed");
        (*env)->ReleaseStringUTFChars(env, path, target);
        return (*env)->NewStringUTF(env, buf);
    }
    if (child == 0) {
        /* The child.  It does not return: it execs, or it says why it could
         * not and it is gone. */
        long rc = aopc_syscall3(AOPC_SYS_execve, (long)target,
                                (long)g_exec_argv, (long)g_exec_envp);
        int err = (int)-rc;
        aopc_syscall3(AOPC_SYS_write, pipefd[1], (long)&err, 4);
        aopc_syscall3(AOPC_SYS_exit_group, 1, 0, 0);
        /* Not reached: exit_group does not come back. */
    }

    /* The parent: four bytes are the errno of a failed exec, and an empty
     * read is a successful one (the close-on-exec write end is gone). */
    int err = 0;
    long n = aopc_syscall3(AOPC_SYS_read, pipefd[0], (long)&err, 4);
    append(buf, sizeof(buf), target);
    append(buf, sizeof(buf), "=");
    if (n == 4) {
        append(buf, sizeof(buf), "exec-failed(errno ");
        append_int(buf, sizeof(buf), err);
        append(buf, sizeof(buf), ")");
    } else {
        append(buf, sizeof(buf), "exec-ok");
    }

    /* The child may be running the binary now: it is stopped either way. */
    aopc_syscall3(AOPC_SYS_kill, child, 9 /* SIGKILL */, 0);
    int status = 0;
    aopc_syscall3(AOPC_SYS_wait4, child, (long)&status, 0);

    (*env)->ReleaseStringUTFChars(env, path, target);
    return (*env)->NewStringUTF(env, buf);
}

/* ------------------------------------------------------------------ */
/* the GAMES' view of a path                                           */
/* ------------------------------------------------------------------ */

/*
 * The kernel's path policy matches on the NAME a process answers to: the
 * first string of its command line, read out of the task's own argument
 * area (patches/linux/0010).  So a process that answers to a game's
 * package name gets that game's rules -- and the port's own instrument
 * can measure what a GAME sees by asking a process under that name.
 *
 * The instrument needs that, because it holds an EXCEPTION for the
 * translator's runner: it may read the runner (that is how it learns the
 * translator's version) and the games may not.  A measurement that only
 * looked at the instrument itself would call the runner a leak.
 *
 * The shell is the tool: it answers "is this path there" and "what names
 * are in this directory" with the same syscalls a game would use, and its
 * stdout is the pipe the answer comes back in.
 */
static const char* g_shell_argv[4];
static const char* g_shell_envp[1];

JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeGameShell(JNIEnv* env, jclass cls,
                                                      jstring pkg, jstring script) {
    static char buf[16384];
    buf[0] = '\0';

    const char* name = pkg ? (*env)->GetStringUTFChars(env, pkg, NULL) : NULL;
    const char* body = script ? (*env)->GetStringUTFChars(env, script, NULL) : NULL;
    if (name == NULL || body == NULL) {
        append(buf, sizeof(buf), "(no name or no script)");
        return (*env)->NewStringUTF(env, buf);
    }

    /* The pipe is NOT close-on-exec: the shell needs the write end. */
    int pipefd[2];
    if (aopc_syscall3(AOPC_SYS_pipe2, (long)pipefd, 0, 0) < 0) {
        append(buf, sizeof(buf), "pipe2 failed");
        return (*env)->NewStringUTF(env, buf);
    }

    /* The shell answers to the game's name: argv[0] IS the name. */
    g_shell_argv[0] = name;
    g_shell_argv[1] = "-c";
    g_shell_argv[2] = body;
    g_shell_argv[3] = NULL;

    long child = aopc_syscall3(AOPC_SYS_clone, 17 /* SIGCHLD */, 0, 0);
    if (child < 0) {
        append(buf, sizeof(buf), "clone failed");
        return (*env)->NewStringUTF(env, buf);
    }
    if (child == 0) {
        /* The child: its stdout is the pipe, and the shell runs under the
         * game's name. */
        aopc_syscall3(AOPC_SYS_dup3, (long)pipefd[1], 1, 0);
        aopc_syscall3(AOPC_SYS_close, pipefd[0], 0, 0);
        long rc = aopc_syscall3(AOPC_SYS_execve, (long)"/system/bin/sh",
                                (long)g_shell_argv, (long)g_shell_envp);
        int err = (int)-rc;
        aopc_syscall3(AOPC_SYS_write, pipefd[1], (long)&err, 4);
        aopc_syscall3(AOPC_SYS_exit_group, 1, 0, 0);
        /* Not reached. */
    }

    /* The parent: its own copy of the write end is closed, so the read
     * ends when the shell is gone. */
    aopc_syscall3(AOPC_SYS_close, pipefd[1], 0, 0);
    long total = 0;
    for (;;) {
        long room = (long)sizeof(buf) - 1 - total;
        if (room <= 0) break;
        long n = aopc_syscall3(AOPC_SYS_read, pipefd[0], (long)(buf + total), room);
        if (n <= 0) break;
        total += n;
    }
    buf[total] = '\0';
    aopc_syscall3(AOPC_SYS_close, pipefd[0], 0, 0);
    int status = 0;
    aopc_syscall3(AOPC_SYS_wait4, child, (long)&status, 0);

    (*env)->ReleaseStringUTFChars(env, pkg, name);
    (*env)->ReleaseStringUTFChars(env, script, body);
    return (*env)->NewStringUTF(env, buf);
}

/* ------------------------------------------------------------------ */
/* the write: what a native module would do                             */
/* ------------------------------------------------------------------ */

/*
 * JNI's SetStaticObjectField writes the field whatever its modifiers say,
 * so this is the route a native module has: no Unsafe, no reflection, no
 * ART internals -- just the field id and the value.
 *
 * The values written are the ones a real arm64 phone reports:
 *   CPU_ABI        "arm64-v8a"     (ro.product.cpu.abilist64[0])
 *   CPU_ABI2       ""              (a phone's abilist64 has one entry)
 *   SUPPORTED_ABIS ["arm64-v8a","armeabi-v7a","armeabi"]
 */
JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeWriteBuild(JNIEnv* env, jclass cls, jstring abi) {
    char buf[256];
    buf[0] = '\0';

    jclass build = find_build(env);
    if (build == NULL) {
        return (*env)->NewStringUTF(env, "no android/os/Build");
    }

    const char* chars = (*env)->GetStringUTFChars(env, abi, NULL);
    if (chars == NULL) {
        return (*env)->NewStringUTF(env, "no value");
    }

    jfieldID cpu_abi = (*env)->GetStaticFieldID(env, build, "CPU_ABI", "Ljava/lang/String;");
    if (cpu_abi == NULL) {
        (*env)->ExceptionClear(env);
        return (*env)->NewStringUTF(env, "no CPU_ABI field");
    }
    (*env)->SetStaticObjectField(env, build, cpu_abi, abi);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        append(buf, sizeof(buf), "CPU_ABI write failed; ");
    } else {
        append(buf, sizeof(buf), "CPU_ABI written; ");
    }

    jfieldID cpu_abi2 = (*env)->GetStaticFieldID(env, build, "CPU_ABI2", "Ljava/lang/String;");
    if (cpu_abi2 != NULL) {
        jstring empty = (*env)->NewStringUTF(env, "");
        (*env)->SetStaticObjectField(env, build, cpu_abi2, empty);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
    } else {
        (*env)->ExceptionClear(env);
    }

    /* SUPPORTED_ABIS: the phone's list. */
    jfieldID abis = (*env)->GetStaticFieldID(env, build, "SUPPORTED_ABIS", "[Ljava/lang/String;");
    if (abis != NULL) {
        static const char* items[] = {"arm64-v8a", "armeabi-v7a", "armeabi"};
        jclass string_class = (*env)->FindClass(env, "java/lang/String");
        jobjectArray array = (*env)->NewObjectArray(env, 3, string_class, NULL);
        for (int i = 0; i < 3; i++) {
            jstring item = (*env)->NewStringUTF(env, items[i]);
            (*env)->SetObjectArrayElement(env, array, i, item);
        }
        (*env)->SetStaticObjectField(env, build, abis, array);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            append(buf, sizeof(buf), "SUPPORTED_ABIS write failed");
        } else {
            append(buf, sizeof(buf), "SUPPORTED_ABIS written");
        }
    } else {
        (*env)->ExceptionClear(env);
    }

    (*env)->ReleaseStringUTFChars(env, abi, chars);
    return (*env)->NewStringUTF(env, buf);
}

/* ------------------------------------------------------------------ */
/* the GPU identity: what the driver says about itself                 */
/* ------------------------------------------------------------------ */

/*
 * The GPU half of the answer.
 *
 * The app is an arm64 guest and the GPU stack on this port is x86_64, so
 * the native bridge is what carries the call across.  The library asks for
 * the loader the way a game does -- dlopen("libvulkan.so") -- and lets the
 * bridge hand over the one that is really there.  The name is tried first
 * and the absolute path second, because the name may land on the guest's
 * own arm64 loader, which has no driver to find, while the absolute path
 * is the host's loader by name.
 */

/* The EGL types, declared here: the EGL headers want a platform header
 * (android/native_window.h) that this freestanding library does not have,
 * and everything below needs is a pointer and an int. */
typedef void* AopcEglDisplay;
typedef void* AopcEglConfig;
typedef void* AopcEglContext;
typedef int AopcEglint;
typedef unsigned int AopcEglenum;
typedef unsigned int AopcEglBoolean;

#define AOPC_EGL_DEFAULT_DISPLAY 0
#define AOPC_EGL_NO_DISPLAY       0
#define AOPC_EGL_NO_CONTEXT       0
#define AOPC_EGL_NO_SURFACE       0
#define AOPC_EGL_FALSE            0
#define AOPC_EGL_TRUE             1
#define AOPC_EGL_NONE             0x3038
#define AOPC_EGL_VENDOR           0x3053
#define AOPC_EGL_VERSION          0x3054
#define AOPC_EGL_EXTENSIONS       0x3055
#define AOPC_EGL_CLIENT_APIS      0x308D
#define AOPC_EGL_SURFACE_TYPE     0x3033
#define AOPC_EGL_PBUFFER_BIT      0x0001
#define AOPC_EGL_RENDERABLE_TYPE  0x3040
#define AOPC_EGL_OPENGL_ES2_BIT   0x0004
#define AOPC_EGL_CONTEXT_CLIENT_VERSION 0x3098

#define AOPC_GL_VENDOR     0x1F00
#define AOPC_GL_RENDERER   0x1F01
#define AOPC_GL_VERSION    0x1F02
#define AOPC_GL_EXTENSIONS 0x1F03

typedef AopcEglDisplay (*PFN_aopc_eglGetDisplay)(void* display_id);
typedef AopcEglenum (*PFN_aopc_eglInitialize)(AopcEglDisplay dpy, AopcEglint* major, AopcEglint* minor);
typedef const char* (*PFN_aopc_eglQueryString)(AopcEglDisplay dpy, AopcEglint name);
typedef AopcEglBoolean (*PFN_aopc_eglChooseConfig)(AopcEglDisplay dpy, const AopcEglint* attrib_list, AopcEglConfig* configs, AopcEglint config_size, AopcEglint* num_config);
typedef AopcEglContext (*PFN_aopc_eglCreateContext)(AopcEglDisplay dpy, AopcEglConfig config, AopcEglContext share_context, const AopcEglint* attrib_list);
typedef AopcEglBoolean (*PFN_aopc_eglMakeCurrent)(AopcEglDisplay dpy, void* draw, void* read, AopcEglContext ctx);
typedef void* (*PFN_aopc_eglGetProcAddress)(const char* procname);

/* There is no libc here, so memset is a loop. */
static void zero(void* memory, size_t size) {
    unsigned char* bytes = (unsigned char*)memory;
    for (size_t i = 0; i < size; i++) bytes[i] = 0;
}

/* A number, in hex. */
static void append_hex(char* buf, int size, unsigned int value) {
    static const char digits[] = "0123456789abcdef";
    char text[16];
    int n = 0;
    text[n++] = '0';
    text[n++] = 'x';
    if (value == 0) {
        text[n++] = '0';
    } else {
        char reverse[8];
        int r = 0;
        while (value > 0 && r < 8) {
            reverse[r++] = digits[value & 0xF];
            value >>= 4;
        }
        while (r > 0) text[n++] = reverse[--r];
    }
    text[n] = '\0';
    append(buf, size, text);
}

/* A string on one line: the driver's own name has a newline in it, and a
 * newline in a log line ends the line. */
static void append_flat(char* buf, int size, const char* text) {
    int used = 0;
    while (used < size && buf[used]) used++;
    int i = 0;
    while (text[i] && used + 1 < size) {
        buf[used++] = text[i] == '\n' ? '|' : text[i];
        i++;
    }
    buf[used] = '\0';
}

/* A 64 bit number, in decimal. */
static void append_u64(char* buf, int size, uint64_t value) {
    char text[24];
    int n = 0;
    if (value == 0) {
        text[n++] = '0';
    } else {
        char reverse[20];
        int r = 0;
        while (value > 0 && r < 20) {
            reverse[r++] = (char)('0' + (int)(value % 10));
            value /= 10;
        }
        while (r > 0) text[n++] = reverse[--r];
    }
    text[n] = '\0';
    append(buf, size, text);
}

/*
 * What the driver told this app, kept for the id check.
 *
 * The Vulkan device's name and its two ids, and the GL renderer's name.
 * The check below compares them with the machine's own card: the card is
 * the one thing that says whether the ids an app was given are the
 * hardware's or a table's.
 */
static char gpu_device_name[128];
static unsigned int gpu_vendor_id;
static unsigned int gpu_device_id;
static char gl_renderer_name[128];

/* A copy, up to the size of the destination. */
static void copy_text(char* out, int size, const char* text) {
    int i = 0;
    if (text == NULL) {
        out[0] = '\0';
        return;
    }
    while (text[i] && i < size - 1) {
        out[i] = text[i];
        i++;
    }
    out[i] = '\0';
}

/* Is one string inside another? */
static int text_contains(const char* haystack, const char* needle) {
    if (haystack == NULL || needle == NULL || needle[0] == '\0') return 0;
    for (int i = 0; haystack[i]; i++) {
        int j = 0;
        while (needle[j] && haystack[i + j] == needle[j]) j++;
        if (needle[j] == '\0') return 1;
    }
    return 0;
}

/* A hex number out of a sysfs attribute ("0x8086"). */
static int parse_hex(const char* text, unsigned int* value) {
    if (text == NULL) return 0;
    int i = 0;
    while (text[i] == ' ' || text[i] == '\t' || text[i] == '\n') i++;
    if (text[i] == '0' && (text[i + 1] == 'x' || text[i + 1] == 'X')) i += 2;
    unsigned int result = 0;
    int digits = 0;
    while (text[i] && digits < 8) {
        char c = text[i];
        unsigned int digit;
        if (c >= '0' && c <= '9') digit = (unsigned int)(c - '0');
        else if (c >= 'a' && c <= 'f') digit = (unsigned int)(c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') digit = (unsigned int)(c - 'A' + 10);
        else break;
        result = (result << 4) | digit;
        digits++;
        i++;
    }
    if (digits == 0) return 0;
    *value = result;
    return 1;
}

/* "/sys/class/drm/cardN" and a tail of it. */
static void card_path(char* out, int size, int index, const char* tail) {
    static const char prefix[] = "/sys/class/drm/card";
    int i = 0;
    while (prefix[i] && i < size - 1) {
        out[i] = prefix[i];
        i++;
    }
    out[i++] = (char)('0' + index);
    out[i] = '\0';
    int j = 0;
    while (tail[j] && i < size - 1) {
        out[i++] = tail[j++];
    }
    out[i] = '\0';
}

/*
 * The machine's own card, as the kernel reports it.
 *
 * /sys/class/drm/cardN/device/vendor and .../device hold the PCI vendor
 * and device id of a PCI card.  A phone's GPU is a platform device and has
 * no such file, so the answer there is "no PCI ids" -- which is an answer
 * and not a failure.
 */
static int read_card_ids(unsigned int* vendor, unsigned int* device) {
    char path[64];
    char text[64];
    for (int index = 0; index < 8; index++) {
        card_path(path, sizeof(path), index, "/device/vendor");
        long n = guest_read_file(path, text, sizeof(text) - 1);
        if (n <= 0) continue;
        if (!parse_hex(text, vendor)) continue;
        card_path(path, sizeof(path), index, "/device/device");
        long m = guest_read_file(path, text, sizeof(text) - 1);
        *device = 0;
        if (m > 0) parse_hex(text, device);
        return 1;
    }
    return 0;
}

/* The card's own ids, as one line. */
static void card_identity(char* buf, int size) {
    unsigned int vendor = 0;
    unsigned int device = 0;
    if (!read_card_ids(&vendor, &device)) {
        append(buf, size, "card: no PCI ids (a platform GPU, or no card at all)");
        return;
    }
    append(buf, size, "card: ");
    append_hex(buf, size, vendor);
    append(buf, size, ":");
    append_hex(buf, size, device);
}

/*
 * The id check.
 *
 * A Vulkan application is told a vendor id and a device id.  Where those
 * two numbers come from is the question: a driver that reads them out of
 * the hardware answers with the hardware's, and a driver that is told what
 * to say answers with the table's.  The card is what tells the two apart,
 * so the card is read and compared here.
 *
 * The names are compared as well: the Vulkan device's name and the GL
 * renderer's name are two answers to the same question, and a device
 * whose two answers disagree is a device whose answers were made up.
 */
static void gpu_id_check(char* buf, int size) {
    append(buf, size, "gpu ids: reported ");
    append_hex(buf, size, gpu_vendor_id);
    append(buf, size, "/");
    append_hex(buf, size, gpu_device_id);
    append(buf, size, " '");
    append(buf, size, gpu_device_name);
    append(buf, size, "'");

    unsigned int card_vendor = 0;
    unsigned int card_device = 0;
    if (read_card_ids(&card_vendor, &card_device)) {
        append(buf, size, "; the card is ");
        append_hex(buf, size, card_vendor);
        append(buf, size, ":");
        append_hex(buf, size, card_device);
        append(buf, size, card_vendor == gpu_vendor_id
                ? " -> this machine's card"
                : " -> NOT this machine's card");
    } else {
        append(buf, size, "; this machine's GPU has no PCI ids (a platform GPU)"
                " -> nothing to compare");
    }

    if (gl_renderer_name[0] != '\0' && gpu_device_name[0] != '\0') {
        append(buf, size, "; the GL renderer says '");
        append(buf, size, gl_renderer_name);
        append(buf, size, "' -> ");
        append(buf, size, (text_contains(gl_renderer_name, gpu_device_name) ||
                           text_contains(gpu_device_name, gl_renderer_name))
                        ? "the same GPU" : "NOT the same GPU");
    }
}

/*
 * The Vulkan identity of the first physical device, as the app's own
 * process sees it.
 *
 * The seven fields are the ones an application reads out of the driver:
 * the device name, the vendor id, the device id, the driver version, the
 * driver id, the driver name and the driver info.  The driver properties
 * ride in the pNext chain of the properties, so they are asked for in one
 * call.
 *
 * Returns 1 when a device was found and the fields were read.
 */
static int vulkan_identity(const char* library, uint32_t api_version, char* buf, int size) {
    if (dlopen == NULL || dlsym == NULL) {
        append(buf, size, "no dlopen in this process (dlopen=");
        append_hex(buf, size, (unsigned int)(uintptr_t)dlopen);
        append(buf, size, " dlsym=");
        append_hex(buf, size, (unsigned int)(uintptr_t)dlsym);
        append(buf, size, ")");
        return 0;
    }

    void* lib = dlopen(library, AOPC_RTLD_NOW | AOPC_RTLD_LOCAL);
    if (lib == NULL) {
        append(buf, size, library);
        append(buf, size, ": did not open");
        return 0;
    }

    PFN_vkGetInstanceProcAddr get_proc =
        (PFN_vkGetInstanceProcAddr)dlsym(lib, "vkGetInstanceProcAddr");
    if (get_proc == NULL) {
        append(buf, size, library);
        append(buf, size, ": no vkGetInstanceProcAddr");
        return 0;
    }

    PFN_vkCreateInstance create_instance =
        (PFN_vkCreateInstance)get_proc(VK_NULL_HANDLE, "vkCreateInstance");
    if (create_instance == NULL) {
        append(buf, size, library);
        append(buf, size, ": no vkCreateInstance");
        return 0;
    }

    VkApplicationInfo application;
    zero(&application, sizeof(application));
    application.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    application.pApplicationName = "spoof-test";
    application.applicationVersion = 1;
    application.pEngineName = "none";
    application.engineVersion = 1;
    application.apiVersion = api_version;

    VkInstanceCreateInfo create;
    zero(&create, sizeof(create));
    create.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    create.pApplicationInfo = &application;

    VkInstance instance = VK_NULL_HANDLE;
    VkResult result = create_instance(&create, NULL, &instance);
    if (result != VK_SUCCESS) {
        append(buf, size, library);
        append(buf, size, ": vkCreateInstance returned ");
        append_int(buf, size, (int)result);
        return 0;
    }

    PFN_vkEnumeratePhysicalDevices enumerate =
        (PFN_vkEnumeratePhysicalDevices)get_proc(instance, "vkEnumeratePhysicalDevices");
    if (enumerate == NULL) {
        append(buf, size, library);
        append(buf, size, ": no vkEnumeratePhysicalDevices");
        return 0;
    }

    uint32_t count = 0;
    enumerate(instance, &count, NULL);
    if (count == 0) {
        append(buf, size, library);
        append(buf, size, ": no physical device");
        return 0;
    }

    VkPhysicalDevice devices[4];
    if (count > 4) count = 4;
    enumerate(instance, &count, devices);

    PFN_vkGetPhysicalDeviceProperties2 get_properties2 =
        (PFN_vkGetPhysicalDeviceProperties2)get_proc(instance, "vkGetPhysicalDeviceProperties2");
    if (get_properties2 == NULL) {
        append(buf, size, library);
        append(buf, size, ": no vkGetPhysicalDeviceProperties2");
        return 0;
    }

    VkPhysicalDeviceDriverProperties driver_properties;
    zero(&driver_properties, sizeof(driver_properties));
    driver_properties.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES;

    VkPhysicalDeviceProperties2 properties;
    zero(&properties, sizeof(properties));
    properties.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
    properties.pNext = &driver_properties;

    get_properties2(devices[0], &properties);

    /* Kept for the id check: what the driver told this app. */
    copy_text(gpu_device_name, sizeof(gpu_device_name), properties.properties.deviceName);
    gpu_vendor_id = properties.properties.vendorID;
    gpu_device_id = properties.properties.deviceID;

    append(buf, size, library);
    append(buf, size, ": instance api=");
    append_u64(buf, size, (uint64_t)(application.apiVersion >> 22));
    append(buf, size, ".");
    append_int(buf, size, (int)((application.apiVersion >> 12) & 0x3FF));
    append(buf, size, ".");
    append_int(buf, size, (int)(application.apiVersion & 0xFFF));
    append(buf, size, " device=");
    append(buf, size, properties.properties.deviceName);
    append(buf, size, " vendorID=");
    append_hex(buf, size, properties.properties.vendorID);
    append(buf, size, " deviceID=");
    append_hex(buf, size, properties.properties.deviceID);
    append(buf, size, " driverVersion=");
    append_u64(buf, size, (uint64_t)properties.properties.driverVersion);
    append(buf, size, " driverID=");
    append_int(buf, size, (int)driver_properties.driverID);
    append(buf, size, " driverName=");
    append_flat(buf, size, driver_properties.driverName);
    append(buf, size, " driverInfo=");
    append_flat(buf, size, driver_properties.driverInfo);

    return 1;
}

/*
 * The GL identity: what the loader says, and what the driver says.
 *
 * The two are different questions and the port's own rule says so: the
 * platform loader owns eglQueryString and answers EGL_VENDOR with "Android"
 * on every device, while the driver owns glGetString and answers with the
 * GPU's own name.  A test that read only one of them would say nothing
 * about the other.
 */
static void gl_identity(char* buf, int size) {
    if (dlopen == NULL || dlsym == NULL) {
        append(buf, size, "egl: no dlopen in this process (dlopen=");
        append_hex(buf, size, (unsigned int)(uintptr_t)dlopen);
        append(buf, size, " dlsym=");
        append_hex(buf, size, (unsigned int)(uintptr_t)dlsym);
        append(buf, size, ")");
        return;
    }

    void* lib = dlopen("libEGL.so", AOPC_RTLD_NOW | AOPC_RTLD_LOCAL);
    if (lib == NULL) {
        append(buf, size, "egl: libEGL.so did not open");
        return;
    }

    PFN_aopc_eglGetDisplay get_display = (PFN_aopc_eglGetDisplay)dlsym(lib, "eglGetDisplay");
    PFN_aopc_eglInitialize initialize = (PFN_aopc_eglInitialize)dlsym(lib, "eglInitialize");
    PFN_aopc_eglQueryString query_string = (PFN_aopc_eglQueryString)dlsym(lib, "eglQueryString");
    PFN_aopc_eglChooseConfig choose_config = (PFN_aopc_eglChooseConfig)dlsym(lib, "eglChooseConfig");
    PFN_aopc_eglCreateContext create_context = (PFN_aopc_eglCreateContext)dlsym(lib, "eglCreateContext");
    PFN_aopc_eglMakeCurrent make_current = (PFN_aopc_eglMakeCurrent)dlsym(lib, "eglMakeCurrent");
    PFN_aopc_eglGetProcAddress get_proc_address = (PFN_aopc_eglGetProcAddress)dlsym(lib, "eglGetProcAddress");
    if (get_display == NULL || initialize == NULL || query_string == NULL) {
        append(buf, size, "egl: the loader has no eglGetDisplay/eglInitialize/eglQueryString");
        return;
    }

    AopcEglDisplay display = get_display((void*)AOPC_EGL_DEFAULT_DISPLAY);
    if (display == AOPC_EGL_NO_DISPLAY) {
        append(buf, size, "egl: no display");
        return;
    }

    AopcEglint major = 0;
    AopcEglint minor = 0;
    if (initialize(display, &major, &minor) != AOPC_EGL_TRUE) {
        append(buf, size, "egl: eglInitialize failed");
        return;
    }

    const char* vendor = query_string(display, AOPC_EGL_VENDOR);
    const char* version = query_string(display, AOPC_EGL_VERSION);
    const char* apis = query_string(display, AOPC_EGL_CLIENT_APIS);
    append(buf, size, "egl: vendor=");
    append(buf, size, vendor ? vendor : "(null)");
    append(buf, size, " version=");
    append(buf, size, version ? version : "(null)");
    append(buf, size, " apis=");
    append(buf, size, apis ? apis : "(null)");

    if (choose_config == NULL || create_context == NULL || make_current == NULL ||
        get_proc_address == NULL) {
        append(buf, size, " gl=(no context)");
        return;
    }

    AopcEglint config_attributes[] = {
        AOPC_EGL_SURFACE_TYPE, AOPC_EGL_PBUFFER_BIT,
        AOPC_EGL_RENDERABLE_TYPE, AOPC_EGL_OPENGL_ES2_BIT,
        AOPC_EGL_NONE};
    AopcEglConfig config = NULL;
    AopcEglint config_count = 0;
    if (choose_config(display, config_attributes, &config, 1, &config_count) !=
            AOPC_EGL_TRUE ||
        config_count == 0) {
        append(buf, size, " gl=(no config)");
        return;
    }

    AopcEglint context_attributes[] = {AOPC_EGL_CONTEXT_CLIENT_VERSION, 2, AOPC_EGL_NONE};
    AopcEglContext context = create_context(display, config, AOPC_EGL_NO_CONTEXT,
                                            context_attributes);
    if (context == AOPC_EGL_NO_CONTEXT) {
        append(buf, size, " gl=(no context)");
        return;
    }

    /* No surface: the context is current without one, which is what
     * EGL_KHR_surfaceless_context is for. */
    if (make_current(display, (void*)AOPC_EGL_NO_SURFACE, (void*)AOPC_EGL_NO_SURFACE,
                     context) != AOPC_EGL_TRUE) {
        append(buf, size, " gl=(not current)");
        return;
    }

    typedef const unsigned char* (*PFN_aopc_glGetString)(unsigned int name);
    PFN_aopc_glGetString get_string =
        (PFN_aopc_glGetString)get_proc_address("glGetString");
    if (get_string == NULL) {
        append(buf, size, " gl=(no glGetString)");
        return;
    }

    const unsigned char* gl_vendor = get_string(AOPC_GL_VENDOR);
    const unsigned char* gl_renderer = get_string(AOPC_GL_RENDERER);
    const unsigned char* gl_version = get_string(AOPC_GL_VERSION);
    append(buf, size, " gl: vendor=");
    append(buf, size, gl_vendor ? (const char*)gl_vendor : "(null)");
    append(buf, size, " renderer=");
    append(buf, size, gl_renderer ? (const char*)gl_renderer : "(null)");
    copy_text(gl_renderer_name, sizeof(gl_renderer_name), gl_renderer);
    append(buf, size, " version=");
    append(buf, size, gl_version ? (const char*)gl_version : "(null)");
}

/*
 * The GPU identity, as one string.
 *
 * The Vulkan loader is asked for by name first and by path second: the name
 * may land on the guest's own arm64 loader, which finds no driver, while
 * the path is the host's loader by name.  Whichever answers with a device
 * is the one that is reported.
 */
JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeGpuIdentity(JNIEnv* env, jclass cls) {
    static char buf[4096];
    buf[0] = '\0';

    char vulkan[3072];
    vulkan[0] = '\0';

    int found = vulkan_identity("libvulkan.so", VK_API_VERSION_1_3, vulkan, sizeof(vulkan));
    if (!found) {
        char second[3072];
        second[0] = '\0';
        if (vulkan_identity("/system/lib64/libvulkan.so", VK_API_VERSION_1_3, second,
                           sizeof(second))) {
            append(vulkan, sizeof(vulkan), second);
        } else {
            append(vulkan, sizeof(vulkan), vulkan);
            append(vulkan, sizeof(vulkan), " | ");
            append(vulkan, sizeof(vulkan), second);
        }
    }

    append(buf, sizeof(buf), "vulkan: ");
    append(buf, sizeof(buf), vulkan);
    append(buf, sizeof(buf), "\n");

    gl_identity(buf, sizeof(buf));
    append(buf, sizeof(buf), "\n");
    card_identity(buf, sizeof(buf));
    append(buf, sizeof(buf), "\n");
    gpu_id_check(buf, sizeof(buf));

    return (*env)->NewStringUTF(env, buf);
}

/*
 * The same question, asked with a Vulkan 1.0 instance.
 *
 * A 1.0 instance is not allowed to ask for a 1.1 command, and the driver
 * refuses it, so the loader has to answer with the 1.0 data instead of
 * calling a pointer it never filled in.  Before the loader was fixed this
 * call took the process down with it.
 */
JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeVulkan10(JNIEnv* env, jclass cls) {
    static char buf[3072];
    buf[0] = '\0';

    vulkan_identity("libvulkan.so", VK_API_VERSION_1_0, buf, sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
}

/*
 * The properties, read the way the module's shadow answers them.
 *
 * __system_property_get is the call the module hooks, so this is the app's
 * own view of the table: what the app is told, not what the property area
 * holds.  It is weak for the same reason dlopen is: the library has no
 * dependency, so the symbol is bound at load time or not at all.
 */
extern int __system_property_get(const char* name, char* value)
    __attribute__((weak));

/* The property's own descriptor, which is what tells an absent property
 * from an empty one: a property that is not in the area has no
 * descriptor at all, and find() answers NULL. */
extern const void* __system_property_find(const char* name)
    __attribute__((weak));

/* Android's own limit on a property's value (PROP_VALUE_MAX). */
#define PROP_VALUE_MAX 92

JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeProps(JNIEnv* env, jclass cls,
                                                 jobjectArray names) {
    static char buf[8192];
    buf[0] = '\0';

    if (__system_property_get == NULL) {
        return (*env)->NewStringUTF(env, "no __system_property_get in this process");
    }

    jsize count = (*env)->GetArrayLength(env, names);
    for (jsize i = 0; i < count; i++) {
        jstring item = (jstring)(*env)->GetObjectArrayElement(env, names, i);
        const char* name = item ? (*env)->GetStringUTFChars(env, item, NULL) : NULL;
        if (name == NULL) continue;

        char value[PROP_VALUE_MAX];
        value[0] = '\0';
        __system_property_get(name, value);

        append(buf, sizeof(buf), name);
        append(buf, sizeof(buf), "=");
        append(buf, sizeof(buf), value);
        append(buf, sizeof(buf), "\n");

        (*env)->ReleaseStringUTFChars(env, item, name);
    }

    return (*env)->NewStringUTF(env, buf);
}

/* The properties that must NOT EXIST.
 *
 * __system_property_get answers an empty value for a property that is not
 * there, and that is the same answer it gives for a property that is there
 * and is empty -- so the difference is only visible through
 * __system_property_find, which answers NULL for a property that is not in
 * the area at all.  A device without the property has no descriptor for it,
 * and a detector that asks for the descriptor learns that it is not there.
 *
 * The names come in, and "name=absent" or "name=present" lines come back.
 */
JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativePropsAbsent(JNIEnv* env, jclass cls,
                                                       jobjectArray names) {
    static char buf[4096];
    buf[0] = '\0';

    if (__system_property_find == NULL) {
        return (*env)->NewStringUTF(env, "no __system_property_find in this process");
    }

    jsize count = (*env)->GetArrayLength(env, names);
    for (jsize i = 0; i < count; i++) {
        jstring item = (jstring)(*env)->GetObjectArrayElement(env, names, i);
        const char* name = item ? (*env)->GetStringUTFChars(env, item, NULL) : NULL;
        if (name == NULL) continue;

        const void* pi = __system_property_find(name);
        append(buf, sizeof(buf), name);
        append(buf, sizeof(buf), "=");
        append(buf, sizeof(buf), pi == NULL ? "absent" : "present");
        append(buf, sizeof(buf), "\n");

        (*env)->ReleaseStringUTFChars(env, item, name);
    }

    return (*env)->NewStringUTF(env, buf);
}

/* ------------------------------------------------------------------ */
/* the translator: what is running this app                           */
/* ------------------------------------------------------------------ */

/*
 * The translator's own version.
 *
 * Intel's Houdini carries its version as a string in the blob ("version:
 * 17.0.0_z.39885.g"); there is no property and no file for it.  The app
 * cannot see the translator in its own maps -- the port filters an app's
 * maps on purpose, so the translator is not in the list the app reads --
 * so the blob itself is read and the marker looked for.
 *
 * The blob is 7.4 MB and the marker sits near its end, so the file is read
 * in chunks and the marker is looked for across the chunk boundary.
 */

JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeTranslator(JNIEnv* env, jclass cls) {
    static char out[512];

    out[0] = '\0';

    if (__system_property_get == NULL) {
        return (*env)->NewStringUTF(env, "no __system_property_get in this process");
    }

    /* The two properties that say what is running this app.  They are read
     * from the guest's own property table, so they are the app's answers and
     * not the host's: the module's shadow has already had its say about
     * them. */
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    __system_property_get("ro.dalvik.vm.native.bridge", value);
    append(out, sizeof(out), "native bridge=");
    append(out, sizeof(out), value);
    value[0] = '\0';
    __system_property_get("ro.llndk.api_level", value);
    append(out, sizeof(out), "\nllndk.api_level=");
    append(out, sizeof(out), value);

    return (*env)->NewStringUTF(env, out);
}

/* ------------------------------------------------------------------ */
/* the property AREA, read the way a native check reads it              */
/* ------------------------------------------------------------------ */

/*
 * __system_property_get is the call the port's hook answers, so it is the
 * app's own view of the table.  The DESCRIPTOR path is the other view: the
 * translator implements find and read over the property AREA it mapped
 * itself, and that area is the port's own -- the hook does not touch it.
 *
 * So the two answers are compared here, in one process, for the same name.
 *
 * The descriptor's layout is bionic's: a serial, then the value, then the
 * name.  The value is at the offset 4.
 */
extern void __system_property_read_callback(const void* pi,
                                            void (*callback)(void* cookie,
                                                             const char* name,
                                                             const char* value,
                                                             uint32_t serial),
                                            void* cookie) __attribute__((weak));

struct aopc_prop_info {
    uint32_t serial;
    char value[92];   /* PROP_VALUE_MAX */
    char name[92];    /* PROP_NAME_MAX */
};

static char g_area_value[128];
static char g_area_name[128];

static void area_callback(void* cookie, const char* name, const char* value, uint32_t serial) {
    (void)cookie;
    (void)serial;
    int i = 0;
    while (name && name[i] && i < (int)sizeof(g_area_name) - 1) { g_area_name[i] = name[i]; i++; }
    g_area_name[i] = '\0';
    i = 0;
    while (value && value[i] && i < (int)sizeof(g_area_value) - 1) { g_area_value[i] = value[i]; i++; }
    g_area_value[i] = '\0';
}

JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativePropsArea(JNIEnv* env, jclass cls, jobjectArray names) {
    static char buf[8192];
    buf[0] = '\0';

    if (__system_property_find == NULL) {
        return (*env)->NewStringUTF(env, "no __system_property_find in this process");
    }

    jsize count = (*env)->GetArrayLength(env, names);
    for (jsize i = 0; i < count; i++) {
        jstring item = (*env)->GetObjectArrayElement(env, names, i);
        const char* name = item ? (*env)->GetStringUTFChars(env, item, NULL) : NULL;
        if (name == NULL) continue;

        const void* pi = __system_property_find(name);
        if (pi == NULL) {
            append(buf, sizeof(buf), name);
            append(buf, sizeof(buf), "=absent\n");
        } else {
            g_area_value[0] = '\0';
            g_area_name[0] = '\0';
            const char* how = "descriptor";
            if (__system_property_read_callback != NULL) {
                __system_property_read_callback(pi, area_callback, NULL);
                how = "read_callback";
            } else {
                const struct aopc_prop_info* p = (const struct aopc_prop_info*)pi;
                int k = 0;
                while (p->value[k] && k < (int)sizeof(g_area_value) - 1) { g_area_value[k] = p->value[k]; k++; }
                g_area_value[k] = '\0';
            }
            append(buf, sizeof(buf), name);
            append(buf, sizeof(buf), "=");
            append(buf, sizeof(buf), g_area_value[0] ? g_area_value : "(empty)");
            append(buf, sizeof(buf), " [");
            append(buf, sizeof(buf), how);
            append(buf, sizeof(buf), "]\n");
        }

        (*env)->ReleaseStringUTFChars(env, item, name);
    }

    return (*env)->NewStringUTF(env, buf);
}

/* ------------------------------------------------------------------ */
/* the property AREA, mapped by the GUEST itself                        */
/* ------------------------------------------------------------------ */

/*
 * The RAW route.
 *
 * The area is a set of files under /dev/__properties__, and they are 0444
 * with a 0711 directory: the guest's own openat succeeds, and the guest's
 * own mmap succeeds.  Nothing here goes through the property API, so the
 * port's hook in bionic -- which answers the API -- cannot see it, and the
 * answer is the AREA's own value: the port's real one.
 *
 * The area is a TRIE (bionic's prop_area) and the walk below is bionic's
 * own walk, ported from libc/system_properties/prop_area.cpp: the name is
 * split at the dots, every part is looked up in a binary tree of siblings
 * (ordered by the LENGTH of the part and then by its bytes, which is
 * bionic's own order), and the node's offset leads to the prop_info.
 */

/* AOPC_SYS_mmap is the ISA's own number, up in the syscall block. */
#define AOPC_PROT_READ 1
#define AOPC_MAP_PRIVATE 2

/* prop_area's own header: bytes_used, serial, magic, version, reserved[28]. */
#define AOPC_AREA_HEADER_SIZE 128
#define AOPC_AREA_MAGIC 0x504f5250u
#define AOPC_AREA_VERSION 0xfc6ed0abu

struct aopc_trie_node {
    uint32_t namelen;
    uint32_t prop;
    uint32_t left;
    uint32_t right;
    uint32_t children;
    char name[1];
};

struct aopc_area_info {
    uint32_t serial;
    char value[92];   /* PROP_VALUE_MAX */
    char name[1];
};

static long aopc_syscall6(long number, long a, long b, long c, long d, long e, long f) {
#if defined(__aarch64__)
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    register long x5 __asm__("x5") = f;
    register long x8 __asm__("x8") = number;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5),
                     "r"(x8) : "memory");
    return x0;
#else
    /* Six arguments fit r0-r5 on arm32, and the number goes in r7. */
    register long r0 __asm__("r0") = a;
    register long r1 __asm__("r1") = b;
    register long r2 __asm__("r2") = c;
    register long r3 __asm__("r3") = d;
    register long r4 __asm__("r4") = e;
    register long r5 __asm__("r5") = f;
    register long r7 __asm__("r7") = number;
    __asm__ volatile("svc #0" : "+r"(r0) : "r"(r1), "r"(r2), "r"(r3), "r"(r4), "r"(r5),
                     "r"(r7) : "memory");
    return r0;
#endif
}

/* Does a piece of text start with a name? */
static int aopc_starts_with(const char* text, const char* prefix) {
    int i = 0;
    while (prefix[i] != '\0' && text[i] == prefix[i]) i++;
    return prefix[i] == '\0';
}

static int aopc_len(const char* s) {
    int n = 0;
    while (s[n]) n++;
    return n;
}

static const char* aopc_dot(const char* s) {
    for (;; s++) {
        if (*s == '\0') return NULL;
        if (*s == '.') return s;
    }
}

static uint32_t aopc_le32(const unsigned char* p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) |
           ((uint32_t)p[3] << 24);
}

/* Copy at most n bytes, and stop at a NUL. */
static void append_n(char* buf, int size, const char* text, int n) {
    int used = 0;
    while (used < size && buf[used]) used++;
    int i = 0;
    while (i < n && text[i] && used + 1 < size) {
        buf[used++] = text[i++];
    }
    buf[used] = '\0';
}

static void append_hex32(char* buf, int size, uint32_t value) {
    static const char digits[] = "0123456789abcdef";
    char text[12];
    int n = 0;
    for (int i = 7; i >= 0; i--) {
        text[n++] = digits[(value >> (i * 4)) & 0xf];
    }
    text[n] = '\0';
    append(buf, size, text);
}

static int aopc_name_cmp(const char* one, uint32_t one_len, const char* two,
                         uint32_t two_len) {
    if (one_len < two_len) return -1;
    if (one_len > two_len) return 1;
    for (uint32_t i = 0; i < one_len; i++) {
        if (one[i] != two[i]) {
            return (int)((unsigned char)one[i]) - (int)((unsigned char)two[i]);
        }
    }
    return 0;
}

/* The area's data: the mapping, plus the offset the data starts at. */
static const unsigned char* g_area_data;

static const unsigned char* aopc_area_obj(uint32_t off) {
    return g_area_data + off;
}

static const struct aopc_trie_node* aopc_area_trie_find(const struct aopc_trie_node* trie,
                                                          const char* name,
                                                          uint32_t namelen) {
    const struct aopc_trie_node* current = trie;
    for (;;) {
        if (current == NULL) return NULL;
        int ret = aopc_name_cmp(name, namelen, current->name, current->namelen);
        if (ret == 0) return current;
        uint32_t next = (ret < 0) ? current->left : current->right;
        if (next == 0) return NULL;
        current = (const struct aopc_trie_node*)aopc_area_obj(next);
    }
}

static const struct aopc_area_info* aopc_area_find(const char* name) {
    const char* remaining = name;
    const struct aopc_trie_node* current =
        (const struct aopc_trie_node*)aopc_area_obj(0);
    for (;;) {
        const char* sep = aopc_dot(remaining);
        int want_subtree = (sep != NULL);
        uint32_t substr = want_subtree ? (uint32_t)(sep - remaining)
                                       : (uint32_t)aopc_len(remaining);
        if (substr == 0) return NULL;
        uint32_t children = current->children;
        if (children == 0) return NULL;
        const struct aopc_trie_node* root =
            (const struct aopc_trie_node*)aopc_area_obj(children);
        current = aopc_area_trie_find(root, remaining, substr);
        if (current == NULL) return NULL;
        if (!want_subtree) break;
        remaining = sep + 1;
    }
    if (current->prop == 0) return NULL;
    return (const struct aopc_area_info*)aopc_area_obj(current->prop);
}

/*
 * The area's files, opened and mapped BY THE GUEST, and the names read out
 * of the mapping.
 *
 * The map is the question, and not the read: the port's own lever for the
 * file surface is the kernel's path policy, and the policy answers the
 * path RESOLUTION -- the open and the map.  So the report says which of
 * the two happened, and the errno when one of them did not.
 */
JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeGuestPropArea(JNIEnv* env, jclass cls,
                                                          jobjectArray paths,
                                                          jobjectArray names) {
    static char buf[16384];
    static unsigned char content[256 * 1024];
    buf[0] = '\0';

    jsize name_count = (*env)->GetArrayLength(env, names);
    jsize path_count = (*env)->GetArrayLength(env, paths);
    int opened = 0;
    int mapped = 0;
    int found = 0;

    for (jsize p = 0; p < path_count; p++) {
        jstring item = (jstring)(*env)->GetObjectArrayElement(env, paths, p);
        const char* path = item ? (*env)->GetStringUTFChars(env, item, NULL) : NULL;
        if (path == NULL) continue;

        long fd = aopc_syscall3(AOPC_SYS_openat, AOPC_AT_FDCWD, (long)path,
                                AOPC_O_RDONLY);
        if (fd < 0) {
            append(buf, sizeof(buf), path);
            append(buf, sizeof(buf), ": open=errno ");
            append_int(buf, sizeof(buf), (int)-fd);
            append(buf, sizeof(buf), "\n");
            (*env)->ReleaseStringUTFChars(env, item, path);
            continue;
        }
        opened++;

        /* The bytes, and the size with them.  The size is what the map
         * needs, and the bytes are the fallback when the map does not
         * happen. */
        long total = 0;
        while (total < (long)sizeof(content)) {
            long n = aopc_syscall3(AOPC_SYS_read, fd, (long)(content + total),
                                   (long)(sizeof(content) - total));
            if (n <= 0) break;
            total += n;
        }

        /* The MAP. */
        long map = aopc_syscall6(AOPC_SYS_mmap, 0, total, AOPC_PROT_READ,
                                 AOPC_MAP_PRIVATE, fd, 0);
        aopc_syscall3(AOPC_SYS_close, fd, 0, 0);

        const unsigned char* area = content;
        int is_mapped = 0;
        if (map > 0) {
            area = (const unsigned char*)map;
            is_mapped = 1;
            mapped++;
        }

        uint32_t bytes_used = 0, serial = 0, magic = 0, version = 0;
        if (total >= 16) {
            bytes_used = aopc_le32(area + 0);
            serial = aopc_le32(area + 4);
            magic = aopc_le32(area + 8);
            version = aopc_le32(area + 12);
        }

        int hits = 0;
        char lines[4096];
        lines[0] = '\0';
        if (magic == AOPC_AREA_MAGIC && version == AOPC_AREA_VERSION) {
            g_area_data = area + AOPC_AREA_HEADER_SIZE;
            for (jsize i = 0; i < name_count; i++) {
                jstring nitem = (jstring)(*env)->GetObjectArrayElement(env, names, i);
                const char* name = nitem ? (*env)->GetStringUTFChars(env, nitem, NULL)
                                         : NULL;
                if (name == NULL) continue;
                const struct aopc_area_info* pi = aopc_area_find(name);
                if (pi != NULL) {
                    append(lines, sizeof(lines), "  ");
                    append(lines, sizeof(lines), name);
                    append(lines, sizeof(lines), "=");
                    append_n(lines, sizeof(lines), pi->value, 92);
                    append(lines, sizeof(lines), "\n");
                    hits++;
                    found++;
                }
                (*env)->ReleaseStringUTFChars(env, nitem, name);
            }
        }

        /* A file that says nothing is not a line of the report: the
         * report is about the values, and 58 context files are noise. */
        if (hits > 0 || magic != AOPC_AREA_MAGIC) {
            append(buf, sizeof(buf), path);
            append(buf, sizeof(buf), ": open=ok map=");
            append(buf, sizeof(buf), is_mapped ? "ok" : "failed");
            append(buf, sizeof(buf), " size=");
            append_int(buf, sizeof(buf), (int)total);
            append(buf, sizeof(buf), " bytes_used=");
            append_int(buf, sizeof(buf), (int)bytes_used);
            append(buf, sizeof(buf), " serial=");
            append_int(buf, sizeof(buf), (int)serial);
            append(buf, sizeof(buf), " magic=");
            append_hex32(buf, sizeof(buf), magic);
            append(buf, sizeof(buf), " version=");
            append_hex32(buf, sizeof(buf), version);
            append(buf, sizeof(buf), "\n");
            append(buf, sizeof(buf), lines);
        }

        (*env)->ReleaseStringUTFChars(env, item, path);
    }

    append(buf, sizeof(buf), "area: ");
    append_int(buf, sizeof(buf), path_count);
    append(buf, sizeof(buf), " path(s), ");
    append_int(buf, sizeof(buf), opened);
    append(buf, sizeof(buf), " opened, ");
    append_int(buf, sizeof(buf), mapped);
    append(buf, sizeof(buf), " mapped, ");
    append_int(buf, sizeof(buf), found);
    append(buf, sizeof(buf), " value(s) read by the guest\n");
    /* The FILE route, in the same form as the other counts: the app opened
     * this many of the area's files, and mapped this many of them.  The
     * path policy answers them, so on a port that hides the area both are
     * zero -- and that is the answer the identity is measured on.  The
     * MAPPING the app inherited from the zygote is a different route, and it
     * is counted by the other call (the one that reads the memory). */
    append(buf, sizeof(buf), "facts: files=");
    append_int(buf, sizeof(buf), path_count);
    append(buf, sizeof(buf), " opened=");
    append_int(buf, sizeof(buf), opened);
    append(buf, sizeof(buf), " mapped=");
    append_int(buf, sizeof(buf), mapped);
    append(buf, sizeof(buf), "\n");
    return (*env)->NewStringUTF(env, buf);
}

static void append_hex8(char* buf, int size, unsigned char v) {
    static const char digits[] = "0123456789abcdef";
    char text[3];
    text[0] = digits[(v >> 4) & 0xf];
    text[1] = digits[v & 0xf];
    text[2] = '\0';
    append(buf, size, text);
}

static void append_hex64(char* buf, int size, uint64_t v) {
    static const char digits[] = "0123456789abcdef";
    char text[20];
    int n = 0;
    int started = 0;
    for (int i = 15; i >= 0; i--) {
        unsigned char d = (unsigned char)((v >> (i * 4)) & 0xf);
        if (d == 0 && !started && i != 0) continue;
        started = 1;
        text[n++] = digits[d];
    }
    text[n] = '\0';
    append(buf, size, text);
}

/*
 * The area's mappings, read by ADDRESS.
 *
 * The path policy hides the area's FILES, and the guest's own open of them
 * fails with ENOENT.  But the mappings themselves are inherited: the zygote
 * maps the area and the app inherits the zygote's mappings, so the app
 * still has the area's pages in its address space -- at the HOST's
 * addresses, and the guest's own maps (which the port's own maps filter
 * does not touch for the area) name them.
 *
 * So the question is whether the guest can READ those pages.  The way that
 * is done without a pointer is /proc/self/mem: the address comes from the
 * maps and the bytes come out of the process's own memory.  This measures
 * it, and the answer is the magic the area starts with (PROP_AREA_MAGIC).
 */
#define AOPC_SYS_pread64 67

static uint64_t aopc_hex(const char* s, int n) {
    uint64_t v = 0;
    for (int i = 0; i < n; i++) {
        char c = s[i];
        uint64_t d;
        if (c >= '0' && c <= '9') d = (uint64_t)(c - '0');
        else if (c >= 'a' && c <= 'f') d = (uint64_t)(c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') d = (uint64_t)(c - 'A' + 10);
        else break;
        v = (v << 4) | d;
    }
    return v;
}

JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeGuestAreaMem(JNIEnv* env, jclass cls,
                                                         jobjectArray names) {
    static char buf[2048];
    static char maps[512 * 1024];
    buf[0] = '\0';

    /* The maps, from the guest. */
    long fd = aopc_syscall3(AOPC_SYS_openat, AOPC_AT_FDCWD, (long)"/proc/self/maps",
                            AOPC_O_RDONLY);
    if (fd < 0) {
        append(buf, sizeof(buf), "maps: open=errno ");
        append_int(buf, sizeof(buf), (int)-fd);
        append(buf, sizeof(buf), "\n");
        return (*env)->NewStringUTF(env, buf);
    }
    long total = 0;
    while (total < (long)sizeof(maps) - 1) {
        long n = aopc_syscall3(AOPC_SYS_read, fd, (long)(maps + total),
                               (long)(sizeof(maps) - 1 - total));
        if (n <= 0) break;
        total += n;
    }
    maps[total] = '\0';
    aopc_syscall3(AOPC_SYS_close, fd, 0, 0);

    /* EVERY line that names the area.
     *
     * The area is split per context: each file under /dev/__properties__
     * holds the properties of its own context, and the app inherits one
     * mapping for each of them from the zygote.  So the measurement walks
     * every one of them: a name is in one of them, and the one that is
     * read first is not the one that holds it.
     */
    const char* line = maps;
    uint64_t addr = 0;
    int found = 0;
    uint64_t addrs[64];
    int addr_count = 0;
    while (*line != '\0') {
        const char* end = line;
        while (*end != '\0' && *end != '\n') end++;
        const char* at = 0;
        for (const char* p = line; p + 18 < end; p++) {
            if (p[0] == '/' && p[1] == 'd' && p[2] == 'e' && p[3] == 'v' &&
                p[4] == '/' && p[5] == '_' && p[6] == '_' && p[7] == 'p') {
                at = p;
                break;
            }
        }
        if (at != 0) {
            /* the address is the first field: hex-dash-hex */
            const char* dash = 0;
            for (const char* p = line; p < end; p++) {
                if (*p == '-') { dash = p; break; }
            }
            if (dash != 0) {
                uint64_t a = aopc_hex(line, (int)(dash - line));
                if (addr_count == 0) addr = a;
                if (addr_count < 64) addrs[addr_count++] = a;
                found = 1;
            }
        }
        line = (*end == '\0') ? end : end + 1;
    }

    if (!found) {
        append(buf, sizeof(buf), "maps: no /dev/__properties__ line\n");
        append(buf, sizeof(buf), "facts: inherited=0 values=0\n");
        return (*env)->NewStringUTF(env, buf);
    }

    append(buf, sizeof(buf), "the area is mapped in ");
    append_int(buf, sizeof(buf), addr_count);
    append(buf, sizeof(buf), " place(s), the first at ");
    append_hex64(buf, sizeof(buf), addr);
    append(buf, sizeof(buf), "\n");

    /* The bytes, out of the process's own memory.
     *
     * /proc/self/mem is denied to an app (errno 13), and it is not needed:
     * the guest's own code can read a mapping it HOLDS, and that is what
     * an anti-cheat's own scan of its address space does.  The mapping is
     * the one the app inherited from the zygote, so the path policy's
     * ENOENT never reached it -- the policy answers the path, and this is
     * not a path.
     */
    /* The values, out of every one of the areas the app holds.
     *
     * A name is in one of them -- the context it belongs to -- so the
     * measurement asks every area for every name and keeps what it finds.
     */
    char found_lines[64][192];
    int found_count = 0;
    int values = 0;
    int magic_ok = 0;

    for (int a = 0; a < addr_count; a++) {
        const unsigned char* area = (const unsigned char*)addrs[a];
        uint32_t magic = aopc_le32(area + 8);
        uint32_t version = aopc_le32(area + 12);
        if (magic != AOPC_AREA_MAGIC || version != AOPC_AREA_VERSION) continue;
        magic_ok = 1;
        g_area_data = area + AOPC_AREA_HEADER_SIZE;

        jsize name_count = (*env)->GetArrayLength(env, names);
        for (jsize i = 0; i < name_count; i++) {
            jstring item = (jstring)(*env)->GetObjectArrayElement(env, names, i);
            const char* name = item ? (*env)->GetStringUTFChars(env, item, NULL) : NULL;
            if (name == NULL) continue;
            const struct aopc_area_info* pi = aopc_area_find(name);
            if (pi != NULL) {
                int already = 0;
                for (int k = 0; k < found_count; k++) {
                    if (aopc_starts_with(found_lines[k], name)) { already = 1; break; }
                }
                if (!already && found_count < 64) {
                    char* slot = found_lines[found_count];
                    int n = 0;
                    while (name[n] != '\0' && n < 80) { slot[n] = name[n]; n++; }
                    slot[n++] = '=';
                    int m = 0;
                    while (pi->value[m] != '\0' && n < 180) { slot[n++] = pi->value[m]; m++; }
                    slot[n] = '\0';
                    found_count++;
                    values++;
                }
            }
            (*env)->ReleaseStringUTFChars(env, item, name);
        }
    }

    if (!magic_ok) {
        append(buf, sizeof(buf), "not the area's magic\n");
    }
    for (int k = 0; k < found_count; k++) {
        append(buf, sizeof(buf), "  ");
        append(buf, sizeof(buf), found_lines[k]);
        append(buf, sizeof(buf), "\n");
    }
    append(buf, sizeof(buf), "facts: inherited=1 values=");
    append_int(buf, sizeof(buf), values);
    append(buf, sizeof(buf), "\n");
    return (*env)->NewStringUTF(env, buf);
}

/* ------------------------------------------------------------------ */
/* the enumeration: every property there is                            */
/* ------------------------------------------------------------------ */

/*
 * The property ENUMERATION: what a game gets when it walks every property
 * there is.
 *
 * The port's hook answers the NAMED reads from the table -- get, find,
 * read, read_callback -- and the enumeration is not one of them:
 * __system_property_foreach walks the AREA, and the area holds the port's
 * own values and the port's own names.  So this asks the question the way
 * a detector asks it: how many properties are there, and how many of them
 * say something about the port.
 *
 * The prop_info the callback gets is the area's own: the value in the
 * union at offset 4 and the name at offset 96 (bionic's prop_info.h).
 */
extern int __system_property_foreach(void (*propfn)(const void* pi, void* cookie),
                                      void* cookie) __attribute__((weak));

/*
 * The port's own GL knobs, and they are DELIBERATE.
 *
 * These are read INSIDE the app's process -- the Mesa loader and libhwui
 * live there -- so the identity carries their VALUE and not an absence:
 * hiding debug.mesa.shader.cache.disable would turn the shader cache off.
 * So it is there, and it is counted apart from the tells: the report says
 * what it is instead of calling it a leak and hiding the fact.
 *
 * debug.mesa.loader.driver.override is NOT on that list any more.  The port
 * picks no driver -- the drirc carries the identity and the driver is the
 * card's own -- so the property is not carried, it is HIDDEN, and an armed
 * app that can see the name at all is looking at a property nothing in the
 * port sets.  That makes it a tell like any other "debug.mesa." name.
 */
static const char* const g_enum_accepted[] = {
    "debug.hwui.renderer",
    "debug.mesa.shader.cache.disable",
    "debug.mesa.shader.cache.max.size",
};

/* The words that carry the port's own marks, in a name or in a value. */
static const char* const g_enum_marks[] = {
    "aopc", "teambr", "emulator", "x86", "intel", "amd", "nouveau", "mesa",
    "houdini", "magisk", "kernelsu", "ksud", "userdebug", "test-keys",
    "amdgpu", "qemu", "goldfish", "ranchu", "genymotion", "bluestacks",
};

/* An exact match, without libc: the library is built with -nostdlib. */
static int aopc_same(const char* a, const char* b) {
    if (a == NULL || b == NULL) return 0;
    int i = 0;
    while (a[i] != '\0' && a[i] == b[i]) i++;
    return a[i] == '\0' && b[i] == '\0';
}

/* A substring test, without libc: the library is built with -nostdlib. */
static int aopc_contains(const char* hay, const char* needle) {
    if (hay == NULL || needle == NULL) return 0;
    int n = 0;
    while (needle[n] != '\0') n++;
    if (n == 0) return 1;
    for (const char* p = hay; *p != '\0'; p++) {
        int i = 0;
        while (i < n && p[i] == needle[i]) i++;
        if (i == n) return 1;
    }
    return 0;
}

static int g_enum_count;
static int g_enum_tells;
static int g_enum_accepted_count;
static char g_enum_accepted_first[8][96];
static int g_enum_accepted_first_count;
static char g_enum_first[64][192];
static int g_enum_first_count;

/*
 * EVERY enumerated property, name and value.
 *
 * The count and the tells answer "is anything wrong"; this answers "what
 * is there", which is the question an audit asks: a property the port's
 * marks do not name can still say something the port does not want said.
 * The list is the guest's own -- the enumeration is the AREA's walk, so it
 * is what an app that walks every property there is would see.
 */
static char g_enum_all[256][160];
static int g_enum_all_count;

static void enum_callback(const void* pi, void* cookie) {
    (void)cookie;
    const struct aopc_prop_info* p = (const struct aopc_prop_info*)pi;
    if (p == NULL) return;
    g_enum_count++;

    /* A knob the port has decided to carry: counted, not a tell. */
    for (size_t i = 0; i < sizeof(g_enum_accepted) / sizeof(g_enum_accepted[0]); i++) {
        if (aopc_same(p->name, g_enum_accepted[i])) {
            g_enum_accepted_count++;
            if (g_enum_accepted_first_count < 8) {
                char* slot = g_enum_accepted_first[g_enum_accepted_first_count];
                int k = 0;
                while (p->name[k] != '\0' && k < 90) { slot[k] = p->name[k]; k++; }
                slot[k] = '\0';
                g_enum_accepted_first_count++;
            }
            return;
        }
    }

    int tell = 0;
    for (size_t i = 0; i < sizeof(g_enum_marks) / sizeof(g_enum_marks[0]); i++) {
        if (aopc_contains(p->name, g_enum_marks[i])
                || aopc_contains(p->value, g_enum_marks[i])) {
            tell = 1;
            break;
        }
    }
    if (g_enum_all_count < 256) {
        char* slot = g_enum_all[g_enum_all_count];
        int i = 0;
        while (p->name[i] != '\0' && i < 70) { slot[i] = p->name[i]; i++; }
        slot[i++] = '=';
        int j = 0;
        while (p->value[j] != '\0' && i < 150) { slot[i++] = p->value[j]; j++; }
        slot[i] = '\0';
        g_enum_all_count++;
    }

    if (!tell) return;

    g_enum_tells++;
    if (g_enum_first_count >= 64) return;
    char* slot = g_enum_first[g_enum_first_count];
    int i = 0;
    while (p->name[i] != '\0' && i < 80) { slot[i] = p->name[i]; i++; }
    slot[i++] = '=';
    int j = 0;
    while (p->value[j] != '\0' && i < 180) { slot[i++] = p->value[j]; j++; }
    slot[i] = '\0';
    g_enum_first_count++;
}

JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativePropsEnum(JNIEnv* env, jclass cls) {
    static char buf[65536];
    buf[0] = '\0';

    if (__system_property_foreach == NULL) {
        return (*env)->NewStringUTF(env, "no __system_property_foreach in this process");
    }

    g_enum_count = 0;
    g_enum_tells = 0;
    g_enum_accepted_count = 0;
    g_enum_accepted_first_count = 0;
    g_enum_first_count = 0;
    g_enum_all_count = 0;
    __system_property_foreach(enum_callback, NULL);

    append(buf, sizeof(buf), "properties: ");
    append_int(buf, sizeof(buf), g_enum_count);
    append(buf, sizeof(buf), "\ntells: ");
    append_int(buf, sizeof(buf), g_enum_tells);
    append(buf, sizeof(buf), "\naccepted: ");
    append_int(buf, sizeof(buf), g_enum_accepted_count);
    append(buf, sizeof(buf), "\n");
    for (int i = 0; i < g_enum_accepted_first_count; i++) {
        append(buf, sizeof(buf), "  ");
        append(buf, sizeof(buf), g_enum_accepted_first[i]);
        append(buf, sizeof(buf), "\n");
    }
    for (int i = 0; i < g_enum_first_count; i++) {
        append(buf, sizeof(buf), "  ");
        append(buf, sizeof(buf), g_enum_first[i]);
        append(buf, sizeof(buf), "\n");
    }
    for (int i = 0; i < g_enum_all_count; i++) {
        append(buf, sizeof(buf), "  ");
        append(buf, sizeof(buf), g_enum_all[i]);
        append(buf, sizeof(buf), "\n");
    }
    return (*env)->NewStringUTF(env, buf);
}


/* ------------------------------------------------------------------ */
/* the anti-cheat's three checks, measured from inside the guest       */
/* ------------------------------------------------------------------ */

/*
 * The three scans that set the anti-cheat's "this is x86" flag
 * (docs/codm/86, and the disassembly the round read out of the
 * library itself):
 *
 *   scan 1  the modules: the walk of the app's own mappings, and the
 *           question "what architecture is this file?"
 *   scan 2  the properties: the (name, value) pairs
 *   scan 3  the self-memory probe: a thread of its own, and the eight
 *           bytes below the link register that thread starts with
 *
 * This measures all three from inside a GUEST, in the process shape a
 * game runs in: the maps are read through the translator's dispatcher
 * (so the port's own filter is in the way, exactly as it is for the
 * game), the properties are read by the guest's own libc, and the
 * thread is a guest thread.
 */

/* The guest's pthread_create: the third scan starts a thread of its
 * own.  The symbol is weak for the same reason the others are -- a
 * process without it gets no thread, and the report says so. */
extern int pthread_create(void** thread, const void* attr,
                          void* (*start)(void*), void* arg)
    __attribute__((weak));

/* What the thread's entry captured. */
struct AceThread {
    unsigned long lr;  /* x30 at the entry */
    int have_lr;
};
static struct AceThread g_ace_thread;

/* The entry.  It is naked because the whole point is the value of x30
 * BEFORE any call: an ordinary function would have overwritten it, and
 * the anti-cheat reads exactly that value. */
__attribute__((naked)) static void* ace_thread_entry(void* arg) {
#if defined(__aarch64__)
    __asm__(
        "stp x29, x30, [sp, #-32]!\n"
        "adrp x0, g_ace_thread\n"
        "add x0, x0, :lo12:g_ace_thread\n"
        "str x30, [x0]\n"
        "mov x29, sp\n"
        "bl ace_thread_body\n"
        "ldp x29, x30, [sp], #32\n"
        "ret\n");
#else
    /* The same thing on arm32: the link register is r14 there, and it is
     * read the same way -- the value the thread STARTS with, before any
     * call has overwritten it.  The captured value is 32 bits wide there,
     * and the struct's field is unsigned long, so it is 32 bits there too. */
    __asm__(
        "push {r4, lr}\n"
        "mov r0, lr\n"
        "bl ace_thread_body_capture\n"
        "pop {r4, lr}\n"
        "bx lr\n");
#endif
}

#if !defined(__aarch64__)
/* The arm32 entry hands the link register to this one instead of storing
 * it from the assembly: the address of a global cannot be reached from a
 * pc-relative load in a shared library without a literal pool the assembler
 * will not place ("out of range pc-relative fixup value"), and the value
 * itself is what the measurement wants. */
__attribute__((used)) static void* ace_thread_body_capture(void* lr) {
    g_ace_thread.lr = (unsigned long)(uintptr_t)lr;
    g_ace_thread.have_lr = 1;
    return 0;
}
#endif

__attribute__((used)) static void* ace_thread_body(void* arg) {
    (void)arg;
    g_ace_thread.have_lr = 1;
    return 0;
}

/* A string compare, without a libc. */
static int ace_eq(const char* a, int alen, const char* b, int blen) {
    if (alen != blen) return 0;
    for (int i = 0; i < alen; i++) {
        if (a[i] != b[i]) return 0;
    }
    return 1;
}

static int ace_ends_with(const char* s, int len, const char* suffix) {
    int n = 0;
    while (suffix[n]) n++;
    if (len < n) return 0;
    return ace_eq(s + len - n, n, suffix, n);
}

static int ace_starts_with(const char* s, int len, const char* prefix) {
    int n = 0;
    while (prefix[n]) n++;
    if (len < n) return 0;
    return ace_eq(s, n, prefix, n);
}

/* The path of a maps line: the sixth field, running to the end of the
 * line.  A path may hold spaces of its own ("/memfd:jit-cache
 * (deleted)" is one path), so it runs to the end and not to the next
 * space. */
static const char* ace_line_path(const char* line, int len, int* out_len) {
    int i = 0;
    int field = 0;
    while (i < len) {
        while (i < len && line[i] == ' ') i++;
        int start = i;
        while (i < len && line[i] != ' ') i++;
        if (i == start) break;
        field++;
        if (field == 6) {
            int end = len;
            while (end > start && line[end - 1] == ' ') end--;
            *out_len = end - start;
            return line + start;
        }
    }
    *out_len = 0;
    return 0;
}

/* The machine of a file, read through the GUEST's own syscalls -- the
 * same route the anti-cheat's file reader takes, and the same route
 * the port's own filter sits on.
 *
 * The anti-cheat reads 52 bytes (its own sub_4C9B84) and answers with
 * three kinds of thing: -1 when the file could not be opened or was
 * shorter than those 52 bytes, -2 when the bytes are not an ELF header
 * -- the magic, the EI_DATA byte and the EI_VERSION byte are all
 * checked -- and the e_machine out of the header otherwise. */
static int ace_file_machine(const char* path, int len) {
    static char buf[1024];
    if (len >= (int)sizeof(buf)) return -1;
    for (int i = 0; i < len; i++) buf[i] = path[i];
    buf[len] = 0;
    long fd = aopc_syscall3(AOPC_SYS_openat, AOPC_AT_FDCWD, (long)buf, AOPC_O_RDONLY);
    if (fd < 0) return -1;
    unsigned char header[52];
    long n = aopc_syscall3(AOPC_SYS_read, fd, (long)header, 52);
    aopc_syscall3(AOPC_SYS_close, fd, 0, 0);
    if (n != 52) return -1;
    if (header[0] != 0x7f || header[1] != 'E' || header[2] != 'L' || header[3] != 'F') {
        return -2;
    }
    if (header[5] != 1 || header[6] != 1) return -2;
    return (int)header[18] | ((int)header[19] << 8);
}

/* Does the text hold the other one?  The anti-cheat's own strstr
 * (sub_497980): the package's own name in a path is what exempts that
 * path from the scan. */
static int ace_contains(const char* s, int len, const char* needle, int nlen) {
    if (nlen <= 0 || nlen > len) return 0;
    for (int i = 0; i + nlen <= len; i++) {
        int k = 0;
        while (k < nlen && s[i + k] == needle[k]) k++;
        if (k == nlen) return 1;
    }
    return 0;
}

/* The length of a string, without a libc. */
static int ace_len(const char* s) {
    int n = 0;
    while (s[n]) n++;
    return n;
}

/* What a machine number says. */
static const char* ace_machine_name(int machine) {
    if (machine == 62) return "x86_64";
    if (machine == 3) return "i386";
    if (machine == 183) return "arm64";
    if (machine == 40) return "arm";
    if (machine == -1) return "unreadable";
    if (machine == -2) return "not an ELF";
    return "another machine";
}

/* One line of the maps, in the anti-cheat's own fields.
 *
 * Its parser reads the line with "%zx-%zx %c%c%c%c %x %x:%x %u %s": the
 * start and the end address, the four permission characters, the file
 * offset, the device, the inode and the path.  The two permission flags
 * the scan keeps are the FIRST one ('r') and the THIRD one ('x') -- a
 * module is a mapping that is readable AND executable. */
struct ace_line {
    unsigned long start;
    unsigned long end;
    unsigned long offset;
    char perms[5];
    const char* path;
    int path_len;
};

static int ace_hex(const char* s, int len, int* i, unsigned long* out) {
    unsigned long v = 0;
    int digits = 0;
    while (*i < len) {
        char c = s[*i];
        int d;
        if (c >= '0' && c <= '9') d = c - '0';
        else if (c >= 'a' && c <= 'f') d = c - 'a' + 10;
        else if (c >= 'A' && c <= 'F') d = c - 'A' + 10;
        else break;
        v = v * 16 + (unsigned long)d;
        digits++;
        (*i)++;
    }
    if (digits == 0) return 0;
    *out = v;
    return 1;
}

static int ace_parse_line(const char* line, int len, struct ace_line* out) {
    int i = 0;
    if (!ace_hex(line, len, &i, &out->start)) return 0;
    if (i >= len || line[i] != '-') return 0;
    i++;
    if (!ace_hex(line, len, &i, &out->end)) return 0;
    while (i < len && line[i] == ' ') i++;
    if (i + 4 > len) return 0;
    for (int k = 0; k < 4; k++) out->perms[k] = line[i + k];
    out->perms[4] = 0;
    i += 4;
    while (i < len && line[i] == ' ') i++;
    if (!ace_hex(line, len, &i, &out->offset)) return 0;
    out->path = ace_line_path(line, len, &out->path_len);
    return out->path != 0;
}

/* A module of the scan: one mapping, one path, and what the two
 * header reads say about it. */
#define ACE_MAX_MODULES 256
#define ACE_PATH_MAX 192

struct ace_module {
    char path[ACE_PATH_MAX];
    unsigned long start;
    unsigned long offset;
    int file_machine;  /* -1 unreadable, -2 not an ELF, else e_machine */
    int mem_read;      /* 0 not read, 1 read, 2 the address was not mapped */
    int mem_machine;   /* the machine, or -2 when the bytes are not a header */
};

static struct ace_module g_ace_modules[ACE_MAX_MODULES];

/* Is the address inside a mapping of the maps text?  The word the
 * anti-cheat reads is at (x30 - 8), and a load from an address that is
 * not mapped would take the process down -- so the question is asked
 * before the load. */
static int ace_addr_mapped(const char* maps, int len, unsigned long addr) {
    int i = 0;
    while (i < len) {
        int start = i;
        while (i < len && maps[i] != '\n') i++;
        int line_len = i - start;
        const char* line = maps + start;
        /* the first field is "start-end" in hex */
        unsigned long lo = 0, hi = 0;
        int j = 0;
        int digits = 0;
        while (j < line_len && line[j] != '-') {
            char c = line[j];
            int v;
            if (c >= '0' && c <= '9') v = c - '0';
            else if (c >= 'a' && c <= 'f') v = c - 'a' + 10;
            else if (c >= 'A' && c <= 'F') v = c - 'A' + 10;
            else break;
            lo = lo * 16 + (unsigned long)v;
            j++;
            digits++;
        }
        if (digits == 0 || j >= line_len || line[j] != '-') { i++; continue; }
        j++;
        digits = 0;
        while (j < line_len && line[j] != ' ') {
            char c = line[j];
            int v;
            if (c >= '0' && c <= '9') v = c - '0';
            else if (c >= 'a' && c <= 'f') v = c - 'a' + 10;
            else if (c >= 'A' && c <= 'F') v = c - 'A' + 10;
            else break;
            hi = hi * 16 + (unsigned long)v;
            j++;
            digits++;
        }
        if (digits > 0 && addr >= lo && addr < hi) return 1;
        i++;
    }
    return 0;
}


/* --- the second door: /proc/self/map_files --------------------------- */
/*
 * The anti-cheat reads /proc/self/map_files as well (its own
 * sub_2739E8, together with /proc/self/root/proc/self/fd), and the
 * port's filter takes the host's x86 modules out of the MAPS TEXT only.
 * The map_files directory is a second door to the same files: every
 * entry is the file behind one mapping, and the header behind it is
 * the header the scan asks about.  Nothing filters it, so the question
 * is asked here of the GUEST, with the guest's own syscalls.
 *
 * The name of an entry is the address range; the file behind it is
 * found in the HOST's maps (the same ranges, the same process), because
 * the report has to name the files and not the ranges.
 */
static const char* ace_host_path(const char* maps, int len, unsigned long start,
                                  int* out_len) {
    int i = 0;
    while (i < len) {
        int s = i;
        while (i < len && maps[i] != '\n') i++;
        int line_len = i - s;
        const char* line = maps + s;
        i++;
        struct ace_line ln;
        if (!ace_parse_line(line, line_len, &ln)) continue;
        if (ln.start == start) {
            *out_len = ln.path_len;
            return ln.path;
        }
    }
    *out_len = 0;
    return 0;
}

static void ace_map_files_scan(char* out, size_t out_size, const char* host_maps,
                               int host_maps_len) {
    struct aopc_dirent64 {
        unsigned long d_ino;
        long d_off;
        unsigned short d_reclen;
        unsigned char d_type;
        char d_name[1];
    };
    static char entries[16 * 1024];
    static char link[512];
    static char path[256];
    int total = 0, x86 = 0, arm = 0, other = 0, notelf = 0, unreadable = 0;
    int listed = 0;

    long fd = aopc_syscall3(AOPC_SYS_openat, AOPC_AT_FDCWD,
                            (long)"/proc/self/map_files", AOPC_O_RDONLY);
    append(out, out_size, "scan1 map_files: ");
    if (fd < 0) {
        append(out, out_size, "the guest cannot open it, errno ");
        append_int(out, out_size, (int)-fd);
        append(out, out_size, "\n");
        return;
    }

    for (;;) {
        long n = aopc_syscall3(AOPC_SYS_getdents64, fd, (long)entries,
                                (long)sizeof(entries));
        if (n <= 0) break;
        long i = 0;
        while (i < n) {
            struct aopc_dirent64* d = (struct aopc_dirent64*)(entries + i);
            if (d->d_reclen < 1 || i + (long)d->d_reclen > n) break;
            i += (long)d->d_reclen;

            int len = 0;
            const char* name = d->d_name;
            while (name[len] && len < 96) len++;
            if (len == 0) continue;
            if (len == 1 && name[0] == '.') continue;
            if (len == 2 && name[0] == '.' && name[1] == '.') continue;

            /* the range, and the file behind it */
            unsigned long start = 0;
            int k = 0;
            while (k < len && name[k] != '-') {
                char c = name[k];
                int v;
                if (c >= '0' && c <= '9') v = c - '0';
                else if (c >= 'a' && c <= 'f') v = c - 'a' + 10;
                else if (c >= 'A' && c <= 'F') v = c - 'A' + 10;
                else break;
                start = start * 16 + (unsigned long)v;
                k++;
            }

            const char* pre = "/proc/self/map_files/";
            int pl = 0;
            while (pre[pl]) { path[pl] = pre[pl]; pl++; }
            for (int q = 0; q < len && pl < (int)sizeof(path) - 1; q++) path[pl++] = name[q];
            path[pl] = 0;

            total++;
            int machine = ace_file_machine(path, pl);
            if (machine == 62 || machine == 3) {
                x86++;
                if (listed < 10) {
                    int hlen = 0;
                    const char* hp = ace_host_path(host_maps, host_maps_len, start, &hlen);
                    append(out, out_size, "\n  x86: ");
                    if (hp != 0) {
                        static char hbuf[256];
                        int ql = hlen < (int)sizeof(hbuf) - 1 ? hlen : (int)sizeof(hbuf) - 1;
                        for (int q = 0; q < ql; q++) hbuf[q] = hp[q];
                        hbuf[ql] = 0;
                        append(out, out_size, hbuf);
                    } else {
                        append(out, out_size, name);
                    }
                    listed++;
                }
            } else if (machine == 183 || machine == 40) {
                arm++;
            } else if (machine == -2) {
                notelf++;
            } else if (machine == -1) {
                unreadable++;
            } else {
                other++;
            }
        }
    }
    aopc_syscall3(AOPC_SYS_close, fd, 0, 0);

    append(out, out_size, "\nscan1 map_files: entries=");
    append_int(out, out_size, total);
    append(out, out_size, " x86=");
    append_int(out, out_size, x86);
    append(out, out_size, " arm64=");
    append_int(out, out_size, arm);
    append(out, out_size, " other=");
    append_int(out, out_size, other);
    append(out, out_size, " not-elf=");
    append_int(out, out_size, notelf);
    append(out, out_size, " unreadable=");
    append_int(out, out_size, unreadable);
    append(out, out_size, "\n");
}

JNIEXPORT jstring JNICALL
Java_aopc_osarch_probe_ProbeActivity_nativeAceScan(JNIEnv* env, jclass cls,
                                                   jstring packageName, jstring hostMapsText) {
    static char maps[512 * 1024];
    static char host_maps[512 * 1024];
    static char out[16384];

    out[0] = 0;
    int used = 0;
    (void)cls;

    /* The package's own name.  The anti-cheat takes it from the
     * framework and drops every path that holds it -- that is how the
     * game's own libraries stay out of its own scan. */
    const char* pkg = "";
    int pkg_len = 0;
    jstring pkg_ref = 0;
    if (packageName != 0) {
        const char* p = (*env)->GetStringUTFChars(env, packageName, 0);
        if (p != 0) {
            pkg = p;
            pkg_len = (int)ace_len(p);
            pkg_ref = packageName;
        }
    }

    /* The HOST's own maps.
     *
     * The anti-cheat's third scan reads eight bytes with a DIRECT load,
     * so the port's filter does not stand between it and the word: the
     * filter takes the bridge's own library out of the maps the GUEST
     * reads, and the word lives in that library.  The check below asks
     * the host's view of the maps, because that is the view that says
     * whether the address is mapped at all. */
    host_maps[0] = 0;
    int host_total = 0;
    if (hostMapsText != 0) {
        const char* h = (*env)->GetStringUTFChars(env, hostMapsText, 0);
        if (h != 0) {
            host_total = (int)ace_len(h);
            if (host_total > (int)sizeof(host_maps) - 1) {
                host_total = (int)sizeof(host_maps) - 1;
            }
            for (int k = 0; k < host_total; k++) host_maps[k] = h[k];
            host_maps[host_total] = 0;
            (*env)->ReleaseStringUTFChars(env, hostMapsText, h);
        }
    }

    /* --- scan 1: the modules ---------------------------------------- */
    long total = guest_read_file("/proc/self/maps", maps, (long)sizeof(maps) - 1);

    /* The anti-cheat's own eligible set, in its own order.
     *
     * A MODULE is a mapping that is READABLE AND EXECUTABLE -- its
     * parser keeps the first permission character and the third one and
     * drops the rest -- whose path ends with ".so" or with ".oat", and
     * whose path does not hold the package's own name.  A path under
     * /dev/ is dropped, and a path under /data/ is exempt -- but only
     * when the package name is empty, which it never is for a real
     * package.
     *
     * One module per path: the anti-cheat's list remembers the path
     * hashes it has seen and skips the second mapping of a path. */
    int eligible = 0;
    int overflow = 0;
    int file_x86 = 0;
    int file_arm = 0;
    int file_other = 0;
    int file_unreadable = 0;
    int mem_x86 = 0;
    int mem_arm = 0;
    int mem_not_elf = 0;
    int mem_failed = 0;
    int file_bad = 0;  /* the file's header was -2, or a machine it does not know */
    int v62 = 0;       /* the ratio rule's numerator */
    int pkg_paths = 0;
    int dev_paths = 0;
    int data_exempt = 0;
    int mod_count = 0;

    int i = 0;
    while (i < total) {
        int start = i;
        while (i < total && maps[i] != '\n') i++;
        int line_len = i - start;
        const char* line = maps + start;
        i++;
        if (line_len <= 0) continue;

        struct ace_line ln;
        if (!ace_parse_line(line, line_len, &ln)) continue;
        if (ln.path == 0 || ln.path_len == 0) continue;
        const char* path = ln.path;
        int plen = ln.path_len;

        if (pkg_len > 0 && ace_contains(path, plen, pkg, pkg_len)) {
            pkg_paths++;
            continue;
        }
        if (pkg_len == 0 && ace_starts_with(path, plen, "/data/")) {
            data_exempt++;
            continue;
        }
        if (ace_starts_with(path, plen, "/dev/")) { dev_paths++; continue; }
        if (!ace_ends_with(path, plen, ".so") && !ace_ends_with(path, plen, ".oat")) {
            continue;
        }
        /* readable AND executable */
        if (ln.perms[0] != 'r' || ln.perms[2] != 'x') continue;

        /* the same path again: the anti-cheat's list has it already */
        int seen = 0;
        for (int k = 0; k < mod_count; k++) {
            if (ace_eq(g_ace_modules[k].path, (int)ace_len(g_ace_modules[k].path),
                       path, plen)) {
                seen = 1;
                break;
            }
        }
        if (seen) continue;
        if (mod_count >= ACE_MAX_MODULES) { overflow++; continue; }

        struct ace_module* m = &g_ace_modules[mod_count];
        int n = plen < ACE_PATH_MAX - 1 ? plen : ACE_PATH_MAX - 1;
        for (int k = 0; k < n; k++) m->path[k] = path[k];
        m->path[n] = 0;
        m->start = ln.start;
        m->offset = ln.offset;
        m->file_machine = 0;
        m->mem_read = 0;
        m->mem_machine = 0;
        mod_count++;
    }

    /* The two header reads, per module.
     *
     * The first is the FILE's own header, read through the guest's
     * syscalls: an x86 machine there sets the flag and the scan stops
     * there.  The second is the header IN MEMORY, 52 bytes at the
     * mapping's own start: an x86 machine there sets the flag too, and
     * an arm64 one is what the dice rolls on. */
    for (int k = 0; k < mod_count; k++) {
        struct ace_module* m = &g_ace_modules[k];
        eligible++;

        int fm = ace_file_machine(m->path, (int)ace_len(m->path));
        m->file_machine = fm;
        int v41 = 0;
        if (fm == 62 || fm == 3) {
            file_x86++;
            continue;
        }
        if (fm == -2) {
            v41 = 1;
            file_bad++;
        } else if (fm == -1) {
            file_unreadable++;
        } else if (fm == 183 || fm == 40) {
            file_arm++;
        } else {
            v41 = 1;
            file_bad++;
            file_other++;
        }

        if (!ace_addr_mapped(maps, (int)total, m->start)) {
            m->mem_read = 2;
            mem_failed++;
            continue;
        }
        unsigned char header[52];
        const unsigned char* at = (const unsigned char*)m->start;
        for (int b = 0; b < 52; b++) header[b] = at[b];
        m->mem_read = 1;
        if (header[0] != 0x7f || header[1] != 'E' || header[2] != 'L' ||
            header[3] != 'F' || header[5] != 1 || header[6] != 1) {
            /* Not an ELF header where the mapping starts: the library
             * keeps its header in another load, and this one is the
             * code.  The read itself worked, so the ratio rule counts
             * this module. */
            m->mem_machine = -2;
            mem_not_elf++;
            v62 += v41;
            continue;
        }
        int mm = (int)header[18] | ((int)header[19] << 8);
        m->mem_machine = mm;
        if (mm == 62 || mm == 3) {
            mem_x86++;
            continue;
        }
        if (mm == 183 || mm == 40) {
            /* The dice: the anti-cheat rolls four per cent of these,
             * one roll per module. */
            mem_arm++;
            continue;
        }
        v62 += v41;
    }

    append(out, sizeof(out), "scan1 modules: eligible=");
    append_int(out, sizeof(out), eligible);
    append(out, sizeof(out), " (readable and executable, .so/.oat; dropped: package=");
    append_int(out, sizeof(out), pkg_paths);
    append(out, sizeof(out), " dev=");
    append_int(out, sizeof(out), dev_paths);
    append(out, sizeof(out), " data=");
    append_int(out, sizeof(out), data_exempt);
    if (overflow > 0) {
        append(out, sizeof(out), " over=");
        append_int(out, sizeof(out), overflow);
    }
    append(out, sizeof(out), ")\n");
    append(out, sizeof(out), "scan1 files: x86=");
    append_int(out, sizeof(out), file_x86);
    append(out, sizeof(out), " arm64=");
    append_int(out, sizeof(out), file_arm);
    append(out, sizeof(out), " other=");
    append_int(out, sizeof(out), file_other);
    append(out, sizeof(out), " unreadable=");
    append_int(out, sizeof(out), file_unreadable);
    append(out, sizeof(out), "\n");
    append(out, sizeof(out), "scan1 branch a (the FILE's header says x86): ");
    append_int(out, sizeof(out), file_x86);
    append(out, sizeof(out), " hit(s)\n");
    append(out, sizeof(out), "scan1 branch b (the header IN MEMORY says x86): ");
    append_int(out, sizeof(out), mem_x86);
    append(out, sizeof(out), " hit(s)\n");
    append(out, sizeof(out), "scan1 branch d (the dice, 4% per arm64 header in memory): ");
    append_int(out, sizeof(out), mem_arm);
    append(out, sizeof(out), " module(s)");
    if (mem_arm > 0) {
        /* the chance that at least one of the rolls comes up */
        unsigned int survive = 10000;
        for (int k = 0; k < mem_arm; k++) survive = survive * 96 / 100;
        append(out, sizeof(out), " -> ");
        append_int(out, sizeof(out), 100 - (int)(survive / 100));
        append(out, sizeof(out), "% in one scan");
    }
    append(out, sizeof(out), "\n");
    append(out, sizeof(out), "scan1 branch c (the ratio rule): numerator=");
    append_int(out, sizeof(out), v62);
    append(out, sizeof(out), " denominator=0 -> dead (the denominator is never filled)\n");
    append(out, sizeof(out), "scan1 branch e (the memory rule): failed reads=");
    append_int(out, sizeof(out), mem_failed);
    append(out, sizeof(out), " denominator=0 -> dead\n");
    append(out, sizeof(out), "scan1 memory: headers read=");
    append_int(out, sizeof(out), mem_arm + mem_x86 + mem_not_elf);
    append(out, sizeof(out), " not a header=");
    append_int(out, sizeof(out), mem_not_elf);
    append(out, sizeof(out), " unmapped=");
    append_int(out, sizeof(out), mem_failed);
    append(out, sizeof(out), "\n");
    for (int k = 0; k < mod_count && k < 128; k++) {
        struct ace_module* m = &g_ace_modules[k];
        append(out, sizeof(out), "  mod: ");
        append(out, sizeof(out), m->path);
        append(out, sizeof(out), " off=");
        append_hex(out, sizeof(out), (unsigned int)m->offset);
        append(out, sizeof(out), " file=");
        append(out, sizeof(out), ace_machine_name(m->file_machine));
        append(out, sizeof(out), " mem=");
        if (m->mem_read == 0) {
            append(out, sizeof(out), "<not read>");
        } else if (m->mem_read == 2) {
            append(out, sizeof(out), "<unmapped>");
        } else {
            append(out, sizeof(out), ace_machine_name(m->mem_machine));
        }
        append(out, sizeof(out), "\n");
    }

    /* The second door to the same files: the map_files directory, which
     * the port's own filter does not cover. */
    ace_map_files_scan(out, sizeof(out), host_maps, host_total);

    /* --- scan 2: the properties ------------------------------------- */
    /* The anti-cheat's own three comparisons (its sub_28D628), each one
     * of them enough on its own: the native bridge's own switch says
     * "1", the ISA property says "x86", or the native bridge property
     * names libhoudini.so. */
    static const char* scan2_names[] = {
        "ro.enable.native.bridge.exec",
        "ro.dalvik.vm.isa.arm",
        "ro.dalvik.vm.native.bridge",
    };
    static const char* scan2_wants[] = {"1", "x86", "libhoudini.so"};
    append(out, sizeof(out), "scan2 properties: ");
    if (__system_property_get == 0) {
        append(out, sizeof(out), "no __system_property_get in this process\n");
    } else {
        int hits = 0;
        for (unsigned int k = 0; k < sizeof(scan2_names) / sizeof(scan2_names[0]); k++) {
            static char value[256];
            value[0] = 0;
            __system_property_get(scan2_names[k], value);
            int hit = (ace_eq(value, (int)ace_len(value), scan2_wants[k],
                              (int)ace_len(scan2_wants[k]))) ? 1 : 0;
            if (hit) hits++;
            append(out, sizeof(out), scan2_names[k]);
            append(out, sizeof(out), "=");
            append(out, sizeof(out), value[0] ? value : "<absent>");
            append(out, sizeof(out), hit ? " HIT" : " no");
            append(out, sizeof(out), k + 1 == sizeof(scan2_names) / sizeof(scan2_names[0])
                                   ? "\n" : " ");
        }
        append(out, sizeof(out), "scan2 verdict: ");
        append_int(out, sizeof(out), hits);
        append(out, sizeof(out), " of 3 comparison(s) hit -> the flag ");
        append(out, sizeof(out), hits ? "goes UP" : "stays down");
        append(out, sizeof(out), "\n");
    }
    /* The properties around them, for the record. */
    static const char* names[] = {
        "ro.hardware",
        "ro.build.type",
        "ro.product.cpu.abilist",
    };
    append(out, sizeof(out), "scan2 context: ");
    if (__system_property_get != 0) {
        for (unsigned int k = 0; k < sizeof(names) / sizeof(names[0]); k++) {
            static char value[256];
            value[0] = 0;
            __system_property_get(names[k], value);
            append(out, sizeof(out), names[k]);
            append(out, sizeof(out), "=");
            append(out, sizeof(out), value[0] ? value : "<absent>");
            append(out, sizeof(out), k + 1 == sizeof(names) / sizeof(names[0]) ? "\n" : " ");
        }
    }

    /* --- scan 3: the self-memory probe ------------------------------ */
    unsigned long lr = 0;
    int have_lr = 0;
    if (pthread_create == 0) {
        append(out, sizeof(out), "scan3 probe: no pthread_create in this process\n");
    } else {
        void* tid = 0;
        g_ace_thread.have_lr = 0;
        g_ace_thread.lr = 0;
        if (pthread_create(&tid, 0, ace_thread_entry, 0) == 0) {
            for (int spin = 0; spin < 100000 && !g_ace_thread.have_lr; spin++) {
                aopc_syscall3(124, 0, 0, 0);  /* sched_yield */
            }
        }
        lr = g_ace_thread.lr;
        have_lr = g_ace_thread.have_lr;
    }

    append(out, sizeof(out), "scan3 probe: x30=");
    if (!have_lr) {
        append(out, sizeof(out), "<no thread>\n");
    } else if (lr == 0) {
        /* the anti-cheat's own code: a zero link register makes it skip
         * the probe (cmp x0, #0 -> return), so this is the clean state. */
        append(out, sizeof(out), "0x0 -> the scan skips the probe\n");
    } else {
        unsigned long addr = lr - 8;
        int mapped = ace_addr_mapped(host_maps, host_total, addr);
        int guest_mapped = ace_addr_mapped(maps, (int)total, addr);
        append(out, sizeof(out), "0x");
        char hex[24];
        int h = 0;
        unsigned long v = lr;
        if (v == 0) hex[h++] = '0';
        while (v > 0 && h < 23) {
            int d = (int)(v & 0xf);
            hex[h++] = (char)(d < 10 ? '0' + d : 'a' + d - 10);
            v >>= 4;
        }
        for (int k = h - 1; k >= 0; k--) {
            char one[2];
            one[0] = hex[k];
            one[1] = 0;
            append(out, sizeof(out), one);
        }
        append(out, sizeof(out), " word@x30-8=");
        if (!mapped) {
            append(out, sizeof(out), "<not mapped in the host's maps>\n");
        } else {
            unsigned long word = *(const unsigned long*)addr;
            unsigned long w = word;
            int k = 0;
            char digits[24];
            while (w > 0 && k < 23) {
                int d = (int)(w & 0xf);
                digits[k++] = (char)(d < 10 ? '0' + d : 'a' + d - 10);
                w >>= 4;
            }
            append(out, sizeof(out), "0x");
            for (int m = k - 1; m >= 0; m--) {
                char one[2];
                one[0] = digits[m];
                one[1] = 0;
                append(out, sizeof(out), one);
            }
            append(out, sizeof(out), word == 0 ? " -> TRIP (zero)"
                                : word == 0x00000000FFFFFF90UL ? " -> TRIP (the poison)"
                                : " -> clean");
            append(out, sizeof(out), guest_mapped ? " (the guest's maps show it too)"
                                                  : " (the port's filter hides it from the guest)");
            append(out, sizeof(out), "\n");
        }
    }

    if (pkg_ref != 0) (*env)->ReleaseStringUTFChars(env, pkg_ref, pkg);

    (void)used;
    return (*env)->NewStringUTF(env, out);
}
