package com.droiddeck.launcher.remote

import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal class RemoteSession(
    private val connect: () -> RemoteStorage,
    private val pause: (Long) -> Unit = Thread::sleep,
) : Closeable {
    private val lifetime = ReentrantReadWriteLock(true)
    private val recovery = Any()
    @Volatile private var storage: RemoteStorage? = null
    private var closed = false
    private val delays = longArrayOf(250, 500, 1000, 2000, 3000)

    private class Changed : IOException("Remote file changed during reconnect")

    @Synchronized
    private fun connection(): RemoteStorage {
        check(!closed)
        return storage ?: connect().also { storage = it }
    }

    private fun <T> retry(operation: (RemoteStorage) -> T): T {
        val start = System.nanoTime()
        var attempt = 0
        while (true) {
            var owner: RemoteStorage? = null
            try {
                return lifetime.read {
                    val session = connection()
                    owner = session
                    operation(session)
                }
            } catch (e: IOException) {
                if (e is Changed || e is FileNotFoundException) throw e
                synchronized(recovery) {
                    if (owner != null && storage === owner) lifetime.write {
                        if (storage === owner) {
                            storage?.abort()
                            storage = null
                        }
                    }
                }
                if (attempt == delays.size || System.nanoTime() - start >= 14_000_000_000L) throw e
                pause(delays[attempt++])
            }
        }
    }

    fun open(path: String): RemoteFile = open(path, -1)

    fun open(path: String, expectedSize: Long): RemoteFile = retry {
        Handle(path, it, it.open(path, expectedSize))
    }

    private inner class Handle(
        val path: String, var owner: RemoteStorage, var file: RemoteFile,
    ) : RemoteFile {
        override val size = file.size
        override val version = file.version
        private var released = false

        @Synchronized
        override fun readAt(offset: Long, length: Int, buffer: ByteArray): Int {
            check(!released)
            return retry { session ->
                if (owner !== session) {
                    if (version == null) throw Changed()
                    val fresh = session.open(path, size)
                    if (fresh.size != size || fresh.version != version) {
                        fresh.close()
                        throw Changed()
                    }
                    file = fresh
                    owner = session
                }
                file.readAt(offset, length, buffer)
            }
        }

        @Synchronized
        override fun close() = lifetime.read {
            if (!released && owner === storage) file.close()
            released = true
        }
    }

    override fun close() = lifetime.write {
        closed = true
        storage?.close()
        storage = null
    }
}
