package io.github.andreacovelli.abyssh.service.terminal

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.andreacovelli.abyssh.MainActivity
import io.github.andreacovelli.abyssh.R
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

private const val TAG = "TerminalNotifier"

private const val CHANNEL_ID = "terminal_notifications_v2"
private const val CHANNEL_ID_V1 = "terminal_notifications"
private const val PROGRESS_CHANNEL_ID = "terminal_progress_v1"

// Cards differ by tag; the sessions' own notification has none, so its id can't clash.
private const val CARD_ID = 1

private const val ACTION_TAPPED = "io.github.andreacovelli.abyssh.action.KITTY_TAPPED"
private const val ACTION_CLOSED = "io.github.andreacovelli.abyssh.action.KITTY_CLOSED"

// How long a card stays when its program sets no limit, as on Android 15 and later. Before
// that, a card posted again without a timeout still went away at its earlier one.
private val DEFAULT_TIMEOUT_MS = TimeUnit.DAYS.toMillis(3)

// Android drops a package's notification updates above five a second.
private const val PROGRESS_INTERVAL_MS = 500L

/**
 * Posts the notifications terminal programs ask for the moment they arrive, as a
 * heads-up banner over whatever is on screen, the same way desktop terminals do, and
 * mirrors the progress they report. Android tells the cards apart by tag, so this keeps
 * no state of its own: a kitty id names one card per tab and pane, and a notification
 * without an id always gets a new card.
 */
