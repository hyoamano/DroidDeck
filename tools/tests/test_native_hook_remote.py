import array
import os
from pathlib import Path
import socket
import struct
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
PROBE_HEADER = r"""
#define _GNU_SOURCE
#include <sys/stat.h>
#include <sys/socket.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/time.h>
#include <arpa/inet.h>
#include <stdint.h>
#include <stddef.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <unistd.h>
#include <errno.h>
#include <limits.h>
#include <assert.h>

static const char *g_ddnatv_root;
static size_t g_ddnatv_root_len;
static long (*libc_syscall)(long, ...) = syscall;
static void ddnatv_resolve_libc(void) {}
static void ddnatv_resolve_path(const char *p, size_t n, char *out, size_t size, int *found) {
    char given[PATH_MAX];
    assert(n < sizeof(given));
    memcpy(given, p, n);
    given[n] = 0;
    *found = realpath(given, out) != NULL;
}

"""

PROBE = PROBE_HEADER + r"""
#include "tools/nativeguest/hook/remote.c"
int main(int argc, char **argv) {
    g_ddnatv_root = argv[1];
    g_ddnatv_root_len = strlen(g_ddnatv_root);
    remote_init();
    assert(remote_ids || !strcmp(argv[4], "missing"));
    if (!strcmp(argv[4], "recovery")) {
        assert(remote_open(AT_FDCWD, argv[2], O_RDONLY, 0) == -1 && errno == EIO);
        return 0;
    }
    assert(remote_open(AT_FDCWD, "/etc/hosts", O_RDONLY, 0) == -2);
    assert(remote_open(AT_FDCWD, argv[2], O_WRONLY, 0) == -1 && errno == EROFS);
    assert(remote_open(AT_FDCWD, argv[2], O_TRUNC | O_RDONLY, 0) == -1 && errno == EROFS);
    assert(remote_open(AT_FDCWD, argv[5], O_WRONLY, 0) == -1 && errno == EROFS);
    assert(remote_open(AT_FDCWD, argv[6], O_CREAT | O_WRONLY, 0) == -1 && errno == EROFS);
    assert(remote_open(AT_FDCWD, argv[7], O_RDONLY, 0) == -2);
    int common = open(argv[8], O_DIRECTORY | O_RDONLY);
    assert(common >= 0);
    int dir = open(argv[3], O_DIRECTORY | O_RDONLY);
    assert(dir >= 0);
    if (strcmp(argv[4], "online")) {
        assert(remote_open(AT_FDCWD, argv[2], O_RDONLY, 0) == -1 && errno == EIO);
        assert(remote_open(dir, "data.pak", O_RDONLY, 0) == -1 && errno == EIO);
        assert(remote_open(AT_FDCWD, argv[5], O_RDONLY, 0) == -1 && errno == EIO);
        return 0;
    }
    int a = remote_open(AT_FDCWD, argv[2], O_RDONLY | O_CLOEXEC, 0);
    int b = remote_open(dir, "data.pak", O_RDONLY, 0);
    assert(a >= 0 && b >= 0);
    assert(fcntl(a, F_GETFD) & FD_CLOEXEC);
    struct stat x, y, stable;
    assert(!fstat(a, &x) && !fstat(b, &y) && !stat(argv[2], &stable));
    assert(x.st_ino != y.st_ino);
    assert(remote_identity(&x) && remote_identity(&y));
    assert(x.st_dev == stable.st_dev && y.st_dev == stable.st_dev);
    assert(x.st_ino == stable.st_ino && y.st_ino == stable.st_ino);
    char c;
    assert(lseek(a, 2, SEEK_SET) == 2);
    assert(read(b, &c, 1) == 1 && c == 'a');
    assert(read(a, &c, 1) == 1 && c == 'c');
    close(a); close(b); close(dir);
    int steam = remote_open(AT_FDCWD, argv[5], O_RDONLY, 0);
    assert(steam >= 0 && read(steam, &c, 1) == 1 && c == 'a');
    close(steam);
    steam = remote_open(common, "DroidDeck-42/data.pak", O_RDONLY, 0);
    assert(steam >= 0 && read(steam, &c, 1) == 1 && c == 'a');
    close(steam); close(common);
    return 0;
}
"""


