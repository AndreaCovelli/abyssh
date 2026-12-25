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
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalNotifierTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val notifier by lazy { TerminalNotifier(context) }

    private val cards: List<Notification> get() = manager.activeNotifications.map { it.notification }

    @Before
    fun allowNotifications() {
        shadowOf(context as ContextWrapper).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun post(
        vararg notifications: TerminalNotification,
        tab: String = "tab",
        pane: Int? = null,
        title: String? = "Tab",
    ) = notifier.post(tab, pane, title, notifications.toList())

    private fun kitty(id: String, title: String = "Title", close: Boolean = false) =
        TerminalNotification(title, "", id, close)

    private fun Notification.text(key: String): String? = extras.getCharSequence(key)?.toString()

    private fun PendingIntent.saved(): Intent = shadowOf(this).savedIntent

    @Test
    fun `an OSC 9 message is the title, with no text`() {
        post(TerminalNotification("", "Job done"))
        assertEquals("Job done", cards.single().text(NotificationCompat.EXTRA_TITLE))
        assertNull(cards.single().text(NotificationCompat.EXTRA_TEXT))
    }

    @Test
    fun `an OSC 777 notification shows its title and body`() {
        post(TerminalNotification("Done", "build finished"))
        assertEquals("Done", cards.single().text(NotificationCompat.EXTRA_TITLE))
        assertEquals("build finished", cards.single().text(NotificationCompat.EXTRA_TEXT))
    }

    @Test
    fun `a notification without text shows the tab's title, then the app's name`() {
        post(TerminalNotification("", " "))
        assertEquals("Tab", cards.single().text(NotificationCompat.EXTRA_TITLE))
        manager.cancelAll()
        post(TerminalNotification("", ""), title = null)
        assertEquals(context.getString(R.string.app_name), cards.single().text(NotificationCompat.EXTRA_TITLE))
    }

    @Test
    fun `the same id replaces the card only in its own tab and pane`() {
        post(kitty("a", "First"), kitty("a", "Second"))
        assertEquals("Second", cards.single().text(NotificationCompat.EXTRA_TITLE))
        post(kitty("a"), tab = "other")
        post(kitty("a"), pane = 1)
        post(kitty("a"), pane = 2)
        assertEquals(4, cards.size)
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
        val report = KittyReport("tab", 2, "a", activated = true, closed = true)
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
        assertEquals(KittyReport("tab", null, "loud", false, true), KittyReport.from(app.broadcastIntents.single()))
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

    private fun connected(state: Int, percent: Int) =
        SessionState(status = SessionStatus.Connected, title = "Build", progress = TerminalProgress(state, percent))

    @Test
    fun `progress shows its state and percentage quietly`() = runTest {
        val states = MutableStateFlow(connected(TerminalProgress.SET, 50))
        backgroundScope.launch { notifier.mirrorProgress("tab", states) }
        runCurrent()
        val card = cards.single()
        assertEquals("Build", card.text(NotificationCompat.EXTRA_TITLE))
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
            advanceTimeBy(501)
            assertEquals(context.getString(text), cards.single().text(NotificationCompat.EXTRA_TEXT))
            val indeterminate = cards.single().extras.getBoolean(NotificationCompat.EXTRA_PROGRESS_INDETERMINATE)
            assertEquals(state == TerminalProgress.INDETERMINATE, indeterminate)
        }
    }

    @Test
    fun `fast progress updates the card twice a second, up to the latest`() = runTest {
        val states = MutableStateFlow(connected(TerminalProgress.SET, 0))
        backgroundScope.launch { notifier.mirrorProgress("tab", states) }
        runCurrent()
        for (percent in 1..40) {
            states.value = connected(TerminalProgress.SET, percent)
            advanceTimeBy(10)
        }
        assertEquals(0, cards.single().extras.getInt(NotificationCompat.EXTRA_PROGRESS))
        advanceTimeBy(101)
        assertEquals(40, cards.single().extras.getInt(NotificationCompat.EXTRA_PROGRESS))
    }

    @Test
    fun `progress goes when it is removed, the connection drops, or the tab closes`() = runTest {
        val states = MutableStateFlow(connected(TerminalProgress.SET, 50))
        val mirror = launch { notifier.mirrorProgress("tab", states) }
        val shown = states.value
        for (gone in listOf(shown.copy(progress = null), shown.copy(status = SessionStatus.Reconnecting))) {
            runCurrent()
            assertEquals(1, cards.size)
            states.value = gone
            advanceTimeBy(501)
            assertTrue(cards.isEmpty())
            states.value = shown
            advanceTimeBy(501)
        }
        assertEquals(1, cards.size)
        post(TerminalNotification("", "Build done"))
        mirror.cancelAndJoin()
        // What the program said stays until the user dismisses it.
        assertEquals("Build done", cards.single().text(NotificationCompat.EXTRA_TITLE))
    }

    @Test
    fun `a new process takes down the progress an old one left`() = runTest {
        backgroundScope.launch { notifier.mirrorProgress("tab", MutableStateFlow(connected(TerminalProgress.SET, 50))) }
        runCurrent()
        post(TerminalNotification("", "Build done"))
        assertEquals(2, cards.size)

        TerminalNotifier(context)

        assertFalse(cards.single().text(NotificationCompat.EXTRA_TITLE) == "Build")
    }
}
