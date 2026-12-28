package io.github.andreacovelli.abyssh.service.terminal

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.R
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

private const val PID = 4021

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalNotifierTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val scope = TestScope()
    private val notifier by lazy { TerminalNotifier(context, scope) }

    private val cards: List<Notification> get() = manager.activeNotifications.map { it.notification }

    @Before
    fun allowNotifications() {
        shadowOf(context as ContextWrapper).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun post(
        vararg notifications: TerminalNotification,
        tab: String = "tab",
        pane: Int? = null,
        run: String = "run",
        title: String = "Tab",
    ) {
        notifier.post(tab, TerminalProgram(run, pane?.let { TmuxPaneProcess(it, PID) }), title, notifications.toList())
        scope.advanceUntilIdle()
    }

    private fun postProgress(states: Flow<SessionState>, tabTitle: () -> String = { "Tab" }) = scope.launch {
        notifier.mirrorProgress("tab", states, tabTitle)
    }

    private fun kitty(id: String, title: String = "Title", close: Boolean = false) =
        TerminalNotification(title, "", id, close)

    private fun Notification.text(key: String): String? = extras.getCharSequence(key)?.toString()

    private fun PendingIntent.saved(): Intent = shadowOf(this).savedIntent

    @Test
    fun `a notification with one text shows it in full below the tab's title`() {
        for (notification in listOf(TerminalNotification("", "Job done"), TerminalNotification("Job done", ""))) {
            post(notification)
            val card = cards.single()
            assertEquals("Tab", card.text(NotificationCompat.EXTRA_TITLE))
            assertEquals("Job done", card.text(NotificationCompat.EXTRA_TEXT))
            assertEquals("Job done", card.text(NotificationCompat.EXTRA_BIG_TEXT))
            manager.cancelAll()
        }
    }

    @Test
    fun `an OSC 777 notification shows its title and body`() {
        post(TerminalNotification("Done", "build finished"))
        assertEquals("Done", cards.single().text(NotificationCompat.EXTRA_TITLE))
        assertEquals("build finished", cards.single().text(NotificationCompat.EXTRA_TEXT))
    }

    @Test
    fun `a notification without text shows the tab's title`() {
        post(TerminalNotification("", " "))
        assertEquals("Tab", cards.single().text(NotificationCompat.EXTRA_TITLE))
    }

    @Test
    fun `the same id replaces the card only in its own tab and pane`() {
        post(kitty("a", "First"), kitty("a", "Second"))
        assertEquals("Second", cards.single().text(NotificationCompat.EXTRA_TEXT))
        post(kitty("a"), tab = "other")
        post(kitty("a"), pane = 1)
        post(kitty("a"), pane = 2)
        assertEquals(4, cards.size)
    }

    @Test
    fun `a silent update lets the next update of the same card alert again`() {
        post(kitty("job", "Started"))
        assertEquals(Notification.GROUP_ALERT_ALL, cards.single().groupAlertBehavior)

        post(kitty("job", "Running").copy(silent = true))
        val quiet = cards.single()
        // On Android 14, AndroidX silences the card by letting only the group summary alert.
        assertFalse(quiet.group.isNullOrEmpty())
        assertEquals(0, quiet.flags and Notification.FLAG_GROUP_SUMMARY)
        assertEquals(Notification.GROUP_ALERT_SUMMARY, quiet.groupAlertBehavior)

        post(kitty("job", "Done"))
        val done = cards.single()
        assertEquals("Done", done.text(NotificationCompat.EXTRA_TEXT))
        assertEquals(Notification.GROUP_ALERT_ALL, done.groupAlertBehavior)
        assertEquals(0, done.flags and Notification.FLAG_ONLY_ALERT_ONCE)
    }

    @Test
    fun `a silent update keeps the alert of the waiting version it replaces`() {
        val silent = kitty("job", "Cleaning up").copy(silent = true)
        post(TerminalNotification("", "other"), kitty("job", "Failed"), silent, silent.copy(title = "Cleaned up"))
        val card = cards.single { it.text(NotificationCompat.EXTRA_TEXT) == "Cleaned up" }
        assertEquals(Notification.GROUP_ALERT_ALL, card.groupAlertBehavior)

        post(TerminalNotification("", "other"), silent, silent.copy(title = "Idle"))
        val quiet = cards.single { it.text(NotificationCompat.EXTRA_TEXT) == "Idle" }
        assertEquals(Notification.GROUP_ALERT_SUMMARY, quiet.groupAlertBehavior)
    }

    @Test
    fun `a pane moved to another tab updates and closes its own card`() {
        val asking = kitty("a", "First").copy(report = true, closeReport = true)
        post(asking, tab = "old", pane = 1)
        post(asking.copy(title = "Second"), tab = "new", pane = 1)
        assertEquals("Second", cards.single().text(NotificationCompat.EXTRA_TEXT))
        assertEquals("new", KittyReport.from(cards.single().contentIntent.saved())?.tabId)

        post(kitty("a", close = true), tab = "new", pane = 1, run = "another session")
        assertEquals(1, cards.size)
        post(kitty("a", close = true), tab = "new", pane = 1)
        assertTrue(cards.isEmpty())
        assertEquals(1, shadowOf(context as ContextWrapper).broadcastIntents.size)
    }

    @Test
    fun `notifications without an id never replace each other`() {
        post(kitty(""), kitty(""), TerminalNotification("", "a"), TerminalNotification("", "a"))
        assertEquals(4, cards.size)
    }

    @Test
    fun `each card opens its own tab`() {
        post(TerminalNotification("", "one"), tab = "one")
        post(kitty("a"), tab = "two")
        post(kitty("b"), tab = "three")
        val tabs = cards.map { it.contentIntent.saved().getStringExtra(EXTRA_TAB_ID) }
        assertEquals(setOf("one", "two", "three"), tabs.toSet())
    }

    @Test
    fun `a tap reports what the program asked for, and a dismissal only the close`() {
        post(kitty("a").copy(report = true, closeReport = true), pane = 2)
        val card = cards.single()
        val report =
            KittyReport("tab", TerminalProgram("run", TmuxPaneProcess(2, PID)), "a", activated = true, closed = true)
        assertTrue(card.contentIntent.isActivity)
        assertEquals(report, KittyReport.from(card.contentIntent.saved()))
        assertEquals(report.copy(activated = false), KittyReport.from(card.deleteIntent.saved()))
    }

    @Test
    fun `each card without an id keeps its own report`() {
        post(kitty("").copy(report = true), tab = "one")
        post(kitty("").copy(report = true), tab = "two")
        val reports = cards.mapNotNull { KittyReport.from(it.contentIntent.saved()) }
        assertEquals(setOf("one", "two"), reports.map { it.tabId }.toSet())
    }

    @Test
    fun `a tap on a card without focus reports in the background`() {
        post(kitty("a").copy(focus = false, report = true, closeReport = true))
        val card = cards.single()
        assertTrue(card.contentIntent.isBroadcast)
        assertNotEquals(card.contentIntent, card.deleteIntent)
        assertEquals(true, KittyReport.from(card.contentIntent.saved())?.activated)
        assertEquals(false, KittyReport.from(card.deleteIntent.saved())?.activated)
    }

    @Test
    fun `an update that asks for no reports drops the old ones`() {
        post(kitty("a").copy(report = true, closeReport = true), kitty("a"))
        assertNull(cards.single().deleteIntent)
        assertEquals(true, KittyReport.from(cards.single().contentIntent.saved())?.isEmpty)
    }

    @Test
    fun `a program closing its card hears of it only when it asked to`() {
        val app = shadowOf(context as ContextWrapper)
        post(kitty("quiet"), kitty("loud").copy(closeReport = true))
        post(kitty("quiet", close = true), kitty("gone", close = true))
        assertTrue(app.broadcastIntents.isEmpty())
        post(kitty("loud", close = true))
        assertEquals(
            KittyReport("tab", TerminalProgram("run"), "loud", false, true),
            KittyReport.from(app.broadcastIntents.single()),
        )
        assertTrue(cards.isEmpty())
    }

    @Test
    fun `a card goes away when its program says, and otherwise after three days`() {
        post(kitty("a").copy(expireMs = 5_000))
        assertEquals(5_000, cards.single().timeoutAfter)
        post(kitty("a"))
        assertEquals(TimeUnit.DAYS.toMillis(3), cards.single().timeoutAfter)
    }

    @Test
    fun `a card that must never expire stays longer than Android would keep it`() {
        post(kitty("a").copy(expireMs = 0))
        assertEquals(TimeUnit.DAYS.toMillis(365), cards.single().timeoutAfter)
    }

    @Test
    fun `cards show at most four a second, in order`() {
        notifier.post("tab", TerminalProgram("run"), "Tab", (1..5).map { TerminalNotification("", "$it") })
        for (shown in 1..5) {
            scope.runCurrent()
            assertEquals(
                (1..shown).map(Int::toString).toSet(),
                cards.map { it.text(NotificationCompat.EXTRA_TEXT) }.toSet(),
            )
            scope.advanceTimeBy(250)
        }
    }

    @Test
    fun `fast updates of a card end on the last one`() {
        for (step in 1..40) {
            notifier.post("tab", TerminalProgram("run"), "Tab", listOf(kitty("a", "Step $step")))
            scope.advanceTimeBy(10)
        }
        assertNotEquals("Step 40", cards.single().text(NotificationCompat.EXTRA_TEXT))
        scope.advanceUntilIdle()
        assertEquals("Step 40", cards.single().text(NotificationCompat.EXTRA_TEXT))
    }

    @Test
    fun `a card closed before it could show reports the close once`() {
        val app = shadowOf(context as ContextWrapper)
        val card = kitty("a").copy(closeReport = true)
        post(card)
        notifier.post(
            "tab",
            TerminalProgram("run"),
            "Tab",
            listOf(TerminalNotification("", "other"), card, card.copy(close = true)),
        )
        scope.advanceUntilIdle()
        assertEquals(1, app.broadcastIntents.size)
        assertEquals("other", cards.single().text(NotificationCompat.EXTRA_TEXT))
    }

    @Test
    fun `a card closed and posted again reports the close and shows`() {
        val app = shadowOf(context as ContextWrapper)
        val card = kitty("a").copy(closeReport = true)
        post(card)
        post(TerminalNotification("", "other"), card.copy(close = true), card.copy(title = "Again"))
        assertEquals(1, app.broadcastIntents.size)
        assertEquals(setOf("other", "Again"), cards.map { it.text(NotificationCompat.EXTRA_TEXT) }.toSet())
    }

    @Test
    fun `a flood keeps the latest cards and every close`() {
        post(kitty("a"))
        post(*Array(60) { TerminalNotification("", "$it") }, kitty("a", close = true))
        val titles = cards.map { it.text(NotificationCompat.EXTRA_TEXT) }
        assertTrue("59" in titles)
        assertFalse("5" in titles)
        assertFalse("Title" in titles)
    }

    private val closed: List<String?>
        get() = shadowOf(context as ContextWrapper).broadcastIntents.map { KittyReport.from(it)?.kittyId }

    @Test
    fun `a card that never shows in a flood reports the close`() {
        val flood = (1..60).map { kitty("$it").copy(closeReport = true) }
        notifier.post("tab", TerminalProgram("run"), "Tab", flood)
        assertEquals((1..15).map(Int::toString), closed)
    }

    @Test
    fun `the oldest card makes room when Android would refuse a new one`() {
        postProgress(MutableStateFlow(connected(TerminalProgress.SET, 50)))
        scope.advanceUntilIdle()
        repeat(60) {
            post(kitty("$it", title = "$it").copy(closeReport = true))
            ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        }

        assertEquals(45, cards.size)
        val texts = cards.map { it.text(NotificationCompat.EXTRA_TEXT) }
        assertTrue(texts.containsAll((16..59).map(Int::toString)))
        assertEquals((0..15).map(Int::toString), closed)
    }

    @Test
    fun `cards about to change make room too when no others can`() {
        postProgress(MutableStateFlow(connected(TerminalProgress.SET, 50)))
        val shown = (0..43).map { kitty("$it").copy(closeReport = true) }
        for (card in shown) {
            post(card)
            ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        }

        post(kitty("new"), *shown.map { it.copy(title = "Again") }.toTypedArray())

        val tags = manager.activeNotifications.map { it.tag }
        assertEquals(45, tags.size)
        assertTrue("terminal:tab:new" in tags)
        assertFalse("terminal:tab:0" in tags)
        assertEquals(listOf("0"), closed)
    }

    @Test
    fun `a card dropped before it got here reports once and takes down its last version`() {
        post(kitty("a").copy(closeReport = true))
        val dropped = TerminalNotification("", "", id = "a", close = true, closeReport = true)
        post(dropped, dropped.copy(id = ""))
        assertTrue(cards.isEmpty())
        assertEquals(listOf("a", ""), closed)
    }

    @Test
    fun `an update needs no room`() {
        repeat(45) { post(kitty("$it")) }
        post(kitty("44", title = "Again"))
        assertEquals(45, cards.size)
        assertTrue(closed.isEmpty())
    }

    @Test
    fun `a card the user doesn't allow reports the close`() {
        val card = kitty("a").copy(closeReport = true)
        shadowOf(context as ContextWrapper).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        post(card, kitty("quiet"))
        assertTrue(cards.isEmpty())
        assertEquals(listOf("a"), closed)
    }

    @Test
    fun `a card in a channel the user turned off reports the close`() {
        post(kitty("shown"))
        val channel = manager.getNotificationChannel(cards.single().channelId)
        channel.importance = NotificationManager.IMPORTANCE_NONE
        manager.createNotificationChannel(channel)
        post(kitty("a").copy(closeReport = true))
        assertEquals(listOf("a"), closed)
    }

    private fun connected(state: Int, percent: Int?) =
        SessionState(status = SessionStatus.Connected, title = "Build", progress = TerminalProgress(state, percent))

    @Test
    fun `progress shows its state and percentage quietly`() {
        val states = MutableStateFlow(connected(TerminalProgress.SET, 50))
        postProgress(states)
        scope.advanceUntilIdle()
        val card = cards.single()
        assertEquals("Tab", card.text(NotificationCompat.EXTRA_TITLE))
        assertEquals(50, card.extras.getInt(NotificationCompat.EXTRA_PROGRESS))
        assertTrue(card.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals("tab", card.contentIntent.saved().getStringExtra(EXTRA_TAB_ID))

        val texts = mapOf(
            TerminalProgress.ERROR to R.string.notification_progress_error,
            TerminalProgress.PAUSE to R.string.notification_progress_paused,
            TerminalProgress.INDETERMINATE to R.string.notification_progress_running,
        )
        for ((state, text) in texts) {
            states.value = connected(state, 50)
            scope.advanceUntilIdle()
            assertEquals(context.getString(text), cards.single().text(NotificationCompat.EXTRA_TEXT))
            val indeterminate = cards.single().extras.getBoolean(NotificationCompat.EXTRA_PROGRESS_INDETERMINATE)
            assertEquals(state == TerminalProgress.INDETERMINATE, indeterminate)
        }
    }

    @Test
    fun `the same progress reported under a new title updates its card`() {
        fun compiling(title: String, reportedUnder: String) = SessionState(
            status = SessionStatus.Connected,
            title = title,
            progress = TerminalProgress(TerminalProgress.INDETERMINATE, null, reportedUnder),
        )
        val states = MutableStateFlow(compiling("Compiling", "Compiling"))
        postProgress(states) { states.value.title.orEmpty() }
        scope.advanceUntilIdle()

        states.value = compiling("Linking", reportedUnder = "Compiling")
        scope.advanceUntilIdle()
        assertEquals("Compiling", cards.single().text(NotificationCompat.EXTRA_TITLE))

        states.value = compiling("Linking", reportedUnder = "Linking")
        scope.advanceUntilIdle()
        assertEquals("Linking", cards.single().text(NotificationCompat.EXTRA_TITLE))
    }

    @Test
    fun `an error without a percentage shows no bar`() {
        postProgress(MutableStateFlow(connected(TerminalProgress.ERROR, null)))
        scope.advanceUntilIdle()
        assertEquals(0, cards.single().extras.getInt(NotificationCompat.EXTRA_PROGRESS_MAX))
        assertFalse(cards.single().extras.getBoolean(NotificationCompat.EXTRA_PROGRESS_INDETERMINATE))
    }

    @Test
    fun `progress goes at once when it is removed, the connection drops, or the tab closes`() {
        val states = MutableStateFlow(connected(TerminalProgress.SET, 50))
        val mirror = postProgress(states)
        val shown = states.value
        for (gone in listOf(shown.copy(progress = null), shown.copy(status = SessionStatus.Reconnecting))) {
            scope.advanceUntilIdle()
            assertEquals(1, cards.size)
            states.value = gone
            scope.runCurrent()
            assertTrue(cards.isEmpty())
            states.value = shown
        }
        scope.advanceUntilIdle()
        assertEquals(1, cards.size)
        post(TerminalNotification("", "Build done"))
        mirror.cancel()
        scope.runCurrent()
        // What the program said stays until the user dismisses it.
        assertEquals("Build done", cards.single().text(NotificationCompat.EXTRA_TEXT))
    }

    @Test
    fun `a new process takes down the progress an old one left`() {
        postProgress(MutableStateFlow(connected(TerminalProgress.SET, 50)))
        post(TerminalNotification("", "Build done"))
        assertEquals(2, cards.size)

        scope.backgroundScope.launch { TerminalNotifier(context, scope).mirrorProgress(MutableStateFlow(emptyList())) }
        scope.runCurrent()

        assertEquals("Build done", cards.single().text(NotificationCompat.EXTRA_TEXT))
    }
}
