package com.droiddeck.launcher.session

import org.json.JSONObject
import java.io.File

object SteamImportPrompt {
    data class Ask(val token: String, val games: List<String>)

    private fun folder(root: File) = File(root, "root/.cache/droiddeck")

    fun gameRequested() = SessionState.gameLaunchPending || SessionState.gameId != null

    private fun message(root: File, name: String) =
        runCatching { JSONObject(File(folder(root), name).readText()) }.getOrNull()

    fun read(root: File): Ask? {
        if (gameRequested()) return null
        val json = message(root, "steam-import.json") ?: return null
        if (json.optString("session") != SessionState.sessionId.orEmpty()) return null
        val token = json.optString("token").takeIf { it.isNotEmpty() } ?: return null
        if (message(root, "steam-import.answer")?.optString("token") == token) return null
        val list = json.optJSONArray("games")
        val games = if (list == null) emptyList() else (0 until list.length()).mapNotNull { list.optString(it).takeIf(String::isNotBlank) }
        return Ask(token, games)
    }

    fun answer(root: File, token: String, now: Boolean): Boolean = runCatching {
        val dir = folder(root).apply { mkdirs() }
        val temp = File(dir, "steam-import.answer.tmp")
        temp.writeText(JSONObject().put("token", token).put("choice", if (now) "now" else "later").toString())
        temp.renameTo(File(dir, "steam-import.answer"))
    }.getOrDefault(false)
}
