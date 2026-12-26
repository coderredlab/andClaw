#define _GNU_SOURCE
#include <jni.h>
#include <errno.h>
#include <dirent.h>
#include <fcntl.h>
#include <limits.h>
#include <inttypes.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#ifndef F_OFD_SETLKW
#define F_OFD_SETLKW 38
#endif

#define MAX_PROOF_TASKS 4096
#define THREAD_FD_LIST_BYTES (MAX_PROOF_TASKS * 12)

static int capability_fd(int fd)
{
    if (fd < 0 || fd >= 3) return fd;
    int duplicate = fcntl(fd, F_DUPFD_CLOEXEC, 3);
    int saved = errno;
    close(fd);
    errno = saved;
    return duplicate;
}

/* Preopen from the Java thread group itself. Child-side proc/tid permission
 * checks may fail on Android even when a parent directory FD was inherited. */
static int open_thread_stats(int *fds, size_t *count, char *list, size_t capacity)
{
    DIR *tasks = opendir("/proc/self/task");
    if (!tasks) return -1;
    int result = -1;
    size_t used = 0;
    for (;;) {
        errno = 0;
        struct dirent *entry = readdir(tasks);
        if (!entry) {
            if (errno == 0 && *count > 0) result = 0;
            break;
        }
        size_t digits = strspn(entry->d_name, "0123456789");
        if (digits == 0 || entry->d_name[digits] != '\0') continue;
        if (*count >= MAX_PROOF_TASKS || digits > 10) break;
        char relative[64];
        memcpy(relative, entry->d_name, digits);
        memcpy(relative + digits, "/stat", 6);
        int fd = capability_fd(openat(dirfd(tasks), relative, O_RDONLY | O_NOFOLLOW | O_CLOEXEC));
        if (fd < 0) {
            if (errno == ENOENT) continue; /* Exited before capture: not a lower-bound task. */
            break;
        }
        int length = snprintf(list + used, capacity - used, "%s%d", *count ? "," : "", fd);
        if (length < 0 || (size_t)length >= capacity - used) {
            close(fd);
            break;
        }
        used += (size_t)length;
        fds[(*count)++] = fd;
    }
    closedir(tasks);
    return result;
}

static int copy_bytes(JNIEnv *env, jbyteArray bytes, char *target)
{
    if (bytes == NULL) return 0;
    jsize length = (*env)->GetArrayLength(env, bytes);
    if (length <= 0 || length >= PATH_MAX) return 0;
    (*env)->GetByteArrayRegion(env, bytes, 0, length, (jbyte *)target);
    if ((*env)->ExceptionCheck(env) || memchr(target, '\0', (size_t)length)) return 0;
    target[length] = '\0';
    return 1;
}

static int owned_gate(const struct stat *st)
{
    return S_ISREG(st->st_mode) && st->st_uid == getuid() && st->st_nlink == 1 &&
           (st->st_mode & 07777) == 0600 && st->st_size == 0;
}

static int same_inode(const struct stat *a, const struct stat *b)
{
    return a->st_dev == b->st_dev && a->st_ino == b->st_ino;
}

static int validate_gate(int fd, const char *path)
{
    struct stat pinned, named;
    return fstat(fd, &pinned) == 0 && owned_gate(&pinned) &&
           lstat(path, &named) == 0 && owned_gate(&named) && same_inode(&pinned, &named);
}

