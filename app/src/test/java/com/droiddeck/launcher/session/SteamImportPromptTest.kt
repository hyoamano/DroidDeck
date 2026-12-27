package com.droiddeck.launcher.session

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, application = Application::class)
class SteamImportPromptTest {
    @get:Rule val temp = TemporaryFolder()

    private fun ask(root: File, text: String) = File(root, "root/.cache/droiddeck").apply { mkdirs() }.resolve("steam-import.json").writeText(text)

    @Test fun aSuppressedPromptChecksForRunningGamesOnlyEveryThirtySeconds() {
        val root = temp.newFolder()
        ask(root, """{"token":"1","games":["Example"]}""")
        var checks = 0
        var running = true
        val poller = SteamImportPrompt.Poller(root) {
            checks++
            running
        }
        repeat(40) { assertNull(poller.poll(it * 1_500L)) }
        assertEquals(2, checks)
        running = false
        assertNull(poller.poll(59_999L))
        assertEquals("1", poller.poll(60_000L)?.token)
    }

    @Test fun aNewOrReturningPromptChecksImmediately() {
        val root = temp.newFolder()
        var running = true
        val poller = SteamImportPrompt.Poller(root) { running }
        ask(root, """{"token":"1"}""")
        assertNull(poller.poll(0L))
        running = false
        ask(root, """{"token":"2"}""")
        assertEquals("2", poller.poll(1_500L)?.token)
        running = true
        assertEquals("2", poller.poll(3_000L)?.token)
        File(root, "root/.cache/droiddeck/steam-import.json").delete()
        assertNull(poller.poll(4_500L))
        ask(root, """{"token":"2"}""")
        assertNull(poller.poll(6_000L))
    }

    @Test fun aRequestFromTheGuestIsRead() {
        val root = temp.newFolder()
        ask(root, """{"token":"7","games":["Absolum","","Hades"]}""")
        assertEquals(SteamImportPrompt.Ask("7", listOf("Absolum", "Hades")), SteamImportPrompt.read(root))
    }

    @Test fun requestsAreScopedToTheCurrentSteamSession() {
        val root = temp.newFolder()
        val previous = SessionState.sessionId
        try {
            SessionState.sessionId = "second"
            ask(root, """{"token":"1","games":["Example"]}""")
            assertNull(SteamImportPrompt.read(root))
            ask(root, """{"token":"1","session":"first","games":["Example"]}""")
            assertNull(SteamImportPrompt.read(root))
            ask(root, """{"token":"2","session":"second","games":["Example"]}""")
            assertEquals("2", SteamImportPrompt.read(root)?.token)
        } finally {
            SessionState.sessionId = previous
        }
    }

    @Test fun aQueuedOrActiveGameSuppressesEvenAnExistingQuestion() {
        val root = temp.newFolder()
        val previous = SessionState.gameId
        val pending = SessionState.gameLaunchPending
        try {
            ask(root, """{"token":"2","games":["Example"]}""")
            SessionState.gameLaunchPending = true
            assertNull(SteamImportPrompt.read(root))
            SessionState.gameLaunchPending = false
            SessionState.gameId = "2050650"
            assertNull(SteamImportPrompt.read(root))
        } finally {
            SessionState.gameId = previous
            SessionState.gameLaunchPending = pending
        }
    }

    @Test fun aThawRebindsTheGuestAndWithdrawsTheOldQuestion() {
        val root = temp.newFolder()
        val previous = SessionState.sessionId
        try {
            SessionState.sessionId = "thawed"
            ask(root, """{"token":"1","session":"first","games":["Example"]}""")
            SteamImportPrompt.begin(root, "thawed")
            val folder = File(root, "root/.cache/droiddeck")
            assertEquals("thawed", File(folder, "steam-import.session").readText())
            assertEquals(false, File(folder, "steam-import.json").exists())
            ask(root, """{"token":"2","session":"unrelated","games":["Other"]}""")
            assertNull(SteamImportPrompt.read(root))
            ask(root, """{"token":"3","session":"thawed","games":["Example"]}""")
            assertEquals("3", SteamImportPrompt.read(root)?.token)
        } finally {
            SessionState.sessionId = previous
        }
    }

    @Test fun aFinishedGameAllowsQuestionsUntilTheNextLaunchOfTheSameGame() {
        val root = temp.newFolder()
        val previous = SessionState.gameId
        try {
            ask(root, """{"token":"2","games":["Example"]}""")
            SessionState.gameId = "42"
            SteamImportPrompt.launching()
            SteamImportPrompt.finished("43")
            assertNull(SteamImportPrompt.read(root))
            SteamImportPrompt.finished("42")
            assertEquals("2", SteamImportPrompt.read(root)?.token)
            SteamImportPrompt.launching()
            assertNull(SteamImportPrompt.read(root))
        } finally {
            SessionState.gameId = previous
            SteamImportPrompt.launching()
        }
    }

    @Test fun restoredAnswerIsReadOnceAndNewAnswersInvalidateTheCachedDecision() {
        val root = temp.newFolder()
        val file = File(root, "root/.cache/droiddeck/steam-import.answer")
        ask(root, """{"token":"1","games":["Example"]}""")
        file.writeText("""{"token":"1","choice":"now"}""")
        assertNull(SteamImportPrompt.read(root))
        file.delete()
        assertNull(SteamImportPrompt.read(root))
        ask(root, """{"token":"2","games":["Other"]}""")
        assertEquals("2", SteamImportPrompt.read(root)?.token)
        SteamImportPrompt.answer(root, "2", false)
        assertNull(SteamImportPrompt.read(root))
    }

    @Test fun anAnsweredRequestIsIgnoredEvenAfterReopeningTheActivity() {
        val root = temp.newFolder()
        ask(root, """{"token":"2","games":["Example"]}""")
        SteamImportPrompt.answer(root, "2", false)
        assertNull(SteamImportPrompt.read(root))
        ask(root, """{"token":"3","games":["Other"]}""")
        assertEquals("3", SteamImportPrompt.read(root)?.token)
    }

    @Test fun noRequestOrABrokenOneIsIgnored() {
        val root = temp.newFolder()
        assertNull(SteamImportPrompt.read(root))
        ask(root, "{")
        assertNull(SteamImportPrompt.read(root))
        ask(root, """{"games":["Hades"]}""")
        assertNull(SteamImportPrompt.read(root))
    }

    @Test fun theAnswerCarriesTheTokenAndTheChoice() {
        val root = temp.newFolder()
        for ((now, choice) in listOf(true to "now", false to "later")) {
            SteamImportPrompt.answer(root, "9", now)
            val json = JSONObject(File(root, "root/.cache/droiddeck/steam-import.answer").readText())
            assertEquals("9", json.getString("token"))
            assertEquals(choice, json.getString("choice"))
        }
    }
}
