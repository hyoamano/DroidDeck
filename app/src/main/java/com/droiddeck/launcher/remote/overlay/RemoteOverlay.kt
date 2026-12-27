package com.droiddeck.launcher.remote.overlay

import com.droiddeck.launcher.remote.RemoteFile
import com.droiddeck.launcher.remote.RemoteIndex
import com.droiddeck.launcher.remote.checkedPath
import com.droiddeck.launcher.remote.overlay.OverlayError.Companion.EEXIST
import com.droiddeck.launcher.remote.overlay.OverlayError.Companion.EFBIG
import com.droiddeck.launcher.remote.overlay.OverlayError.Companion.EINVAL
import com.droiddeck.launcher.remote.overlay.OverlayError.Companion.EISDIR
import com.droiddeck.launcher.remote.overlay.OverlayError.Companion.ENOENT
import com.droiddeck.launcher.remote.overlay.OverlayError.Companion.ENOSPC
import com.droiddeck.launcher.remote.overlay.OverlayError.Companion.ENOTDIR
import com.droiddeck.launcher.remote.overlay.OverlayError.Companion.ENOTEMPTY
import com.droiddeck.launcher.remote.overlay.OverlayIndex.Entry
import com.droiddeck.launcher.remote.overlay.OverlayIndex.Kind
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermission

