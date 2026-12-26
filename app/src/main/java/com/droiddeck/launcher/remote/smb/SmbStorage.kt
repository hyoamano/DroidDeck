package com.droiddeck.launcher.remote.smb

import androidx.annotation.Keep
import com.droiddeck.launcher.R
import com.droiddeck.launcher.remote.RemoteConnection
import com.droiddeck.launcher.remote.RemoteEntry
import com.droiddeck.launcher.remote.RemoteField
import com.droiddeck.launcher.remote.RemoteFile
import com.droiddeck.launcher.remote.RemoteProtocol
import com.droiddeck.launcher.remote.RemoteProvider
import com.droiddeck.launcher.remote.RemoteReadContext
import com.droiddeck.launcher.remote.RemoteStorage
import com.droiddeck.launcher.remote.checkedPath
import com.droiddeck.launcher.remote.readRange
import com.droiddeck.launcher.remote.validSegment
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal object SmbProvider : RemoteProvider {
    override val protocol = RemoteProtocol("smb", "SMB", listOf(
        RemoteField("host", R.string.remote_host, required = true),
        RemoteField("share", R.string.remote_share, required = true),
        RemoteField("user", R.string.remote_user),
        RemoteField("password", R.string.remote_password, secret = true),
    ))

    override fun configure(values: Map<String, String>): RemoteConnection = SmbConnection(
        values.getValue("host"), values.getValue("share"), values.getValue("user"), values.getValue("password"),
    )
}

private class SmbConnection(
    val host: String,
    val share: String,
    val user: String,
    val password: String,
) : RemoteConnection {
    init {
        require(host.isNotBlank() && host.none { it.isWhitespace() || it.isISOControl() || it in "/\\@?#" })
        require(validSegment(share) && share.isNotBlank())
        require('\u0000' !in user && '\u0000' !in password)
    }

    override val label = "$host/$share"
    override fun connect(reads: RemoteReadContext): RemoteStorage = SmbStorage(this, reads)
}

@Keep
private object SmbNative {
    init { System.loadLibrary("ddsmb") }

    external fun connect(host: ByteArray, share: ByteArray, user: ByteArray, password: ByteArray): Long
    external fun list(context: Long, path: ByteArray, result: SmbListing)
    // -1 requests a plain open, 0 means the server already closed the buffered file.
    external fun compound(context: Long, path: ByteArray, metadata: LongArray, content: ByteArray?): Long
    external fun open(context: Long, path: ByteArray): Long
    external fun size(context: Long, file: Long, stamp: LongArray): Long
    external fun maxRead(context: Long): Int
    external fun read(context: Long, file: Long, offset: Long, buffer: ByteArray, start: Int, length: Int): Int
    external fun close(context: Long, file: Long)
    external fun disconnect(context: Long, abort: Boolean)
}

@Keep
private class SmbListing {
    val entries = ArrayList<RemoteEntry>()
    fun add(bytes: ByteArray, directory: Boolean, size: Long) {
        if (entries.size >= 200_000) throw IOException("Remote directory too large")
        entries += RemoteEntry(bytes.decodeToString(throwOnInvalidSequence = true), directory, size)
    }
}

private class SmbStorage(config: SmbConnection, private val reads: RemoteReadContext) : RemoteStorage {
    private val context = SmbNative.connect(
        config.host.toByteArray(), config.share.toByteArray(),
        config.user.ifBlank { "guest" }.toByteArray(), config.password.toByteArray(),
    )
    private val limit = SmbNative.maxRead(context)
    private var closed = false
    private val lifetime = ReentrantReadWriteLock(true)
    private val handles = ConcurrentHashMap.newKeySet<Handle>()

    override fun list(path: String): List<RemoteEntry> = lifetime.write {
        check(!closed)
        val listing = SmbListing()
        SmbNative.list(context, checkedPath(path, allowRoot = true).toByteArray(), listing)
        listing.entries
    }

    override fun open(path: String): RemoteFile = open(path, -1)

    override fun open(path: String, expectedSize: Long): RemoteFile = lifetime.read {
        check(!closed)
        val name = checkedPath(path).toByteArray()
        val metadata = LongArray(5)
        val content = reads.reserve(expectedSize, limit)
        var retained = false
        var file = 0L
        try {
            val result = SmbNative.compound(context, name, metadata, content)
            if (result == -1L) {
                file = SmbNative.open(context, name)
                metadata[4] = SmbNative.size(context, file, metadata)
            } else {
                file = result
            }
            val version = metadata.take(4).joinToString(":")
            val bytes = if (file == 0L) checkNotNull(content) else null
            Handle(path, file, metadata[4], version, bytes).also {
                handles += it
                retained = bytes != null
                if (bytes != null) reads.buffered(bytes)
            }.view
        } catch (e: Exception) {
            if (file != 0L) SmbNative.close(context, file)
            throw e
        } finally {
            if (content != null && !retained) reads.release(content)
        }
    }

    private inner class Handle(
        path: String, val file: Long, override val size: Long, override val version: String, var content: ByteArray?,
    ) : RemoteFile {
        private val io = ReentrantReadWriteLock()
        val view = if (content == null) reads.reader(path, this, concurrent = true) else this

        override fun readAt(offset: Long, length: Int, buffer: ByteArray): Int = lifetime.read {
            io.read {
                if (this !in handles) throw IOException("Closed remote file")
                val bytes = content
                readRange(size, offset, length, buffer, limit) { pos, start, count ->
                    if (bytes != null) {
                        bytes.copyInto(buffer, start, pos.toInt(), pos.toInt() + count)
                        count
                    } else {
                        SmbNative.read(context, file, pos, buffer, start, count).also { reads.network(it) }
                    }
                }
            }
        }

        fun invalidate() {
            if (view !== this) view.close()
            clearMemory()
        }

        private fun clearMemory() {
            content?.let(reads::release)
            content = null
        }

        override fun close() = lifetime.read {
            if (handles.remove(this)) io.write {
                clearMemory()
                if (file != 0L) SmbNative.close(context, file)
            }
        }
    }

    override fun close() = disconnect(false)
    override fun abort() = disconnect(true)

    private fun disconnect(abort: Boolean) {
        val stale = lifetime.write {
            if (closed) return
            closed = true
            val open = handles.toList()
            handles.clear()
            if (!abort) open.forEach { if (it.file != 0L) SmbNative.close(context, it.file) }
            SmbNative.disconnect(context, abort)
            open
        }
        stale.forEach { it.invalidate() }
        reads.close()
    }
}
