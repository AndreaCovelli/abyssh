package io.github.andreacovelli.abyssh.service.terminal

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** Pins the cross-tab notification behavior: per-tab id identity, per-tab
 *  expiry, the tab-close hook, and focus on tap. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalNotificationCrossTabTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val notifier = TerminalNotifier.getInstance(context)
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUpNotificationAccess() {
        shadowOf(context as ContextWrapper).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.cancelAll()
    }

    @Test
    fun `the same kitty id in two tabs keeps two notifications`() {
        // Two tabs are two independent terminals; the same kitty id in both is
        // legal, and each tab's card must survive the other tab's post.
        notifier.postKitty("tab-a", "Tab A", listOf(KittyNotification("dup-1", "Build A", "", close = false)))
        notifier.postKitty("tab-b", "Tab B", listOf(KittyNotification("dup-1", "Build B", "", close = false)))
        assertEquals(2, manager.activeNotifications.size)
    }

    @Test
    fun `a w= repost from a second tab must not cancel the first tab's expiry`() {
        notifier.postKitty(
            "tab-a",
            "Tab A",
            listOf(KittyNotification("dup-2", "Slow", "", close = false, expireMs = 5_000)),
        )
        notifier.postKitty(
            "tab-b",
            "Tab B",
            listOf(KittyNotification("dup-2", "Fast", "", close = false, expireMs = 100)),
        )
        // Runs only the nearest queued expiry — the 100 ms one from tab B; tab
        // A's 5 s window has not run out yet, so its card must still be up.
        ShadowLooper.runMainLooperOneTask()
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun `closing a tab takes its progress notification down`() {
        notifier.postProgress("tab-9", "Build", TerminalProgress(TerminalProgress.SET, 50))
        assertEquals(1, manager.activeNotifications.size)
        // The close hook below is what removeTab calls: an ongoing card
        // cannot be swiped away, so only the hook can take the card down.
        notifier.tabClosed("tab-9")
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun `closing a tab takes its kitty cards down`() {
        // tabClosed takes the closed tab's kitty cards down the same way as
        // its progress card, and cancels their expiry timers in the same
        // hook, so nothing of the tab is left on the shade.
        notifier.postKitty(
            "tab-k",
            "Tab K",
            listOf(KittyNotification("k-1", "Built", "", close = false, expireMs = 5_000)),
        )
        assertEquals(1, manager.activeNotifications.size)
        notifier.tabClosed("tab-k")
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun `a tap card wires activation through the activity and close through deleteIntent`() {
        notifier.postKitty(
            "tab-c",
            "Tab C",
            listOf(KittyNotification("dup-3", "Both", "", close = false, report = true, closeReport = true)),
        )
        val card = manager.activeNotifications[0].notification
        assertTrue(card.flags and Notification.FLAG_AUTO_CANCEL != 0)
        val content = shadowOf(card.contentIntent).getSavedIntent()
        assertTrue(content.getBooleanExtra(KittyReportReceiver.EXTRA_ACTIVATION, false))
        val delete = shadowOf(card.deleteIntent).getSavedIntent()
        assertFalse(delete.getBooleanExtra(KittyReportReceiver.EXTRA_ACTIVATION, true))
        // The kitty spec requires both reports on a tap of an a=report+c=1
        // card. The close leg rides deleteIntent here, and the Android docs
        // limit deleteIntent to "Clear All" and swiping — whether a tap with
        // autoCancel fires it is undocumented and needs an emulator check.
    }

    @Test
    fun `unnamed notifications are always unique (spec)`() {
        // Spec: "if no i key is specified, no updating must take place" —
        // two unnamed notifications are two unique cards, never a replace.
        notifier.postKitty("tab-u", "Tab U", listOf(KittyNotification("", "First", "", close = false)))
        notifier.postKitty("tab-u", "Tab U", listOf(KittyNotification("", "Second", "", close = false)))
        assertEquals(2, manager.activeNotifications.size)
    }

    @Test
    fun `a repeat of the same kitty id in one tab replaces the card`() {
        // Spec: updating is a post with the same i; the card is replaced on
        // screen, not stacked.
        notifier.postKitty("tab-r", "Tab R", listOf(KittyNotification("rep-1", "First", "", close = false)))
        notifier.postKitty("tab-r", "Tab R", listOf(KittyNotification("rep-1", "Second", "", close = false)))
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun `a tap without a=report opens the posting tab (focus)`() {
        notifier.postKitty("tab-d", "Tab D", listOf(KittyNotification("dup-4", "Plain", "", close = false)))
        val saved = shadowOf(manager.activeNotifications[0].notification.contentIntent).getSavedIntent()
        // Focus is the kitty default action: a tap surfaces the tab that
        // posted the notification.
        assertTrue(saved.hasExtra(KittyReportReceiver.EXTRA_TAB_ID))
    }
}
