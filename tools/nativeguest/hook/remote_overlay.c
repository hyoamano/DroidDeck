#include <pthread.h>

static int overlay_enabled(void) {
    return remote_ids && (__atomic_load_n(&remote_ids->active, __ATOMIC_ACQUIRE) & 2);
}

static const char *remote_relative(const char *path) {
    if (!path || !g_ddnatv_root_len || strncmp(path, g_ddnatv_root, g_ddnatv_root_len)) return NULL;
    const char *guest = path + g_ddnatv_root_len;
    if (strncmp(guest, REMOTE_MOUNT, sizeof(REMOTE_MOUNT) - 1)) return NULL;
    return guest + sizeof(REMOTE_MOUNT) - 1;
}

static const char *remote_candidate(int dirfd, const char *path, char *absolute) {
    if (!path || !*path || !g_ddnatv_root_len) return NULL;
    if (path[0] != '/') {
        if (!libc_syscall || (remote_ids && !__atomic_load_n(&remote_ids->active, __ATOMIC_ACQUIRE))) return NULL;
        char link[64];
        if (dirfd == AT_FDCWD) strcpy(link, "/proc/self/cwd");
        else snprintf(link, sizeof(link), "/proc/self/fd/%d", dirfd);
        ssize_t n = libc_syscall(SYS_readlinkat, AT_FDCWD, link, absolute, PATH_MAX - 1);
        if (n <= 0 || n + strlen(path) + 2 > PATH_MAX) return NULL;
        absolute[n] = '/';
        strcpy(absolute + n + 1, path);
        path = absolute;
    }
    return strstr(path, REMOTE_MOUNT) || strstr(path, "/steamapps/common/DroidDeck-") ? path : NULL;
}

static const char *overlay_name(int dirfd, const char *path, char *resolved, int directory) {
    char absolute[PATH_MAX];
    const char *given = remote_candidate(dirfd, path, absolute);
    if (!given) return NULL;
    const char *end = given + strlen(given);
    if (directory) while (end > given + 1 && end[-1] == '/') end--;
    const char *last = memrchr(given, '/', end - given);
    if (!last) return NULL;
    int found = 0;
    ddnatv_resolve_path(given, last - given, resolved, PATH_MAX, &found);
    size_t parent = strlen(resolved);
    if (!found || parent + (end - last) >= PATH_MAX) return remote_relative(given) ? "" : NULL;
    memcpy(resolved + parent, last, end - last);
    resolved[parent + (end - last)] = 0;
    const char *name = remote_relative(resolved);
    if (!name && remote_relative(given)) return "";
    return name;
}

static int overlay_path(int dirfd, const char *path) {
    if (remote_relative(path)) return 1;
    char resolved[PATH_MAX];
    return overlay_name(dirfd, path, resolved, 0) != NULL;
}

static mode_t overlay_umask(void) {
    // umask(0) would briefly change permissions for other threads.
    int fd = libc_syscall(SYS_openat, AT_FDCWD, "/proc/thread-self/status", O_RDONLY | O_CLOEXEC, 0);
    if (fd < 0) return 0077;
    char text[256];
    ssize_t n = libc_syscall(SYS_read, fd, text, sizeof(text) - 1);
    libc_syscall(SYS_close, fd);
    if (n <= 0) return 0077;
    text[n] = 0;
    const char *field = strstr(text, "\nUmask:");
    return field ? (mode_t)strtoul(field + 7, NULL, 8) : 0077;
}

static int overlay_mutate(int op, int dirfd, const char *path, int otherfd, const char *other, int flags, mode_t permissions) {
    char src[PATH_MAX], dst[PATH_MAX];
    const char *name = overlay_name(dirfd, path, src, op == 'M' || (op == 'D' && flags == 1));
    const char *to = other ? overlay_name(otherfd, other, dst, 0) : NULL;
    if (!name && !to) return -2;
    if (!overlay_enabled()) { errno = EROFS; return -1; }
    if (!name || (other && !to)) { errno = EXDEV; return -1; }
    if (!*name || (to && !*to)) { errno = EACCES; return -1; }
    if (name[strlen(name) - 1] == '/' || (to && to[strlen(to) - 1] == '/')) { errno = ENOTDIR; return -1; }
    int mode = flags;
    unsigned char sync = 0;
    if (op == 'W') {
        mode = (flags & O_ACCMODE) | (flags & O_CREAT ? 4 : 0) | (flags & O_EXCL ? 8 : 0)
            | (flags & O_TRUNC ? 16 : 0) | (flags & O_APPEND ? 32 : 0);
        sync = (flags & O_SYNC) == O_SYNC ? 2 : (flags & O_DSYNC) ? 1 : 0;
        if (sync) mode |= 64;
    } else if (flags & ~1) {
        errno = EOPNOTSUPP;
        return -1;
    }
    int create = op == 'M' || (op == 'W' && (flags & O_CREAT));
    uint16_t bits = 0;
    if (create) {
        mode |= 0x80;
        bits = htons(permissions & 0777 & ~overlay_umask());
    }
    int sock = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (sock < 0) return -1;
    // Zero length distinguishes mutations from the original read-only request.
    unsigned char header[] = { 0, 0, op, mode };
    int result = -1, error = EIO;
    if (!remote_connect(sock) && send(sock, header, sizeof(header), MSG_NOSIGNAL) == sizeof(header)
        && !remote_send_name(sock, name) && (!to || !remote_send_name(sock, to))
        && (!create || send(sock, &bits, sizeof(bits), MSG_NOSIGNAL) == sizeof(bits))
        && (!sync || send(sock, &sync, sizeof(sync), MSG_NOSIGNAL) == sizeof(sync))) {
        errno = EIO;
        result = remote_response(sock, flags, op);
        error = errno;
    }
    libc_syscall(SYS_close, sock);
    if (result < 0) errno = error;
    return result;
}

