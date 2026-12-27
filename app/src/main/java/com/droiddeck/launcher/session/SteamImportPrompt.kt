package com.droiddeck.launcher.session

import android.util.Log
import org.json.JSONObject
import java.io.File

object SteamImportPrompt {
    data class Ask(val token: String, val games: List<String>)

    internal class Poller(
        private val root: File,
        private val gameRunning: () -> Boolean = { SteamGameProcess.running() },
    ) {
        private var checkedToken: String? = null
        private var nextProcessCheck = 0L
        private var suppressed = false

        fun poll(now: Long): Ask? {
            val ask = read(root)
            if (ask != null && (ask.token != checkedToken || now >= nextProcessCheck)) {
                suppressed = gameRunning()
                nextProcessCheck = now + 30_000L
            }
            checkedToken = ask?.token
            return if (suppressed) null else ask
        }
    }

    private data class Answer(val root: File, val token: String, val received: Boolean)

    @Volatile private var finishedGame: String? = null
    private var checked: Answer? = null

    private fun folder(root: File) = File(root, "root/.cache/droiddeck")

    fun launching() {
        finishedGame = null
    }

    fun finished(gameId: String) {
        finishedGame = gameId
    }

    fun gameRequested() = SessionState.gameLaunchPending || SessionState.gameId?.let { it != finishedGame } == true

    // A thawed watcher still has the original session's DD_DEBUG_DIR.
    @Synchronized
    fun begin(root: File, session: String) {
        checked = null
        runCatching {
            val dir = folder(root).apply { mkdirs() }
            val temp = File(dir, "steam-import.session.tmp")
            temp.writeText(session)
            check(temp.renameTo(File(dir, "steam-import.session")))
            File(dir, "steam-import.json").delete()
        }.onFailure { Log.w("SteamImport", "Could not reset the import prompt", it) }
    }

    private fun message(root: File, name: String) =
        runCatching { File(folder(root), name).takeIf { it.isFile }?.let { JSONObject(it.readText()) } }.getOrNull()

    @Synchronized
    fun read(root: File): Ask? {
        if (gameRequested()) return null
        val json = message(root, "steam-import.json") ?: return null
        if (json.optString("session") != SessionState.sessionId.orEmpty()) return null
        val token = json.optString("token").takeIf { it.isNotEmpty() } ?: return null
        val answer = checked?.takeIf { it.root == root && it.token == token }
            ?: Answer(root, token, message(root, "steam-import.answer")?.optString("token") == token).also { checked = it }
        if (answer.received) return null
        val list = json.optJSONArray("games")
        val games = if (list == null) emptyList() else (0 until list.length()).mapNotNull { list.optString(it).takeIf(String::isNotBlank) }
        return Ask(token, games)
    }

    @Synchronized
    fun answer(root: File, token: String, now: Boolean): Boolean = runCatching {
        val dir = folder(root).apply { mkdirs() }
        val temp = File(dir, "steam-import.answer.tmp")
        temp.writeText(JSONObject().put("token", token).put("choice", if (now) "now" else "later").toString())
        temp.renameTo(File(dir, "steam-import.answer")).also { if (it) checked = Answer(root, token, true) }
    }.getOrDefault(false)
}
