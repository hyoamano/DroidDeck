package com.droiddeck.launcher.remote

import java.io.Closeable
import java.io.IOException

internal data class RemoteEntry(val name: String, val directory: Boolean, val size: Long) {
    init {
        require(validSegment(name) && size >= 0)
    }
}

internal interface RemoteStorage : Closeable {
    fun list(path: String): List<RemoteEntry>
    fun open(path: String): RemoteFile
    fun open(path: String, expectedSize: Long): RemoteFile = open(path)
    fun abort() = close()
}

internal interface RemoteFile : Closeable {
    val size: Long
    val version: String? get() = null
    fun readAt(offset: Long, length: Int, buffer: ByteArray): Int
}

internal fun validSegment(name: String) =
    name.isNotEmpty() && name != "." && name != ".." && name.toByteArray().size <= 255 &&
        name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }

internal fun checkedPath(path: String, allowRoot: Boolean = false): String {
    require((allowRoot && path.isEmpty()) || path.split('/').all(::validSegment))
    return path
}

internal fun childPath(parent: String, name: String): String {
    require(validSegment(name))
    return if (parent.isEmpty()) name else "${checkedPath(parent)}/$name"
}

internal fun readRange(
    size: Long, offset: Long, length: Int, buffer: ByteArray, limit: Int,
    read: (Long, Int, Int) -> Int,
): Int {
    require(size >= 0 && offset >= 0 && length in 0..buffer.size && limit > 0)
    if (offset >= size) return 0
    val wanted = minOf(size - offset, length.toLong()).toInt()
    var filled = 0
    while (filled < wanted) {
        val chunk = minOf(limit, wanted - filled)
        val count = read(offset + filled, filled, chunk)
        if (count !in 1..chunk) throw IOException("Incomplete remote read")
        filled += count
    }
    return filled
}
