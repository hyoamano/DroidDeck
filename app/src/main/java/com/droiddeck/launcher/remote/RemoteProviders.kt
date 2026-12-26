package com.droiddeck.launcher.remote

import com.droiddeck.launcher.remote.smb.SmbProvider
import org.json.JSONObject

internal val installedRemoteProviders = RemoteProviders(listOf(SmbProvider))

internal class RemoteProviders(providers: List<RemoteProvider>) {
    val protocols = providers.map { it.protocol }
    private val byId = providers.associateBy { it.protocol.id }

    init {
        require(byId.size == providers.size)
    }

    private fun provider(id: String) = requireNotNull(byId[id]) { "Unknown storage protocol" }

    fun encode(id: String, values: Map<String, String>): JSONObject {
        val protocol = provider(id).protocol
        require(protocol.complete(values))
        val details = JSONObject().put("protocol", id)
        for (field in protocol.fields) {
            val value = values[field.key].orEmpty()
            details.put(field.key, if (field.secret) value else value.trim())
        }
        return details
    }

    fun decode(details: JSONObject): RemoteConnection {
        val provider = provider(details.getString("protocol"))
        val values = provider.protocol.fields.associate { field ->
            field.key to requireNotNull(details.opt(field.key) as? String)
        }
        require(provider.protocol.complete(values))
        return provider.configure(values)
    }
}
