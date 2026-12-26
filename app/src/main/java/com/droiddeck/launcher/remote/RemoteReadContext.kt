package com.droiddeck.launcher.remote

import java.io.Closeable

internal class RemoteReadContext(private val cache: RemoteMemoryCache? = null) : Closeable {
    fun reserve(size: Long, limit: Int): ByteArray? =
        if (cache?.reserveSmall(size, limit) == true) ByteArray(size.toInt()) else null

    fun release(buffer: ByteArray) {
        cache?.releaseSmall(buffer.size)
    }

    fun buffered(buffer: ByteArray) {
        cache?.recordSmall()
        network(buffer.size)
    }

    fun network(count: Int) {
        cache?.ioStats?.network(count)
    }

    fun reader(path: String, source: RemoteFile, concurrent: Boolean = false): RemoteFile =
        if (cache == null || cache.mib == 0) source
        else AdaptiveRemoteFile(source, cache, this, path, pipeline = concurrent)

    override fun close() {
        cache?.invalidate(this)
    }
}
