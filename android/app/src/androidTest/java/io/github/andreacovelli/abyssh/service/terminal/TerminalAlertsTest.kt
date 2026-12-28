package io.github.andreacovelli.abyssh.service.terminal

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val TAB = "TerminalAlertsTest"

/** The notifications of terminal programs, from the native library to Android's notification service. */
@RunWith(AndroidJUnit4::class)
class TerminalAlertsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val notifications = mutableListOf<TerminalNotification>()
    private val state = MutableStateFlow(SessionState())

    // The tab's title as each batch of notifications arrived.
    private val titles = mutableListOf<String?>()

    // The bells each update to the state came with.
    private val bells = mutableListOf<Int>()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private var attention = TerminalAttention.Focused
    private val terminal = TerminalEmulator(
        bridge = GhosttyBridge(),
        scope = scope,
        dispatcher = Dispatchers.Unconfined,
        state = state,
        publishClipboardText = {},
        publishNotifications = {
            notifications += it
            titles += state.value.title
        },
        scrollbackLimitBytes = { 0 },
        onPublished = { bells += it },
        snapshotIntervalMs = { 0 },
        attention = { attention },
    )

    @Before
    fun openTerminal() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        cancelCards()
        terminal.open()
    }

    @After
    fun closeTerminal() {
        terminal.destroy()
        scope.cancel()
        cancelCards()
    }

    private fun print(data: String) = terminal.writeRemote(data.replace("\\e", "\u001b").toByteArray())

    @Test
    fun chunksWithTheirOptionsArriveAsOneNotification() {
        print("\\e]99;i=a:d=0:a=-focus,report:c=1:w=9000:s=c2lsZW50;Build\\e\\text")
        print("\\e]99;i=a:p=body;done; 0 errors\\e\\")
        terminal.requestSnapshot(force = true)

        val expected = TerminalNotification(
            title = "Build",
            body = "done; 0 errors",
            id = "a",
            report = true,
            closeReport = true,
            focus = false,
            expireMs = 9000,
            silent = true,
        )
        assertEquals(listOf(expected), notifications)
    }

    @Test
    fun aProgramCanNotifyOnlyWhileItsTerminalIsUnfocusedOrInvisible() {
        fun titlesPosted(): List<String> {
            notifications.clear()
            print("\\e]99;o=unfocused;Unfocused\\e\\\\e]99;o=invisible;Invisible\\e\\\\e]99;;Always\\e\\")
            return notifications.map { it.title }
        }

        assertEquals(listOf("Unfocused", "Invisible", "Always"), titlesPosted())
        terminal.addViewer()
        assertEquals(listOf("Always"), titlesPosted())
        attention = TerminalAttention.Visible
        assertEquals(listOf("Unfocused", "Always"), titlesPosted())
        terminal.removeViewer()
        assertEquals(listOf("Unfocused", "Invisible", "Always"), titlesPosted())
    }

    @Test
    fun whatAProgramSendsRightBeforeTheShellExitsArrives() {
        print("\\e]9;Build done\\e\\\\e]99;;Bye\\e\\")

        terminal.destroy()

        assertEquals(
            listOf(TerminalNotification("", "Build done"), TerminalNotification("Bye", "")),
            notifications,
        )
    }

    @Test
    fun progressIsPartOfTheStateUntilTheTerminalGoes() {
        print("\\e]9;4;1;40\\e\\\\e]9;4;2\\e\\")
        terminal.requestSnapshot(force = true)
        assertEquals(TerminalProgress(TerminalProgress.ERROR, 40, title = ""), state.value.progress)

        terminal.destroy()

        assertNull(state.value.progress)
    }

    @Test
    fun aRecapturedTerminalKeepsProgressAndUnfinishedNotifications() {
        print("\\e]9;4;1;40\\e\\\\e]99;i=a:d=0;Build\\e\\")

        terminal.open(carry = true)
        print("\\e]99;i=a:p=body;done\\e\\")
        terminal.requestSnapshot(force = true)

        assertEquals(TerminalProgress(TerminalProgress.SET, 40, title = ""), state.value.progress)
        assertEquals(listOf(TerminalNotification("Build", "done", id = "a")), notifications)
    }

    @Test
    fun scannedOutputNotifiesAndRepliesWithoutBeingDrawn() {
        val output = "drawn\u001b]9;Do\u001b\\\u001b]9;4;2;80\u001b\\\u001b]99;i=q:p=?;\u001b\\\u001b]99;i=a;Split"
        terminal.alerts.scan(output.toByteArray())
        terminal.alerts.scan(" text\u001b\\".toByteArray())
        terminal.requestSnapshot(force = true)

        assertEquals(
            listOf(TerminalNotification("", "Do"), TerminalNotification("Split text", "", id = "a")),
            notifications,
        )
        assertEquals(TerminalProgress(TerminalProgress.ERROR, 80, title = ""), state.value.progress)
        assertTrue(terminal.alerts.drainReplies().decodeToString().startsWith("\u001b]99;i=q:p=?;"))
        // The cursor is still in the first cell.
        print("\\e[6n")
        assertEquals("\u001b[1;1R", terminal.drainPtyWrites().decodeToString())
    }

    @Test
    fun aTerminalOpenedByAScanShowsNothingUntilItIsOpened() {
        terminal.destroy()
        terminal.open(drawn = false)
        terminal.alerts.scan("text\u001b]9;4;1;40\u001b\\\u001b]99;i=a:d=0;Build\u001b\\".toByteArray())
        terminal.requestSnapshot(force = true)
        assertEquals(TerminalProgress(TerminalProgress.SET, 40, title = ""), state.value.progress)
        assertNull(state.value.snapshot)

        terminal.open(carry = true)
        print("\\e]99;i=a:p=body;done\\e\\")
        terminal.requestSnapshot(force = true)

        assertNotNull(state.value.snapshot)
        assertEquals(listOf(TerminalNotification("Build", "done", id = "a")), notifications)
    }

    @Test
    fun aNewSessionsProgramsDoNotFinishTheOldOnesNotifications() {
        print("\\e]9;4;1;40\\e\\\\e]99;i=a:d=0:c=1;Old\\e\\")
        terminal.requestSnapshot(force = true)

        terminal.alerts.forget()
        assertNull(state.value.progress)
        print("\\e]99;i=a;New\\e\\")
        terminal.requestSnapshot(force = true)

        assertEquals(listOf(TerminalNotification("New", "", id = "a")), notifications)
    }

    @Test
    fun outputNotifiesAtOnceEvenWhileAnImageNeverFinishesLoading() {
        print("\\e_Ga=t,f=24,s=1,v=1,i=1,m=1;AAAA\\e\\")
        assertTrue(terminal.isImageLoading())

        print("\\e]9;Done\\e\\")

        assertEquals(listOf(TerminalNotification("", "Done")), notifications)
    }

    @Test
    fun progressChangesAtOnceEvenWhileAnImageNeverFinishesLoading() {
        print("\\e_Ga=t,f=24,s=1,v=1,i=1,m=1;AAAA\\e\\")

        print("\\e]9;4;1;40\\e\\")
        assertEquals(TerminalProgress(TerminalProgress.SET, 40, title = ""), state.value.progress)
        print("\\e]9;4;0\\e\\")
        assertNull(state.value.progress)
    }

    @Test
    fun aNotificationFindsTheTitleSetRightBeforeIt() {
        print("\\e]2;Old\\e\\")
        terminal.requestSnapshot(force = true)

        print("\\e]2;New\\e\\\\e]9;Done\\e\\")

        assertEquals(listOf<String?>("New"), titles)
    }

    @Test
    fun progressComesWithTheTitleSetNextToItAndWithoutTheLastBell() {
        print("\\e]2;Old\\e\\\u0007")
        terminal.requestSnapshot(force = true)
        assertEquals(1, bells.last())

        print("\\e]9;4;3\\e\\\\e]2;New\\e\\")

        assertEquals("New", state.value.title)
        assertEquals("New", state.value.progress?.title)
        assertEquals(0, bells.last())

        print("\\e]2;Newer\\e\\\\e]9;4;3\\e\\")

        assertEquals("Newer", state.value.progress?.title)
    }

    @Test
    fun progressGoesWhenNoReportFollows() {
        print("\\e]9;4;1;40\\e\\")
        terminal.requestSnapshot(force = true)
        assertNotNull(state.value.progress)

        waitFor(seconds = 20) { state.value.progress == null }
    }

    @Test
    fun repliesToKittyQueriesStayApartFromTheOthers() {
        print("\\e]99;i=q:p=?;\\e\\\\e[c")

        assertTrue(terminal.alerts.drainReplies().decodeToString().startsWith("\u001b]99;i=q:p=?;"))
        assertTrue(terminal.drainPtyWrites().decodeToString().startsWith("\u001b[?"))
        assertEquals(0, terminal.alerts.drainReplies().size)
    }

    @Test
    fun aPostedCardKeepsItsCloseReportUntilItsProgramClosesIt() {
        val notifier = TerminalNotifier(context, scope)
        val card = TerminalNotification("Build", "", id = "a", closeReport = true)
        notifier.post(TAB, TerminalProgram("run"), TAB, listOf(card))
        waitFor { cards().size == 1 }

        // TerminalNotifier reports a close through the intent Android returns here.
        assertNotNull(cards().single().notification.deleteIntent)
        notifier.post(TAB, TerminalProgram("run"), TAB, listOf(card.copy(close = true)))

        waitFor { cards().isEmpty() }
    }

    @Test
    fun aCardGoesAwayWhenItsTimeIsUpUnlessItIsPostedAgain() {
        val notifier = TerminalNotifier(context, scope)
        val card = TerminalNotification("Short", "", id = "a", expireMs = 2000)
        notifier.post(
            TAB,
            TerminalProgram("run"),
            TAB,
            listOf(card, card.copy(id = "b"), card.copy(id = "b", expireMs = -1)),
        )
        waitFor { cards().size == 2 }

        waitFor { cards().size == 1 }
        Thread.sleep(1000)

        assertEquals("terminal:$TAB:b", cards().single().tag)
    }

    // Only this test's, since the app on a phone may show some of its own.
    private fun cards() = manager.activeNotifications.filter { it.tag.orEmpty().startsWith("terminal:$TAB:") }

    private fun cancelCards() = cards().forEach { manager.cancel(it.tag, it.id) }

    private fun waitFor(seconds: Int = 10, condition: () -> Boolean) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out" }
            Thread.sleep(50)
        }
    }
}
