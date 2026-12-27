package com.droiddeck.launcher.remote

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteLibraryTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun storage(listing: (String) -> List<RemoteEntry>) = object : RemoteStorage {
        override fun list(path: String) = listing(path)
        override fun open(path: String): RemoteFile = error("Import must not read game content")
        override fun close() {}
    }

    @Test fun pathsStayRelative() {
        for (path in listOf("", "/abs", "../x", "a/.", "a//b", "a/../b", "a\\x", "a/", "C:x", "a\u0000b")) {
            assertThrows(IllegalArgumentException::class.java) { checkedPath(path) }
        }
        assertEquals("游戏/目录/a.exe", childPath("游戏/目录", "a.exe"))
        assertThrows(IllegalArgumentException::class.java) { childPath("", "nested/exe") }
        assertEquals("", checkedPath("", allowRoot = true))
    }

    @Test fun readsUseAbsoluteOffsetsAndLimit() {
        val start = 4294967303L
        val output = ByteArray(300000)
        val chunks = mutableListOf<Int>()
        val n = readRange(start + output.size, start, output.size, output, 65536) { pos, index, length ->
            assertEquals(start + index, pos)
            chunks.add(length)
            if (index == 0) 1 else length
        }
        assertEquals(output.size, n)
        assertEquals(listOf(65536, 65536, 65536, 65536, 65536, 37855), chunks)
    }

    @Test fun shortReadEofAndFailures() {
        val buf = ByteArray(8)
        assertEquals(3, readRange(Long.MAX_VALUE, Long.MAX_VALUE - 3, 8, buf, 8) { _, _, size -> size })
        assertEquals(0, readRange(4, 4, 1, buf, 8) { _, _, _ -> error("EOF") })
        for (bad in listOf(-1, 0, 9)) {
            assertThrows(IOException::class.java) { readRange(9, 0, 8, buf, 8) { _, _, _ -> bad } }
        }
        assertThrows(IllegalArgumentException::class.java) { readRange(8, -1, 1, buf, 8) { _, _, _ -> 1 } }
    }

    @Test fun metadataOnlyAndNestedExecutable() {
        val root = File(tmp.root, "Example")
        val backend = storage {
            when (it) {
                "Games/Example" -> listOf(RemoteEntry("游戏", true, 0), RemoteEntry("data.pak", false, 5368709120L))
                "Games/Example/游戏" -> listOf(RemoteEntry("game.exe", false, 3584))
                else -> error(it)
            }
        }
        val exe = RemoteTree.create(backend, "Games/Example", "游戏/game.exe", root)
        assertEquals(File(root, "游戏/game.exe"), exe)
        assertEquals(3584L, exe.length())
        assertEquals(5368709120L, File(root, "data.pak").length())
        assertThrows(IllegalStateException::class.java) { RemoteTree.create(backend, "Games/Example", "游戏/game.exe", root) }
    }

    @Test fun errorsRemoveStagingOnly() {
        val keep = tmp.newFile("keep")
        val dst = File(tmp.root, "target")
        val backend = storage { listOf(RemoteEntry("x.exe", false, 5), RemoteEntry("X.exe", false, 2)) }
        assertThrows(IOException::class.java) { RemoteTree.create(backend, "", "x.exe", dst) }
        assertThrows(IOException::class.java) { RemoteTree.create(storage { emptyList() }, "", "x.exe", dst) }
        assertThrows(IOException::class.java) { RemoteTree.create(backend, "", "x.exe", dst) { throw IOException() } }
        assertEquals(listOf(keep), tmp.root.listFiles()!!.toList())
    }

    @Test fun overlayFlagsRemainSharedAcrossGameListChanges() {
        val file = tmp.newFile()
        val ids = RemoteIdentities(file, writable = true)
        fun flags() = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).long
        ids.setActive(true)
        assertEquals(3L, flags())
        ids.markWritable()
        assertEquals(7L, flags())
        ids.setActive(false)
        assertEquals(0L, flags())
        ids.setActive(true)
        assertEquals(7L, flags())
        RemoteIdentities(file, writable = true).setActive(true)
        assertEquals(3L, flags())
    }

    @Test fun identitySurvivesDelayedReleaseAndSlotCollision() {
        val file = tmp.newFile()
        val ids = RemoteIdentities(file)
        fun word(pos: Int) = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).getLong(pos)
        val slot = 16 + 2 * 32
        assertEquals(0L, word(0))
        ids.setActive(true)
        assertEquals(1L, word(0))
        val old = ids.register(86, 2, 500, 9)
        val collision = ids.register(86, 4098, 500, 10)
        val replacement = ids.register(86, 2, 500, 11)
        old.close()
        assertEquals(86L, word(8))
        assertEquals(86L, word(slot))
        assertEquals(11L, word(slot + 24))
        assertEquals(10L, word(slot + 32 + 24))
        replacement.close()
        assertEquals(0L, word(slot))
        collision.close()
        assertEquals(0L, word(slot + 32))
    }

    @Test fun lateCallbacksCannotChangeAReplacementServersTable() {
        val file = tmp.newFile()
        val previous = RemoteIdentities(file, writable = true)
        val held = previous.register(86, 2, 500, 9)
        previous.close()
        val current = RemoteIdentities(file, writable = true)
        current.setActive(true)
        current.register(86, 2, 600, 10)
        val snapshot = file.readBytes()
        previous.markWritable()
        previous.setActive(false)
        held.close()
        assertArrayEquals(snapshot, file.readBytes())
        assertThrows(IllegalStateException::class.java) { previous.register(86, 3, 500, 12) }
    }

    @Test fun exhaustedSlotsFailWithoutEvictingOpenFiles() {
        val file = tmp.newFile()
        val ids = RemoteIdentities(file)
        val opened = List(16) { ids.register(86, 2L + it * 4096, 500, it.toLong()) }
        assertThrows(IllegalStateException::class.java) { ids.register(86, 2L + 16 * 4096, 500, 17) }
        opened.first().close()
        ids.register(86, 2L + 16 * 4096, 500, 17).close()
        opened.forEach { it.close() }
    }
}
