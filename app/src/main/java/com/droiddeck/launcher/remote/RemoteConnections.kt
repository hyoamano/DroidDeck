package com.droiddeck.launcher.remote

import android.content.SharedPreferences
import com.droiddeck.launcher.stores.CredentialCipher
import org.json.JSONObject
import java.util.UUID

internal data class RemoteLibrary(val id: String, val label: String)

internal class RemoteConnections(
    private val prefs: SharedPreferences,
    private val providers: RemoteProviders = installedRemoteProviders,
    private val keys: CredentialCipher.KeyProvider = CredentialCipher.Keystore,
) {
    val protocols get() = providers.protocols

    fun libraries() = prefs.all.keys.filter { it.startsWith("label.") }.map {
        RemoteLibrary(it.removePrefix("label."), prefs.getString(it, null).orEmpty())
    }.sortedBy { it.label }

    fun add(protocol: String, values: Map<String, String>): RemoteLibrary {
        val details = providers.encode(protocol, values)
        val config = providers.decode(details)
        config.connect().use { it.list("") }
        val library = RemoteLibrary(UUID.randomUUID().toString(), config.label)
        val sealed = CredentialCipher.seal(details.toString(), keys)
        check(prefs.edit().putString("label.${library.id}", library.label)
            .putString("connection.${library.id}", sealed.toString()).commit())
        return library
    }

    fun connect(id: String, reads: RemoteReadContext): RemoteStorage {
        val sealed = JSONObject(requireNotNull(prefs.getString("connection.$id", null)))
        val details = JSONObject(CredentialCipher.open(sealed, keys))
        return providers.decode(details).connect(reads)
    }

    fun contains(id: String) = prefs.contains("connection.$id")

    fun remove(id: String) = prefs.edit().remove("label.$id").remove("connection.$id").commit()
}
