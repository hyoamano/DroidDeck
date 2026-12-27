package com.droiddeck.launcher.remote

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Locale

internal class RemoteIndex(val files: Map<String, Long>, private val links: Map<String, File> = emptyMap()) {
    fun requireExecutable(exe: String) {
        if ((files[exe] ?: -1L) < 0) throw IOException("Executable unavailable")
    }

    fun matches(folder: File): Boolean {
        if (!folder.isDirectory || Files.isSymbolicLink(folder.toPath())) return false
        var count = 0
        for (file in folder.walkTopDown().drop(1)) {
            if (Files.isSymbolicLink(file.toPath())) return false
            val path = file.relativeTo(folder).invariantSeparatorsPath
            val size = files[path] ?: return false
            val local = links[path]
            if (size < 0 && !file.isDirectory || size >= 0 && (!file.isFile || file.length() != size)) return false
            if (local != null) {
                if (size < 0) {
                    if (Files.getPosixFilePermissions(local.toPath()) != Files.getPosixFilePermissions(file.toPath())) return false
                } else if (!Files.isSameFile(local.toPath(), file.toPath())) return false
            }
            count++
        }
        return count == files.size
    }

    fun stage(parent: File, checkActive: () -> Unit): File {
        val staging = Files.createTempDirectory(parent.toPath(), ".import-").toFile()
        try {
            for ((path, size) in files) {
                checkActive()
                val target = File(staging, path)
                val local = links[path]
                if (size < 0) {
                    check(target.mkdir())
                    if (local != null) Files.setPosixFilePermissions(target.toPath(), Files.getPosixFilePermissions(local.toPath()))
                } else if (local != null) {
                    Files.createLink(target.toPath(), local.toPath())
                } else {
                    check(target.createNewFile())
                    RandomAccessFile(target, "rw").use { it.setLength(size) }
                    check(target.setReadOnly())
                }
            }
            return staging
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw e
        }
    }
}

internal object RemoteTree {
    const val MOUNT = "mnt/ddremote"

    fun scan(storage: RemoteStorage, root: String, exe: String, checkActive: () -> Unit): RemoteIndex {
        require(checkedPath(exe).endsWith(".exe", ignoreCase = true))
        return scan(storage, root, checkActive).also { it.requireExecutable(exe) }
    }

    fun scan(storage: RemoteStorage, root: String, checkActive: () -> Unit): RemoteIndex {
        checkedPath(root, allowRoot = true)
        val files = linkedMapOf<String, Long>()
        fun visit(remote: String, relative: String, depth: Int) {
            checkActive()
            if (depth > 64) throw IOException("Remote tree too deep")
            val names = HashSet<String>()
            for (entry in storage.list(remote)) {
                checkActive()
                if (files.size >= 200_000 || !names.add(entry.name.lowercase(Locale.ROOT))) {
                    throw IOException("Ambiguous or oversized remote tree")
                }
                val path = childPath(relative, entry.name)
                files[path] = if (entry.directory) -1L else entry.size
                if (entry.directory) visit(childPath(remote, entry.name), path, depth + 1)
            }
        }
        visit(root, "", 0)
        return RemoteIndex(files)
    }

    fun create(
        storage: RemoteStorage, root: String, exe: String, destination: File,
        onScanned: (RemoteIndex) -> Unit = {}, checkActive: () -> Unit = {},
    ): File {
        val parent = requireNotNull(destination.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        check(!destination.exists() && !Files.isSymbolicLink(destination.toPath()))
        val index = scan(storage, root, exe, checkActive)
        onScanned(index)
        val staging = index.stage(parent, checkActive)
        try {
            checkActive()
            Files.move(staging.toPath(), destination.toPath())
            return File(destination, exe)
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }
}