class NativeRemoteTest(unittest.TestCase):
    def test_descriptor_and_identity(self):
        with tempfile.TemporaryDirectory() as temp:
            base = Path(temp)
            guest = base / "linuxfs"
            folder = guest / "mnt/ddremote/uuid/Game"
            folder.mkdir(parents=True)
            placeholder = folder / "data.pak"
            placeholder.write_bytes(bytes(3))
            table = base / ".ddremote-ids"
            table.write_bytes(struct.pack("<QQ", 1, 0) + bytes(4096 * 32))
            program = base / "probe"
            subprocess.run(["cc", "-x", "c", "-I", str(ROOT), "-", "-o", str(program)],
                           input=PROBE, text=True, check=True)
            args = [str(program), str(guest), str(placeholder), str(folder)]
            common = guest / "steamapps/common"
            common.mkdir(parents=True)
            alias = common / "DroidDeck-42"
            alias.symlink_to(folder, target_is_directory=True)
            local = common / "DroidDeck-43"
            local.mkdir()
            (local / "data.pak").write_bytes(b"local")
            def command(mode):
                return args + [mode, str(alias / "data.pak"), str(alias / "new.ini"), str(local / "data.pak"), str(common)]

            stable = placeholder.stat()
            with socket.socket(socket.AF_UNIX) as server:
                server.bind(f"\0dd.remote.{os.getuid()}")
                server.listen()
                server.settimeout(5)
                with subprocess.Popen(command("online")) as process:
                    try:
                        for i in range(4):
                            source = base / str(i)
                            source.write_bytes(b"abc")
                            raw = source.stat()
                            with server.accept()[0] as client, source.open("rb") as file, table.open("r+b") as ids:
                                n, = struct.unpack("!H", client.recv(2, socket.MSG_WAITALL))
                                self.assertEqual(client.recv(n, socket.MSG_WAITALL), b"uuid/Game/data.pak")
                                ids.seek(8)
                                ids.write(struct.pack("<Q", raw.st_dev))
                                ids.seek(16 + 32 * (raw.st_ino % 4096))
                                ids.write(struct.pack("<QQQQ", raw.st_dev, raw.st_ino, stable.st_dev, stable.st_ino))
                                ids.flush()
                                client.sendmsg([b"\1"], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, array.array("i", [file.fileno()]))])
                        self.assertEqual(process.wait(timeout=5), 0)
                    finally:
                        if process.poll() is None:
                            process.kill()
            subprocess.run(command("offline"), check=True, timeout=5)
            private = base / "remote-overlays/uuid/files/data.pak"
            private.parent.mkdir(parents=True)
            os.link(placeholder, private)
            with table.open("r+b") as ids:
                ids.write(struct.pack("<Q", 11))
            subprocess.run(command("recovery"), check=True, timeout=5)
            table.unlink()
            subprocess.run(command("missing"), check=True, timeout=5)


OVERLAY_HEADER = r"""
#include <sys/wait.h>
#include <dlfcn.h>
#include "tools/nativeguest/hook/remote.c"
#include "tools/nativeguest/hook/remote_quota.c"
"""

