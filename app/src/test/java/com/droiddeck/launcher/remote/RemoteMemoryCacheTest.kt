package com.droiddeck.launcher.remote

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class RemoteMemoryCacheTest {
    private val mib = 1024 * 1024
    private val chunk = 64 * 1024
    private val owner = Any()

    private fun RemoteMemoryCache.reader(
        scope: Any, path: String, stamp: String, length: Long, limit: Int, pipeline: Boolean = false,
        read: (Long, ByteArray, Int, Int) -> Int,
    ) = AdaptiveRemoteFile(object : RemoteFile {
        override val size = length
        override val version = stamp
        override fun readAt(offset: Long, length: Int, buffer: ByteArray) =
            readRange(size, offset, length, buffer, limit) { pos, start, n -> read(pos, buffer, start, n) }
        override fun close() = Unit
    }, this, scope, path, pipeline)

    @Test fun readContextUsesInjectedBudgetAndScopesHitsToConnection() {
        val source = object : RemoteFile {
            override val size = chunk.toLong()
            override val version = "1"
            override fun readAt(offset: Long, length: Int, buffer: ByteArray) = length
            override fun close() = Unit
        }
        assertSame(source, RemoteReadContext().reader("file", source))
        RemoteMemoryCache(0).use { cache ->
            val reads = RemoteReadContext(cache)
            assertSame(source, reads.reader("file", source, concurrent = true))
            assertNull(reads.reserve(1, chunk))
        }
        RemoteMemoryCache(1).use { cache ->
            RemoteReadContext(cache).use { reads ->
                val buffers = List(4) { requireNotNull(reads.reserve(chunk.toLong(), chunk)) }
                assertNull(reads.reserve(1, chunk))
                buffers.forEach(reads::release)
                assertEquals(0, cache.stats().smallBytes)
                repeat(3) {
                    reads.reader("file", source).use { it.readAt(0, chunk, ByteArray(chunk)) }
                }
                assertEquals(1L, cache.stats().hits)
                RemoteReadContext(cache).use { other ->
                    other.reader("file", source).use { it.readAt(0, chunk, ByteArray(chunk)) }
                    assertEquals(1L, cache.stats().hits)
                }
                assertEquals(chunk, cache.stats().hotBytes)
            }
            assertEquals(0, cache.stats().hotBytes)
        }
    }

    @Test fun smallFileAllowanceUsesExactBytesAcrossHandles() {
        RemoteMemoryCache(32).use { cache ->
            assertFalse(cache.reserveSmall(-1, chunk))
            assertFalse(cache.reserveSmall(0, chunk))
            assertFalse(cache.reserveSmall(chunk + 1L, mib))
            assertFalse(cache.reserveSmall(100, 99))
            repeat(256) { assertTrue(cache.reserveSmall(32768, chunk)) }
            assertFalse(cache.reserveSmall(1, chunk))
            assertEquals(8 * mib, cache.stats().smallBytes)
            repeat(256) { cache.releaseSmall(32768) }
            assertEquals(0, cache.stats().smallBytes)
        }
    }

    @Test fun offReadsOnlyRequestedBytes() {
        RemoteMemoryCache(0).use { cache ->
            assertFalse(cache.reserveSmall(1, chunk))
            var calls = 0
            cache.reader(owner, "pak", "v", 2L * mib, mib) { _, _, _, n ->
                calls++
                assertEquals(chunk, n)
                n
            }.use { reader ->
                repeat(6) { reader.readAt((it % 2) * chunk.toLong(), chunk, ByteArray(chunk)) }
            }
            assertEquals(6, calls)
            assertEquals(0, cache.stats().aheadBytes)
            assertEquals(0, cache.stats().hotBytes)
        }
    }

    @Test fun syncWindowsGrowOnMissAndResetAfterSeekAboveFourGiB() {
        RemoteMemoryCache(32).use { cache ->
            val base = 5L shl 30
            val calls = mutableListOf<Pair<Long, Int>>()
            cache.reader(owner, "pak", "v", base + 12 * mib, 4 * mib) { pos, _, _, n ->
                calls += pos to n
                n
            }.use { r ->
                val buf = ByteArray(2 * chunk)
                repeat(32) { r.readAt(base + it * buf.size, buf.size, buf) }
                assertEquals(listOf(2 * chunk, mib / 2, mib, 2 * mib, 4 * mib), calls.map { it.second })
                assertEquals(base, calls.first().first)
                assertEquals(4 * mib, cache.stats().peakBytes)
                r.readAt(base + 3, 7, buf)
                assertEquals(base + 3 to 7, calls.last())
                assertEquals(0, cache.stats().busyBytes)
                repeat(10) { r.readAt(base + 1111L * it, 127, buf) }
                assertTrue(calls.takeLast(10).all { it.second == 127 })
            }
        }
    }

    @Test fun shortSequentialBurstsAfterSeeksBoundUnusedReads() {
        val calls = AtomicInteger()
        val stride = 2 * chunk
        val buffer = ByteArray(stride)
        RemoteMemoryCache(32).use { cache ->
            cache.reader(owner, "pak", "v", 8L shl 30, 4 * mib, true) { _, _, _, n ->
                calls.addAndGet(n)
                n
            }.use { r ->
                r.readAt(0, stride, buffer)
                var requested = stride
                for (burst in 1..32) {
                    val pos = (5L shl 30) + burst * 16L * mib
                    repeat(burst) { i ->
                        assertEquals(stride, r.readAt(pos + i * stride, stride, buffer))
                        requested += stride
                    }
                    assertTrue(calls.get() <= requested + requested / 8)
                }
            }
        }
    }

    @Test fun pipelineOverlapsDemandAndKeepsInFlightBuffersChargedOnSeek() {
        RemoteMemoryCache(32).use { cache ->
            val started = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val stride = 2 * chunk
            val buffer = ByteArray(stride)
            cache.reader(owner, "pak", "v", 9L * mib, 4 * mib, true) { pos, _, _, n ->
                if (pos == 5L * stride) {
                    started.countDown()
                    resume.await(5, TimeUnit.SECONDS)
                }
                n
            }.use { r ->
                try {
                    repeat(4) { r.readAt(it * stride.toLong(), stride, buffer) }
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    assertEquals(1, r.readAt(3, 1, buffer))
                    assertTrue(cache.stats().busyBytes in 1..4 * mib)
                } finally {
                    resume.countDown()
                }
            }
        }
    }

    @Test fun sharedAllowanceFallsBackWithoutBlockingAndRecoversOnClose() {
        RemoteMemoryCache(32).use { cache ->
            val buffer = ByteArray(2 * chunk)
            val readers = List(5) { i ->
                cache.reader(owner, "pak$i", "v", 12L * mib, 4 * mib) { _, _, _, n -> n }
            }
            readers.forEach { r -> repeat(32) { r.readAt(it.toLong() * buffer.size, buffer.size, buffer) } }
            assertEquals(16 * mib, cache.stats().busyBytes)
            assertEquals(16 * mib, cache.stats().peakBytes)
            readers.first().close()
            assertEquals(12 * mib, cache.stats().busyBytes)
            readers.last().readAt(4L * mib, buffer.size, buffer)
            assertEquals(16 * mib, cache.stats().busyBytes)
            readers.forEach { it.close() }
            assertEquals(0, cache.stats().busyBytes)
        }
    }

    @Test fun unalignedReadsShortRepliesSeeksAndEofMatchSource() {
        val data = ByteArray(2 * mib + 111) { (it xor (it shr 12)).toByte() }
        RemoteMemoryCache(32).use { cache ->
            cache.reader(owner, "pak", "v", data.size.toLong(), chunk) { pos, out, start, n ->
                val count = minOf(n, 23001)
                data.copyInto(out, start, pos.toInt(), pos.toInt() + count)
                count
            }.use { r ->
                val buffer = ByteArray(98001)
                var pos = 7
                while (pos < data.size) {
                    val count = r.readAt(pos.toLong(), buffer.size, buffer)
                    assertEquals(minOf(data.size - pos, buffer.size), count)
                    assertArrayEquals(data.copyOfRange(pos, pos + count), buffer.copyOf(count))
                    pos += count
                }
                assertEquals(0, r.readAt(pos.toLong(), 1, buffer))
                assertEquals(1, r.readAt(5, 1, buffer))
                assertEquals(data[5], buffer[0])
            }
            val stats = cache.stats()
            assertEquals(data.size - 7L - 98001, stats.servedBytes)
            assertEquals(stats.aheadBytes, stats.servedBytes)
            assertEquals(0, stats.busyBytes)
            assertEquals(0, stats.hotBytes)
        }
    }

    @Test fun failedPrefetchRetriesDemandAndPropagatesPersistentError() {
        RemoteMemoryCache(16).use { cache ->
            val calls = AtomicInteger()
            val buf = ByteArray(2 * chunk)
            val boundary = 5L * buf.size
            cache.reader(owner, "pak", "v", 5L * mib, 4 * mib, true) { pos, out, _, n ->
                if (pos == boundary && calls.incrementAndGet() == 1) throw IOException()
                if (pos >= 4L * mib) return@reader 0
                out.fill(42)
                n
            }.use { r ->
                repeat(6) { assertEquals(buf.size, r.readAt(it.toLong() * buf.size, buf.size, buf)) }
                assertEquals(2, calls.get())
                assertEquals(42, buf[0].toInt())
                assertThrows(IOException::class.java) { r.readAt(4L * mib, chunk, buf) }
            }
        }
    }

    @Test fun shortSourceReadsFillWindowAndInvalidationRejectsAlreadyBufferedBytes() {
        val base = Long.MAX_VALUE - 3L * mib
        val src = object : RemoteFile {
            override val size = Long.MAX_VALUE
            override fun readAt(offset: Long, length: Int, buffer: ByteArray): Int {
                val n = minOf(31009, length)
                for (i in 0 until n) buffer[i] = (offset + i).toByte()
                return n
            }
            override fun close() = Unit
        }
        RemoteMemoryCache(32).use { cache ->
            val buf = ByteArray(131071)
            val r = AdaptiveRemoteFile(src, cache, owner, "test", pipeline = true)
            repeat(18) { i ->
                val pos = base + i * buf.size
                assertEquals(buf.size, r.readAt(pos, buf.size, buf))
                assertArrayEquals(ByteArray(buf.size) { (pos + it).toByte() }, buf)
            }
            r.invalidate()
            assertThrows(IOException::class.java) { r.readAt(base + 18 * buf.size, 1, buf) }
            assertTrue(cache.stats().peakBytes <= 4 * mib)
        }
    }

    @Test fun lruAdmitsOnSecondReadEvictsLeastRecentAndScopesVersions() {
        RemoteMemoryCache(16).use { cache ->
            val bytes = ByteArray(mib)
            var calls = 0
            fun fetch(i: Int, scope: Any = owner, version: String = "v") {
                cache.reader(scope, "file$i", version, mib.toLong(), mib) { _, out, _, n ->
                    calls++
                    out.fill(i.toByte())
                    n
                }.use { it.readAt(0, mib, bytes) }
                assertEquals(i, bytes.last().toInt())
                bytes.fill(-1)
            }
            repeat(4) { i -> repeat(2) { fetch(i) } }
            assertEquals(8, calls)
            fetch(0)
            repeat(2) { fetch(4) }
            fetch(0)
            fetch(1)
            assertEquals(11, calls)
            assertEquals(4 * mib, cache.stats().hotBytes)
            assertEquals(2L, cache.stats().hits)
            fetch(0, Any())
            fetch(0, version = "changed")
            cache.invalidate(owner)
            assertEquals(0, cache.stats().hotBytes)
            fetch(0)
            assertEquals(14, calls)
        }
    }
}