internal class RemoteOverlay(
    private val directory: File,
    private val view: File,
    private val policy: OverlayPolicy = OverlayPolicy(),
) {
    private val files = File(directory, "files")
    private val metadata = File(directory, "metadata")
    private val index = OverlayIndex()
    private val records = File(metadata, "whiteouts")
    private val pending = File(metadata, "pending")
    private val data = File(metadata, "copy")
    private val link = File(metadata, "link")
    private val replaced = File(metadata, "replaced")

    companion object {
        private val locks = Array(32) { Any() }
    }

    private fun safe(file: File): File {
        if (Files.isSymbolicLink(file.toPath()) || file.canonicalFile != file.absoluteFile) throw IOException("Unsafe overlay path")
        return file
    }

    private fun local(path: String) = safe(File(files, checkedPath(path)))
    private fun visible(path: String) = safe(File(view, checkedPath(path)))

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    fun <T> locked(
        onIncomplete: () -> Unit = {},
        block: RemoteOverlay.() -> T,
    ): T = synchronized(locks[directory.hashCode() and 31]) {
        for (folder in listOf(directory, files, metadata)) {
            safe(folder)
            if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) throw IOException("Overlay unavailable")
        }
        RandomAccessFile(safe(File(metadata, "lock")), "rw").use { lock ->
            lock.channel.lock().use {
                val limit = policy.maxStorageBytes.toString()
                if (lock.readLine() != limit) {
                    lock.setLength(0)
                    lock.seek(0)
                    lock.writeBytes(limit)
                }
                try {
                    Files.deleteIfExists(File(metadata, "state.tmp").toPath())
                    if (safe(pending).exists()) {
                        val journal = pending.readLines()
                        index.load(journal.drop(1))
                        finish(journal.first(), replay = true)
                    }
                    Files.deleteIfExists(replaced.toPath())
                    Files.deleteIfExists(link.toPath())
                    Files.deleteIfExists(data.toPath())
                    index.load(if (safe(records).exists()) records.readLines().drop(1) else emptyList())
                    block()
                } catch (e: Exception) {
                    if (!Files.notExists(pending.toPath(), NOFOLLOW_LINKS)) onIncomplete()
                    throw e
                }
            }
        }
    }

    private fun writeState(target: File, operation: String) {
        val temporary = File(metadata, "state.tmp")
        Files.deleteIfExists(temporary.toPath())
        FileOutputStream(temporary).use {
            it.write((operation + "\n" + index.encode()).toByteArray())
            it.fd.sync()
        }
        move(temporary, target)
    }

    private fun publish(operation: String, path: String, source: String = "") {
        val command = "$operation\t$path\t$source"
        writeState(pending, command)
        finish(command)
    }

    private fun File.setMode(mode: Int) {
        require(mode in 0..0x1ff)
        val permissions = PosixFilePermission.entries.filter { mode and (0x100 shr it.ordinal) != 0 }.toSet()
        Files.setPosixFilePermissions(toPath(), permissions)
    }

    private fun pruneEmptyParents(path: String) {
        if (index.entries.any { (name, entry) -> entry.kind != Kind.DELETED && name.startsWith("$path/") }) {
            throw OverlayError(ENOTEMPTY)
        }
        val root = local(path).toPath()
        if (Files.notExists(root, NOFOLLOW_LINKS)) return
        val parents = ArrayList<Path>()
        Files.walk(root).use { paths ->
            paths.forEach {
                if (!Files.isDirectory(it, NOFOLLOW_LINKS)) throw OverlayError(ENOTEMPTY)
                if (it != root) parents.add(it)
            }
        }
        parents.asReversed().forEach(Files::delete)
    }

    private fun finish(command: String, replay: Boolean = false) {
        val (operation, path, source) = command.split('\t')
        val destination = visible(path)
        when (operation) {
            "put", "copy" -> {
                val from = if (operation == "copy" || source.isEmpty()) safe(data) else local(source)
                val to = local(path)
                if (from.exists()) {
                    try {
                        move(from, to)
                    } catch (e: IOException) {
                        Files.deleteIfExists(pending.toPath())
                        throw e
                    }
                }
                if (safe(link).exists()) move(link, destination)
                if (!Files.isSameFile(to.toPath(), destination.toPath())) throw IOException("Overlay publication failed")
                if (source.isNotEmpty()) Files.deleteIfExists(visible(source).toPath())
            }
            "delete", "rmdir" -> {
                val privateFile = local(path)
                if (replay && (operation == "rmdir" || destination.isDirectory || privateFile.isDirectory)) {
                    if (destination.exists() && !destination.isDirectory) throw OverlayError(ENOTDIR)
                    pruneEmptyParents(path)
                }
                Files.deleteIfExists(destination.toPath())
                Files.deleteIfExists(privateFile.toPath())
            }
            "mkdir" -> {
                val privateDir = local(path)
                Files.createDirectories(privateDir.toPath())
                Files.createDirectories(destination.toPath())
                if (source.isNotEmpty()) {
                    val mode = source.toInt() or 0x1c0
                    privateDir.setMode(mode)
                    destination.setMode(mode)
                }
            }
            else -> throw IOException("Invalid overlay journal")
        }
        move(pending, records)
    }

    private fun checkSpace(bytes: Long) {
        if (bytes <= 0) return
        var available = policy.maxStorageBytes
        for ((path, entry) in index.entries) {
            if (entry.kind == Kind.FILE) available -= local(path).length()
        }
        if (bytes > available) throw OverlayError(ENOSPC)
    }

    private fun copy(path: String, size: Long, open: (String) -> RemoteFile) {
        if (size > policy.maxCopyBytes) throw OverlayError(EFBIG)
        checkSpace(size)
        val version = open(path).use { source ->
            if (source.size != size) throw IOException("Remote size changed")
            FileOutputStream(data).use { output ->
                val buffer = ByteArray(128 * 1024)
                var offset = 0L
                while (offset < size) {
                    val count = minOf(size - offset, buffer.size.toLong()).toInt()
                    val n = source.readAt(offset, count, buffer)
                    if (n !in 1..count) throw IOException("Incomplete remote copy")
                    output.write(buffer, 0, n)
                    offset += n
                }
                output.fd.sync()
            }
            source.version
        }
        if (version != null) open(path).use {
            if (it.size != size || it.version != version) throw IOException("Remote version changed")
        }
    }

    private fun shadow(path: String) = index.entries[path]?.shadows ?: visible(path).exists()

    private fun put(path: String, source: String = "", copied: Boolean = false) {
        val file = local(path)
        Files.createDirectories(file.parentFile!!.toPath())
        Files.createLink(link.toPath(), if (source.isEmpty() || copied) data.toPath() else local(source).toPath())
        // The guest identifies local files by link count until the visible name is replaced.
        val replacing = index.entries[path]?.kind == Kind.FILE
        if (replacing) Files.createLink(replaced.toPath(), requireLocal(path).toPath())
        index.entries[path] = Entry(Kind.FILE, shadow(path))
        if (source.isNotEmpty()) index.remove(source)
        publish(if (copied) "copy" else "put", path, source)
        if (replacing) Files.deleteIfExists(replaced.toPath())
    }

    fun writable(path: String, create: Boolean, exclusive: Boolean, truncate: Boolean, open: (String) -> RemoteFile): File =
        writable(path, create, exclusive, truncate, open, null) {}

    fun writable(
        path: String, create: Boolean, exclusive: Boolean, truncate: Boolean, open: (String) -> RemoteFile,
        createMode: Int?, openCreated: (File) -> Unit,
    ): File {
        val target = visible(path)
        if (!target.parentFile!!.isDirectory) throw OverlayError(ENOENT)
        val exists = target.exists()
        if (exists && exclusive && create) throw OverlayError(EEXIST)
        if (target.isDirectory) throw OverlayError(EISDIR)
        if (!exists && !create) throw OverlayError(ENOENT)
        if (index.entries[path]?.kind == Kind.FILE) {
            val current = requireLocal(path)
            if (truncate) RandomAccessFile(current, "rw").use { it.setLength(0) }
            return current
        }
        return staged {
            if (exists && !truncate) copy(path, target.length(), open) else Files.createFile(data.toPath())
            if (!exists && createMode != null) {
                openCreated(data)
                data.setMode(createMode)
            }
            put(path)
            local(path)
        }
    }

    fun requireLocal(path: String): File {
        if (index.entries[path]?.kind != Kind.FILE) throw OverlayError(ENOENT)
        val current = local(path)
        if (!current.isFile || !Files.isSameFile(current.toPath(), visible(path).toPath())) throw IOException("Stale overlay")
        return current
    }

    private fun <T> staged(block: () -> T): T {
        try {
            return block()
        } finally {
            if (!pending.exists()) {
                Files.deleteIfExists(data.toPath())
                Files.deleteIfExists(link.toPath())
            }
        }
    }

    fun mkdir(path: String, mode: Int? = null) {
        val target = visible(path)
        if (target.exists()) throw OverlayError(EEXIST)
        if (!target.parentFile!!.isDirectory) throw OverlayError(ENOENT)
        index.entries[path] = Entry(Kind.DIRECTORY, shadow(path))
        publish("mkdir", path, mode?.toString().orEmpty())
    }

    fun delete(path: String, directory: Boolean) {
        val target = visible(path)
        if (!target.exists()) throw OverlayError(ENOENT)
        if (target.isDirectory != directory) throw OverlayError(if (directory) ENOTDIR else EISDIR)
        if (directory) {
            if (target.list()?.isEmpty() != true) throw OverlayError(ENOTEMPTY)
            pruneEmptyParents(path)
        }
        index.remove(path)
        publish(if (directory) "rmdir" else "delete", path)
    }

    fun rename(from: String, to: String, noReplace: Boolean, open: (String) -> RemoteFile) {
        val source = visible(from)
        val destination = visible(to)
        if (!source.exists() || !destination.parentFile!!.isDirectory) throw OverlayError(ENOENT)
        if (noReplace && destination.exists()) throw OverlayError(EEXIST)
        if (from == to) return
        if (source.isDirectory || destination.isDirectory) throw OverlayError(EISDIR)
        if (index.entries[from]?.kind == Kind.FILE) {
            requireLocal(from)
            put(to, from)
        } else {
            staged {
                copy(from, source.length(), open)
                put(to, from, copied = true)
            }
        }
    }

    fun merge(remote: RemoteIndex, prefix: String = ""): RemoteIndex {
        val before = index.encode()
        val result = index.merge(remote, prefix, ::local)
        if (index.encode() != before) writeState(records, "")
        return result
    }
}
