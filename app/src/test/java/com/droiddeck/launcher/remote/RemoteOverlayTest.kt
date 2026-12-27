package com.droiddeck.launcher.remote

import com.droiddeck.launcher.remote.overlay.OverlayError
import com.droiddeck.launcher.remote.overlay.OverlayPolicy
import com.droiddeck.launcher.remote.overlay.RemoteOverlay
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteOverlayTest {
    @get:Rule val tmp = TemporaryFolder()
    private val view by lazy { tmp.newFolder("view") }
    private val base by lazy { tmp.newFolder("overlay") }
    private val reads = AtomicInteger()
    private var stamp = "stable"

    private fun layer() = RemoteOverlay(base, view, OverlayPolicy(8, 12))
    private fun remote(name: String = "a", size: Int = 6) = File(view, name).also {
        it.writeBytes(ByteArray(size))
        it.setReadOnly()
    }
    private fun source(path: String) = object : RemoteFile {
        override val size = File(view, path).length()
        override val version = stamp
        override fun readAt(offset: Long, length: Int, buffer: ByteArray): Int {
            reads.incrementAndGet()
            buffer[0] = (offset + 65).toByte()
            return 1
        }
        override fun close() = Unit
    }

    @Test fun shortReadsPublishOneInodeAndSurviveIndexRebuild() {
        remote()
        layer().locked {
            val local = writable("a", false, false, false, ::source)
            assertEquals("ABCDEF", local.readText())
            assertTrue(Files.isSameFile(File(view, "a").toPath(), local.toPath()))
            local.writeText("edit")
        }
        val fresh = layer().locked { merge(RemoteIndex(mapOf("a" to 9L, "new" to 2L))) }
        assertFalse(fresh.matches(view))
        view.deleteRecursively()
        assertTrue(fresh.stage(tmp.root) {}.renameTo(view))
        assertTrue(fresh.matches(view))
        assertEquals("edit", File(view, "a").readText())
        assertEquals(2, File(view, "new").length())
        assertEquals(6, reads.get())
    }

    @Test fun readQueuedBeforeCopyUsesOnlyPublishedLocalIdentity() {
        val target = remote()
        layer().locked {
            assertThrows(IOException::class.java) { requireLocal("a") }
            writable("a", false, false, false, ::source).writeText("edited")
        }
        layer().locked {
            assertEquals("edited", requireLocal("a").readText())
            target.delete()
            target.writeText("forged")
            assertThrows(IOException::class.java) { requireLocal("a") }
        }
    }

    @Test fun oversizedCopiesAndExclusiveCreationFailBeforeReading() {
        remote(size = 100)
        layer().locked {
            assertEquals(OverlayError.EFBIG, assertThrows(OverlayError::class.java) {
                writable("a", false, false, false, ::source)
            }.errno)
            assertEquals(OverlayError.EEXIST, assertThrows(OverlayError::class.java) {
                writable("a", true, true, true, ::source)
            }.errno)
            assertEquals(0, writable("a", false, false, true, ::source).length())
        }
        assertEquals(0, reads.get())
    }

    @Test fun creationModesApplyOnlyToNewFilesAndSurviveRefresh() {
        val existing = remote()
        fun permissions(file: File) = PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))
        val fresh = layer().locked {
            mkdir("tmp", 0b111_000_000)
            val imported = writable("a", true, false, false, ::source, 0b111_000_000) { fail() }
            assertFalse(imported.canExecute())
            assertEquals("ABCDEF", existing.readText())
            val executable = writable("tmp/run", true, true, false, ::source, 0b111_101_000) { }
            assertEquals("rwxr-x---", permissions(executable))
            writable("tmp/run", true, false, true, ::source, 0b110_000_000) { fail() }
            assertEquals("rwxr-x---", permissions(executable))
            val readOnly = writable("tmp/config", true, true, false, ::source, 0b100_000_000) { it.writeText("value") }
            assertEquals("r--------", permissions(readOnly))
            assertEquals("value", readOnly.readText())
            merge(RemoteIndex(mapOf("a" to 6L)))
        }
        val rebuilt = fresh.stage(tmp.root) {}
        assertEquals("rwx------", permissions(File(rebuilt, "tmp")))
        assertEquals("rwxr-x---", permissions(File(rebuilt, "tmp/run")))
        assertEquals("r--------", permissions(File(rebuilt, "tmp/config")))
        assertTrue(fresh.matches(rebuilt))
    }

    @Test fun interruptedMkdirRestoresModeInBothDirectories() {
        layer().locked {}
        File(base, "metadata/pending").writeText("mkdir\ttemp\t448\nDIRECTORY\tfalse\ttemp\n")
        layer().locked {}
        val expected = PosixFilePermissions.fromString("rwx------")
        assertEquals(expected, Files.getPosixFilePermissions(File(base, "files/temp").toPath()))
        assertEquals(expected, Files.getPosixFilePermissions(File(view, "temp").toPath()))
    }

    @Test fun removingAnEmptyRemoteDirectoryPrunesOnlyUnusedPrivateParents() {
        File(view, "d/sub").mkdirs()
        val rebuilt = layer().locked {
            writable("d/sub/tmp", true, true, false, ::source).writeText("value")
            rename("d/sub/tmp", "tmp", false, ::source)
            merge(RemoteIndex(mapOf("d" to -1L)))
        }
        view.deleteRecursively()
        assertTrue(rebuilt.stage(tmp.root) {}.renameTo(view))
        assertTrue(File(base, "files/d/sub").isDirectory)
        layer().locked { delete("d", true) }
        repeat(2) {
            layer().locked {
                assertFalse(File(base, "files/d").exists())
                assertEquals("value", requireLocal("tmp").readText())
                assertFalse("d" in merge(RemoteIndex(mapOf("d" to -1L))).files)
            }
        }
    }

    @Test fun replayOfInterruptedDirectoryRemovalPreservesWhiteouts() {
        layer().locked {}
        File(base, "files/d/sub/empty").mkdirs()
        val pending = File(base, "metadata/pending")
        pending.writeText("delete\td\t\nDELETED\ttrue\td\nDELETED\ttrue\td/sub/remote\n")
        repeat(2) { layer().locked {} }
        assertFalse(pending.exists())
        assertFalse(File(base, "files/d").exists())
        assertTrue(File(base, "metadata/whiteouts").readText().contains("DELETED\ttrue\td/sub/remote"))
    }

    @Test fun replayOfRmdirCannotDeleteAReplacementFile() {
        layer().locked {}
        val replacement = File(view, "d").apply { writeText("save") }
        val pending = File(base, "metadata/pending")
        pending.writeText("rmdir\td\t\nDELETED\ttrue\td\n")
        assertEquals(OverlayError.ENOTDIR, assertThrows(OverlayError::class.java) { layer().locked {} }.errno)
        assertEquals("save", replacement.readText())
        assertTrue(pending.exists())
        replacement.delete()
        layer().locked {}
        assertFalse(pending.exists())
    }

    @Test fun privateFilesLinksAndIndexedDirectoriesPreventRemovalBeforePublication() {
        File(view, "d").mkdir()
        val dir = File(base, "files/d").apply { mkdirs() }
        fun refused() {
            layer().locked {
                assertEquals(OverlayError.ENOTEMPTY, assertThrows(OverlayError::class.java) { delete("d", true) }.errno)
            }
            assertTrue(File(view, "d").isDirectory)
            assertFalse(File(base, "metadata/pending").exists())
        }
        val unknown = File(dir, "unknown").apply { writeText("save") }
        refused()
        assertEquals("save", unknown.readText())
        unknown.delete()
        val target = tmp.newFolder("outside")
        Files.createSymbolicLink(unknown.toPath(), target.toPath())
        refused()
        assertTrue(target.isDirectory && Files.isSymbolicLink(unknown.toPath()))
        unknown.delete()
        layer().locked { mkdir("d/kept") }
        File(view, "d/kept").delete()
        refused()
        assertTrue(File(dir, "kept").isDirectory)
    }

    @Test fun renameReplaceWhiteoutAndRecreate() {
        remote()
        remote("gone")
        layer().locked {
            mkdir("dir")
            writable("dir/tmp", true, true, false, ::source).writeText("first")
            rename("dir/tmp", "a", false, ::source)
            writable("tmp", true, true, false, ::source).writeText("new")
            assertThrows(OverlayError::class.java) { rename("tmp", "a", true, ::source) }
            assertEquals("first", File(view, "a").readText())
            rename("tmp", "a", false, ::source)
            assertEquals("new", File(view, "a").readText())
            delete("gone", false)
            delete("dir", true)
            delete("a", false)
        }
        assertEquals(0, reads.get())
        layer().locked {
            val index = merge(RemoteIndex(mapOf("a" to 6L, "gone" to 6L, "tmp" to 1L)))
            assertEquals(setOf("tmp"), index.files.keys)
            writable("a", true, true, false, ::source).writeText("back")
        }
        assertEquals("back", File(view, "a").readText())
    }

    @Test fun concurrentOpenAndQuotaRecovery() {
        remote()
        remote("b", 7)
        val first = layer()
        val pool = Executors.newFixedThreadPool(6)
        try {
            val files = List(12) { pool.submit<File> { layer().locked { writable("a", false, false, false, ::source) } } }
            files.forEach { assertEquals("ABCDEF", it.get().readText()) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(6, reads.get())
        first.locked {
            assertEquals(OverlayError.ENOSPC, assertThrows(OverlayError::class.java) {
                writable("b", false, false, false, ::source)
            }.errno)
            delete("a", false)
            rename("b", "c", false, ::source)
            assertEquals("ABCDEFG", File(view, "c").readText())
            assertFalse(File(view, "b").exists())
        }
    }

    @Test fun changedVersionAndInterruptedCopyLeaveOriginalAndNoTemporary() {
        val target = remote()
        layer().locked {
            assertThrows(IOException::class.java) {
                writable("a", false, false, false) { source(it).also { stamp = "changed" } }
            }
            assertThrows(IOException::class.java) {
                writable("a", false, false, false) { throw IOException("Disconnected") }
            }
        }
        assertFalse(File(base, "metadata/copy").exists())
        assertFalse(File(base, "files/a").exists())
        assertArrayEquals(ByteArray(6), target.readBytes())
    }

    @Test fun rejectsTraversalAndSymlinkParents() {
        Files.createSymbolicLink(File(view, "dir").toPath(), tmp.root.toPath())
        layer().locked {
            assertThrows(IllegalArgumentException::class.java) { writable("../escape", true, false, false, ::source) }
            assertThrows(IOException::class.java) { writable("dir/escape", true, false, false, ::source) }
        }
        assertFalse(File(tmp.root, "escape").exists())
    }

    @Test fun recoveryFinishesInterruptedPublicationAndCleansOrphan() {
        val target = remote()
        layer().locked { }
        val metadata = File(base, "metadata")
        val copy = File(metadata, "copy").also { it.writeText("changed") }
        Files.createLink(File(metadata, "link").toPath(), copy.toPath())
        File(metadata, "pending").writeText("put\ta\t\nFILE\ttrue\ta\n")
        Files.move(copy.toPath(), File(base, "files/a").toPath())
        layer().locked { assertEquals("changed", writable("a", false, false, false, ::source).readText()) }
        assertEquals("changed", target.readText())
        copy.writeText("partial")
        layer().locked { assertFalse(copy.exists()) }
        assertTrue(layer().locked { merge(RemoteIndex(mapOf("a" to 3L))) }.matches(view))
        assertEquals(0, reads.get())
    }

    @Test fun failedRenameLeavesBothFilesAndNoCopy() {
        val before = remote("before")
        val after = remote("after")
        layer().locked {
            assertThrows(IOException::class.java) {
                rename("before", "after", false) { path ->
                    object : RemoteFile by source(path) {
                        override fun readAt(offset: Long, length: Int, buffer: ByteArray): Int {
                            if (offset > 0) throw IOException("Disconnected")
                            return 1
                        }
                    }
                }
            }
        }
        assertArrayEquals(ByteArray(6), before.readBytes())
        assertArrayEquals(ByteArray(6), after.readBytes())
        assertFalse(File(base, "metadata/copy").exists())
        assertFalse(File(base, "files/before").exists())
    }

    @Test fun localCreationShadowsLaterRemoteAdditionAndLegacyRefresh() {
        File(view, "nested").mkdir()
        layer().locked {
            writable("nested/new", true, true, false, ::source).writeText("local")
        }
        val tree = RemoteIndex(mapOf("new" to 900L, "another" to 800L))
        layer().locked {
            assertEquals(mapOf("new" to 5L, "another" to 800L), merge(tree, "nested/").files)
        }
        layer().locked { delete("nested/new", false) }
        assertEquals(mapOf("another" to 800L), layer().locked { merge(tree, "nested/") }.files)
        assertEquals(0, reads.get())
    }

    @Test fun danglingLinkAndReplacedViewFailClosed() {
        val link = File(view, "dangling")
        Files.createSymbolicLink(link.toPath(), File(tmp.root, "missing").toPath())
        layer().locked {
            assertThrows(IOException::class.java) { writable("dangling", true, false, true, ::source) }
            val privateCopy = writable("a", true, true, false, ::source)
            privateCopy.writeText("original")
            val alias = File(view, "a")
            alias.delete()
            alias.writeText("changed")
            assertThrows(IOException::class.java) { writable("a", true, false, true, ::source) }
            assertEquals("original", privateCopy.readText())
        }
    }
}
