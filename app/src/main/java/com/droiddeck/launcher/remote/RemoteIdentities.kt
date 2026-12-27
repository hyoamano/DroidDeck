package com.droiddeck.launcher.remote

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel

internal class RemoteIdentities(
    file: File, private val writable: Boolean = false, private var checkReads: Boolean = false,
) : Closeable {
    // Shared with nativeguest/hook/remote.c. Publish the proxy device last.
    private val table = RandomAccessFile(file, "rw").use { backing ->
        backing.setLength(BYTES)
        backing.channel.map(FileChannel.MapMode.READ_WRITE, 0, BYTES).order(ByteOrder.LITTLE_ENDIAN)
    }
    private val owners = arrayOfNulls<Any>(COUNT)

    init {
        table.putLong(0, 0L)
        table.putLong(8, 0L)
        for (slot in owners.indices) table.putLong(HEADER + slot * STRIDE, 0L)
    }

    private var issued = false
    private var closed = false

    @Synchronized
    override fun close() {
        closed = true
    }

    @Synchronized
    fun requireReadChecks() {
        if (closed || checkReads) return
        checkReads = true
        if (table.getLong(0) != 0L) setActive(true)
    }

    @Synchronized
    fun markWritable() {
        if (closed) return
        issued = true
        if (table.getLong(0) != 0L) setActive(true)
    }

    @Synchronized
    fun setActive(active: Boolean) {
        if (closed) return
        val flags = if (writable && issued) 7L else if (writable) 3L else 1L
        table.putLong(0, if (!active) 0L else if (checkReads) flags or CHECK_READS else flags)
    }

    @Synchronized
    fun register(device: Long, inode: Long, stableDevice: Long, stableInode: Long): Closeable {
        check(!closed)
        require(device != 0L)
        val key = inode.toInt() and (COUNT - 1)
        var slot = -1
        for (i in 0 until PROBES) {
            val index = (key + i) and (COUNT - 1)
            val pos = HEADER + index * STRIDE
            if (table.getLong(pos) == device && table.getLong(pos + 8) == inode) {
                slot = index
                break
            }
            if (owners[index] == null && slot < 0) slot = index
        }
        check(slot >= 0)
        val owner = Any()
        owners[slot] = owner
        val pos = HEADER + slot * STRIDE
        table.putLong(pos, 0L)
        table.putLong(pos + 8, inode)
        table.putLong(pos + 16, stableDevice)
        table.putLong(pos + 24, stableInode)
        table.putLong(pos, device)
        table.putLong(8, device)
        return Closeable {
            synchronized(this) {
                if (!closed && owners[slot] === owner) {
                    table.putLong(pos, 0L)
                    owners[slot] = null
                }
            }
        }
    }

    companion object {
        // Guests map the file once, even when the first game is imported later.
        fun prepareInactive(file: File) {
            RandomAccessFile(file, "rw").use {
                it.setLength(BYTES)
                it.writeLong(0L)
                it.writeLong(0L)
            }
        }

        private const val CHECK_READS = 8L
        private const val COUNT = 4096
        private const val STRIDE = 32
        private const val PROBES = 16
        private const val HEADER = 16
        private const val BYTES = HEADER + COUNT * STRIDE.toLong()
    }
}