JNIEXPORT jint JNICALL
Java_com_coderred_andclaw_proroot_NativeStartupBridge_nativeAcquire(
    JNIEnv *env, jobject instance, jbyteArray path_bytes)
{
    (void)instance;
    char path[PATH_MAX];
    if (!copy_bytes(env, path_bytes, path) || path[0] != '/') return -EINVAL;
    char *leaf = strrchr(path, '/');
    if (leaf == NULL || leaf == path || strcmp(leaf + 1, "native-launch-admission.lock") != 0) return -EINVAL;
    *leaf = '\0';
    int directory = open(path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (directory < 0) return -errno;
    int result = -EACCES;
    int fd = -1;
    struct stat parent, current, st, named;
    if (fstat(directory, &parent) != 0 || !S_ISDIR(parent.st_mode) || parent.st_uid != getuid()) goto done;
    fd = capability_fd(openat(directory, leaf + 1, O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK, 0600));
    if (fd < 0) { result = -errno; goto done; }
    if (fstat(fd, &st) != 0 || !owned_gate(&st)) goto done;
    struct flock lock = { .l_type = F_WRLCK, .l_whence = SEEK_SET, .l_start = 0, .l_len = 0 };
    int acquired;
    do { acquired = fcntl(fd, F_OFD_SETLKW, &lock); } while (acquired < 0 && errno == EINTR);
    if (acquired < 0) { result = -errno; goto done; }
    if (fstatat(directory, leaf + 1, &named, AT_SYMLINK_NOFOLLOW) != 0 ||
        !owned_gate(&named) || !same_inode(&st, &named) || lstat(path, &current) != 0 ||
        !S_ISDIR(current.st_mode) || current.st_uid != getuid() || !same_inode(&parent, &current)) goto done;
    result = fd;
    fd = -1;
done:
    if (fd >= 0) close(fd);
    close(directory);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_coderred_andclaw_proroot_NativeStartupBridge_nativeValidate(
    JNIEnv *env, jobject instance, jint fd, jbyteArray path_bytes)
{
    (void)instance;
    char path[PATH_MAX];
    return fd >= 0 && copy_bytes(env, path_bytes, path) && validate_gate(fd, path) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_coderred_andclaw_proroot_NativeStartupBridge_nativeClose(JNIEnv *env, jobject instance, jint fd)
{
    (void)env;
    (void)instance;
    /* Never F_UNLCK: a controlled child may still hold this same OFD after the
     * Java owner dies. Only final-reference close releases global admission. */
    return close(fd) == 0 ? 0 : -errno;
}

static void child_refused(int trace, const char *message, size_t length)
{
    if (trace >= 0) (void)write(STDERR_FILENO, message, length);
    _exit(125);
}

/* Optional diagnostic pipe only carries launcher stderr. Nonblocking writes
 * ensure a failed worker can't deadlock the thread that still owns admission. */
static int run_inherited(int admission, int pidfd, const int *threads, size_t count,
                         char *const argv[], char *diagnostic, size_t capacity)
{
    char *environment[] = { "PATH=/system/bin:/system/xbin:/usr/bin:/bin", NULL };
    int trace[2] = { -1, -1 };
    if (diagnostic && pipe2(trace, O_CLOEXEC | O_NONBLOCK) == 0) {
        trace[0] = capability_fd(trace[0]);
        trace[1] = capability_fd(trace[1]);
    }
    /* No pthread/ART atfork handlers or JNI work in the child. */
#ifdef SYS_fork
    pid_t child = (pid_t)syscall(SYS_fork);
#else
    pid_t child = (pid_t)syscall(SYS_clone, SIGCHLD, 0, 0, 0, 0);
#endif
    if (child == 0) {
        if (trace[1] >= 0 && dup2(trace[1], STDERR_FILENO) < 0) _exit(125);
        static const char inherited_fd[] = "andclaw-worker bridge-inherited-fd 0\n";
        static const char exec_failed[] = "andclaw-worker bridge-exec 0\n";
        if ((pidfd >= 0 && fcntl(pidfd, F_SETFD, 0) != 0) ||
            fcntl(admission, F_SETFD, 0) != 0)
            child_refused(trace[1], inherited_fd, sizeof(inherited_fd) - 1);
        for (size_t i = 0; i < count; ++i)
            if (fcntl(threads[i], F_SETFD, 0) != 0)
                child_refused(trace[1], inherited_fd, sizeof(inherited_fd) - 1);
        execve(argv[0], argv, environment);
        child_refused(trace[1], exec_failed, sizeof(exec_failed) - 1);
    }
    int status, error = errno;
    pid_t waited = -1;
    if (trace[1] >= 0) close(trace[1]);
    if (child > 0) {
        do { waited = waitpid(child, &status, 0); } while (waited < 0 && errno == EINTR);
        error = errno;
    }
    int result = waited > 0 && WIFEXITED(status) ? WEXITSTATUS(status) : 125;
    if (diagnostic && result != 0) {
        if (child < 0 || waited < 0) {
            snprintf(diagnostic, capacity, "andclaw-worker %s %d\n",
                     child < 0 ? "bridge-fork" : "bridge-wait", error);
        } else if (WIFSIGNALED(status)) {
            snprintf(diagnostic, capacity, "andclaw-worker bridge-signal %d\n", WTERMSIG(status));
        } else if (trace[0] >= 0) {
            ssize_t bytes;
            do { bytes = read(trace[0], diagnostic, capacity - 1); } while (bytes < 0 && errno == EINTR);
            if (bytes > 0) diagnostic[bytes] = '\0';
        }
    }
    if (trace[0] >= 0) close(trace[0]);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_coderred_andclaw_proroot_NativeStartupBridge_nativeRunWorker(
    JNIEnv *env, jobject instance, jint admission, jbyteArray launcher_bytes, jint action,
    jobjectArray arguments, jbyteArray diagnostic)
{
    (void)instance;
    const int expected = action == 0 || action == 2 || action == 6 ? 5 :
        action == 1 || action == 5 ? 4 : action == 3 || action == 7 ? 1 :
        action == 4 ? 0 : action == 8 ? 2 : -1;
    if (expected < 0 || arguments == NULL || (*env)->GetArrayLength(env, arguments) != expected) return 125;
    char launcher[PATH_MAX];
    char values[5][PATH_MAX];
    if (!copy_bytes(env, launcher_bytes, launcher) || launcher[0] != '/') return 125;
    struct stat gate;
    if (admission < 0 || fstat(admission, &gate) != 0 || !owned_gate(&gate)) return 125;
    for (int i = 0; i < expected; ++i) {
        jbyteArray value = (*env)->GetObjectArrayElement(env, arguments, i);
        if (value == NULL) return 125;
        int copied = copy_bytes(env, value, values[i]);
        (*env)->DeleteLocalRef(env, value);
        if (!copied) return 125;
    }
    char detail[256] = { 0 };
    char *trace = diagnostic && (*env)->GetArrayLength(env, diagnostic) >= (jsize)sizeof(detail)
        ? detail : NULL;
    if (action == 2 || action == 3 || action == 4 || action == 7) {
        char *argv[8] = { launcher, action == 2 ? "--startup-lease-proof" :
            action == 3 ? "--native-v2-present" :
            action == 4 ? "--startup-uid-capabilities" : "--native-inode-mode", NULL };
        for (int i = 0; i < expected; ++i) argv[i + 2] = values[i];
        argv[expected + 2] = NULL;
        int result = run_inherited(admission, -1, NULL, 0, argv, trace, sizeof(detail));
        if (trace && result != 0)
            (*env)->SetByteArrayRegion(env, diagnostic, 0, sizeof(detail), (const jbyte *)detail);
        return result;
    }
    const pid_t owner = getpid();
    int thread_fds[MAX_PROOF_TASKS];
    char thread_list[THREAD_FD_LIST_BYTES];
    size_t thread_count = 0;
    int result = 125;
    int pidfd = -1;
    timer_t resume_timer;
    int timer_created = 0;
    const char *phase = "bridge-tasks";
    if (open_thread_stats(thread_fds, &thread_count, thread_list, sizeof(thread_list)) != 0) goto finished;
    phase = "bridge-pidfd";
    pidfd = capability_fd((int)syscall(434 /* pidfd_open */, owner, 0));
    if (pidfd < 0) goto finished;
    struct sigevent event = { .sigev_notify = SIGEV_SIGNAL, .sigev_signo = SIGCONT };
    phase = "bridge-resume-timer";
    if (timer_create(CLOCK_MONOTONIC, &event, &resume_timer) != 0) goto finished;
    timer_created = 1;
    struct timespec deadline;
    phase = "bridge-clock";
    if (clock_gettime(CLOCK_MONOTONIC, &deadline) != 0) goto finished;
    deadline.tv_nsec += 500000000L;
    if (deadline.tv_nsec >= 1000000000L) { deadline.tv_sec++; deadline.tv_nsec -= 1000000000L; }
    uint64_t deadline_ns = (uint64_t)deadline.tv_sec * UINT64_C(1000000000) + (uint64_t)deadline.tv_nsec;
    char numbers[4][32];
    snprintf(numbers[0], sizeof(numbers[0]), "%ld", (long)owner);
    snprintf(numbers[1], sizeof(numbers[1]), "%d", pidfd);
    snprintf(numbers[2], sizeof(numbers[2]), "%d", admission);
    snprintf(numbers[3], sizeof(numbers[3]), "%" PRIu64, deadline_ns);
    char *argv[13];
    argv[0] = launcher;
    argv[1] = action == 0 ? "--startup-uid-proof" : action == 1 ? "--migrate-native-v2" :
        action == 5 ? "--gateway-uid-proof" : action == 6 ? "--reconcile-native-inode-v4" :
        "--native-inode-batch";
    argv[2] = numbers[0];
    argv[3] = numbers[1];
    argv[4] = thread_list;
    argv[5] = numbers[2];
    argv[6] = numbers[3];
    for (int i = 0; i < expected; ++i) argv[i + 7] = values[i];
    argv[expected + 7] = NULL;
    /* Keep resuming until the exact child is reaped: it can be descheduled
     * past the first expiry before delivering STOP. The original absolute
     * deadline still bounds proof acceptance; later pulses only prevent a
     * dead/delayed helper from leaving the Java group stopped indefinitely. */
    struct itimerspec expiry = {
        .it_interval = { .tv_sec = 0, .tv_nsec = 500000000L },
        .it_value = deadline,
    };
    phase = "bridge-resume-timer";
    if (timer_settime(resume_timer, TIMER_ABSTIME, &expiry, NULL) != 0) goto finished;
    result = run_inherited(admission, pidfd, thread_fds, thread_count, argv, trace, sizeof(detail));
    /* A helper that dies right after sending STOP can be reaped before the stop
     * takes effect. No new STOP can follow the reap, and generating SIGCONT
     * discards a pending one, so the timer is never deleted under a stopped group. */
    kill(owner, SIGCONT);
    phase = NULL;
finished:
    if (trace && phase) snprintf(detail, sizeof(detail), "andclaw-worker %s %d\n", phase, errno);
    if (timer_created) timer_delete(resume_timer);
    if (pidfd >= 0) close(pidfd);
    for (size_t i = 0; i < thread_count; ++i) close(thread_fds[i]);
    if (trace && result != 0)
        (*env)->SetByteArrayRegion(env, diagnostic, 0, sizeof(detail), (const jbyte *)detail);
    return result;
}
