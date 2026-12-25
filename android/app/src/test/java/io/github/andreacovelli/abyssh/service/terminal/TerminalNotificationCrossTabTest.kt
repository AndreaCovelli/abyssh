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

/** Reproductions for the demo-zig-burst review findings that need a real
 *  notification manager: the cross-tab id sharing and the tab-close gap. */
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
        // No code path ties a tab close to the notifier today: removeTab and
        // dispose touch no notifier API, and an ongoing card cannot be swiped
        // away. This assert states the invariant a close hook must create.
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
    fun `a tap without a=report opens no specific tab - focus is unimplemented`() {
        notifier.postKitty("tab-d", "Tab D", listOf(KittyNotification("dup-4", "Plain", "", close = false)))
        val saved = shadowOf(manager.activeNotifications[0].notification.contentIntent).getSavedIntent()
        // Focus is the kitty default action: a tap must surface the tab that
        // posted the notification; today the intent selects no tab at all.
        assertTrue(saved.hasExtra(KittyReportReceiver.EXTRA_TAB_ID))
    }
}
