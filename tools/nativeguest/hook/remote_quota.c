#ifndef DDNATV_HOST_TEST
#include <dirent.h>
#include <sys/uio.h>

static int quota_charge(int parent, const char *name, unsigned depth, uint64_t *remaining) {
    if (depth > 128) { errno = ELOOP; return -1; }
    int fd = libc_syscall(SYS_openat, parent, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
    if (fd < 0) return -1;
    DIR *dir = fdopendir(fd);
    if (!dir) { libc_syscall(SYS_close, fd); return -1; }
    int error = 0;
    for (;;) {
        errno = 0;
        struct dirent *entry = readdir(dir);
        if (!entry) { error = errno; break; }
        const char *child = entry->d_name;
        if (!strcmp(child, ".") || !strcmp(child, "..")) continue;
        struct stat st;
        if (libc_syscall(SYS_newfstatat, fd, child, &st, AT_SYMLINK_NOFOLLOW)) { error = errno; break; }
        if (S_ISDIR(st.st_mode)) {
            if (quota_charge(fd, child, depth + 1, remaining)) { error = errno; break; }
        } else if (!S_ISREG(st.st_mode)) {
            error = EIO;
            break;
        } else if ((uint64_t)st.st_size > *remaining) {
            error = ENOSPC;
            break;
        } else {
            *remaining -= st.st_size;
        }
    }
    closedir(dir);
    if (error) { errno = error; return -1; }
    return 0;
}

// OFD locks also conflict with the service's FileChannel lock.
static int quota_active(void) {
    return remote_ids && (__atomic_load_n(&remote_ids->active, __ATOMIC_ACQUIRE) & 4);
}

enum quota_operation { QUOTA_WRITE, QUOTA_TRUNCATE, QUOTA_SEEK };

static __attribute__((noinline)) int quota_begin(int fd, off_t offset, size_t bytes, const struct iovec *iov, int count,
                                                 enum quota_operation op, int *cancel) {
    char link[64], path[512];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    ssize_t n = libc_syscall(SYS_readlinkat, AT_FDCWD, link, path, sizeof(path) - 1);
    if (n <= 0) return -2;
    path[n] = 0;
    char *id = strstr(path, "/remote-overlays/");
    if (!id) return -2;
    char *tail = strchr(id + sizeof("/remote-overlays/") - 1, '/');
    if (!tail || strncmp(tail, "/files/", 7)) return -2;
    if (tail - path + sizeof("/metadata/lock") > sizeof(path)) { errno = ENAMETOOLONG; return -1; }
    strcpy(tail, "/metadata/lock");
    int lock = overlay_lock(path, op == QUOTA_SEEK ? F_RDLCK : F_WRLCK, cancel);
    if (lock < 0 || op == QUOTA_SEEK) return lock;
    struct stat st;
    if (libc_syscall(SYS_fstat, fd, &st)) return overlay_finish(lock, *cancel, -1);
    if (op == QUOTA_WRITE) {
        if (count < 0 || count > IOV_MAX) { errno = EINVAL; return overlay_finish(lock, *cancel, -1); }
        for (int i = 0; i < count; i++) {
            if (!iov || iov[i].iov_len > SSIZE_MAX - bytes) { errno = EINVAL; return overlay_finish(lock, *cancel, -1); }
            bytes += iov[i].iov_len;
        }
        int flags = libc_syscall(SYS_fcntl, fd, F_GETFL, 0);
        if (flags < 0) return overlay_finish(lock, *cancel, -1);
        if (flags & O_APPEND) offset = st.st_size;
        else if (offset == -1) offset = libc_syscall(SYS_lseek, fd, 0, SEEK_CUR);
        if (offset < 0) { errno = EINVAL; return overlay_finish(lock, *cancel, -1); }
        if (!bytes) return lock;
    }
    if (bytes > (uint64_t)INT64_MAX - offset) { errno = ENOSPC; return overlay_finish(lock, *cancel, -1); }
    off_t end = offset + bytes;
    if (end <= st.st_size) return lock;
    char limit[32] = {0}, *stop;
    if (libc_syscall(SYS_read, lock, limit, sizeof(limit) - 1) <= 0) { errno = EIO; return overlay_finish(lock, *cancel, -1); }
    uint64_t remaining = strtoull(limit, &stop, 10);
    if (*stop || !st.st_nlink || remaining < (uint64_t)(end - st.st_size)) {
        errno = ENOSPC;
        return overlay_finish(lock, *cancel, -1);
    }
    remaining -= end - st.st_size;
    strcpy(tail, "/metadata/copy");
    if (!libc_syscall(SYS_newfstatat, AT_FDCWD, path, &st, AT_SYMLINK_NOFOLLOW)) {
        if ((uint64_t)st.st_size > remaining) { errno = ENOSPC; return overlay_finish(lock, *cancel, -1); }
        remaining -= st.st_size;
    } else if (errno != ENOENT) return overlay_finish(lock, *cancel, -1);
    strcpy(tail, "/files");
    if (quota_charge(AT_FDCWD, path, 0, &remaining)) return overlay_finish(lock, *cancel, -1);
    return lock;
}

#define GUARDED_IO(name, result, parameters, arguments, ...) \
    result name parameters { \
        static __typeof__(&name) original; \
        if (!original) original = dlsym(RTLD_NEXT, #name); \
        if (!original) { errno = ENOSYS; return -1; } \
        if (!quota_active()) return original arguments; \
        int saved = errno; \
        int cancel; \
        int lock = quota_begin(fd, __VA_ARGS__, &cancel); \
        if (lock == -1) return -1; \
        errno = saved; \
        if (lock < 0) return original arguments; \
        result value; \
        pthread_cleanup_push(overlay_close_lock, (void *)(intptr_t)lock); \
        pthread_setcancelstate(cancel, NULL); \
        value = original arguments; \
        pthread_setcancelstate(PTHREAD_CANCEL_DISABLE, NULL); \
        pthread_cleanup_pop(1); \
        pthread_setcancelstate(cancel, NULL); \
        return value; \
    }

GUARDED_IO(write, ssize_t, (int fd, const void *buf, size_t n), (fd, buf, n), -1, n, NULL, 0, QUOTA_WRITE)
GUARDED_IO(pwrite, ssize_t, (int fd, const void *buf, size_t n, off_t pos), (fd, buf, n, pos), pos, n, NULL, 0, QUOTA_WRITE)
GUARDED_IO(writev, ssize_t, (int fd, const struct iovec *v, int n), (fd, v, n), -1, 0, v, n, QUOTA_WRITE)
GUARDED_IO(pwritev, ssize_t, (int fd, const struct iovec *v, int n, off_t pos), (fd, v, n, pos), pos, 0, v, n, QUOTA_WRITE)
GUARDED_IO(ftruncate, int, (int fd, off_t size), (fd, size), 0, size, NULL, 0, QUOTA_TRUNCATE)
GUARDED_IO(lseek, off_t, (int fd, off_t pos, int whence), (fd, pos, whence), 0, 0, NULL, 0, QUOTA_SEEK)
#undef GUARDED_IO

#ifdef __LP64__
__asm__(
    ".globl pwrite64\n.set pwrite64, pwrite\n"
    ".globl pwritev64\n.set pwritev64, pwritev\n"
    ".globl ftruncate64\n.set ftruncate64, ftruncate\n"
    ".globl lseek64\n.set lseek64, lseek\n"
);
#endif
#endif
