package com.droiddeck.launcher.remote.overlay

import com.droiddeck.launcher.remote.RemoteIndex
import com.droiddeck.launcher.remote.checkedPath
import java.io.File
import java.io.IOException
import java.nio.file.Files

internal class OverlayIndex {
    enum class Kind { FILE, DIRECTORY, DELETED }
    data class Entry(val kind: Kind, val shadows: Boolean)

    val entries = linkedMapOf<String, Entry>()

    fun load(lines: List<String>) {
        entries.clear()
        for (line in lines) {
            val fields = line.split('\t', limit = 3)
            entries[checkedPath(fields[2])] = Entry(Kind.valueOf(fields[0]), fields[1].toBooleanStrict())
        }
    }

    fun encode() = buildString {
        for ((path, entry) in entries) appendLine("${entry.kind}\t${entry.shadows}\t$path")
    }

    fun remove(path: String) {
        if (entries[path]?.shadows != false) entries[path] = Entry(Kind.DELETED, true)
        else entries.remove(path)
    }

    fun merge(remote: RemoteIndex, prefix: String, local: (String) -> File): RemoteIndex {
        if (entries.isEmpty()) return remote
        val merged = LinkedHashMap<String, Long>()
        val links = mutableMapOf<String, File>()
        for ((path, size) in remote.files) {
            if ('/' in path && merged[path.substringBeforeLast('/')] != -1L) continue
            val entry = entries[prefix + path]
            if (entry == null || entry.kind == Kind.DIRECTORY && size < 0) merged[path] = size
        }
        for ((name, entry) in entries.toMap()) {
            if (!name.startsWith(prefix)) continue
            val path = name.removePrefix(prefix)
            if (entry.kind == Kind.DELETED) continue
            if (path in remote.files && !entry.shadows) entries[name] = entry.copy(shadows = true)
            val parts = path.split('/')
            var parent = ""
            for (part in parts.dropLast(1)) {
                parent = if (parent.isEmpty()) part else "$parent/$part"
                merged[parent] = -1L
            }
            val file = local(name)
            val directory = entry.kind == Kind.DIRECTORY
            if (Files.isSymbolicLink(file.toPath()) || (if (directory) !file.isDirectory else !file.isFile)) {
                throw IOException("Missing overlay entry")
            }
            links[path] = file
            merged[path] = if (directory) -1L else file.length()
        }
        return RemoteIndex(merged, links)
    }
}
