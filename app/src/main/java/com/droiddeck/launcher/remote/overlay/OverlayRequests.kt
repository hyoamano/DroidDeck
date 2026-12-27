package com.droiddeck.launcher.remote.overlay

import android.net.LocalSocket
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.droiddeck.launcher.remote.RemoteFile
import com.droiddeck.launcher.remote.RemoteLibraries
import com.droiddeck.launcher.remote.checkedPath
import java.io.DataInputStream
import java.io.FileDescriptor
import java.io.IOException

internal class OverlayRequests(
    private val libraries: RemoteLibraries,
    private val open: (String, String) -> RemoteFile,
) {
    private fun path(input: DataInputStream): String {
        val size = input.readUnsignedShort()
        require(size in 1..4095)
        return checkedPath(ByteArray(size).also(input::readFully).decodeToString(throwOnInvalidSequence = true))
    }

    fun serveLocalRead(client: LocalSocket, request: String) {
        val fd = libraries.modify(request) { path, _, _ ->
            Os.open(requireLocal(path).path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 0)
        }
        try {
            client.setFileDescriptorsForSend(arrayOf(fd))
            client.outputStream.write(1)
        } finally {
            Os.close(fd)
        }
    }

    fun serve(client: LocalSocket, input: DataInputStream, issued: () -> Unit) {
        var descriptor: FileDescriptor? = null
        val status = try {
            val operation = input.readUnsignedByte().toChar()
            val header = input.readUnsignedByte()
            val flags = header and 0x7f
            val request = path(input)
            val destination = if (operation == 'R') path(input) else null
            val permissions = if (header and 0x80 != 0) {
                require(operation == 'M' || operation == 'W' && flags and 4 != 0)
                input.readUnsignedShort().also { require(it <= 0x1ff) }
            } else null
            val sync = if (flags and 64 != 0) {
                require(operation == 'W')
                when (input.readUnsignedByte()) {
                    1 -> OsConstants.O_DSYNC
                    2 -> OsConstants.O_SYNC
                    else -> throw OverlayError(OverlayError.EINVAL)
                }
            } else 0
            libraries.modify(request) { name, library, root ->
                val source = { relative: String -> open(library, if (root.isEmpty()) relative else "$root/$relative") }
                when (operation) {
                    'W' -> {
                        require(flags and 3 != 3)
                        val mode = (flags and 3) or sync or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW or
                            (if (flags and 32 != 0) OsConstants.O_APPEND else 0)
                        val file = writable(name, flags and 4 != 0, flags and 8 != 0, flags and 16 != 0, source, permissions) {
                            descriptor = Os.open(it.path, mode, 0)
                        }
                        if (descriptor == null) descriptor = Os.open(file.path, mode, 0)
                        issued()
                    }
                    'M' -> mkdir(name, permissions)
                    'D' -> delete(name, flags == 1)
                    'R' -> {
                        val prefix = request.dropLast(name.length)
                        if (destination == null || !destination.startsWith(prefix)) throw OverlayError(OverlayError.EXDEV)
                        rename(name, destination.removePrefix(prefix), flags == 1, source)
                    }
                    else -> throw OverlayError(OverlayError.EINVAL)
                }
            }
            0
        } catch (error: OverlayError) {
            error.errno
        } catch (error: ErrnoException) {
            error.errno
        } catch (error: IOException) {
            (error.cause as? ErrnoException)?.errno ?: if (error.message?.contains("No space") == true) {
                OsConstants.ENOSPC
            } else OsConstants.EIO
        } catch (_: IllegalArgumentException) {
            OsConstants.EINVAL
        } catch (_: Exception) {
            OsConstants.EIO
        }
        try {
            if (status == 0) descriptor?.let { client.setFileDescriptorsForSend(arrayOf(it)) }
            client.outputStream.write(status)
        } finally {
            descriptor?.let(Os::close)
        }
    }
}