OVERLAY_PROBE = PROBE_HEADER + OVERLAY_HEADER + r"""
int main(int argc, char **argv) {
    g_ddnatv_root = argv[1];
    g_ddnatv_root_len = strlen(g_ddnatv_root);
    remote_init();
    assert(overlay_enabled());
    int dir = open(argv[2], O_DIRECTORY | O_RDONLY);
    assert(dir >= 0);
    umask(0027);
    assert(overlay_mutate('M', dir, "newdir///", -1, NULL, 0, 0777) == 0);
    assert(overlay_mutate('D', dir, "newdir/", -1, NULL, 1, 0) == 0);
    assert(overlay_mutate('M', dir, "/tmp/local/", -1, NULL, 0, 0700) == -2);
    assert(fchdir(dir) == 0);
    char folder[] = "tmpXXXXXX", temp[] = "tmpXXXXXX.sav";
    assert(overlay_temp(folder, folder, 0, 0, 1) == 0);
    int tmp = overlay_temp(temp, temp, 4, 0, 0);
    assert(tmp >= 0 && strstr(temp, ".sav") && !strstr(temp, "XXXXXX"));
    close(tmp);
    int fd = remote_open(dir, "notes", O_RDWR | O_CREAT | O_CLOEXEC, 0777);
    assert(fd >= 0 && (fcntl(fd, F_GETFD) & FD_CLOEXEC));
    int sync_flags[] = { O_DSYNC, O_SYNC };
    for (int i = 0; i < 2; i++) {
        int other = remote_open(dir, "notes", O_WRONLY | O_CREAT | sync_flags[i], 0600);
        assert(other >= 0 && (fcntl(other, F_GETFL) & O_SYNC) == sync_flags[i]);
        close(other);
    }
    int local = remote_open(dir, "notes", O_RDONLY, 0);
    assert(local >= 0);
    struct stat a, b;
    assert(fstat(fd, &a) == 0 && fstat(local, &b) == 0 && a.st_ino == b.st_ino);
    assert(overlay_mutate('D', dir, "notes/", -1, NULL, 1, 0) == -1 && errno == ENOTDIR);
    assert(overlay_mutate('D', dir, "notes/", -1, NULL, 0, 0) < 0);
    assert(write(fd, "abc", 3) == 3);
    assert(pwrite(fd, "d", 1, 7) == 1);
    assert(pwrite(fd, "e", 1, 8) == -1 && errno == ENOSPC);
    assert(ftruncate(fd, 9) == -1 && errno == ENOSPC);
    assert(ftruncate(fd, 6) == 0);
    struct iovec vec[2] = { { "x", 1 }, { "y", 1 } };
    assert(pwritev(fd, vec, 2, 7) == -1 && errno == ENOSPC);
    assert(fcntl(fd, F_SETFL, O_APPEND) == 0);
    assert(writev(fd, vec, 2) == 2);
    assert(write(dup(fd), "z", 1) == -1 && errno == ENOSPC);
    assert(ftruncate(fd, 0) == 0);
    for (int i = 0; i < 16; i++) {
        int pid = fork();
        assert(pid >= 0);
        if (pid == 0) {
            int n = write(fd, "z", 1);
            _exit(n == 1 ? 0 : n == -1 && errno == ENOSPC ? 1 : 2);
        }
    }
    int success = 0;
    for (int i = 0; i < 16; i++) {
        int status;
        assert(wait(&status) > 0 && WIFEXITED(status) && WEXITSTATUS(status) <= 1);
        success += !WEXITSTATUS(status);
    }
    assert(success == 8);
    assert(overlay_mutate('R', dir, "notes", dir, "new", 1, 0) == -1 && errno == EEXIST);
    assert(overlay_mutate('R', dir, "notes", AT_FDCWD, "/tmp/elsewhere", 0, 0) == -1 && errno == EXDEV);
    assert(overlay_mutate('D', dir, "notes", -1, NULL, 0, 0) == 0);
    assert(write(fd, "x", 1) == -1 && errno == ENOSPC);
    return 0;
}
"""


LOCK_PROBE = PROBE_HEADER + r"""
#undef F_OFD_SETLKW
#define F_OFD_SETLKW F_OFD_SETLK
""" + OVERLAY_HEADER + r"""
int main(int argc, char **argv) {
    g_ddnatv_root = argv[1];
    g_ddnatv_root_len = strlen(g_ddnatv_root);
    remote_init();
    const char *name = "uuid/Game/config.ini";
    int fd = open(argv[3], O_RDWR);
    int shared = dup(fd);
    assert(fd >= 0 && shared >= 0);
    assert(lseek(fd, 8, SEEK_SET) == 8);
    int cancel;
    int lock = quota_begin(fd, -1, 1, NULL, 0, QUOTA_WRITE, &cancel);
    assert(lock >= 0);
    int other = open("/dev/null", O_RDONLY);
    assert(other >= 0 && lseek(other, 0, SEEK_SET) == 0);
    assert(lseek(shared, 20, SEEK_SET) == -1 && errno == EAGAIN);
    assert(lseek64(shared, 20, SEEK_SET) == -1 && errno == EAGAIN);
    assert(overlay_finish(lock, cancel, libc_syscall(SYS_write, fd, "x", 1)) == 1);
    assert(lseek(shared, 20, SEEK_SET) == 20);
    assert(write(fd, "x", 1) == -1 && errno == ENOSPC);
    struct stat old;
    assert(stat(argv[2], &old) == 0 && old.st_size == 9);
    old.st_mode &= ~S_IWUSR;
    overlay_mode(AT_FDCWD, argv[2], &old);
    assert(!(old.st_mode & S_IWUSR));
    assert(rename(argv[4], argv[3]) == 0);
    lock = quota_begin(fd, -1, 0, NULL, 0, QUOTA_WRITE, &cancel);
    assert(lock >= 0);
    assert(overlay_read(name, argv[2], O_RDONLY, &old) == -1 && errno == EAGAIN);
    overlay_finish(lock, cancel, 0);
    assert(overlay_read(name, argv[2], O_RDONLY, &old) == -1 && errno == ESTALE);
    assert(rename(argv[5], argv[2]) == 0);
    int fresh = overlay_read(name, argv[2], O_RDONLY, &old);
    char c;
    assert(fresh >= 0 && read(fresh, &c, 1) == 1 && c == 'z');
    assert(unlink(argv[2]) == 0 && unlink(argv[3]) == 0);
    assert(overlay_read(name, argv[2], O_RDONLY, &old) == -1 && errno == ENOENT);
    return 0;
}
"""


