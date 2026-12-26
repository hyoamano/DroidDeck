package com.droiddeck.launcher.session

internal object RemoteCacheSetting {
    const val DEFAULT_MIB = 32
    val choicesMiB = listOf(0, 16, DEFAULT_MIB, 64, 128)
}
