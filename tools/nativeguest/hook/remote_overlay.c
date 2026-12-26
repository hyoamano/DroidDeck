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

static const char *overlay_name(int dirfd, const char *path, char *resolved) {
    char absolute[PATH_MAX];
    const char *given = remote_candidate(dirfd, path, absolute);
    if (!given) return NULL;
    const char *last = strrchr(given, '/');
    int found = 0;
    ddnatv_resolve_path(given, last - given, resolved, PATH_MAX, &found);
    if (!found || strlen(resolved) + strlen(last) >= PATH_MAX) return remote_relative(given) ? "" : NULL;
    strcat(resolved, last);
    const char *name = remote_relative(resolved);
    if (!name && remote_relative(given)) return "";
    return name;
}

static int overlay_path(int dirfd, const char *path) {
    if (remote_relative(path)) return 1;
    char resolved[PATH_MAX];
    return overlay_name(dirfd, path, resolved) != NULL;
}

static int overlay_mutate(int op, int dirfd, const char *path, int otherfd, const char *other, int flags) {
    char src[PATH_MAX], dst[PATH_MAX];
    const char *name = overlay_name(dirfd, path, src);
    const char *to = other ? overlay_name(otherfd, other, dst) : NULL;
    if (!name && !to) return -2;
    if (!overlay_enabled()) { errno = EROFS; return -1; }
    if (!name || (other && !to)) { errno = EXDEV; return -1; }
    if (!*name || (to && !*to)) { errno = EACCES; return -1; }
    int mode = flags;
    if (op == 'W') {
        mode = (flags & O_ACCMODE) | (flags & O_CREAT ? 4 : 0) | (flags & O_EXCL ? 8 : 0)
            | (flags & O_TRUNC ? 16 : 0) | (flags & O_APPEND ? 32 : 0);
    } else if (flags & ~1) {
        errno = EOPNOTSUPP;
        return -1;
    }
    int sock = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (sock < 0) return -1;
    // Zero length distinguishes mutations from the original read-only request.
    unsigned char header[] = { 0, 0, op, mode };
    int result = -1, error = EIO;
    if (!remote_connect(sock) && send(sock, header, sizeof(header), MSG_NOSIGNAL) == sizeof(header)
        && !remote_send_name(sock, name) && (!to || !remote_send_name(sock, to))) {
        errno = EIO;
        result = remote_response(sock, flags, op);
        error = errno;
    }
    libc_syscall(SYS_close, sock);
    if (result < 0) errno = error;
    return result;
}

static void overlay_mode(int dirfd, const char *target, struct stat *st) {
    if (st && S_ISREG(st->st_mode) && !(st->st_mode & S_IWUSR) && overlay_enabled() &&
        overlay_path(dirfd, target)) st->st_mode |= S_IWUSR;
}

static int overlay_read(const char *name, int flags, const struct stat *visible) {
    const char *game = strchr(name, '/');
    const char *relative = game ? strchr(game + 1, '/') : NULL;
    if (!relative || game == name) { errno = EACCES; return -1; }
    char path[PATH_MAX];
    if (snprintf(path, sizeof(path), "%s/../remote-overlays/%.*s/files%s",
                 g_ddnatv_root, (int)(game - name), name, relative) >= (int)sizeof(path)) {
        errno = ENAMETOOLONG;
        return -1;
    }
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
                                    directory ? 0 : flags | O_RDWR | O_EXCL | O_CREAT);
        if (result >= 0) memcpy(pattern + original - suffix - 6, token, 6);
        if (result >= 0 || errno != EEXIST) return result;
    }
    errno = EEXIST;
    return -1;
}
