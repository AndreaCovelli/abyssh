package io.github.andreacovelli.abyssh.service.terminal

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.R
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Pins the OSC 9/777 card fallback chain and the OSC 9;4 progress card
 *  rendering the conformance audit accepted: progress cards are quiet and
 *  keep the last SET percent through error/pause, the OSC 9 message becomes
 *  the card title, and OSC 777 title/body show as they are. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalOscNotificationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val notifier = TerminalNotifier.getInstance(context)
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUpNotificationAccess() {
        shadowOf(context as ContextWrapper).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.cancelAll()
    }

    @Test
    fun `an error progress keeps the last set percent on the bar`() {
        notifier.postProgress("tab-e", "Build", TerminalProgress(TerminalProgress.SET, 50))
        notifier.postProgress("tab-e", "Build", TerminalProgress(TerminalProgress.ERROR, -1))
        assertEquals(1, manager.activeNotifications.size)
        val card = manager.activeNotifications[0].notification
        assertEquals(
            context.getString(R.string.notification_progress_error),
            card.extras.getCharSequence(NotificationCompat.EXTRA_TEXT),
        )
        assertEquals(50, card.extras.getInt(NotificationCompat.EXTRA_PROGRESS))
        assertEquals(false, card.extras.getBoolean(NotificationCompat.EXTRA_PROGRESS_INDETERMINATE))
    }

    @Test
    fun `a paused progress keeps the last set percent even when a percent rides`() {
        // Accepted by the audit: pause does not retune the bar, it recolors
        // the one the program already drew.
        notifier.postProgress("tab-p", "Sync", TerminalProgress(TerminalProgress.SET, 50))
        notifier.postProgress("tab-p", "Sync", TerminalProgress(TerminalProgress.PAUSE, 25))
        val card = manager.activeNotifications[0].notification
        assertEquals(
            context.getString(R.string.notification_progress_paused),
            card.extras.getCharSequence(NotificationCompat.EXTRA_TEXT),
        )
        assertEquals(50, card.extras.getInt(NotificationCompat.EXTRA_PROGRESS))
    }

    @Test
    fun `an indeterminate progress renders the indeterminate running card`() {
        notifier.postProgress("tab-i", "Watch", TerminalProgress(TerminalProgress.INDETERMINATE, -1))
        val card = manager.activeNotifications[0].notification
        assertEquals(true, card.extras.getBoolean(NotificationCompat.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(
            context.getString(R.string.notification_progress_running),
            card.extras.getCharSequence(NotificationCompat.EXTRA_TEXT),
        )
    }

    @Test
    fun `a set progress without a percent renders zero instead of crashing`() {
        notifier.postProgress("tab-s", "Build", TerminalProgress(TerminalProgress.SET, -1))
        val card = manager.activeNotifications[0].notification
        assertEquals(
            context.getString(R.string.notification_progress_percent, 0),
            card.extras.getCharSequence(NotificationCompat.EXTRA_TEXT),
        )
        assertEquals(0, card.extras.getInt(NotificationCompat.EXTRA_PROGRESS))
    }

    @Test
    fun `an osc 9 card shows its message as the title with no body`() {
        // OSC 9 carries only a message: it becomes the title, no description.
        notifier.post("Tab", listOf(TerminalNotification("", "Job done")))
        val card = manager.activeNotifications[0].notification
        assertEquals("Job done", card.extras.getCharSequence(NotificationCompat.EXTRA_TITLE))
        assertEquals(null, card.extras.getCharSequence(NotificationCompat.EXTRA_TEXT))
    }

    @Test
    fun `an osc 777 card shows title and body as they are`() {
        notifier.post("Tab", listOf(TerminalNotification("Done", "build finished")))
        val card = manager.activeNotifications[0].notification
        assertEquals("Done", card.extras.getCharSequence(NotificationCompat.EXTRA_TITLE))
        assertEquals("build finished", card.extras.getCharSequence(NotificationCompat.EXTRA_TEXT))
    }

    @Test
    fun `a blank osc 777 title lifts the body into the title`() {
        // Accepted by the audit: Android cards effectively require a title,
        // so a blank title collapses into the body instead of posting an
        // untitled card.
        notifier.post("Tab", listOf(TerminalNotification("  ", "body text")))
        val card = manager.activeNotifications[0].notification
        assertEquals("body text", card.extras.getCharSequence(NotificationCompat.EXTRA_TITLE))
        assertEquals(null, card.extras.getCharSequence(NotificationCompat.EXTRA_TEXT))
    }

    @Test
    fun `a blank card falls back to the tab title and then the app name`() {
        notifier.post("Tab T", listOf(TerminalNotification("", "")))
        assertEquals(
            "Tab T",
            manager.activeNotifications[0].notification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE),
        )
        manager.cancelAll()
        notifier.post(null, listOf(TerminalNotification("", "")))
        assertEquals(
            context.getString(R.string.app_name),
            manager.activeNotifications[0].notification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE),
        )
    }
}