CANCEL_PROBE = PROBE_HEADER + OVERLAY_HEADER + r"""
#include <pthread.h>
static int file;
static void *worker(void *arg) {
    struct iovec vec = { "x", 1 };
    assert(!pthread_cancel(pthread_self()));
    switch ((intptr_t)arg) {
        case 0: write(file, "x", 1); break;
        case 1: pwrite(file, "x", 1, 0); break;
        case 2: writev(file, &vec, 1); break;
        case 3: pwritev(file, &vec, 1, 0); break;
    }
    return NULL;
}
int main(int argc, char **argv) {
    static struct remote_table table = { .active = 7 };
    remote_ids = &table;
    file = open(argv[1], O_WRONLY);
    int lock = open(argv[2], O_RDWR);
    assert(file >= 0 && lock >= 0);
    for (intptr_t i = 0; i < 4; i++) {
        pthread_t t;
        void *result;
        assert(!pthread_create(&t, NULL, worker, (void *)i));
        assert(!pthread_join(t, &result) && result == PTHREAD_CANCELED);
        struct flock region = { .l_type = F_WRLCK, .l_whence = SEEK_SET };
        assert(!fcntl(lock, F_OFD_SETLK, &region));
        region.l_type = F_UNLCK;
        assert(!fcntl(lock, F_OFD_SETLK, &region));
    }
    assert(write(file, "ok", 2) == 2);
    return 0;
}
"""


