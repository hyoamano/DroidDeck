package com.droiddeck.launcher.remote

import android.net.LocalServerSocket
import android.net.LocalSocket
import java.io.File
import java.io.IOException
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
            @Volatile var failBind = false
        }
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
