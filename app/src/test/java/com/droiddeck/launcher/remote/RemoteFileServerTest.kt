package com.droiddeck.launcher.remote

import android.net.LocalServerSocket
import android.net.LocalSocket
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [RemoteFileServerTest.Listener::class])
class RemoteFileServerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val table get() = File(app.filesDir, ".ddremote-ids")

    @Implements(LocalServerSocket::class)
    class Listener {
        private val closed = CountDownLatch(1)

        @Implementation
        fun __constructor__(name: String) {
            bindings++
            if (failBind) throw IOException(name)
        }

        @Implementation
        fun accept(): LocalSocket {
            closed.await(5, TimeUnit.SECONDS)
            throw IOException("closed")
        }

        @Implementation
        fun close() { closed.countDown() }

        companion object {
            @Volatile var bindings = 0
            @Volatile var failBind = false
        }
    }

    private fun register(id: String) {
        val folder = File(LinuxRuntime.rootDir(app), "${RemoteTree.MOUNT}/$id/Game").apply { mkdirs() }
        File(folder, "Game.exe").createNewFile()
        RemoteLibraries(app).prefs.edit().putString("game.$id",
            """{"library":"test","root":"Game","name":"Game","exe":"Game.exe"}""").commit()
    }

    @Test fun localLaunchClearsStaleFlagsWithoutStartingAListenerOrWaiting() {
        val initial = Listener.bindings
        RemoteIdentities(table, writable = true).apply {
            setActive(true)
            markWritable()
            register(86, 2, 500, 9)
            close()
        }
        SessionRemoteFiles(app, 0).use { files ->
            files.prepareGuest()
            assertArrayEquals(ByteArray(16), table.inputStream().use { it.readNBytes(16) })
            assertEquals(initial, Listener.bindings)
        }
        register("late")
        assertEquals(initial, Listener.bindings)
    }

    @Test fun emptySessionActivatesTheExistingGuestMappingOnFirstImport() {
        val initial = Listener.bindings
        SessionRemoteFiles(app, 0).use { files ->
            files.prepareGuest()
            assertTrue(files.awaitReady(null))
            assertFalse(files.awaitReady("first"))
            assertFalse(files.needsLaunchCheck())
            assertEquals(initial, Listener.bindings)
            val guest = RandomAccessFile(table, "r").use {
                it.channel.map(FileChannel.MapMode.READ_ONLY, 0, 16L + 4096 * 32)
            }
            assertEquals(0, guest.get(0).toInt())
            register("first")
            assertTrue(files.awaitReady("first"))
            assertFalse(files.needsLaunchCheck())
            assertEquals(3, guest.get(0).toInt())
            assertEquals(initial + 1, Listener.bindings)
        }
    }

    @Test fun failedRecoveryBlocksOnlyThatGameUntilSuccessfulReplay() {
        register("broken")
        register("good")
        val pending = File(app.filesDir, "remote-overlays/broken/metadata/pending")
        pending.parentFile!!.mkdirs()
        pending.writeText("invalid\tGame.exe\t\n")
        val libraries = RemoteLibraries(app)
        repeat(2) {
            libraries.recover()
            assertThrows(IllegalStateException::class.java) { libraries.resolve("broken/Game/Game.exe") }
            assertThrows(IllegalStateException::class.java) { libraries.modify("broken/Game/Game.exe") { _, _, _ -> fail() } }
            assertEquals("Game/Game.exe", libraries.resolve("good/Game/Game.exe").path)
            assertEquals("Game.exe", libraries.modify("good/Game/Game.exe") { name, _, _ -> name })
            val server = RemoteFileServer(app, 0)
            val worker = server.start()
            try {
                assertTrue(server.awaitReady("good"))
                assertFalse(server.awaitReady("broken"))
                assertEquals(11, table.inputStream().use { it.read() })
                assertTrue(pending.isFile)
            } finally {
                server.close()
                worker.join(5000)
            }
        }
        SessionRemoteFiles(app, 0).use { files ->
            files.prepareGuest()
            assertTrue(files.awaitReady("good"))
            assertTrue(files.needsLaunchCheck())
            assertFalse(files.awaitReady("broken"))
        }
        pending.writeText("delete\tobsolete.ini\t\n")
        libraries.recover()
        assertFalse(pending.exists())
        assertEquals("Game/Game.exe", libraries.resolve("broken/Game/Game.exe").path)
    }

    @Test fun failedLiveReplayBlocksFurtherOpensOnlyForTheAffectedGame() {
        register("broken")
        register("good")
        val server = RemoteFileServer(app, 0)
        val worker = server.start()
        try {
            assertTrue(server.awaitReady("broken"))
            val libraries = ReflectionHelpers.getField<RemoteLibraries>(server, "libraries")
            val pending = File(app.filesDir, "remote-overlays/broken/metadata/pending")
            val bad = "broken/Game/Game.exe"
            assertThrows(IOException::class.java) {
                libraries.modify(bad) { _, _, _ -> throw IOException("ordinary operation failure") }
            }
            assertTrue(server.allReady())
            assertEquals(3, table.inputStream().use { it.read() })
            pending.writeText("invalid\tGame.exe\t\n")
            assertThrows(IOException::class.java) { libraries.modify(bad) { _, _, _ -> fail() } }
            assertFalse(server.awaitReady("broken"))
            assertFalse(server.allReady())
            assertEquals(11, table.inputStream().use { it.read() })
            assertThrows(IllegalStateException::class.java) { libraries.resolve(bad) }
            assertThrows(IllegalStateException::class.java) { libraries.modify(bad) { _, _, _ -> fail() } }
            assertTrue(pending.isFile)
            assertTrue(server.awaitReady("good"))
            assertEquals("Game/Game.exe", libraries.resolve("good/Game/Game.exe").path)
            assertEquals("Game.exe", libraries.modify("good/Game/Game.exe") { name, _, _ -> name })
        } finally {
            server.close()
            worker.join(5000)
        }
    }

    @Test fun incompleteLiveDeletionBlocksReadsBeforeTheNextMutation() {
        register("broken")
        val libraries = RemoteLibraries(app)
        libraries.recover()
        val visible = File(LinuxRuntime.rootDir(app), "${RemoteTree.MOUNT}/broken/Game/old.ini")
        visible.writeText("old")
        val base = File(app.filesDir, "remote-overlays/broken")
        val unexpected = File(base, "files/old.ini/keep").apply { parentFile!!.mkdirs(); writeText("keep") }
        assertThrows(java.nio.file.DirectoryNotEmptyException::class.java) {
            libraries.modify("broken/Game/old.ini") { path, _, _ -> delete(path, false) }
        }
        assertFalse(visible.exists())
        assertTrue(File(base, "metadata/pending").isFile)
        assertThrows(IllegalStateException::class.java) { libraries.resolve("broken/Game/Game.exe") }
        assertEquals("keep", unexpected.readText())
    }

    @Test fun readinessRequiresAnInitializedTableAndAnOpenListener() {
        val server = RemoteFileServer(app, 0)
        val worker = server.start()
        try {
            assertTrue(server.awaitReady())
            assertEquals(16L + 4096 * 32, table.length())
            val prefs = RemoteLibraries(app).prefs
            assertEquals(0, table.inputStream().use { it.read() })
            prefs.edit().putString("game.first", "{}").commit()
            assertEquals(3, table.inputStream().use { it.read() })
            prefs.edit().remove("game.first").commit()
            assertEquals(0, table.inputStream().use { it.read() })
        } finally {
            server.close()
            worker.join(5000)
        }
        assertFalse(server.awaitReady())
        assertFalse(worker.isAlive)
    }

    @Test fun closedWorkerCannotResetTheReplacementTable() {
        val server = RemoteFileServer(app, 0)
        server.close()
        table.writeText("replacement")
        val worker = server.start()
        worker.join(5000)
        assertFalse(worker.isAlive)
        assertEquals(11L, table.length())
    }

    @Test fun bindFailureLeavesExistingIdentitiesAlone() {
        Listener.failBind = true
        try {
            table.writeText("other")
            val server = RemoteFileServer(app, 0)
            val worker = server.start()
            assertFalse(server.awaitReady())
            worker.join(5000)
            assertFalse(worker.isAlive)
            assertEquals(5L, table.length())
        } finally {
            Listener.failBind = false
        }
    }
}
