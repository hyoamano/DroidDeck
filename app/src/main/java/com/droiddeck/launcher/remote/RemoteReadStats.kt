package com.droiddeck.launcher.remote

internal class RemoteReadStats {
    private val sizes = LongArray(6)
    private val times = LongArray(6)
    private var calls = 0L
    private var bytes = 0L
    private var nanos = 0L
    private var networkCalls = 0L
    private var networkBytes = 0L
    private var maxRead = 0
    private var readyHits = 0L
    private var readyBytes = 0L

    @Synchronized
    fun windowHit(count: Int) {
        readyHits++
        readyBytes += count
    }

    @Synchronized
    fun network(count: Int) {
        networkCalls++
        if (count > 0) {
            networkBytes += count
            maxRead = maxOf(maxRead, count)
        }
    }

    @Synchronized
    fun proxy(requested: Int, returned: Int, elapsed: Long) {
        calls++
        bytes += returned
        nanos += elapsed
        sizes[when {
            requested <= 4096 -> 0
            requested <= 16384 -> 1
            requested <= 32768 -> 2
            requested <= 65536 -> 3
            requested <= 131072 -> 4
            else -> 5
        }]++
        times[when {
            elapsed < 100_000 -> 0
            elapsed < 1_000_000 -> 1
            elapsed < 5_000_000 -> 2
            elapsed < 10_000_000 -> 3
            elapsed < 25_000_000 -> 4
            else -> 5
        }]++
    }

    @Synchronized
    override fun toString() = "proxy=$calls bytes=$bytes us=${nanos / 1000} sizeKiB[4,16,32,64,128,+]=${sizes.contentToString()} " +
        "ms[0.1,1,5,10,25,+]=${times.contentToString()} reads=$networkCalls netBytes=$networkBytes maxRead=$maxRead " +
        "windowHits=$readyHits windowBytes=$readyBytes"
}