class RemoteOverlayTest(unittest.TestCase):
    def test_cancelled_writes_release_metadata_lock(self):
        with tempfile.TemporaryDirectory() as temp:
            base = Path(temp)
            overlay = base / "remote-overlays/uuid"
            (overlay / "files").mkdir(parents=True)
            (overlay / "metadata").mkdir()
            lock = overlay / "metadata/lock"
            lock.write_text("12")
            file = overlay / "files/test"
            file.write_bytes(b"abcd")
            program = base / "probe"
            subprocess.run(["cc", "-O2", "-x", "c", "-I", str(ROOT), "-", "-ldl", "-pthread", "-o", str(program)],
                           input=CANCEL_PROBE, text=True, check=True)
            subprocess.run([program, file, lock], check=True, timeout=5)
            self.assertEqual(file.read_bytes(), b"okcd")

    def test_seek_and_replacement_share_metadata_lock(self):
        with tempfile.TemporaryDirectory() as temp:
            base = Path(temp)
            guest = base / "linuxfs"
            view = guest / "mnt/ddremote/uuid/Game"
            view.mkdir(parents=True)
            overlay = base / "remote-overlays/uuid"
            files = overlay / "files"
            files.mkdir(parents=True)
            (overlay / "metadata").mkdir()
            (overlay / "metadata/lock").write_text("20")
            (base / ".ddremote-ids").write_bytes(struct.pack("<QQ", 7, 0) + bytes(4096 * 32))
            for name, contents in [("config.ini", bytes(8)), ("temp", b"z")]:
                (files / name).write_bytes(contents)
                os.link(files / name, view / name)
            program = base / "probe"
            subprocess.run(["cc", "-x", "c", "-I", str(ROOT), "-", "-ldl", "-o", str(program)],
                           input=LOCK_PROBE, text=True, check=True)
            subprocess.run([program, guest, view / "config.ini", files / "config.ini", files / "temp", view / "temp"],
                           check=True, timeout=5)

    def test_local_fd_protocol_and_concurrent_growth(self):
        with tempfile.TemporaryDirectory() as temp:
            base = Path(temp)
            guest = base / "linuxfs"
            view = guest / "mnt/ddremote/uuid/Game"
            view.mkdir(parents=True)
            overlay = base / "remote-overlays/uuid"
            (overlay / "files/nested").mkdir(parents=True)
            (overlay / "metadata").mkdir()
            (overlay / "metadata/lock").write_text("12")
            (overlay / "files/nested/other").write_bytes(bytes(4))
            (base / ".ddremote-ids").write_bytes(struct.pack("<QQ", 7, 0) + bytes(4096 * 32))
            program = base / "probe"
            subprocess.run(["cc", "-x", "c", "-I", str(ROOT), "-", "-ldl", "-o", str(program)],
                           input=OVERLAY_PROBE, text=True, check=True)
            with socket.socket(socket.AF_UNIX) as server:
                server.bind(f"\0dd.remote.{os.getuid()}")
                server.listen()
                server.settimeout(5)
                with subprocess.Popen([program, guest, view]) as process:
                    try:
                        requests = [
                            (b"M", 0, b"newdir", 0o750), (b"D", 1, b"newdir", None),
                            (b"M", 0, b"tmp", 0o700), (b"W", 14, b"tmp", 0o600),
                            (b"W", 6, b"notes", 0o750), (b"W", 69, b"notes", 0o600),
                            (b"W", 69, b"notes", 0o600), (b"D", 1, b"notes", None),
                            (b"R", 1, b"notes", None), (b"D", 0, b"notes", None),
                        ]
                        sync_modes = iter([(1, os.O_DSYNC), (2, os.O_SYNC)])
                        for op, flags, first, mode in requests:
                            with server.accept()[0] as client:
                                header = flags if mode is None else flags | 0x80
                                self.assertEqual(client.recv(4, socket.MSG_WAITALL), b"\0\0" + op + bytes([header]))
                                for name in ([first, b"new"] if op == b"R" else [first]):
                                    n, = struct.unpack("!H", client.recv(2, socket.MSG_WAITALL))
                                    path = client.recv(n, socket.MSG_WAITALL)
                                    if name == b"tmp":
                                        self.assertRegex(path, rb"^uuid/Game/tmp[a-z0-9]{6}(\.sav)?$")
                                    else:
                                        self.assertEqual(path, b"uuid/Game/" + name)
                                if mode is not None:
                                    self.assertEqual(client.recv(2, socket.MSG_WAITALL), struct.pack("!H", mode))
                                file = overlay / "files/notes"
                                if op == b"M":
                                    (view / path.decode().split("/")[-1]).mkdir()
                                    client.sendall(b"\0")
                                elif op == b"D" and flags == 1:
                                    if first == b"newdir":
                                        (view / "newdir").rmdir()
                                        client.sendall(b"\0")
                                    else:
                                        client.sendall(bytes([20]))
                                elif op == b"W" and first == b"tmp":
                                    with tempfile.TemporaryFile() as out:
                                        rights = array.array("i", [out.fileno()])
                                        client.sendmsg([b"\0"], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, rights)])
                                elif op == b"W" and flags & 64:
                                    tag, flag = next(sync_modes)
                                    self.assertEqual(client.recv(1), bytes([tag]))
                                    with os.fdopen(os.open(file, os.O_WRONLY | flag), "wb") as out:
                                        rights = array.array("i", [out.fileno()])
                                        client.sendmsg([b"\0"], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, rights)])
                                elif op == b"W":
                                    with file.open("w+b") as out:
                                        os.link(file, view / "notes")
                                        rights = array.array("i", [out.fileno()])
                                        client.sendmsg([b"\0"], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, rights)])
                                elif op == b"R":
                                    client.sendall(bytes([17]))
                                else:
                                    self.assertEqual(file.read_bytes(), b"z" * 8)
                                    file.unlink()
                                    (view / "notes").unlink()
                                    client.sendall(b"\0")
                        self.assertEqual(process.wait(timeout=5), 0)
                    finally:
                        if process.poll() is None:
                            process.kill()