internal class TerminalNotifier(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    init {
        // An ongoing card outlives the process that would have updated it.
        manager.activeNotifications
            .filter { it.notification.channelId == PROGRESS_CHANNEL_ID }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    /**
     * Shows [alerts] from tab [tabId], and pane [paneId] when it shows a tmux window. One
     * without any text shows the [tabTitle].
     */
    fun post(tabId: String, paneId: Int?, tabTitle: String?, alerts: List<TerminalAlert>) {
        if (!canPost()) return
        ensureChannel()
        for (alert in alerts) {
            when (alert) {
                is TerminalNotification -> {
                    val tag = UUID.randomUUID().toString()
                    show(tag, card(alert.title, alert.body, tabTitle).setContentIntent(openTab(tag, tabId)))
                }

                is KittyNotification -> if (alert.close) {
                    close(kittyTag(tabId, paneId, alert.id))
                } else {
                    postKitty(tabId, paneId, tabTitle, alert)
                }
            }
        }
    }

    private fun postKitty(tabId: String, paneId: Int?, tabTitle: String?, alert: KittyNotification) {
        // Per the kitty protocol, only a notification with an id can be updated.
        val tag = if (alert.id.isEmpty()) UUID.randomUUID().toString() else kittyTag(tabId, paneId, alert.id)
        // A tap also takes the card away, but Android reports only other ways to close one
        // through the delete intent, so the tap reports both.
        val tapped = KittyReport(tabId, paneId, alert.id, activated = alert.report, closed = alert.closeReport)
        val card = card(alert.title, alert.body, tabTitle)
            .setContentIntent(if (alert.focus) openTab(tag, tabId, tapped) else report(ACTION_TAPPED, tag, tapped))
        if (alert.closeReport) card.setDeleteIntent(report(ACTION_CLOSED, tag, tapped.copy(activated = false)))
        if (alert.expireMs > 0) card.setTimeoutAfter(alert.expireMs)
        show(tag, card)
    }

    /** Takes down the card [tag] for its program, which hears of it if it asked to, as when the user does. */
    private fun close(tag: String) {
        val card = manager.activeNotifications.firstOrNull { it.tag == tag } ?: return
        manager.cancel(tag, card.id)
        try {
            card.notification.deleteIntent?.send()
        } catch (e: PendingIntent.CanceledException) {
            Log.w(TAG, "Couldn't report a closed notification", e)
        }
    }

    /**
     * Shows the progress of each of the [tabs] as a card while the tab is connected, until
     * the tab closes. Never returns.
     */
    suspend fun mirrorProgress(tabs: Flow<List<TabSession>>) = coroutineScope {
        val mirrors = mutableMapOf<String, Job>()
        tabs.collect { open ->
            (mirrors.keys - open.map { it.id }.toSet()).forEach { closed -> mirrors.remove(closed)?.cancel() }
            open.filter { it.id !in mirrors }.forEach { tab ->
                mirrors[tab.id] = launch { mirrorProgress(tab.id, tab.sessionState) }
            }
        }
    }

    /** Mirrors the progress in [states], the state of tab [tabId], and takes the card down when cancelled. */
    suspend fun mirrorProgress(tabId: String, states: Flow<SessionState>) {
        val tag = "progress:$tabId"
        try {
            states.distinctUntilChangedBy { it.shownProgress }.collect { state ->
                val progress = state.shownProgress
                if (progress == null) {
                    manager.cancel(tag, CARD_ID)
                } else {
                    postProgress(tag, tabId, state.title, progress)
                }
                // The states are conflated, so the next one is the latest by then.
                delay(PROGRESS_INTERVAL_MS)
            }
        } finally {
            manager.cancel(tag, CARD_ID)
        }
    }

    /** Shows [progress] quietly: ticks must not banner or chime. */
    private fun postProgress(tag: String, tabId: String, tabTitle: String?, progress: TerminalProgress) {
        if (!canPost()) return
        ensureProgressChannel()
        val text = when (progress.state) {
            TerminalProgress.SET -> context.getString(R.string.notification_progress_percent, progress.percent)
            TerminalProgress.ERROR -> context.getString(R.string.notification_progress_error)
            TerminalProgress.PAUSE -> context.getString(R.string.notification_progress_paused)
            else -> context.getString(R.string.notification_progress_running)
        }
        val card = NotificationCompat.Builder(context, PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(tabTitle?.takeIf { it.isNotBlank() } ?: context.getString(R.string.app_name))
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openTab(tag, tabId))
        if (progress.state == TerminalProgress.INDETERMINATE) {
            card.setProgress(0, 0, true)
        } else {
            card.setProgress(100, progress.percent, false)
        }
        show(tag, card)
    }

    /** A card with [title] and [body]; a missing title falls back to the body, then to [tabTitle]. */
    private fun card(title: String, body: String, tabTitle: String?): NotificationCompat.Builder {
        val shownTitle = listOf(title, body, tabTitle.orEmpty()).firstOrNull { it.isNotBlank() }
        val card = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(shownTitle ?: context.getString(R.string.app_name))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setTimeoutAfter(DEFAULT_TIMEOUT_MS)
        if (title.isNotBlank() && body.isNotBlank()) {
            card.setContentText(body)
            card.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }
        return card
    }

    // canPost() has checked POST_NOTIFICATIONS; lint cannot see through the helper.
    @SuppressLint("MissingPermission")
    private fun show(tag: String, card: NotificationCompat.Builder) = manager.notify(tag, CARD_ID, card.build())

    private fun canPost(): Boolean {
        val permissionGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        return permissionGranted && manager.areNotificationsEnabled()
    }

    private fun kittyTag(tabId: String, paneId: Int?, kittyId: String): String = "kitty:$tabId:${paneId ?: ""}:$kittyId"

    /**
     * Opens tab [tabId]. The activity sends [report] itself, since Android blocks a
     * receiver that opens an activity. The [tag] keeps one card's intent apart from another's.
     */
    private fun openTab(tag: String, tabId: String, report: KittyReport? = null): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setIdentifier(tag)
            .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_TAB_ID, tabId)
        report?.putInto(intent)
        return PendingIntent.getActivity(context, 0, intent, PENDING_INTENT_FLAGS)
    }

    private fun report(action: String, tag: String, report: KittyReport): PendingIntent {
        val intent = Intent(context, KittyReportReceiver::class.java).setAction(action).setIdentifier(tag)
        return PendingIntent.getBroadcast(context, 0, report.putInto(intent), PENDING_INTENT_FLAGS)
    }

    private fun ensureChannel() {
        // The system freezes a channel's importance at creation, so a new id is
        // the only way to move the channel up to heads-up level.
        manager.deleteNotificationChannel(CHANNEL_ID_V1)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_terminal),
            NotificationManager.IMPORTANCE_HIGH,
        )
        channel.description = context.getString(R.string.notification_channel_terminal_description)
        manager.createNotificationChannel(channel)
    }

    private fun ensureProgressChannel() {
        if (manager.getNotificationChannel(PROGRESS_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            PROGRESS_CHANNEL_ID,
            context.getString(R.string.notification_channel_terminal_progress),
            NotificationManager.IMPORTANCE_LOW,
        )
        channel.description = context.getString(R.string.notification_channel_terminal_progress_description)
        manager.createNotificationChannel(channel)
    }

    private companion object {
        const val PENDING_INTENT_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    }
}

/** The progress to show for the tab: none while it isn't connected, when nothing updates it. */
private val SessionState.shownProgress: TerminalProgress?
    get() = progress.takeIf { status == SessionStatus.Connected }
