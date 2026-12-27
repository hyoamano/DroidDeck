package com.droiddeck.launcher.frontend

import android.content.ContextWrapper
import com.droiddeck.launcher.frontend.AddedGameArt.Slot
import com.droiddeck.launcher.remote.RemoteLibraries
import com.droiddeck.launcher.remote.RemoteTree
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.SessionPrefs
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RemoteGamesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val steam get() = SessionPrefs.activeSteamRoot(app)

    private fun game(): AddedGames.Game {
        val folder = File(LinuxRuntime.rootDir(app), "${RemoteTree.MOUNT}/uuid/Game").apply { mkdirs() }
        val exe = File(folder, "Game.exe").apply { createNewFile() }
        RemoteLibraries(app).prefs.edit().putString("game.uuid",
            """{"library":"test","root":"Game","name":"Game","exe":"Game.exe","detected":42}""").commit()
        AddedExes.put(app, AddedExes.Entry(folder.path, exe.path))
        return requireNotNull(AddedGames.single(app, folder.path))
    }

    private fun cover(id: Int) = File(steam, "appcache/librarycache/$id/library_600x900.jpg").apply {
        parentFile!!.mkdirs()
        writeText("Steam $id")
    }

    @Test fun remotePlaceholdersDoNotHideSteamOrLocalArt() {
        val game = game()
        val placeholder = File(game.folder, "cover.jpg")
        RandomAccessFile(placeholder, "rw").use { it.setLength(1024) }
        File(game.folder, "icon.png").createNewFile()
        assertTrue(AddedGameArt.missing(app, game).containsAll(listOf(Slot.COVER, Slot.ICON)))
        assertTrue(AddedGameArt.folderImages(app, game.folder).isEmpty())
        val cached = cover(42)
        assertEquals(cached, AddedGameArt.resolve(app, game).portrait)
        assertEquals(AddedGameArt.STEAM, AddedGameArt.describe(app, game).single { it.slot == Slot.COVER }.source)
        val overlay = File(app.filesDir, "remote-overlays/uuid/files/poster.png").apply {
            parentFile!!.mkdirs()
            writeText("local")
        }
        val visible = File(game.folder, "poster.png")
        Files.createLink(visible.toPath(), overlay.toPath())
        assertEquals(visible, AddedGameArt.resolve(app, game).portrait)
        assertEquals(listOf(visible), AddedGameArt.folderImages(app, game.folder))
    }

    @Test fun editingAnAppIdDropsOldAutomaticArtBeforeRepublishing() {
        val game = game()
        val cache = AddedGameArt.cacheDir(app, game).apply { mkdirs() }
        File(cache, "steam-appid").writeText("42")
        File(cache, "p.jpg").writeText("old")
        val chosen = File(cache, "chosen-logo.png").apply { writeText("chosen") }
        val newCover = cover(43)
        RemoteGames(app).update(game.folder, "43") {}
        val art = AddedGameArt.resolve(app, game)
        assertEquals(newCover, art.portrait)
        assertEquals(chosen, art.logo)
        assertFalse(File(cache, "p.jpg").exists())
        val detected = cover(42)
        RemoteGames(app).update(game.folder, "") {}
        assertEquals(detected, AddedGameArt.resolve(app, game).portrait)
        assertEquals(chosen, AddedGameArt.resolve(app, game).logo)
    }

    @Test fun automaticCacheAndBothProvidersUseOneMatchAcrossAnEdit() {
        val game = game()
        val cache = File(AddedGameArt.cacheDir(app, game), "remote-42")
        val context = object : ContextWrapper(app) {
            var edited = false
            override fun getApplicationContext(): android.content.Context {
                if (!edited && cache.isDirectory) {
                    edited = true
                    RemoteLibraries(app).setAppId(game.folder, "43")
                }
                return app
            }
        }
        val calls = mutableListOf<String>()
        val sources = AddedGameArt.Sources(
            storeLogo = { false },
            steamSearch = { error("Unexpected search") },
            steam = { id, dir, _ -> calls += "steam-$id-${dir.name}"; false },
            sgdbGame = { _, id, _ -> id },
            sgdb = { _, id, dir, _ -> calls += "sgdb-$id-${dir.name}"; false },
        )
        AddedGameArt.fetchMissing(context, listOf(game), "key", sources)
        assertTrue(context.edited)
        assertEquals(listOf("steam-42-remote-42", "sgdb-42-remote-42"), calls)
    }

    @Test fun aDownloadStartedBeforeAnAppIdEditCannotReplaceTheNewCover() {
        val game = game()
        val newCover = cover(43)
        val sources = AddedGameArt.Sources(
            storeLogo = { false },
            steamSearch = { error("Unexpected search") },
            steam = { id, cache, _ ->
                assertEquals("42", id)
                RemoteGames(app).update(game.folder, "43") {}
                File(cache, "p.jpg").writeText("late")
                true
            },
            sgdbGame = { _, _, _ -> null },
            sgdb = { _, _, _, _ -> false },
        )
        AddedGameArt.fetchMissing(app, listOf(game), "", sources)
        assertEquals(newCover, AddedGameArt.resolve(app, game).portrait)
    }

    @Test fun aRemovedCatalogRecordCannotBeLaunchedThroughAnOldExeEntry() {
        val game = game()
        RemoteLibraries(app).prefs.edit().remove("game.uuid").commit()
        assertNull(AddedGames.single(app, game.folder.path))
        assertTrue(AddedGames.scan(app).none { it.folder == game.folder })
    }

    @Test fun aSavedRouteMustStillTargetThisRemoteCopy() {
        val game = game()
        val config = File(steam, "userdata/123/config").apply { mkdirs() }
        File(config, ".droiddeck-routes.json").writeText("""{"${game.appId}":42}""")
        val link = File(steam, "steamapps/common/DroidDeck-42")
        link.parentFile!!.mkdirs()
        val manifest = File(steam, "steamapps/appmanifest_42.acf")
        manifest.writeText(""""AppState" { "appid" "42" "installdir" "DroidDeck-42" }""")
        fun route() = AddedGames.single(app, game.folder.path)!!.steamAppId
        Files.createSymbolicLink(link.toPath(), File("/mnt/ddremote/other/Game").toPath())
        assertNull(route())
        Files.delete(link.toPath())
        Files.createSymbolicLink(link.toPath(), File(game.guestDir).toPath())
        assertEquals(42, route())
        manifest.writeText(""""AppState" { "appid" "42" "installdir" "Local" }""")
        assertNull(route())
        manifest.writeText(""""AppState" { "appid" "7" "installdir" "DroidDeck-42" "UserConfig" { "appid" "42" } }""")
        assertNull(route())
        manifest.writeText("\uFEFF\"AppState\"\r\n{\r\n\t\"AppID\"\t\t\"42\"\r\n\t\"installdir\"\t\t\"DroidDeck-42\"\r\n}\r\n")
        assertEquals(42, route())
        val storage = File(app.filesDir, "Other").apply { mkdirs() }
        SessionPrefs.setSteamLibraries(app, """[{"id":"1","path":"${storage.path}"}]""")
        val library = Library.steamLibraries(app).single { it.second == "Other" }.first
        val other = File(library, "steamapps/appmanifest_42.acf")
        other.parentFile!!.mkdirs()
        other.writeText(""""AppState" { "appid" "42" "installdir" "Local" }""")
        assertNull(route())
        assertNull(AddedGames.scan(app).single { it.folder == game.folder }.steamAppId)
        Files.delete(other.toPath())
        Files.createLink(other.toPath(), manifest.toPath())
        assertEquals(42, route())
    }
}
