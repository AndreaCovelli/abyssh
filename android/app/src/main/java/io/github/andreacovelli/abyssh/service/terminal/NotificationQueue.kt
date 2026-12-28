package io.github.andreacovelli.abyssh.service.terminal

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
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

// Android silently refuses an app's cards past the 50th. The margin is for the summaries it
// adds itself, and for a card it lists only a moment after the post.
private const val MAX_CARDS = 45

/**
 * Shows and takes down cards in the order they come, at a rate Android accepts. A card
 * that changes while it waits keeps its place, and only its latest version shows, which
 * alerts if any version it replaced would have. When there are too many, the oldest makes
 * room, unless it is ongoing. A card that goes away or never shows sends its delete intent,
 * so its program doesn't wait for it. Calls may come from any thread but the main one, and
 * [scope] must not run on it either: each waits for Android's notification service, which
 * holds back a program that floods it.
 */
internal class NotificationQueue(private val context: Context, private val scope: CoroutineScope) {
    private sealed interface Change

    private class Show(val ongoing: Boolean, val silent: Boolean, val card: () -> Notification) : Change

    /** [unshown] is the version of the card that was still waiting, if any. */
    private class Close(val unshown: Show?) : Change

    private val manager = NotificationManagerCompat.from(context)

    // The changes to make, by tag. Its lock guards everything below and each change made.
    private val waiting = LinkedHashMap<String, Change>()
    private var draining = false

    /**
     * Shows [card], built once its turn comes, in place of the last one with this [tag].
     * An [ongoing] card never makes room for others. [card] is told whether to be silent: a
     * [silent] one still alerts in place of a waiting one that would have.
     */
    fun show(tag: String, ongoing: Boolean = false, silent: Boolean = false, card: (silent: Boolean) -> Notification) =
        synchronized(waiting) {
            // A program that closes a card and shows it again still hears of the close.
            (waiting[tag] as? Close)?.let { takeDown(tag, it) }
            val replacesAlert = (waiting[tag] as? Show)?.silent == false
            val staysSilent = silent && !replacesAlert
            put(tag, Show(ongoing, staysSilent) { card(staysSilent) })
        }

    /** Takes down the card [tag] for its program, which hears of it if it asked to, as when the user does. */
    fun close(tag: String) = synchronized(waiting) {
        put(tag, closing(waiting[tag]))
    }

    /** Closes the card [tag] as [close] does, in place of showing [card], its next version. */
    fun drop(tag: String, card: (silent: Boolean) -> Notification) = synchronized(waiting) {
        show(tag, card = card)
        close(tag)
    }

    /** Takes down the card [tag] at once, telling nobody. */
    fun cancel(tag: String) = synchronized(waiting) {
        waiting -= tag
        manager.cancel(tag, CARD_ID)
    }

    /** The close of a card whose last change is still [waiting], if any. */
    private fun closing(waiting: Change?): Close = waiting as? Close ?: Close(waiting as? Show)

    private fun put(tag: String, change: Change) {
        waiting[tag] = change
        val droppable = waiting.entries.filter { (it.value as? Show)?.ongoing != true }
        if (droppable.size > MAX_CARDS) {
            val (oldest, dropped) = droppable.first().toPair()
            waiting -= oldest
            takeDown(oldest, closing(dropped))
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

    // Returns whether the card shows. canPost() has checked POST_NOTIFICATIONS; lint cannot
    // see through the helper.
    @SuppressLint("MissingPermission")
    private fun post(tag: String, change: Show): Boolean {
        val card = change.card()
        if (!canPost(card)) {
            reportClosed(card)
            return false
        }
        makeRoom(tag)
        manager.notify(tag, CARD_ID, card)
        return true
    }

    /**
     * Takes down the oldest cards while Android would refuse a new one, [tag]. Those about to
     * change go last, together with the change.
     */
    private fun makeRoom(tag: String) {
        val shown = manager.activeNotifications
        if (shown.any { it.tag == tag }) return
        shown.filter { it.tag != null && it.id == CARD_ID && !it.isOngoing }
            .sortedWith(compareBy({ it.tag in waiting }, { it.postTime }))
            .take((shown.size - MAX_CARDS + 1).coerceAtLeast(0))
            .forEach { takeDown(it.tag, closing(waiting.remove(it.tag))) }
    }

    private fun takeDown(tag: String, change: Close) {
        val card = if (change.unshown != null) {
            change.unshown.card()
        } else {
            manager.activeNotifications.firstOrNull { it.tag == tag }?.notification
        }
        // Also when Android doesn't list the card, which it does only a moment after the post.
        manager.cancel(tag, CARD_ID)
        card?.let(::reportClosed)
    }

    private fun reportClosed(card: Notification) {
        try {
            card.deleteIntent?.send()
        } catch (e: PendingIntent.CanceledException) {
            Log.w(TAG, "Couldn't report a closed notification", e)
        }
    }

    /** Whether the user lets the app show [card], whose channel must exist. */
    private fun canPost(card: Notification): Boolean {
        val permissionGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        return permissionGranted && manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(card.channelId)?.importance != NotificationManager.IMPORTANCE_NONE
    }
}
