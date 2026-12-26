package com.droiddeck.launcher.remote

import android.content.Context
import com.droiddeck.launcher.remote.smb.SmbProvider
import com.droiddeck.launcher.stores.CredentialCipher
import javax.crypto.KeyGenerator
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RemoteProviderTest {
    private val alternate = object : RemoteProvider {
        override val protocol = RemoteProtocol("test", "Test", listOf(
            RemoteField("path", 0, required = true), RemoteField("token", 0, secret = true),
        ))
        override fun configure(values: Map<String, String>) = object : RemoteConnection {
            override val label = values.getValue("path")
            override fun connect(reads: RemoteReadContext) = object : RemoteStorage {
                override fun list(path: String) = listOf(RemoteEntry(label, true, 0))
                override fun open(path: String): RemoteFile = error("Unexpected file access")
                override fun close() = reads.close()
            }
        }
    }
    private val providers = RemoteProviders(listOf(SmbProvider, alternate))

    @Test fun existingConnectionDetailsRemainReadable() {
        val old = JSONObject("""{"protocol":"smb","host":"server","share":"games","user":"","password":" x "}""")
        assertEquals("server/games", providers.decode(old).label)
        val fields = providers.protocols.first().fields
        assertEquals(listOf("password"), fields.filter { it.secret }.map { it.key })
        val values = mapOf("host" to " server ", "share" to "games", "password" to " x ")
        val saved = providers.encode("smb", values)
        assertEquals(old.length(), saved.length())
        for (key in old.keys()) assertEquals(old.getString(key), saved.getString(key))
    }

    @Test fun fieldsAndValidationFollowTheSelectedProtocol() {
        val values = mapOf("path" to "library", "password" to "unrelated", "protocol" to "smb")
        val details = providers.encode("test", values)
        assertFalse(details.has("password"))
        assertEquals("library", providers.decode(details).label)
        assertFalse(alternate.protocol.complete(mapOf("path" to "  ")))
        assertThrows(IllegalArgumentException::class.java) { providers.encode("smb", values) }
        assertThrows(IllegalArgumentException::class.java) { providers.decode(details.put("protocol", "unknown")) }
        assertThrows(IllegalArgumentException::class.java) { RemoteProviders(listOf(alternate, alternate)) }
    }

    @Test fun savedConnectionUsesOnlyTheEncryptedEnvelopeAndPublicLabel() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("test-remote", Context.MODE_PRIVATE)
        val key = KeyGenerator.getInstance("AES").generateKey()
        val keys = CredentialCipher.KeyProvider { key }
        val saved = RemoteConnections(prefs, providers, keys)
        val library = saved.add("test", mapOf("path" to "games", "token" to " secret "))
        assertEquals(setOf("label.${library.id}", "connection.${library.id}"), prefs.all.keys)
        assertEquals("games", library.label)
        val envelope = JSONObject(prefs.getString("connection.${library.id}", null)!!)
        assertTrue(CredentialCipher.isEnvelope(envelope))
        assertFalse(envelope.toString().contains("secret"))
        assertEquals(" secret ", JSONObject(CredentialCipher.open(envelope, keys)).getString("token"))
        val restored = RemoteConnections(prefs, providers, keys)
        assertEquals(listOf(library), restored.libraries())
        restored.connect(library.id, RemoteReadContext()).use {
            assertEquals("games", it.list("").single().name)
        }
        assertTrue(restored.remove(library.id))
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun invalidShareIsRejectedBeforeOpeningAConnection() {
        val details = providers.encode("smb", mapOf("host" to "server", "share" to "../data"))
        assertThrows(IllegalArgumentException::class.java) { providers.decode(details) }
    }
}
