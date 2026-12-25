package io.github.andreacovelli.abyssh.service.terminal

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "NotificationQueue"

// Cards differ by tag; the sessions' own notification has none, so its id can't clash.
private const val CARD_ID = 1

// Android drops updates to an app's cards while it posts more than five a second.
private const val POST_INTERVAL_MS = 250L

// Android shows at most this many cards of one app.
private const val MAX_WAITING = 50

/**
 * Shows and takes down cards in the order they come, at a rate Android accepts. A card
 * that changes while it waits keeps its place, and only its latest version shows. Calls
 * may come from any thread.
 */
internal class NotificationQueue(private val context: Context, private val scope: CoroutineScope) {
    private sealed interface Change

    private class Show(val card: () -> Notification) : Change

    /** [unshown] is the version of the card that was still waiting, if any. */
    private class Close(val unshown: Show?) : Change

    private val manager = NotificationManagerCompat.from(context)

    // The changes to make, by tag. Its lock guards everything below and each change made.
    private val waiting = LinkedHashMap<String, Change>()
    private var draining = false

    /** Shows [card], built once its turn comes, in place of the last one with this [tag]. */
    fun show(tag: String, card: () -> Notification) = synchronized(waiting) {
        // A program that closes a card and shows it again still hears of the close.
        (waiting[tag] as? Close)?.let { takeDown(tag, it) }
        put(tag, Show(card))
    }

    /** Takes down the card [tag] for its program, which hears of it if it asked to, as when the user does. */
    fun close(tag: String) = synchronized(waiting) {
        val last = waiting[tag]
        put(tag, last as? Close ?: Close(last as? Show))
    }

    /** Takes down the card [tag] at once, telling nobody. */
    fun cancel(tag: String) = synchronized(waiting) {
        waiting -= tag
        manager.cancel(tag, CARD_ID)
    }

    private fun put(tag: String, change: Change) {
        waiting[tag] = change
        if (waiting.size > MAX_WAITING) {
            val (oldest, dropped) = waiting.entries.first().toPair()
            waiting -= oldest
            if (dropped is Close) takeDown(oldest, dropped)
        }
        if (draining) return
        draining = true
        scope.launch { drain() }
    }

    private suspend fun drain() {
        while (true) {
            val posted = synchronized(waiting) {
                val next = waiting.entries.firstOrNull()?.toPair()
                if (next == null) {
                    draining = false
                    return
                }
                val (tag, change) = next
                waiting -= tag
                when (change) {
                    is Show -> post(tag, change)

                    is Close -> {
                        takeDown(tag, change)
                        false
                    }
                }
            }
            if (posted) delay(POST_INTERVAL_MS)
        }
    }

    // Returns whether the user lets the app post. canPost() has checked POST_NOTIFICATIONS;
    // lint cannot see through the helper.
    @SuppressLint("MissingPermission")
    private fun post(tag: String, change: Show): Boolean {
        if (!canPost()) return false
        manager.notify(tag, CARD_ID, change.card())
        return true
    }

    private fun takeDown(tag: String, change: Close) {
        val card = if (change.unshown != null) {
            change.unshown.card()
        } else {
            manager.activeNotifications.firstOrNull { it.tag == tag }?.notification
        }
        // Also when Android doesn't list the card, which it does only a moment after the post.
        manager.cancel(tag, CARD_ID)
        try {
            card?.deleteIntent?.send()
        } catch (e: PendingIntent.CanceledException) {
            Log.w(TAG, "Couldn't report a closed notification", e)
        }
    }

    private fun canPost(): Boolean {
        val permissionGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        return permissionGranted && manager.areNotificationsEnabled()
    }
}
