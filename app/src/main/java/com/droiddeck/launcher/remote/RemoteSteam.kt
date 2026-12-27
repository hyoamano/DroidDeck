package com.droiddeck.launcher.remote

import com.droiddeck.launcher.frontend.GameIdentifier
import com.droiddeck.launcher.frontend.SteamPics
import org.json.JSONObject
import java.io.IOException

internal data class RemoteSteam(val manual: Int? = null, val detected: Int? = null, val manifest: JSONObject? = null) {
    val appId get() = manual ?: detected
    val installed get() = manifest?.takeIf { appId == detected && it.optInt("appid") == appId }

    companion object {
        private val filename = Regex("appmanifest_([0-9]+)\\.acf", RegexOption.IGNORE_CASE)

        fun parse(text: String): Int? = text.trim().takeIf { it.all { digit -> digit in '0'..'9' } }
            ?.toIntOrNull()?.takeIf { it > 0 && it != GameIdentifier.SPACEWAR }

        fun gameRoot(path: String): String? {
            val parts = path.split('/')
            val common = parts.indices.firstOrNull { i ->
                parts[i].equals("common", true) && (i == 0 || parts[i - 1].equals("steamapps", true))
            } ?: return null
            if (common + 2 >= parts.size) return null
            return parts.take(common + 2).joinToString("/")
        }

        private fun state(text: String): Map<*, *>? = try {
            val root = SteamPics.KeyValues(text.removePrefix("\uFEFF"), strict = true).read()
            if (root.size == 1) root["appstate"] as? Map<*, *> else null
        } catch (_: IOException) {
            null
        }

        fun matchesInstall(text: String, appId: Int, dir: String): Boolean {
            val values = state(text) ?: return false
            return values["appid"] == appId.toString() && values["installdir"] == dir
        }

        private fun number(value: Any?, allowZero: Boolean = false): String? {
            val text = value as? String ?: return null
            if (text.length !in 1..20 || !text.all { it in '0'..'9' }) return null
            val parsed = text.toULongOrNull() ?: return null
            return text.takeIf { allowZero || parsed != 0uL }
        }

        private fun installedBuild(id: Int, state: Map<*, *>): JSONObject? {
            if (state["stateflags"] != "4") return null
            val build = number(state["buildid"]) ?: return null
            val depots = state["installeddepots"] as? Map<*, *> ?: return null
            if (depots.isEmpty()) return null
            val installed = JSONObject()
            for ((key, entry) in depots) {
                val fields = entry as? Map<*, *> ?: return null
                val data = JSONObject().put("manifest", number(fields["manifest"]) ?: return null)
                for (field in listOf("size", "dlcappid")) {
                    if (field in fields) data.put(field, number(fields[field], allowZero = true) ?: return null)
                }
                installed.put(number(key) ?: return null, data)
            }
            val result = JSONObject().put("appid", id.toString()).put("buildid", build).put("InstalledDepots", installed)
            number(state["sizeondisk"], allowZero = true)?.let { result.put("SizeOnDisk", it) }
            for (key in listOf("UserConfig", "MountedConfig")) {
                val config = state[key.lowercase()] as? Map<*, *> ?: continue
                val language = config["language"] as? String ?: continue
                if (language.matches(Regex("[a-zA-Z0-9_-]{1,32}"))) {
                    result.put(key, JSONObject().put("language", language))
                }
            }
            if ("shareddepots" in state) {
                val shared = JSONObject()
                for ((key, owner) in state["shareddepots"] as? Map<*, *> ?: return null) {
                    shared.put(number(key) ?: return null, number(owner) ?: return null)
                }
                result.put("SharedDepots", shared)
            }
            return result
        }

        fun detect(storage: RemoteStorage, root: String, index: RemoteIndex, exe: String, checkActive: () -> Unit): RemoteSteam {
            val folder = root.substringAfterLast('/')
            if (folder.isNotEmpty()) {
                val parent = root.substringBeforeLast('/', "")
                val library = if (parent.substringAfterLast('/').equals("common", true)) {
                    parent.substringBeforeLast('/', "")
                } else parent
                var found: RemoteSteam? = null
                val files = try {
                    storage.list(library)
                } catch (_: IOException) {
                    emptyList()
                }
                for (file in files) {
                    val match = filename.matchEntire(file.name) ?: continue
                    val id = parse(match.groupValues[1]) ?: continue
                    if (file.directory || file.size !in 1..524288L) continue
                    checkActive()
                    val text = storage.text(childPath(library, file.name), file.size) ?: continue
                    val values = state(text) ?: continue
                    val name = values["installdir"] as? String ?: continue
                    if (!name.equals(folder, true) || values["appid"] != id.toString()) continue
                    if (found != null) return RemoteSteam()
                    found = RemoteSteam(detected = id, manifest = installedBuild(id, values))
                }
                if (found != null) return found
            }
            val dirs = setOf("", exe.substringBeforeLast('/', ""))
            val id = dirs.mapNotNull { dir ->
                val relative = childPath(dir, "steam_appid.txt")
                val size = index.files[relative] ?: return@mapNotNull null
                if (size !in 1..64L) return@mapNotNull null
                val path = if (root.isEmpty()) relative else "$root/$relative"
                storage.text(path, size)?.removePrefix("\uFEFF")?.let(::parse)
            }.distinct().singleOrNull()
            return RemoteSteam(detected = id)
        }

        private fun RemoteStorage.text(path: String, expected: Long): String? = try {
            open(path).use { file ->
                if (file.size != expected) return null
                val bytes = ByteArray(expected.toInt())
                if (file.readAt(0, bytes.size, bytes) != bytes.size) return null
                bytes.decodeToString(throwOnInvalidSequence = true)
            }
        } catch (_: IOException) {
            null
        }
    }
}
