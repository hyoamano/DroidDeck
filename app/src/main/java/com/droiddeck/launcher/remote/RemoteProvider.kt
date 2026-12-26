package com.droiddeck.launcher.remote

import androidx.annotation.StringRes

internal data class RemoteField(
    val key: String,
    @StringRes val label: Int,
    val required: Boolean = false,
    val secret: Boolean = false,
)

internal class RemoteProtocol(val id: String, val name: String, val fields: List<RemoteField>) {
    init {
        require(id.isNotBlank())
        require(fields.all { it.key.isNotBlank() && it.key != "protocol" })
        require(fields.distinctBy { it.key }.size == fields.size)
    }

    fun complete(values: Map<String, String>) = fields.all { !it.required || !values[it.key].isNullOrBlank() }
}

internal interface RemoteProvider {
    val protocol: RemoteProtocol
    fun configure(values: Map<String, String>): RemoteConnection
}

internal interface RemoteConnection {
    val label: String
    fun connect(reads: RemoteReadContext = RemoteReadContext()): RemoteStorage
}
