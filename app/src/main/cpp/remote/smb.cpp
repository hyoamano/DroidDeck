#include <jni.h>
#include <cerrno>
#include <condition_variable>
#include <fcntl.h>
#include <mutex>
#include <poll.h>
#include <pthread.h>
#include <sys/eventfd.h>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>
#include <sys/stat.h>
#include <unistd.h>
#include <smb2/smb2.h>
#include <smb2/libsmb2.h>
#include <smb2/libsmb2-raw.h>

#define SMB_EXPORT extern "C" JNIEXPORT
#define SMB(name) Java_com_droiddeck_launcher_remote_smb_SmbNative_##name

static std::string utf8(JNIEnv *env, jbyteArray value) {
    std::string text(env->GetArrayLength(value), '\0');
    env->GetByteArrayRegion(value, 0, text.size(), reinterpret_cast<jbyte *>(text.data()));
    return text;
}

static void fail(JNIEnv *env, const char *operation) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), operation);
}

struct Request {
    unsigned &pending;
    int status = -EIO;
    void *data = nullptr;
    bool done = false;

    static void finish(smb2_context *, int status, void *data, void *opaque) {
        auto &request = *static_cast<Request *>(opaque);
        request.status = status;
        request.data = data;
        request.done = true;
        --request.pending;
    }
};

class Session {
    std::mutex lock;
    std::condition_variable changed;
    pthread_t worker{};
    const int wake;
    bool stopping = false;
    bool polling = false;
    bool failed = false;
    unsigned pending = 0;
    unsigned closing = 0;

    void signal() {
        if (polling) {
            while (eventfd_write(wake, 1) < 0 && errno == EINTR) {}
        } else {
            changed.notify_all();
        }
    }

    void service() {
        std::unique_lock<std::mutex> guard(lock);
        while (context) {
            changed.wait(guard, [&] { return stopping || failed || pending || closing; });
            if (stopping || failed) break;
            pollfd fds[] = {
                {smb2_get_fd(context), static_cast<short>(smb2_which_events(context)), 0},
                {wake, POLLIN, 0}
            };
            polling = true;
            guard.unlock();
            int rc;
            do {
                rc = poll(fds, 2, 500);
            } while (rc < 0 && errno == EINTR);
            guard.lock();
            polling = false;
            if (stopping) break;
            if (fds[1].revents & POLLIN) {
                eventfd_t value;
                while (eventfd_read(wake, &value) < 0 && errno == EINTR) {}
            }
            if (rc < 0 || fds[0].fd < 0 || (fds[0].revents & POLLNVAL) ||
                smb2_service(context, fds[0].revents) < 0) {
                failed = true;
                break;
            }
            changed.notify_all();
        }
        if (failed) {
            // Destruction completes pending callbacks before their callers can return.
            smb2_destroy_context(context);
            context = nullptr;
            changed.notify_all();
        }
    }

    static void closed(smb2_context *, int, void *, void *opaque) {
        --static_cast<Session *>(opaque)->closing;
    }

public:
    smb2_context *context;

    Session(smb2_context *context, int wake) : wake(wake), context(context) {}

    bool start() {
        return pthread_create(&worker, nullptr, [](void *self) -> void * {
            static_cast<Session *>(self)->service();
            return nullptr;
        }, this) == 0;
    }

    void stop(bool abort) {
        {
            std::unique_lock<std::mutex> guard(lock);
            if (!abort) changed.wait(guard, [&] { return !context || !closing; });
            stopping = true;
            signal();
        }
        pthread_join(worker, nullptr);
        if (context && !abort) smb2_disconnect_share(context);
    }

    ~Session() {
        if (context) smb2_destroy_context(context);
        close(wake);
    }

    std::unique_lock<std::mutex> exclusive() {
        std::unique_lock<std::mutex> guard(lock);
        changed.wait(guard, [&] { return !context || !closing; });
        return guard;
    }

    template<class Submit>
    int run(Submit submit, void **result = nullptr) {
        std::unique_lock<std::mutex> guard(lock);
        if (!context || failed) return -EIO;
        Request request{pending};
        ++pending;
        int rc = submit(context, Request::finish, &request);
        if (rc < 0) {
            --pending;
            return rc;
        }
        signal();
        changed.wait(guard, [&] { return !context || request.done; });
        if (!context) return -EIO;
        if (result) *result = request.data;
        return request.status;
    }

