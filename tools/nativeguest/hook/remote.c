#ifndef DDNATV_HOST_TEST

#define REMOTE_MOUNT "/mnt/ddremote/"
#define REMOTE_COUNT 4096
#define REMOTE_PROBES 16
#define REMOTE_CHECK_READS 8

// Layout shared with RemoteIdentities.kt. Android may reuse an inode after release.
struct remote_identity {
    uint64_t device, inode, stable_device, stable_inode;
};

struct remote_table {
    uint64_t active, device;
    struct remote_identity entries[REMOTE_COUNT];
};

static const struct remote_table *remote_ids;

static void remote_init(void) {
    if (!g_ddnatv_root_len || remote_ids) return;
    char path[PATH_MAX];
    if (snprintf(path, sizeof(path), "%s/../.ddremote-ids", g_ddnatv_root) >= (int)sizeof(path)) return;
    ddnatv_resolve_libc();
    if (!libc_syscall) return;
    int fd = libc_syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW, 0);
    if (fd < 0) return;
    struct stat st;
    if (libc_syscall(SYS_fstat, fd, &st) == 0 && st.st_size == sizeof(*remote_ids)) {
        void *p = mmap(NULL, sizeof(*remote_ids), PROT_READ, MAP_SHARED, fd, 0);
        if (p != MAP_FAILED) remote_ids = p;
    }
    libc_syscall(SYS_close, fd);
}

static int remote_identity(struct stat *st) {
    if (!remote_ids || !st->st_dev || st->st_dev != __atomic_load_n(&remote_ids->device, __ATOMIC_ACQUIRE)) return 0;
    for (int i = 0; i < REMOTE_PROBES; i++) {
        const struct remote_identity *e = &remote_ids->entries[(st->st_ino + i) % REMOTE_COUNT];
        if (__atomic_load_n(&e->device, __ATOMIC_ACQUIRE) != st->st_dev || e->inode != st->st_ino) continue;
        st->st_dev = e->stable_device;
        st->st_ino = e->stable_inode;
        return 1;
    }
    return 0;
}

static int remote_connect(int sock) {
    uid_t uid = libc_syscall(SYS_getuid);
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    int len = snprintf(addr.sun_path + 1, sizeof(addr.sun_path) - 1, "dd.remote.%u", uid);
    if (connect(sock, (void *)&addr, offsetof(struct sockaddr_un, sun_path) + 1 + len)) return -1;
    struct ucred peer;
    socklen_t size = sizeof(peer);
    if (libc_syscall(SYS_getsockopt, sock, SOL_SOCKET, SO_PEERCRED, &peer, &size) || peer.uid != uid) return -1;
    struct timeval timeout = { .tv_sec = 30 };
    setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    return 0;
}

static int remote_send_name(int sock, const char *name) {
    size_t n = strlen(name);
    if (!n || n >= PATH_MAX) return -1;
    uint16_t length = htons(n);
    if (send(sock, &length, sizeof(length), MSG_NOSIGNAL) != sizeof(length) ||
        send(sock, name, n, MSG_NOSIGNAL) != (ssize_t)n) return -1;
    return 0;
}

static int remote_response(int sock, int flags, int operation) {
    unsigned char ok;
    struct iovec iov = { &ok, 1 };
    union { struct cmsghdr align; char bytes[CMSG_SPACE(sizeof(int))]; } control;
    struct msghdr msg = { .msg_iov = &iov, .msg_iovlen = 1,
                           .msg_control = control.bytes, .msg_controllen = sizeof(control.bytes) };
    if (recvmsg(sock, &msg, (flags & O_CLOEXEC) ? MSG_CMSG_CLOEXEC : 0) != 1) return -1;
    struct cmsghdr *c = CMSG_FIRSTHDR(&msg);
    if (operation && !c) {
        if (ok == 0 && operation != 'W') return 0;
        errno = ok ? ok : EIO;
        return -1;
    }
    if (!c || c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS || c->cmsg_len != CMSG_LEN(sizeof(int))) return -1;
    int fd;
    memcpy(&fd, CMSG_DATA(c), sizeof(fd));
    if (ok != (operation ? 0 : 1) || (msg.msg_flags & MSG_CTRUNC)) {
        libc_syscall(SYS_close, fd);
        return -1;
    }
    return fd;
}

#include "remote_overlay.c"

static int remote_open(int dirfd, const char *path, int flags, mode_t mode) {
    if (!path || !*path || !g_ddnatv_root_len || (flags & O_PATH)) return -2;
    if (flags & O_DIRECTORY) {
        if ((flags & O_TMPFILE) == O_TMPFILE && overlay_path(dirfd, path)) {
            errno = EOPNOTSUPP;
            return -1;
        }
        return -2;
    }
    if (flags & (O_ACCMODE | O_CREAT | O_TRUNC))
        return overlay_mutate('W', dirfd, path, -1, NULL, flags, mode);
    char absolute[PATH_MAX], target[PATH_MAX];
    const char *given = remote_candidate(dirfd, path, absolute);
    if (!given) return -2;
    int found = 0;
    ddnatv_resolve_path(given, strlen(given), target, sizeof(target), &found);
    const char *name = remote_relative(found ? target : given);
    if (!name) return -2;
    if (!found) { errno = ENOENT; return -1; }
    struct stat st;
    if (libc_syscall(SYS_newfstatat, AT_FDCWD, target, &st, 0)) return -1;
    if (S_ISDIR(st.st_mode)) return -2;
    if (!remote_ids) { errno = EIO; return -1; }
    if (st.st_nlink > 1 && overlay_enabled() && !(__atomic_load_n(&remote_ids->active, __ATOMIC_ACQUIRE) & REMOTE_CHECK_READS))
        return overlay_read(name, target, flags, &st);
    int sock = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (sock < 0) return -1;
    int fd = -1;
    if (!remote_connect(sock) && !remote_send_name(sock, name)) fd = remote_response(sock, flags, 0);
    libc_syscall(SYS_close, sock);
    if (fd < 0) errno = EIO;
    return fd;
}

#endif
