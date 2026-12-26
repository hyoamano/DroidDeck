package com.droiddeck.launcher.remote.overlay

import java.io.IOException

internal data class OverlayPolicy(
    val maxCopyBytes: Long = 16L * 1024 * 1024,
    val maxStorageBytes: Long = 256L * 1024 * 1024,
) {
    init {
        require(maxCopyBytes >= 0 && maxStorageBytes >= 0)
    }
}

internal class OverlayError(val errno: Int) : IOException("Overlay operation failed ($errno)") {
    companion object {
        const val ENOENT = 2
        const val EEXIST = 17
        const val EXDEV = 18
        const val ENOTDIR = 20
        const val EISDIR = 21
        const val EINVAL = 22
        const val EFBIG = 27
        const val ENOSPC = 28
        const val ENOTEMPTY = 39
    }
}