    void release(smb2fh *fh) {
        std::unique_lock<std::mutex> guard(lock);
        changed.wait(guard, [&] { return !context || closing < 64; });
        if (!context || failed) return;
        ++closing;
        if (smb2_close_async(context, fh, closed, this) < 0) {
            --closing;
            failed = true;
        }
        signal();
    }
};

static Session *session(jlong id) { return reinterpret_cast<Session *>(id); }
static smb2fh *handle(jlong id) { return reinterpret_cast<smb2fh *>(id); }

SMB_EXPORT jlong SMB(connect)(JNIEnv *env, jobject, jbyteArray host, jbyteArray share, jbyteArray user, jbyteArray password) {
    auto *s = smb2_init_context();
    if (s) {
        smb2_set_timeout(s, 10);
        smb2_set_password(s, utf8(env, password).c_str());
        if (!smb2_connect_share(s, utf8(env, host).c_str(), utf8(env, share).c_str(), utf8(env, user).c_str())) {
            int wake = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
            if (wake >= 0) {
                auto *client = new Session(s, wake);
                if (client->start()) return reinterpret_cast<jlong>(client);
                delete client;
                fail(env, "SMB worker unavailable");
                return 0;
            }
        }
        smb2_destroy_context(s);
    }
    fail(env, "SMB connection failed");
    return 0;
}

SMB_EXPORT void SMB(list)(JNIEnv *env, jobject, jlong context, jbyteArray path, jobject listing) {
    auto guard = session(context)->exclusive();
    auto *s = session(context)->context;
    if (!s) return fail(env, "SMB connection lost");
    auto add = env->GetMethodID(env->GetObjectClass(listing), "add", "([BZJ)V");
    if (!add) return;
    auto *dir = smb2_opendir(s, utf8(env, path).c_str());
    if (!dir) return fail(env, "SMB directory unavailable");
    while (auto *entry = smb2_readdir(s, dir)) {
        auto type = entry->st.smb2_type;
        if (type != SMB2_TYPE_FILE && type != SMB2_TYPE_DIRECTORY) continue;
        if (!strcmp(entry->name, ".") || !strcmp(entry->name, "..")) continue;
        auto length = static_cast<jsize>(strlen(entry->name));
        auto name = env->NewByteArray(length);
        if (!name) break;
        env->SetByteArrayRegion(name, 0, length, reinterpret_cast<const jbyte *>(entry->name));
        env->CallVoidMethod(listing, add, name, type == SMB2_TYPE_DIRECTORY, static_cast<jlong>(entry->st.smb2_size));
        env->DeleteLocalRef(name);
        if (env->ExceptionCheck()) break;
    }
    smb2_closedir(s, dir);
}

struct CompoundOpen {
    smb2_command_cb finish;
    void *opaque;
    smb2_file_id id{};
    bool opened = false;
    bool closed = false;
    int remaining = 0;
    uint32_t error = 0;
    jlong metadata[5]{};
    std::vector<uint8_t> bytes;
    uint32_t received = 0;

    explicit CompoundOpen(size_t size) : bytes(size) {}

    void complete(smb2_context *s, uint32_t status) {
        if (!error) error = status;
        // A failed compound can still deliver callbacks for every remaining command.
        if (--remaining) return;
        smb2fh *fh = nullptr;
        if (opened && !closed && status != SMB2_STATUS_SHUTDOWN) {
            fh = smb2_fh_from_file_id(s, &id);
            if (!fh) error = SMB2_STATUS_INSUFFICIENT_RESOURCES;
        }
        if (!error && !bytes.empty() &&
            (received != bytes.size() || metadata[4] != static_cast<jlong>(bytes.size()))) {
            error = SMB2_STATUS_END_OF_FILE;
        }
        finish(s, error ? -EIO : 0, fh, opaque);
    }