static void overlay_mode(int dirfd, const char *target, struct stat *st) {
    if (st && st->st_nlink == 1 && S_ISREG(st->st_mode) && !(st->st_mode & S_IWUSR) && overlay_enabled() &&
        overlay_path(dirfd, target)) st->st_mode |= S_IWUSR;
}

static void overlay_close_lock(void *arg) {
    int saved = errno;
    libc_syscall(SYS_close, (int)(intptr_t)arg);
    errno = saved;
}

static ssize_t overlay_finish(int lock, int cancel, ssize_t result) {
    if (lock >= 0) {
        overlay_close_lock((void *)(intptr_t)lock);
        pthread_setcancelstate(cancel, NULL);
    }
    return result;
}

static int overlay_lock(const char *path, short type, int *cancel) {
    pthread_setcancelstate(PTHREAD_CANCEL_DISABLE, cancel);
    int fd = libc_syscall(SYS_openat, AT_FDCWD, path, O_RDWR | O_NOFOLLOW | O_CLOEXEC, 0);
    if (fd < 0) {
        pthread_setcancelstate(*cancel, NULL);
        return -1;
    }
    struct flock range = { .l_type = type, .l_whence = SEEK_SET };
    if (libc_syscall(SYS_fcntl, fd, F_OFD_SETLKW, &range) == 0) return fd;
    return overlay_finish(fd, *cancel, -1);
}

static int overlay_open_local(const char *path, int flags, const struct stat *visible) {
    int fd = libc_syscall(SYS_openat, AT_FDCWD, path, flags | O_NOFOLLOW, 0);
    if (fd < 0) return -1;
    struct stat local;
    if (libc_syscall(SYS_fstat, fd, &local) || local.st_dev != visible->st_dev ||
        local.st_ino != visible->st_ino || !S_ISREG(local.st_mode)) {
        libc_syscall(SYS_close, fd);
        errno = ESTALE;
        return -1;
    }
    return fd;
}

static int overlay_read(const char *name, const char *target, int flags, const struct stat *visible) {
    const char *game = strchr(name, '/');
    const char *relative = game ? strchr(game + 1, '/') : NULL;
    if (!relative || game == name) { errno = EACCES; return -1; }
    char path[PATH_MAX];
    if (snprintf(path, sizeof(path), "%s/../remote-overlays/%.*s/files%s",
                 g_ddnatv_root, (int)(game - name), name, relative) >= (int)sizeof(path)) {
        errno = ENAMETOOLONG;
        return -1;
    }
    int fd = overlay_open_local(path, flags, visible);
    if (fd >= 0 || (errno != ESTALE && errno != ENOENT)) return fd;
    char lock_path[PATH_MAX];
    if (snprintf(lock_path, sizeof(lock_path), "%s/../remote-overlays/%.*s/metadata/lock",
                 g_ddnatv_root, (int)(game - name), name) >= (int)sizeof(lock_path)) {
        errno = ENAMETOOLONG;
        return -1;
    }
    int cancel;
    int lock = overlay_lock(lock_path, F_RDLCK, &cancel);
    if (lock < 0) return -1;
    struct stat fresh;
    if (!libc_syscall(SYS_newfstatat, AT_FDCWD, target, &fresh, AT_SYMLINK_NOFOLLOW))
        fd = overlay_open_local(path, flags, &fresh);
    return overlay_finish(lock, cancel, fd);
}

static int overlay_temp(char *pattern, const char *path, int suffix, int flags, int directory) {
    if (!overlay_path(AT_FDCWD, path)) return -2;
    size_t len = strlen(path), original = strlen(pattern);
    if (suffix < 0 || len >= PATH_MAX || (size_t)suffix + 6 > len || (size_t)suffix + 6 > original ||
        memcmp(path + len - suffix - 6, "XXXXXX", 6)) { errno = EINVAL; return -1; }
    char candidate[PATH_MAX];
    memcpy(candidate, path, len + 1);
    char *token = candidate + len - suffix - 6;
    for (int attempt = 0; attempt < 64; attempt++) {
        unsigned char bytes[6];
        if (libc_syscall(SYS_getrandom, bytes, sizeof(bytes), 0) != sizeof(bytes)) return -1;
        for (int i = 0; i < 6; i++) token[i] = "abcdefghijklmnopqrstuvwxyz0123456789"[bytes[i] % 36];
        int result = overlay_mutate(directory ? 'M' : 'W', AT_FDCWD, candidate, -1, NULL,
                                    directory ? 0 : flags | O_RDWR | O_EXCL | O_CREAT, directory ? 0700 : 0600);
        if (result >= 0) memcpy(pattern + original - suffix - 6, token, 6);
        if (result >= 0 || errno != EEXIST) return result;
    }
    errno = EEXIST;
    return -1;
}
