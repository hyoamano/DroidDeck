package com.droiddeck.launcher.remote

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong

internal class RemoteMemoryCache(val mib: Int) : Closeable {
    companion object {
        private const val MIB = 1024 * 1024
        private const val MAX_KEYS = 4096
    }

    init { require(mib in 0..Int.MAX_VALUE / MIB) }

    val workers = Executors.newFixedThreadPool(4) { Thread(it, "remote-prefetch") }
    val ioStats = RemoteReadStats()
    private val quarter = mib * MIB / 4
    private val small = Semaphore(quarter)
    private var allocated = 0
    private var peak = 0
    private val fetched = AtomicLong()
    private val served = AtomicLong()
    private val buffered = AtomicLong()

    data class FileKey(val owner: Any, val path: String, val version: String, val size: Long)
    data class Range(val file: FileKey, val offset: Long, val length: Int)
    private val recent = LinkedHashSet<Range>()
    private val hot = LinkedHashMap<Range, ByteArray>(16, 0.75f, true)
    private var hotBytes = 0
    private var requests = 0L
    private var repeats = 0L
    private var hits = 0L
    private var hitBytes = 0L

    fun reserveSmall(size: Long, limit: Int): Boolean =
        size in 1L..minOf(65536, limit).toLong() && small.tryAcquire(size.toInt())

    fun releaseSmall(size: Int) = small.release(size)

    fun recordSmall() = buffered.incrementAndGet()

    @Synchronized
    fun reserve(bytes: Int): Boolean {
        if (bytes > 2 * quarter - allocated) return false
        allocated += bytes
        peak = maxOf(peak, allocated)
        return true
    }

    @Synchronized
    fun release(bytes: Int) {
        allocated -= bytes
        check(allocated >= 0)
    }

    fun fetched(count: Int) = fetched.addAndGet(count.toLong())
    fun served(count: Int) = served.addAndGet(count.toLong())

    @Synchronized
    fun lookup(key: Range, output: ByteArray, buffered: Boolean): Boolean {
        requests++
        if (buffered) return false
        val data = hot[key]
        if (data != null) {
            data.copyInto(output)
            repeats++
            hits++
            hitBytes += data.size
            return true
        }
        return false
    }

    @Synchronized
    fun remember(key: Range, bytes: ByteArray) {
        if (key.length > quarter || hot.containsKey(key)) return
        if (recent.add(key)) {
            if (recent.size > MAX_KEYS) recent.remove(recent.first())
            return
        }
        repeats++
        recent.remove(key)
        while (hotBytes + key.length > quarter || hot.size >= MAX_KEYS) {
            hotBytes -= hot.remove(hot.keys.first())!!.size
        }
        hot[key] = bytes.copyOf(key.length)
        hotBytes += key.length
    }

    @Synchronized
    fun invalidate(owner: Any) {
        recent.removeAll { it.file.owner === owner }
        hot.keys.removeAll { it.file.owner === owner }
        hotBytes = hot.values.sumOf { it.size }
    }

    data class Stats(
        val mib: Int, val small: Long, val smallBytes: Int,
        val aheadBytes: Long, val servedBytes: Long, val busyBytes: Int, val peakBytes: Int,
        val requests: Long, val repeats: Long, val hits: Long, val hitBytes: Long, val hotBytes: Int,
    )

    @Synchronized
    fun stats() = Stats(
        mib, buffered.get(), quarter - small.availablePermits(),
        fetched.get(), served.get(), allocated, peak,
        requests, repeats, hits, hitBytes, hotBytes,
    )

    @Synchronized
    override fun close() {
        workers.shutdown()
        recent.clear()
        hot.clear()
        hotBytes = 0
    }
}