    static void created(smb2_context *s, int status, void *data, void *arg) {
        auto &op = *static_cast<CompoundOpen *>(arg);
        if (!status) {
            auto *reply = static_cast<smb2_create_reply *>(data);
            memcpy(op.id, reply->file_id, sizeof(op.id));
            op.opened = true;
        }
        op.complete(s, status);
    }

    static void queried(smb2_context *s, int status, void *data, void *arg) {
        auto &op = *static_cast<CompoundOpen *>(arg);
        if (!status) {
            auto *reply = static_cast<smb2_query_info_reply *>(data);
            auto *info = static_cast<smb2_file_all_info *>(reply->output_buffer);
            if (!info) {
                status = SMB2_STATUS_DATA_ERROR;
            } else {
                if (info->standard.directory || info->standard.end_of_file > INT64_MAX ||
                    (info->basic.file_attributes & (SMB2_FILE_ATTRIBUTE_DIRECTORY | SMB2_FILE_ATTRIBUTE_REPARSE_POINT))) {
                    status = SMB2_STATUS_INVALID_PARAMETER;
                } else {
                    op.metadata[0] = static_cast<jlong>(info->index_number);
                    op.metadata[1] = info->basic.last_write_time.tv_sec;
                    op.metadata[2] = info->basic.last_write_time.tv_usec * 1000;
                    op.metadata[3] = info->basic.creation_time.tv_sec;
                    op.metadata[4] = static_cast<jlong>(info->standard.end_of_file);
                }
                smb2_free_data(s, info);
            }
        }
        op.complete(s, status);
    }

    static void read(smb2_context *s, int status, void *data, void *arg) {
        auto &op = *static_cast<CompoundOpen *>(arg);
        if (!status) op.received = static_cast<smb2_read_reply *>(data)->data_length;
        op.complete(s, status);
    }

    static void released(smb2_context *s, int status, void *, void *arg) {
        auto &op = *static_cast<CompoundOpen *>(arg);
        op.closed = !status;
        op.complete(s, status);
    }

    int submit(smb2_context *s, const char *path, smb2_command_cb cb, void *arg) {
        finish = cb;
        opaque = arg;
        smb2_create_request open{};
        open.impersonation_level = SMB2_IMPERSONATION_IMPERSONATION;
        open.desired_access = SMB2_FILE_READ_DATA | SMB2_FILE_READ_ATTRIBUTES;
        open.share_access = SMB2_FILE_SHARE_READ | SMB2_FILE_SHARE_WRITE;
        open.create_disposition = SMB2_FILE_OPEN;
        open.create_options = SMB2_FILE_NON_DIRECTORY_FILE;
        open.name = path;
        auto *chain = smb2_cmd_create_async(s, &open, created, this);
        if (!chain) return -ENOMEM;
        remaining = 1;
        auto append = [&](smb2_pdu *next) {
            if (!next) {
                smb2_free_pdu(s, chain);
                return false;
            }
            smb2_add_compound_pdu(s, chain, next);
            ++remaining;
            return true;
        };
        smb2_query_info_request query{};
        query.info_type = SMB2_0_INFO_FILE;
        query.file_info_class = SMB2_FILE_ALL_INFORMATION;
        query.output_buffer_length = 65535;
        memcpy(query.file_id, compound_file_id, SMB2_FD_SIZE);
        if (!append(smb2_cmd_query_info_async(s, &query, queried, this))) return -ENOMEM;
        if (!bytes.empty()) {
            smb2_read_request rd{};
            rd.length = bytes.size();
            rd.buf = bytes.data();
            memcpy(rd.file_id, compound_file_id, SMB2_FD_SIZE);
            if (!append(smb2_cmd_read_async(s, &rd, read, this))) return -ENOMEM;
            smb2_close_request close{};
            memcpy(close.file_id, compound_file_id, SMB2_FD_SIZE);
            if (!append(smb2_cmd_close_async(s, &close, released, this))) return -ENOMEM;
        }
        smb2_queue_pdu(s, chain);
        return 0;
    }
};

