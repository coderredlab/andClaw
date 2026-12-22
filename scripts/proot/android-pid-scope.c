// SPDX-License-Identifier: GPL-2.0-or-later
// Compiled into the Android PRoot tracer. Some Android kernels have no
// CONFIG_PID_NS. Only then is there exactly one possible PID scope per boot.
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <linux/magic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/vfs.h>
#include <unistd.h>

#include "path/path.h"
#include "tracee/reg.h"
#include "tracee/mem.h"

static bool proc_fd(int fd, dev_t dev)
{
    struct statfs fs;
    struct stat st;
    return fd >= 0 && fstatfs(fd, &fs) == 0 && fs.f_type == PROC_SUPER_MAGIC &&
        fstat(fd, &st) == 0 && st.st_dev == dev;
}

static bool singleton_status(int proc, dev_t dev)
{
    int fd = openat(proc, "self/status", O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return false;
    char text[8192];
    size_t used = 0;
    bool complete = false;
    if (proc_fd(fd, dev)) {
        while (used < sizeof(text) - 1) {
            ssize_t n = read(fd, text + used, sizeof(text) - 1 - used);
            if (n <= 0) {
                complete = n == 0;
                break;
            }
            used += n;
        }
    }
    close(fd);
    if (!complete || used < 7 || memcmp(text, "Name:\t", 6) || text[used - 1] != '\n' ||
        memchr(text, '\0', used)) return false;
    text[used] = '\0';
    char pid[32], tgid[32];
    snprintf(pid, sizeof(pid), "Pid:\t%d", getpid());
    snprintf(tgid, sizeof(tgid), "Tgid:\t%d", getpid());
    int pids = 0, tgids = 0;
    bool voluntary = false, involuntary = false;
    char *next = text, *line;
    while ((line = strsep(&next, "\n"))) {
        if (!strncmp(line, "NSpid:", 6) || !strncmp(line, "NStgid:", 7) ||
            !strncmp(line, "NSpgid:", 7) || !strncmp(line, "NSsid:", 6)) return false;
        if (!strncmp(line, "Pid:", 4) && (strcmp(line, pid) || ++pids != 1)) return false;
        if (!strncmp(line, "Tgid:", 5) && (strcmp(line, tgid) || ++tgids != 1)) return false;
        if (!strncmp(line, "voluntary_ctxt_switches:", 24)) voluntary = true;
        if (!strncmp(line, "nonvoluntary_ctxt_switches:", 27)) involuntary = true;
    }
    return pids == 1 && tgids == 1 && voluntary && involuntary;
}

static bool mount_namespace(int proc, int ns)
{
    int fd = openat(ns, "mnt", O_PATH | O_CLOEXEC);
    if (fd < 0) return false;
    struct statfs fs;
    bool verified = false;
    if (fstatfs(fd, &fs) == 0) {
        verified = fs.f_type == NSFS_MAGIC;
    } else if (errno == EACCES) {
        // Android can deny nsfs getattr even for our own namespace. Require
        // the exact same kernel name on the pinned FD, not just a symlink.
        char path[32], name[32], pinned[32];
        snprintf(path, sizeof(path), "self/fd/%d", fd);
        ssize_t n = readlinkat(ns, "mnt", name, sizeof(name));
        if (n >= 7 && n < (ssize_t)sizeof(name) && !memcmp(name, "mnt:[", 5) &&
            name[5] >= '1' && name[5] <= '9' && name[n - 1] == ']' &&
            readlinkat(proc, path, pinned, sizeof(pinned)) == n && !memcmp(name, pinned, n)) {
            name[n - 1] = '\0';
            verified = strspn(name + 5, "0123456789") == (size_t)n - 6 &&
                strtoull(name + 5, NULL, 10) <= UINT32_MAX;
        }
    }
    close(fd);
    return verified;
}

static bool singleton_namespaces(int proc, dev_t dev)
{
    int fd = openat(proc, "self/ns", O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return false;
    DIR *dir = fdopendir(fd);
    if (!dir) {
        close(fd);
        return false;
    }
    struct stat st;
    bool verified = false, mnt = false;
    if (!proc_fd(fd, dev) || fstatat(fd, "pid", &st, AT_SYMLINK_NOFOLLOW) != -1 || errno != ENOENT ||
        fstatat(fd, "pid_for_children", &st, AT_SYMLINK_NOFOLLOW) != -1 || errno != ENOENT) goto out;
    for (int i = 0; i <= 64; ++i) {
        errno = 0;
        struct dirent *entry = readdir(dir);
        if (!entry) {
            verified = !errno && mnt && mount_namespace(proc, fd);
            break;
        }
        if (!strcmp(entry->d_name, "pid") || !strcmp(entry->d_name, "pid_for_children")) break;
        if (!strcmp(entry->d_name, "mnt")) {
            if (mnt || entry->d_type != DT_LNK) break;
            mnt = true;
        }
    }
out:
    closedir(dir);
    return verified;
}

bool android_pid_path(const char *path)
{
    return !strcmp(path, "/proc/self/ns/pid") || !strcmp(path, "/proc/thread-self/ns/pid");
}

// Keep an unsupported, denied or remapped /proc opaque. The identity used by
// the SDK is the real proc root inode; it is not a namespace FD or an nsfs ID.
ino_t android_pid_scope(const Tracee *tracee, const char *host)
{
    const char *profile = getenv("PROOT_ANDROID_PID_SCOPE_COMPAT");
    if (!profile || strcmp(profile, "proc-singleton-v1")) return 0;
    char self[64], thread[64];
    snprintf(self, sizeof(self), "/proc/%d/ns/pid", tracee->pid);
    snprintf(thread, sizeof(thread), "/proc/%d/task/%d/ns/pid", getpid(), getpid());
    if (strcmp(host, self) && strcmp(host, thread)) return 0;
    struct stat root, st;
    if (lstat(host, &st) != -1 || errno != ENOENT) return 0;
    int proc = open("/proc", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (proc < 0) return 0;
    // The tracer is single-threaded and stays outside the guest. Kernel
    // CONFIG_PID_NS cannot change across the traced fork/exec tree.
    static bool singleton;
    ino_t inode = 0;
    if (!fstat(proc, &root) && root.st_ino == 1 && proc_fd(proc, root.st_dev)) {
        if (!singleton) singleton = singleton_status(proc, root.st_dev) && singleton_namespaces(proc, root.st_dev);
        if (singleton) inode = root.st_ino;
    }
    close(proc);
    return inode;
}

int android_pid_readlink(Tracee *tracee)
{
    char path[PATH_MAX];
    if (read_path(tracee, path, peek_reg(tracee, ORIGINAL, SYSARG_2)) <= 0 || !android_pid_path(path) ||
        read_path(tracee, path, peek_reg(tracee, MODIFIED, SYSARG_2)) <= 0) return -ENOENT;
    ino_t inode = android_pid_scope(tracee, path);
    if (!inode) return -ENOENT;
    char target[32];
    int n = snprintf(target, sizeof(target), "pid:[%" PRIuMAX "]", (uintmax_t)inode);
    size_t size = peek_reg(tracee, ORIGINAL, SYSARG_4);
    if (!size) return -EINVAL;
    if (size > (size_t)n) size = n;
    int rc = write_data(tracee, peek_reg(tracee, ORIGINAL, SYSARG_3), target, size);
    return rc < 0 ? -EFAULT : (int)size;
}
