package com.droiddeck.launcher.session

import com.droiddeck.launcher.frontend.SteamShortcuts
import com.droiddeck.launcher.remote.RemoteLibraries
import com.droiddeck.launcher.remote.RemoteTree
import com.droiddeck.launcher.runtime.LinuxRuntime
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
class RemoteLaunchTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val guest = "/${RemoteTree.MOUNT}/uuid/Game"
    private val folder get() = File(LinuxRuntime.rootDir(app), guest.removePrefix("/"))
    private var waits = 0

    private fun steam(gameId: String?) =
        SessionService.launchFilesReady(app, true, gameId, null, emptyList()) { waits++; false }

    private fun proton(vararg args: String) =
        SessionService.launchFilesReady(app, false, null, NoSteamLaunch.PROTON_RUN, args.toList()) { waits++; false }

    @Test fun localRunsSkipTheWaitAndSteamCanStartWithoutRemoteFiles() {
        RemoteLibraries(app).prefs.edit().putString("game.uuid", """{"detected":42}""").commit()
        assertTrue(proton("--app", "42"))
        assertTrue(proton("--app", "42", "--dir", "/local"))
        assertEquals(0, waits)
        assertTrue(steam(null))
        assertTrue(steam("42"))
        assertEquals(2, waits)
        assertFalse(proton("--app", "42", "--dir", guest))
        assertEquals(3, waits)
    }

    @Test fun adoptedSteamGameNeedsRemoteFilesOnlyWhileItsInstallIsLinked() {
        val apps = File(SessionPrefs.activeSteamRoot(app), "steamapps")
        val link = File(apps, "common/DroidDeck-42")
        link.parentFile!!.mkdirs()
        val manifest = File(apps, "appmanifest_42.acf")
        manifest.writeText(""""AppState" { "appid" "42" "installdir" "DroidDeck-42" }""")
        for (target in listOf(File(guest), folder)) {
            Files.createSymbolicLink(link.toPath(), target.toPath())
            assertFalse(proton("--app", "42"))
            assertFalse(steam("42"))
            assertTrue(proton("--app", "42", "--dir", "/local"))
            Files.delete(link.toPath())
        }
        assertEquals(4, waits)
        assertTrue(proton("--app", "42"))
        assertEquals(4, waits)
    }

    @Test fun shortcutAndFullGameIdsResolveTheSameRemoteFolder() {
        val shortcut = SessionPrefs.addedGameAppId(app, folder.path, 0x87654321L)
        val gameId = java.lang.Long.toUnsignedString(SteamShortcuts.gameId(shortcut))
        assertTrue(SessionService.launchFilesReady(app, true, gameId, null, emptyList()) { it == "uuid" })
        assertFalse(SessionService.launchFilesReady(app, false, null, "$guest/Game.exe", emptyList()) { it != "uuid" })
        assertFalse(steam(gameId))
        assertFalse(steam(shortcut.toString()))
        assertTrue(SessionService.launchFilesReady(app, true, gameId, null, emptyList()) { true })
    }
}
