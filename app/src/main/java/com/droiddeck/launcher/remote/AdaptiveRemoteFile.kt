package com.droiddeck.launcher.remote

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Semaphore

internal class AdaptiveRemoteFile(
    private val source: RemoteFile,
    private val cache: RemoteMemoryCache,
    owner: Any,
    path: String,
    private val pipeline: Boolean = false,
) : RemoteFile {
    private companion object {
        const val KIB = 1024
        const val MIB = 1024 * KIB
    }

    override val size = source.size
    override val version = source.version
    private val identity = version?.let { RemoteMemoryCache.FileKey(owner, path, it, size) }
    private val allowance = Semaphore(4 * MIB)
    private var closed = false
    private var next = -1L
    private var run = 0
    private var sequentialBytes = 0L
    private var afterSeek = false
    private var current: Block? = null
    private val pending = ArrayDeque<Block>()
    private var spare: ByteArray? = null

    private fun window(): Int = when {
        size < 128 * KIB || run < 2 || sequentialBytes < 128 * KIB -> 0
        run >= 16 && !pipeline -> 4 * MIB
        run >= 8 && !pipeline -> 2 * MIB
        run >= 4 -> MIB
        else -> 512 * KIB
    }

    private fun blockLength(pos: Long, demand: Int, ahead: Long): Int {
        val limit = minOf(size - pos, window().toLong()).toInt()
        if (!afterSeek || limit <= demand) return limit
        val remaining = sequentialBytes / 8 - ahead
        if (remaining < 128 * KIB) return 0
        val allowed = minOf(limit.toLong(), demand + remaining).toInt()
        return if (allowed == limit) limit else Integer.highestOneBit(allowed)
    }

    private fun release(data: ByteArray) {
        cache.release(data.size)
        allowance.release(data.size)
    }

    private fun allocate(length: Int): ByteArray? {
        spare?.let {
            spare = null
            if (it.size == length) return it
            release(it)
        }
        if (!allowance.tryAcquire(length)) return null
        if (!cache.reserve(length)) {
            allowance.release(length)
            return null
        }
        return ByteArray(length)
    }

    private fun direct(pos: Long, output: ByteArray, dest: Int, count: Int): Int {
        if (dest == 0) return source.readAt(pos, count, output)
        val temporary = ByteArray(minOf(count, 128 * KIB))
        val n = source.readAt(pos, temporary.size, temporary)
        if (n !in 1..temporary.size) throw IOException("Incomplete remote read")
        temporary.copyInto(output, dest, 0, n)
        return n
    }

    private inner class Block(val start: Long, val data: ByteArray, async: Boolean) {
        val end = start + data.size
        @Volatile private var discarded = false
        private val ready = if (async) CompletableFuture.runAsync({
            if (!discarded) fill()
        }, cache.workers) else null

        fun fill() {
            readRange(size, start, data.size, data, Int.MAX_VALUE) { pos, dest, count ->
                direct(pos, data, dest, count)
            }
            cache.fetched(data.size)
        }

        fun available() = ready == null || (ready.isDone && !ready.isCompletedExceptionally)

        fun await(): Boolean = try {
            ready?.join()
            true
        } catch (_: CompletionException) {
            false
        }

        fun discard() {
            discarded = true
            // A running JNI read still owns its destination until completion.
            if (ready == null) release(data) else ready.whenComplete { _, _ -> release(data) }
        }
    }

    private fun reset() {
        current?.discard()
        while (pending.isNotEmpty()) pending.removeFirst().discard()
        spare?.let(::release)
        current = null
        spare = null
        next = -1L
        run = 0
        sequentialBytes = 0
    }

    private fun load(pos: Long, count: Int): Block? {
        pending.removeFirstOrNull()?.let {
            if (it.await()) return it
            it.discard()
            while (pending.isNotEmpty()) pending.removeFirst().discard()
        }
        val length = blockLength(pos, count, 0)
        if (length <= count) return null
        val block = Block(pos, allocate(length) ?: return null, false)
        try {
            block.fill()
        } catch (e: Exception) {
            block.discard()
            throw e
        }
        return block
    }

    private fun advance(block: Block, pos: Long) {
        if (pipeline && run >= 4 && (run >= 8 || pos - block.start >= block.data.size / 4)) {
            val depth = if (run >= 16 && sequentialBytes >= 2 * MIB) 3 else 1
            var offset = pending.lastOrNull()?.end ?: block.end
            while (pending.size < depth && offset < size) {
                val length = blockLength(offset, 0, offset - pos)
                if (length == 0) break
                val data = allocate(length) ?: break
                pending.addLast(Block(offset, data, true))
                offset += length
            }
        }
        if (pos == block.end) {
            spare?.let(::release)
            spare = block.data
            current = null
        }
    }

    @Synchronized
    override fun readAt(offset: Long, length: Int, buffer: ByteArray): Int {
        if (closed) throw IOException("Closed remote file")
        require(offset >= 0 && length in 0..buffer.size)
        if (length == 0 || offset >= size) return 0
        val wanted = minOf(size - offset, length.toLong()).toInt()
        if (offset != next) {
            if (next >= 0) afterSeek = true
            reset()
        }
        val first = current ?: pending.firstOrNull()
        val hit = first != null && offset + wanted <= first.end && first.available()
        val key = identity?.let { RemoteMemoryCache.Range(it, offset, wanted) }
        if (key != null && cache.lookup(key, buffer, hit)) {
            reset()
            return wanted
        }
        run = minOf(run + 1, 16)
        sequentialBytes += wanted
        try {
            readRange(size, offset, wanted, buffer, Int.MAX_VALUE) { pos, dest, count ->
                val block = current ?: load(pos, count)?.also { current = it }
                    ?: return@readRange direct(pos, buffer, dest, count)
                val from = (pos - block.start).toInt()
                val n = minOf(block.data.size - from, count)
                block.data.copyInto(buffer, dest, from, from + n)
                cache.served(n)
                advance(block, pos + n)
                n
            }
            next = offset + wanted
            if (next == size) {
                afterSeek = true
                reset()
            }
            if (hit) cache.ioStats.windowHit(wanted)
            if (key != null) cache.remember(key, buffer)
            return wanted
        } catch (e: Exception) {
            reset()
            throw e
        }
    }

    @Synchronized
    fun invalidate() {
        closed = true
        reset()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        invalidate()
        source.close()
    }
}
