package com.droiddeck.launcher.remote

import com.droiddeck.launcher.frontend.AddedExes
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.frontend.AddedGamesPublisher
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.NoSteamLaunch
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.StoreGameSidecar
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RemoteRegistrationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val mount get() = File(LinuxRuntime.rootDir(app), RemoteTree.MOUNT)

    private class Storage(val root: String) : RemoteStorage {
        val content = mutableMapOf<String, String>()
        val sizes = mutableMapOf("Game.exe" to 10L, "assets.pak" to 12345678901L)
        val reads = mutableListOf<String>()

        override fun list(path: String): List<RemoteEntry> {
            val entries = content.filterKeys { it.substringBeforeLast('/', "") == path }.map { (name, value) ->
                RemoteEntry(name.substringAfterLast('/'), false, value.toByteArray().size.toLong())
            }
            if (path == root && content.keys.any { it.startsWith("$root/Bin/") }) {
                return entries + RemoteEntry("Bin", true, 0)
            }
            return if (path == root) entries + sizes.map { RemoteEntry(it.key, false, it.value) } else entries
        }

        override fun open(path: String): RemoteFile {
            reads += path
            val bytes = content.getValue(path).toByteArray()
            return object : RemoteFile {
                override val size = bytes.size.toLong()
                override fun readAt(offset: Long, length: Int, buffer: ByteArray): Int {
                    bytes.copyInto(buffer, 0, offset.toInt(), offset.toInt() + length)
                    return length
                }
                override fun close() {}
            }
        }
        override fun close() {}
    }

    @Test fun acfMustMatchBothFolderAndIdAndTakesPrecedenceOverText() {
        for ((root, parent) in listOf("steamapps/common/Game" to "steamapps/", "common/Game" to "", "Game" to "")) {
            val storage = Storage(root)
            storage.content["$root/steam_appid.txt"] = "\uFEFF2050650\n"
            val index = RemoteTree.scan(storage, root, "Game.exe") {}
            fun detected() = RemoteSteam.detect(storage, root, index, "Game.exe") {}.detected
            fun manifest(id: Int, name: String) = """"AppState" { "appid" "$id" "installdir" "$name" }"""
            storage.content["${parent}appmanifest_42.acf"] = manifest(42, "Other")
            storage.content["${parent}appmanifest_43.acf"] = manifest(44, "Game")
            assertEquals(2050650, detected())
            storage.content["${parent}appmanifest_42.acf"] = manifest(42, "game")
            assertEquals(42, detected())
            storage.content["${parent}appmanifest_43.acf"] = manifest(43, "Game")
            assertNull(detected())
            assertFalse(storage.reads.any { it.endsWith(".exe") || it.endsWith(".pak") })
        }
    }

    @Test fun nestedExeUsesSteamGameRootAndPublishesOnlyMatchingInstalledBuild() {
        val catalog = RemoteLibraries(app)
        val library = RemoteLibrary("test", "nas/deck")
        catalog.prefs.edit().putString("connection.test", "unused").commit()
        val root = "PC/SteamApps/Common/Game"
        val storage = Storage(root)
        storage.content["$root/Bin/Play.exe"] = "test"
        storage.content["$root/steam_appid.txt"] = "42"
        val acf = "PC/SteamApps/appmanifest_42.acf"
        val installed = """
            "AppState" {
                "appid" "42" "installdir" "Game" "StateFlags" "4" "buildid" "123"
                "LastOwner" "999" "LauncherPath" "private"
                "InstalledDepots" { "43" { "manifest" "18446744073709551614" "size" "618" "dlcappid" "44" } }
                "SharedDepots" { "45" "46" }
            }
        """.trimIndent()
        storage.content[acf] = "﻿$installed"
        val previous = AddedGamesPublisher.now
        AddedGamesPublisher.now = true
        try {
            val folder = catalog.importFrom(library, "$root/Bin", "$root/Bin/Play.exe", {}) { storage }
            assertEquals("Game", folder.name)
            val game = AddedGames.single(app, folder.path)!!
            fun listing() = org.json.JSONArray(AddedGames.writeListing(app, listOf(game), emptyList()).readText()).getJSONObject(0)
            assertEquals(42, listing().getInt("remoteSteamId"))
            val build = listing().getJSONObject("remoteManifest")
            assertEquals("123", build.getString("buildid"))
            val depot = build.getJSONObject("InstalledDepots").getJSONObject("43")
            assertEquals("18446744073709551614", depot.getString("manifest"))
            assertEquals("44", depot.getString("dlcappid"))
            assertEquals("46", build.getJSONObject("SharedDepots").getString("45"))
            assertFalse(build.has("LastOwner") || build.has("LauncherPath"))
            assertEquals(listOf(acf), storage.reads)
            catalog.setAppId(folder, "47")
            assertFalse(listing().has("remoteManifest"))
            catalog.setAppId(folder, "")
            storage.content[acf] = installed.replace("123", "124")
            catalog.refreshFrom(folder, storage)
            assertEquals("124", listing().getJSONObject("remoteManifest").getString("buildid"))
            for (bad in listOf(installed.replace("StateFlags\" \"4", "StateFlags\" \"6"), installed.dropLast(1),
                installed.replace("18446744073709551614", "oops"), installed.replace("42", "48"),
                installed.replace("Game", "Other"), installed.replace("appid", "appid\" \"99\" \"appid"))) {
                storage.content[acf] = bad
                catalog.refreshFrom(folder, storage)
                assertFalse(listing().has("remoteManifest"))
            }
            storage.content[acf] = installed
            catalog.refreshFrom(folder, storage)
            assertTrue(listing().has("remoteManifest"))
            storage.content.remove(acf)
            catalog.refreshFrom(folder, storage)
            assertFalse(listing().has("remoteManifest"))
            assertEquals(42, listing().getInt("remoteSteamId"))
        } finally {
            AddedGamesPublisher.now = previous
        }
    }

    @Test fun movedGameRequiresSameAppAndKeepsItsShortcut() {
        val catalog = RemoteLibraries(app)
        val library = RemoteLibrary("test", "nas/deck")
        catalog.prefs.edit().putString("connection.test", "unused").commit()
        val flat = Storage("Game")
        flat.content["Game/steam_appid.txt"] = "42"
        val folder = catalog.importFrom(library, "Game", "Game/Game.exe", {}) { flat }
        val first = AddedGames.single(app, folder.path)!!
        val path = "${folder.parentFile!!.name}/Game/Game.exe"
        val moved = Storage("steamapps/common/Game")
        val acf = """
            "AppState" {
                "appid" "42" "installdir" "Game" "StateFlags" "4" "buildid" "123"
                "SizeOnDisk" "61812860703"
                "InstalledDepots" { "43" { "manifest" "20" } }
                "UserConfig" { "language" "schinese" }
                "MountedConfig" { "language" "schinese" }
            }
        """.trimIndent()
        moved.content["steamapps/appmanifest_41.acf"] = acf.replace("42", "41")
        assertThrows(java.io.IOException::class.java) { catalog.refreshFrom(folder, moved) }
        assertEquals("Game/Game.exe", catalog.resolve(path).path)
        moved.content.clear()
        moved.content["steamapps/appmanifest_42.acf"] = acf
        catalog.refreshFrom(folder, moved)
        assertEquals("steamapps/common/Game/Game.exe", catalog.resolve(path).path)
        assertEquals(first.appId, AddedGames.single(app, folder.path)!!.appId)
        val manifest = catalog.steam(folder)!!.installed!!
        assertEquals("61812860703", manifest.getString("SizeOnDisk"))
        assertEquals("schinese", manifest.getJSONObject("UserConfig").getString("language"))
        assertEquals("schinese", manifest.getJSONObject("MountedConfig").getString("language"))
        assertThrows(RemoteLibraries.DuplicateGame::class.java) {
            catalog.importFrom(library, "", "steamapps/common/Game/Game.exe", {}) { moved }
        }
    }

    @Test fun selectingSteamappsImportsOnlyTheChosenGame() {
        val catalog = RemoteLibraries(app)
        catalog.prefs.edit().putString("connection.test", "unused").commit()
        val storage = Storage("steamapps/common/Game")
        val folder = catalog.importFrom(RemoteLibrary("test", "nas/deck"), "steamapps",
            "steamapps/common/Game/Game.exe", {}) { storage }
        assertEquals("Game", folder.name)
        assertEquals("steamapps/common/Game/Game.exe", catalog.resolve("${folder.parentFile!!.name}/Game/Game.exe").path)
    }

    @Test fun overlaySurvivesRefreshRecoveryAndRemoval() {
        val catalog = RemoteLibraries(app)
        val library = RemoteLibrary("test", "nas/deck")
        catalog.prefs.edit().putString("connection.test", "unused").commit()
        val storage = Storage("Game")
        storage.content["Game/options"] = "initial"
        val previous = AddedGamesPublisher.now
        AddedGamesPublisher.now = true
        try {
            val folder = catalog.importFrom(library, "Game", "Game/Game.exe", {}) { storage }
            val id = folder.parentFile!!.name
            val privateCopy = catalog.modify("$id/Game/options") { path, _, root ->
                writable(path, false, false, false) { storage.open("$root/$it") }
            }
            assertEquals("initial", privateCopy.readText())
            privateCopy.writeText("edited")
            catalog.modify("$id/Game/assets.pak") { path, _, _ -> delete(path, false) }
            storage.content["Game/options"] = "changed"
            storage.sizes["Game.exe"] = 90L
            catalog.refreshFrom(folder, storage)
            assertEquals(90L, File(folder, "Game.exe").length())
            assertFalse(File(folder, "assets.pak").exists())
            assertTrue(Files.isSameFile(privateCopy.toPath(), File(folder, "options").toPath()))
            val backup = File(mount, ".previous-$id")
            assertTrue(folder.renameTo(backup))
            val staging = Files.createTempDirectory(folder.parentFile!!.toPath(), ".import-")
            RemoteLibraries(app).recover()
            assertFalse(Files.exists(staging))
            assertEquals("edited", File(folder, "options").readText())
            catalog.removeGame(folder)
            assertFalse(folder.exists())
            assertEquals("edited", privateCopy.readText())
        } finally {
            AddedGamesPublisher.now = previous
        }
    }

    @Test fun refreshAndRecoveryUseTheSelectedExeAndItsSteamId() {
        val catalog = RemoteLibraries(app)
        val storage = Storage("Games/Game")
        val folder = File(mount, "uuid/Game")
        val selected = File(folder, "Bin/Play.exe")
        selected.parentFile!!.mkdirs()
        selected.createNewFile()
        File(folder, "Game.exe").createNewFile()
        catalog.prefs.edit().putString("game.uuid",
            """{"library":"test","root":"Games/Game","name":"Game","exe":"Game.exe"}""").commit()
        SessionPrefs.setAddedGameExe(app, folder.path, selected.path)
        storage.content["Games/Game/Bin/Play.exe"] = "remote"
        storage.content["Games/Game/Bin/steam_appid.txt"] = "42"
        catalog.refreshFrom(folder, storage)
        assertEquals(6L, selected.length())
        assertFalse(File(folder, "Game.exe").exists())
        assertEquals(42, catalog.steam(folder)!!.detected)
        assertEquals(listOf("Games/Game/Bin/steam_appid.txt"), storage.reads)
        catalog.recover()
        assertEquals(selected.path, AddedExes.list(app).single { it.folder == folder.path }.exe)

        val replacement = catalog.modify("uuid/Game/Bin/Play.exe") { path, _, _ ->
            writable(path, false, false, true) { error("Unexpected copy") }
        }.apply { writeText("local") }
        storage.content.clear()
        storage.sizes.remove("Game.exe")
        catalog.refreshFrom(folder, storage)
        assertTrue(Files.isSameFile(replacement.toPath(), selected.toPath()))
        assertEquals("local", AddedGames.single(app, folder.path)!!.exe.readText())
        val offline = object : RemoteStorage by storage {
            override fun list(path: String): List<RemoteEntry> = throw java.io.IOException("offline")
        }
        assertThrows(java.io.IOException::class.java) { catalog.refreshFrom(folder, offline) }
        assertEquals("local", selected.readText())
    }

    @Test fun refreshRejectsATombstonedExecutableBeforePublishing() {
        val catalog = RemoteLibraries(app)
        val storage = Storage("Game")
        val folder = File(mount, "uuid/Game").apply { mkdirs() }
        File(folder, "Game.exe").createNewFile()
        catalog.prefs.edit().putString("game.uuid",
            """{"library":"test","root":"Game","name":"Game","exe":"Game.exe"}""").commit()
        catalog.modify("uuid/Game/Game.exe") { path, _, _ -> delete(path, false) }
        storage.content["Game/steam_appid.txt"] = "42"
        assertThrows(java.io.IOException::class.java) { catalog.refreshFrom(folder, storage) }
        assertFalse(File(folder, "assets.pak").exists())
        assertNull(catalog.steam(folder)!!.detected)
    }

    @Test fun legacyRefreshUsesOnlySelectionsUnderTheOriginalGameRoot() {
        val catalog = RemoteLibraries(app)
        val storage = Storage("Game")
        val folder = File(mount, "uuid/deck")
        val selected = File(folder, "Game/Play.exe")
        selected.parentFile!!.mkdirs()
        selected.createNewFile()
        catalog.prefs.edit().putString("game.uuid",
            """{"library":"test","root":"","name":"deck","exe":"Game/Game.exe"}""").commit()
        SessionPrefs.setAddedGameExe(app, folder.path, selected.path)
        storage.sizes.remove("Game.exe")
        storage.sizes["Play.exe"] = 22L
        catalog.refreshFrom(folder, storage)
        assertEquals(22L, selected.length())
        val sibling = File(folder, "Other/Play.exe").apply { parentFile!!.mkdirs(); createNewFile() }
        SessionPrefs.setAddedGameExe(app, folder.path, sibling.path)
        storage.sizes.remove("Play.exe")
        storage.sizes["Game.exe"] = 33L
        catalog.refreshFrom(folder, storage)
        assertEquals(33L, File(folder, "Game/Game.exe").length())
        assertTrue(sibling.isFile)
    }

    @Test fun refreshAddsAndRemovesPlaceholdersAndPreservesIdentityOnFailure() {
        val catalog = RemoteLibraries(app)
        val library = RemoteLibrary("test", "nas/deck")
        catalog.prefs.edit().putString("connection.test", "unused").commit()
        val storage = Storage("Game")
        val previous = AddedGamesPublisher.now
        AddedGamesPublisher.now = true
        try {
            val folder = catalog.importFrom(library, "Game", "Game/Game.exe", {}) { storage }
            val first = AddedGames.single(app, folder.path)!!
            val id = folder.parentFile!!.name
            val oldTime = first.exe.lastModified()
            catalog.refreshFrom(folder, storage)
            assertEquals(oldTime, first.exe.lastModified())
            assertNull(catalog.steam(folder)!!.appId)
            storage.content["Game/steam_appid.txt"] = "2050650\n"
            storage.sizes.remove("assets.pak")
            storage.sizes["Game.exe"] = 33L
            catalog.refreshFrom(folder, storage)
            assertEquals(2050650, catalog.steam(folder)!!.appId)
            assertFalse(File(folder, "assets.pak").exists())
            assertEquals(33L, first.exe.length())
            assertEquals(8L, catalog.resolve("$id/Game/steam_appid.txt").placeholder.length())
            assertEquals(first.appId, AddedGames.single(app, folder.path)!!.appId)
            for (bad in listOf("0", "-2", "2147483648", "480", "abc")) {
                assertThrows(IllegalArgumentException::class.java) { catalog.setAppId(folder, bad) }
            }
            catalog.setAppId(folder, "123")
            catalog.refreshFrom(folder, storage)
            assertEquals(123, catalog.steam(folder)!!.appId)
            val listing = AddedGames.writeListing(app, listOf(first), emptyList())
            assertEquals(123, org.json.JSONArray(listing.readText()).getJSONObject(0).getInt("remoteSteamId"))
            catalog.setAppId(folder, "")
            assertEquals(2050650, RemoteLibraries(app).steam(folder)!!.appId)
            storage.sizes.clear()
            assertThrows(java.io.IOException::class.java) { catalog.refreshFrom(folder, storage) }
            assertEquals(33L, first.exe.length())
            assertEquals(2050650, catalog.steam(folder)!!.appId)
            storage.sizes["Game.exe"] = 45L
            assertThrows(java.io.IOException::class.java) {
                catalog.refreshFrom(folder, storage) { throw java.io.IOException() }
            }
            assertEquals(33L, first.exe.length())
            assertEquals(listOf("Game"), folder.parentFile!!.list()!!.toList())
        } finally {
            AddedGamesPublisher.now = previous
        }
    }

    @Test fun remoteEntryStaysEditableWhenSteamLinksTheGame() {
        val catalog = RemoteLibraries(app)
        catalog.prefs.edit().putString("connection.test", "unused").commit()
        val previous = AddedGamesPublisher.now
        AddedGamesPublisher.now = true
        try {
            val folder = catalog.importFrom(RemoteLibrary("test", "nas/deck"), "Game", "Game/Game.exe", {}) { Storage("Game") }
            catalog.setAppId(folder, "42")
            val game = AddedGames.single(app, folder.path)!!
            val root = SessionPrefs.activeSteamRoot(app)
            val config = File(root, "userdata/123/config").apply { mkdirs() }
            File(config, ".droiddeck-routes.json").writeText("""{"${game.appId}":42}""")
            val common = File(root, "steamapps/common").apply { mkdirs() }
            File(root, "steamapps/appmanifest_42.acf").writeText(
                """
                "AppState"
                {
                    "appid" "42"
                    "name" "Game"
                    "StateFlags" "4"
                    "installdir" "DroidDeck-42"
                }
                """.trimIndent())
            for (target in listOf(File(game.guestDir), folder)) {
                val link = File(common, "DroidDeck-42").toPath()
                Files.deleteIfExists(link)
                Files.createSymbolicLink(link, target.toPath())
                val full = Library.launchableGames(app)
                val steam = Library.steamGames(app)
                val quick = Library.mergeQuickSteamGames(steam, full, Library.claimedFolders(steam))
                for (games in listOf(full, quick)) {
                    assertEquals(42L, games.single().gameId)
                    assertEquals(Library.ADDED, games.single().library)
                    assertEquals(folder, games.single().gameFiles)
                }
            }
            catalog.setAppId(folder, "43")
            assertNull(AddedGames.single(app, folder.path)!!.steamAppId)
        } finally {
            AddedGamesPublisher.now = previous
        }
    }

    @Test fun automaticRootImportsOnlyTheSelectedGame() {
        val catalog = RemoteLibraries(app)
        val library = RemoteLibrary("test", "nas/deck")
        catalog.prefs.edit().putString("connection.test", "unused").commit()
        val title = "RESIDENT EVIL 4  BIOHAZARD RE4"
        val storage = object : RemoteStorage {
            override fun list(path: String): List<RemoteEntry> {
                if (path.isEmpty()) return emptyList()
                assertEquals(title, path)
                return listOf(RemoteEntry("re4.exe", false, 233689576L), RemoteEntry("CrashReport.exe", false, 12))
            }
            override fun open(path: String): RemoteFile = error("Unexpected content read")
            override fun close() {}
        }
        val previous = AddedGamesPublisher.now
        AddedGamesPublisher.now = true
        try {
            val folder = catalog.importFrom(library, null, "$title/re4.exe", {}) { storage }
            val id = folder.parentFile!!.name
            val game = AddedGames.scan(app).single { it.folder == folder }
            assertEquals(title, game.name)
            assertEquals("/mnt/ddremote/$id/$title", game.guestDir)
            assertEquals("${game.guestDir}/re4.exe", game.guestExe)
            val command = NoSteamLaunch.addedCommand(game)
            assertEquals(listOf("--dir", game.guestDir, "--", game.guestExe), command.args.takeLast(4))
            assertEquals("$title/re4.exe", catalog.resolve("$id/$title/re4.exe").path)
            assertThrows(RemoteLibraries.DuplicateGame::class.java) {
                catalog.importFrom(library, title, "$title/re4.exe", {}) { error("Unexpected connection") }
            }
        } finally {
            AddedGamesPublisher.now = previous
        }
    }

    @Test fun explicitShareRootKeepsSiblingAssetsAcrossRefreshAndRecovery() {
        val catalog = RemoteLibraries(app)
        val library = RemoteLibrary("test", "nas/deck")
        catalog.prefs.edit().putString("connection.test", "unused").commit()
        val storage = object : RemoteStorage {
            var size = 12L
            override fun list(path: String) = when (path) {
                "" -> listOf(RemoteEntry("Bin", true, 0), RemoteEntry("assets.pak", false, size))
                "Bin" -> listOf(RemoteEntry("Play.exe", false, 10))
                else -> error(path)
            }
            override fun open(path: String): RemoteFile = error("Unexpected content read")
            override fun close() {}
        }
        val previous = AddedGamesPublisher.now
        AddedGamesPublisher.now = true
        try {
            val folder = catalog.importFrom(library, "", "Bin/Play.exe", {}) { storage }
            val id = folder.parentFile!!.name
            assertEquals("deck", folder.name)
            assertEquals("Bin/Play.exe", catalog.resolve("$id/deck/Bin/Play.exe").path)
            assertEquals(12L, File(folder, "assets.pak").length())
            val restarted = RemoteLibraries(app)
            restarted.recover()
            storage.size = 42L
            restarted.refreshFrom(folder, storage)
            assertEquals("deck", restarted.gameName(folder))
            assertEquals(42L, restarted.resolve("$id/deck/assets.pak").placeholder.length())
            assertThrows(RemoteLibraries.DuplicateGame::class.java) {
                restarted.importFrom(library, "", "Bin/Play.exe", {}) { error("Unexpected connection") }
            }
        } finally {
            AddedGamesPublisher.now = previous
        }
    }

    @Test fun firstScanCompletesInterruptedRegistrationWithoutChangingUserChoices() {
        val catalog = RemoteLibraries(app)
        val folder = File(mount, "uuid/Game").apply { mkdirs() }
        val exe = File(folder, "Game.exe").apply { createNewFile() }
        val alternate = File(folder, "Other.exe").apply { createNewFile() }
        catalog.prefs.edit().putString("game.uuid",
            """{"library":"test","root":"Game","name":"Game","exe":"Game.exe"}""").commit()
        assertEquals(exe, AddedGames.scan(app).single { it.folder == folder }.exe)
        assertEquals(exe.path, SessionPrefs.addedGameExe(app, folder.path))
        SessionPrefs.setAddedGameExe(app, folder.path, alternate.path)
        AddedExes.put(app, AddedExes.Entry(folder.path, alternate.path))
        repeat(2) { RemoteLibraries(app).recover() }
        assertEquals(alternate.path, AddedExes.list(app).single { it.folder == folder.path }.exe)
        assertEquals(alternate, AddedGames.single(app, folder.path)!!.exe)
        SessionPrefs.setAddedGameRemoved(app, folder.path, true)
        catalog.recover()
        assertFalse(catalog.hasGames())
        assertTrue(AddedExes.list(app).none { it.folder == folder.path })
    }

    @Test fun malformedRemoteRecordDoesNotBlockOtherGames() {
        val catalog = RemoteLibraries(app)
        val remote = File(mount, "uuid/Game")
        val local = File(LinuxRuntime.rootDir(app), "root/Games/Example")
        for (folder in listOf(remote, local)) {
            folder.mkdirs()
            val exe = File(folder, "Play.exe").apply { createNewFile() }
            AddedExes.put(app, AddedExes.Entry(folder.path, exe.path))
        }
        val valid = File(mount, "other/Game").apply { mkdirs() }
        File(valid, "Game.exe").createNewFile()
        catalog.prefs.edit().putString("game.uuid", "{").putString("game.other",
            """{"library":"test","root":"Game","name":"Game","exe":"Game.exe"}""").commit()
        val games = AddedGames.scan(app)
        assertTrue(games.any { it.folder == local })
        assertTrue(games.any { it.folder == valid })
        assertTrue(games.none { it.folder == remote })
        catalog.recover()
    }

    @Test fun retryRepairsInterruptedRegistrationAndRejectsInvalidExecutables() {
        val catalog = RemoteLibraries(app)
        val folder = File(mount, "uuid/Game").apply { mkdirs() }
        val exe = File(folder, "Game.exe")
        val outside = File(app.filesDir, "outside.exe").apply { writeText("keep") }
        Files.createSymbolicLink(exe.toPath(), outside.toPath())
        catalog.prefs.edit().putString("connection.test", "unused").putString("game.uuid",
            """{"library":"test","root":"Game","name":"Game","exe":"Game.exe"}""").commit()
        catalog.recover()
        assertTrue(AddedExes.list(app).none { it.folder == folder.path })
        Files.delete(exe.toPath())
        exe.createNewFile()
        SessionPrefs.setAddedGameExe(app, folder.path, exe.path)
        assertThrows(RemoteLibraries.DuplicateGame::class.java) {
            catalog.importFrom(RemoteLibrary("test", "nas/deck"), null, "Game/Game.exe", {}) { error("Unexpected connection") }
        }
        assertEquals(exe.path, AddedExes.list(app).single { it.folder == folder.path }.exe)
        assertEquals("keep", outside.readText())
    }

    @Test fun refreshRecoversTreeAndRouteTogetherAtEachPublicationStep() {
        val catalog = RemoteLibraries(app)
        val folder = File(mount, "uuid/Game").apply { mkdirs() }
        val backup = File(mount, ".previous-uuid")
        val exe = File(folder, "Game.exe").apply { writeText("old") }
        fun save(root: String) = catalog.prefs.edit().putString("game.uuid",
            """{"library":"test","root":"$root","name":"Game","exe":"Game.exe"}""")
        save("Game").commit()
        val local = catalog.modify("uuid/Game/options") { path, _, _ ->
            writable(path, true, false, false) { error("Unexpected read") }
        }.apply { writeText("keep") }
        for (step in 0..3) {
            assertTrue(catalog.prefs.edit().putBoolean("refresh.uuid", true).commit())
            if (step >= 1) assertTrue(folder.renameTo(backup))
            if (step >= 2) {
                assertTrue(folder.mkdir())
                exe.writeText("new")
                Files.createLink(File(folder, "options").toPath(), local.toPath())
            }
            if (step == 3) {
                save("steamapps/common/Game").remove("refresh.uuid").commit()
            } else {
                assertThrows(IllegalStateException::class.java) { catalog.resolve("uuid/Game/Game.exe") }
            }
            repeat(2) { RemoteLibraries(app).recover() }
            val resolved = catalog.resolve("uuid/Game/Game.exe")
            assertEquals(if (step == 3) "steamapps/common/Game/Game.exe" else "Game/Game.exe", resolved.path)
            assertEquals(if (step == 3) "new" else "old", resolved.placeholder.readText())
            assertTrue(Files.isSameFile(local.toPath(), File(folder, "options").toPath()))
            assertFalse(backup.exists())
            assertFalse(catalog.prefs.contains("refresh.uuid"))
            assertEquals(listOf("Game"), folder.parentFile!!.list()!!.toList())
        }
    }

    @Test fun oldShareImportsKeepTheirIdPathAndUserTitle() {
        val catalog = RemoteLibraries(app)
        val folder = File(mount, "uuid/deck")
        val exe = File(folder, "Game/Binaries/Play.exe")
        check(exe.parentFile!!.mkdirs())
        check(exe.createNewFile())
        catalog.prefs.edit().putString("connection.test", "unused").putString("game.uuid",
            """{"library":"test","root":"","name":"deck","exe":"Game/Binaries/Play.exe"}""").commit()
        val previous = AddedGamesPublisher.now
        AddedGamesPublisher.now = true
        try {
            val id = SessionPrefs.addedGameAppId(app, folder.path, 4000000000L)
            AddedGames.registerRemote(app, folder, exe)
            val game = AddedGames.scan(app).single { it.folder == folder }
            assertEquals("Game", game.name)
            assertEquals(id, game.appId)
            assertEquals("/mnt/ddremote/uuid/deck/Game/Binaries/Play.exe", game.guestExe)
            assertEquals("Game/Binaries/Play.exe", catalog.resolve("uuid/deck/Game/Binaries/Play.exe").path)
            SessionPrefs.setAddedGameName(app, folder.path, "Custom")
            assertEquals("Custom", AddedGames.scan(app).single { it.folder == folder }.name)
            assertThrows(RemoteLibraries.DuplicateGame::class.java) {
                catalog.importFrom(RemoteLibrary("test", "nas/deck"), "Game", "Game/Binaries/Play.exe", {}) {
                    error("Unexpected connection")
                }
            }
        } finally {
            AddedGamesPublisher.now = previous
        }
    }

    @Test fun catalogAndLauncherKeepTheGameRootAndSelectedExe() {
        val catalog = RemoteLibraries(app)
        val library = RemoteLibrary("test", "nas/share")
        val folder = File(mount, "uuid/Game")
        val exe = File(folder, "Binaries/游戏.exe")
        check(exe.parentFile!!.mkdirs())
        check(exe.createNewFile())
        File(folder, "launcher.exe").createNewFile()
        StoreGameSidecar.file(folder).writeText("""{"store":"gog","id":"1","title":"Wrong","state":"installing"}""")
        catalog.prefs.edit().putString("game.uuid",
            """{"library":"test","root":"Games/Game","name":"Game","exe":"Binaries/游戏.exe"}""").commit()
        val previous = AddedGamesPublisher.now
        AddedGamesPublisher.now = true
        try {
            AddedGames.registerRemote(app, folder, exe)
            val game = AddedGames.scan(app).single { it.folder == folder }
            assertEquals("Game", game.name)
            assertEquals("/mnt/ddremote/uuid/Game/Binaries/游戏.exe", game.guestExe)
            assertEquals("/mnt/ddremote/uuid/Game/Binaries", game.guestDir)
            assertFalse(catalog.forget(library))
            val target = RemoteLibraries(app).resolve("uuid/Game/Binaries/游戏.exe")
            assertEquals(RemoteTarget("test", "Games/Game/Binaries/游戏.exe", exe), target)
            AddedGames.remove(app, folder)
            assertFalse(catalog.hasGames())
            assertFalse(folder.exists())
            assertFalse(AddedExes.list(app).any { it.folder == folder.path })
            assertTrue(catalog.forget(library))
        } finally {
            AddedGamesPublisher.now = previous
        }
    }

    @Test fun importPublishesOnceAndRollsBackMissingExe() {
        val catalog = RemoteLibraries(app)
        val library = RemoteLibrary("test", "nas/share")
        catalog.prefs.edit().putString("connection.test", "unused").commit()
        var closes = 0
        val storage = object : RemoteStorage {
            override fun list(path: String) = listOf(RemoteEntry("Play.exe", false, 1000))
            override fun open(path: String): RemoteFile = error("Unexpected content read")
            override fun close() { closes++ }
        }
        val previous = AddedGamesPublisher.now
        AddedGamesPublisher.now = true
        try {
            val folder = catalog.importFrom(library, "Games/A", "Games/A/Play.exe", {}) { storage }
            val id = folder.parentFile!!.name
            assertEquals("Games/A/Play.exe", catalog.resolve("$id/A/Play.exe").path)
            assertThrows(RemoteLibraries.DuplicateGame::class.java) {
                catalog.importFrom(library, "Games/A", "Games/A/Play.exe", {}) { error("Unexpected connection") }
            }
            assertThrows(java.io.IOException::class.java) {
                catalog.importFrom(library, "Games/B", "Games/B/Missing.exe", {}) { storage }
            }
            assertEquals(2, closes)
            assertEquals(listOf(id), mount.list()!!.toList())
            assertEquals(listOf(folder.path), AddedExes.list(app).map { it.folder })
            assertEquals(1, catalog.prefs.all.keys.count { it.startsWith("game.") })
            AddedGames.remove(app, folder)
            assertTrue(catalog.forget(library))
        } finally {
            AddedGamesPublisher.now = previous
        }
    }

    @Test fun invalidRequestsAndSymlinksCannotEscapeTheGameFolder() {
        val catalog = RemoteLibraries(app)
        val folder = File(mount, "uuid/Game")
        check(folder.mkdirs())
        val outside = File(app.filesDir, "outside.exe").apply { writeText("keep") }
        Files.createSymbolicLink(File(folder, "linked.exe").toPath(), outside.toPath())
        catalog.prefs.edit().putString("game.uuid", """{"library":"test","root":"","name":"Game"}""").commit()
        for (path in listOf("uuid/Game/linked.exe", "uuid/Game/../outside.exe", "uuid/Other/no.exe", "other/Game/missing")) {
            assertThrows(IllegalArgumentException::class.java) { catalog.resolve(path) }
        }
        catalog.removeGame(folder)
        assertEquals("keep", outside.readText())
    }
}
