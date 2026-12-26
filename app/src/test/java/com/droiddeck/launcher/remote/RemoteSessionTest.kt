package com.droiddeck.launcher.remote

import java.io.IOException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class RemoteSessionTest {
    private var version = "original"
    private var failures = 0
    private var connections = 0
    private var opens = 0
    private var offline = false
    private val offsets = mutableListOf<Long>()
    private val sizes = mutableListOf<Long>()

    private fun connect(): RemoteStorage {
        connections++
        if (offline) throw IOException("Offline")
        return object : RemoteStorage {
            var closed = false
            override fun list(path: String) = error("Unexpected listing")
            override fun open(path: String, expectedSize: Long): RemoteFile {
                sizes += expectedSize
                return open(path)
            }
            override fun open(path: String): RemoteFile {
                check(!closed)
                opens++
                return object : RemoteFile {
                    override val version = this@RemoteSessionTest.version
                    override val size = 6L shl 30
                    override fun readAt(offset: Long, length: Int, buffer: ByteArray): Int {
                        check(!closed)
                        offsets += offset
                        if (failures > 0) {
                            failures--
                            buffer[0] = 9
                            throw IOException("Disconnected")
                        }
                        buffer.fill(7, 0, length)
                        return length
                    }
                    override fun close() { check(!closed) }
                }
            }
            override fun close() { closed = true }
        }
    }

    @Test fun reconnectRestoresOtherHandlesLazilyAndRetriesTheOriginalOffset() {
        RemoteSession(::connect) {}.use { session ->
            val a = session.open("one")
            val b = session.open("two")
            failures = 1
            val out = ByteArray(3)
            val start = 4294967355L
            assertEquals(3, a.readAt(start, 3, out))
            assertArrayEquals(byteArrayOf(7, 7, 7), out)
            assertEquals(3, opens)
            assertEquals(2, b.readAt(13, 2, out))
            assertEquals(listOf(start, start, 13L), offsets)
            assertEquals(2, connections)
            assertEquals(4, opens)
            a.close()
            b.close()
            assertThrows(IllegalStateException::class.java) { b.readAt(0, 1, out) }
        }
    }

    @Test fun reconnectUsesTheConfirmedSizeInsteadOfTheInitialHint() {
        RemoteSession(::connect) {}.use { session ->
            session.open("game", 1024).use { file ->
                failures = 1
                assertEquals(1, file.readAt(0, 1, ByteArray(1)))
                assertEquals(listOf(1024L, 6L shl 30), sizes)
            }
        }
    }

    @Test fun changedFileWithSameSizeCannotSupplyBytesToAnExistingHandle() {
        RemoteSession(::connect) {}.use { session ->
            val file = session.open("game")
            failures = 1
            version = "replaced"
            repeat(2) { assertThrows(IOException::class.java) { file.readAt(1, 1, ByteArray(1)) } }
            assertEquals(listOf(1L), offsets)
            assertEquals(2, connections)
            file.close()
        }
    }

    @Test fun prolongedOutageIsBoundedAndDoesNotPoisonLaterOpens() {
        RemoteSession(::connect) {}.use { session ->
            val file = session.open("game")
            failures = 1
            offline = true
            assertThrows(IOException::class.java) { file.readAt(1, 1, ByteArray(1)) }
            assertTrue(connections in 2..7)
            offline = false
            file.close()
            session.open("other").use { assertEquals(1, it.readAt(0, 1, ByteArray(1))) }
        }
    }

    @Test fun simultaneousReadsFailTogetherAndReconnectOnlyOnce() {
        val attempts = AtomicInteger()
        val reads = CyclicBarrier(4)
        val aborts = AtomicInteger()
        val workers = Executors.newFixedThreadPool(4)
        fun connectStorage(): RemoteStorage {
            val generation = attempts.incrementAndGet()
            return object : RemoteStorage {
                override fun list(path: String) = error("Unexpected listing")
                override fun open(path: String) = object : RemoteFile {
                    override val size = 100L
                    override val version = path
                    override fun readAt(offset: Long, length: Int, buffer: ByteArray): Int {
                        reads.await(3, TimeUnit.SECONDS)
                        if (generation == 1) throw IOException("Disconnected")
                        buffer[0] = (path.toInt() + offset).toByte()
                        return 1
                    }
                    override fun close() {}
                }
                override fun abort() { aborts.incrementAndGet() }
                override fun close() {}
            }
        }
        try {
            RemoteSession(::connectStorage) {}.use { session ->
                val jobs = (1..4).map { i ->
                    workers.submit<Int> {
                        session.open(i.toString()).use {
                            val data = ByteArray(1)
                            assertEquals(1, it.readAt(i * 2L, 1, data))
                            data[0].toInt()
                        }
                    }
                }
                assertEquals(listOf(3, 6, 9, 12), jobs.map { it.get(10, TimeUnit.SECONDS) })
                assertEquals(2, attempts.get())
                assertEquals(1, aborts.get())
            }
        } finally {
            workers.shutdownNow()
        }
    }
}