SMB_EXPORT jlong SMB(compound)(JNIEnv *env, jobject, jlong context, jbyteArray path,
                               jlongArray metadata, jbyteArray content) {
    const auto name = utf8(env, path);
    auto *client = session(context);
    CompoundOpen op(content ? env->GetArrayLength(content) : 0);
    void *file = nullptr;
    int status = client->run([&](auto *s, auto cb, auto *arg) {
        return op.submit(s, name.c_str(), cb, arg);
    }, &file);
    if (status < 0) {
        if (file) client->release(static_cast<smb2fh *>(file));
        switch (op.error) {
        case SMB2_STATUS_NOT_SUPPORTED:
        case SMB2_STATUS_NOT_IMPLEMENTED:
        case SMB2_STATUS_INVALID_PARAMETER:
        case SMB2_STATUS_INVALID_INFO_CLASS:
        case SMB2_STATUS_INVALID_DEVICE_REQUEST:
        case SMB2_STATUS_FILE_CLOSED:
        case SMB2_STATUS_STOPPED_ON_SYMLINK:
        case SMB2_STATUS_END_OF_FILE:
            return -1;
        default:
            if (nterror_to_errno(op.error) == ENOENT || nterror_to_errno(op.error) == EACCES) {
                env->ThrowNew(env->FindClass("java/io/FileNotFoundException"), "SMB file unavailable");
            } else {
                fail(env, "SMB compound open failed");
            }
            return 0;
        }
    }
    env->SetLongArrayRegion(metadata, 0, 5, op.metadata);
    if (content) env->SetByteArrayRegion(content, 0, op.received, reinterpret_cast<jbyte *>(op.bytes.data()));
    return reinterpret_cast<jlong>(file);
}

SMB_EXPORT jlong SMB(open)(JNIEnv *env, jobject, jlong context, jbyteArray path) {
    const auto name = utf8(env, path);
    void *f = nullptr;
    int status = session(context)->run([&](auto *s, auto cb, auto *arg) {
        return smb2_open_async(s, name.c_str(), O_RDONLY, cb, arg);
    }, &f);
    if (status < 0 || !f) {
        if (status == -ENOENT || status == -EACCES) {
            env->ThrowNew(env->FindClass("java/io/FileNotFoundException"), "SMB file unavailable");
        } else {
            fail(env, "SMB open failed");
        }
    }
    return reinterpret_cast<jlong>(f);
}

SMB_EXPORT jlong SMB(size)(JNIEnv *env, jobject, jlong context, jlong file, jlongArray stamp) {
    smb2_stat_64 st{};
    int status = session(context)->run([&](auto *s, auto cb, auto *arg) {
        return smb2_fstat_async(s, handle(file), &st, cb, arg);
    });
    if (status || st.smb2_type != SMB2_TYPE_FILE || st.smb2_size > INT64_MAX) {
        fail(env, "SMB file unavailable");
        return -1;
    }
    const jlong identity[] = {static_cast<jlong>(st.smb2_ino), static_cast<jlong>(st.smb2_mtime),
                              static_cast<jlong>(st.smb2_mtime_nsec), static_cast<jlong>(st.smb2_btime)};
    env->SetLongArrayRegion(stamp, 0, 4, identity);
    return static_cast<jlong>(st.smb2_size);
}

SMB_EXPORT jint SMB(maxRead)(JNIEnv *, jobject, jlong context) {
    return smb2_get_max_read_size(session(context)->context);
}

SMB_EXPORT jint SMB(read)(JNIEnv *env, jobject, jlong context, jlong file, jlong offset,
                        jbyteArray buffer, jint start, jint length) {
    if (offset < 0 || length <= 0 || start < 0 || length > env->GetArrayLength(buffer) - start) return -1;
    std::vector<uint8_t> block(length);
    int n = session(context)->run([&](auto *s, auto cb, auto *arg) {
        return smb2_pread_async(s, handle(file), block.data(), length, offset, cb, arg);
    });
    if (n <= 0 || n > length) return -1;
    env->SetByteArrayRegion(buffer, start, n, reinterpret_cast<const jbyte *>(block.data()));
    return n;
}

SMB_EXPORT void SMB(close)(JNIEnv *, jobject, jlong context, jlong file) {
    session(context)->release(handle(file));
}

SMB_EXPORT void SMB(disconnect)(JNIEnv *, jobject, jlong context, jboolean abort) {
    auto *s = session(context);
    s->stop(abort);
    delete s;
}
