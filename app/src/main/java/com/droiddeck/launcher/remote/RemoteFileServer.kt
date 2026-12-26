package com.droiddeck.launcher.remote

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.droiddeck.launcher.remote.overlay.OverlayRequests
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal class RemoteFileServer(context: Context, cacheMiB: Int) : Closeable {
    private val app = context.applicationContext
    private val libraries = RemoteLibraries(app)
    private val storage = app.getSystemService(StorageManager::class.java)
    private val cache = RemoteMemoryCache(cacheMiB)
    private val opened = AtomicInteger()
    private val sessions = mutableMapOf<String, RemoteSession>()
    private val overlay = OverlayRequests(libraries) { library, path -> session(library).open(path) }
    private val readers = List(4) { HandlerThread("remote-read-$it") }
    @Volatile private var stopped = false
    @Volatile private var server: LocalServerSocket? = null

    fun start() {
        thread(name = "remote-opens") {
            val ids = runCatching { RemoteIdentities(File(app.filesDir, ".ddremote-ids"), writable = true) }.getOrElse {
                cache.close()
                Log.w("RemoteFiles", "Remote identity table unavailable")
                return@thread
            }
            val slots = Semaphore(readers.size)
            val openers = Executors.newFixedThreadPool(readers.size) { Thread(it, "remote-open") }
            val changes = libraries.observeGames(ids::setActive)
            try {
                runCatching { libraries.recover() }.onFailure { Log.w("RemoteFiles", "Overlay recovery failed", it) }
                ids.setActive(libraries.hasGames())
                val handlers = readers.map { reader -> lazy { reader.start(); Handler(reader.looper) } }
                var next = 0
                LocalServerSocket("dd.remote.${Process.myUid()}").use { listener ->
                    server = listener
                    while (!stopped) {
                        val client = listener.accept()
                        slots.acquireUninterruptibly()
                        val handler = handlers[next]
                        next = (next + 1) % handlers.size
                        openers.execute {
                            try {
                                client.use { if (!stopped) serve(it, ids, handler) }
                            } catch (_: Exception) {
                                if (!stopped) Log.w("RemoteFiles", "Remote file unavailable")
                            } finally {
                                slots.release()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                if (!stopped) Log.w("RemoteFiles", "Remote file service unavailable")
            } finally {
                changes.close()
                openers.shutdown()
                slots.acquireUninterruptibly(readers.size)
                readers.filter { it.isAlive }.forEach { it.quitSafely() }
                sessions.values.forEach { it.close() }
                Log.i("RemoteCache", "${cache.stats()} ${cache.ioStats}")
                cache.close()
            }
        }
    }

    private fun session(library: String) = synchronized(sessions) {
        sessions.getOrPut(library) { RemoteSession({ libraries.connect(library, RemoteReadContext(cache)) }) }
    }

    private fun serve(client: LocalSocket, ids: RemoteIdentities, handler: Lazy<Handler>) {
        if (client.peerCredentials.uid != Process.myUid()) return
        client.soTimeout = 5000
        val input = DataInputStream(client.inputStream)
        val length = input.readUnsignedShort()
        if (length == 0) return overlay.serve(client, input, ids::markWritable)
        require(length in 1..4095)
        val path = ByteArray(length).also { input.readFully(it) }.decodeToString(throwOnInvalidSequence = true)
        val target = libraries.resolve(path)
        val stable = Os.lstat(target.placeholder.path)
        require(OsConstants.S_ISREG(stable.st_mode))
        // A first write may have replaced this placeholder while the read request was queued.
        if (stable.st_nlink > 1) return overlay.serveLocalRead(client, path)
        val remote = session(target.library).open(target.path, stable.st_size)
        if (opened.incrementAndGet() % 1024 == 0) Log.i("RemoteCache", "${cache.stats()} ${cache.ioStats}")
        val callback = ReadCallback(remote, cache.ioStats)
        val fd = try {
            if (stopped || stable.st_size != remote.size) throw IOException("Stale remote entry")
            checkNotNull(storage).openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, handler.value)
        } catch (e: Exception) {
            remote.close()
            throw e
        }
        fd.use {
            val proxy = Os.fstat(it.fileDescriptor)
            callback.registration = ids.register(proxy.st_dev, proxy.st_ino, stable.st_dev, stable.st_ino)
            client.setFileDescriptorsForSend(arrayOf(it.fileDescriptor))
            client.outputStream.write(1)
        }
    }

    private class ReadCallback(private val file: RemoteFile, private val stats: RemoteReadStats) : ProxyFileDescriptorCallback() {
        @Volatile var registration: Closeable? = null

        override fun onGetSize() = file.size

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int = try {
            val start = System.nanoTime()
            file.readAt(offset, size, data).also { stats.proxy(size, it, System.nanoTime() - start) }
        } catch (e: Exception) {
            throw ErrnoException("pread", OsConstants.EIO, e)
        }

        override fun onRelease() {
            try {
                registration?.close()
            } finally {
                file.close()
            }
        }
    }

    override fun close() {
        stopped = true
        server?.let {
            runCatching { Os.shutdown(it.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { it.close() }
        }
    }
}
