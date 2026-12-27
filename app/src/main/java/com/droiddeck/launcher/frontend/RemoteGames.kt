package com.droiddeck.launcher.frontend

import android.content.Context
import com.droiddeck.launcher.remote.RemoteLibraries
import com.droiddeck.launcher.remote.RemoteSteam
import java.io.File

internal class RemoteGames(context: Context) {
    private val app = context.applicationContext
    private val catalog = RemoteLibraries(app)

    data class Build(val appId: String, val buildId: String)
    data class Info(val manual: Int?, val detected: Int?, val installed: Build?)

    companion object {
        fun folder(context: Context, game: Library.SteamGame) =
            game.gameFiles?.takeIf { game.library == Library.ADDED && AddedGames.remoteFolder(context, it) }

        fun validAppId(text: String) = text.isBlank() || RemoteSteam.parse(text) != null
    }

    fun info(folder: File): Info? = catalog.steam(folder)?.let { steam ->
        val build = steam.installed?.let { Build(it.getString("appid"), it.getString("buildid")) }
        Info(steam.manual, steam.detected, build)
    }

    private fun publish(folder: File, manual: String?, checkActive: () -> Unit): Pair<List<AddedGames.Game>, Boolean> {
        val before = catalog.steam(folder)?.appId
        if (manual == null) catalog.refresh(folder, checkActive) else catalog.setAppId(folder, manual)
        val changed = before != catalog.steam(folder)?.appId
        if (changed) AddedGames.single(app, folder.path)?.let { AddedGameArt.forgetOtherAppsArt(app, it) }
        return AddedGamesPublisher.republish(app) to changed
    }

    fun update(folder: File, manual: String?, checkActive: () -> Unit): Info? {
        publish(folder, manual, checkActive)
        return info(folder)
    }

    fun prepare(game: Library.SteamGame, folder: File, onAppIdChanged: () -> Unit): Library.SteamGame {
        val (games, changed) = publish(folder, null) {}
        val entry = games.single { it.folder == folder }
        if (changed) onAppIdChanged()
        return if (!changed && entry.gameId == game.gameId) game else Library.addedGame(app, entry)
    }
}
