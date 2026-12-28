package io.github.andreacovelli.abyssh.service.terminal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.andreacovelli.abyssh.MainActivity
import io.github.andreacovelli.abyssh.R
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

private const val CHANNEL_ID = "terminal_notifications"
private const val PROGRESS_CHANNEL_ID = "terminal_progress"

private const val ACTION_TAPPED = "io.github.andreacovelli.abyssh.action.KITTY_TAPPED"
private const val ACTION_CLOSED = "io.github.andreacovelli.abyssh.action.KITTY_CLOSED"

// How long a card stays when its program sets no limit, as on Android 15 and later. Before
// that, a card posted again without a timeout still went away at its earlier one.
private val DEFAULT_TIMEOUT_MS = TimeUnit.DAYS.toMillis(3)

// For a card that must never expire, since without a timeout Android would set its own.
private val NEVER_TIMEOUT_MS = TimeUnit.DAYS.toMillis(365)

/**
 * Posts the notifications terminal programs ask for and mirrors the progress they report.
 * Android tells the cards apart by tag: a kitty id names one card per tab, or per tmux
 * pane, which can move to another tab's window, and a notification without an id always
 * gets a new card. Calls, and [scope], must stay off the main thread, as for
 * [NotificationQueue].
 */
internal class TerminalNotifier(private val context: Context, scope: CoroutineScope) {
    private val manager = NotificationManagerCompat.from(context)
    private val queue = NotificationQueue(context, scope)

    /**
     * Shows the [notifications] that [program] posted in tab [tabId], and takes down those
     * they close. [tabTitle] heads the cards with a single text.
     */
    fun post(tabId: String, program: TerminalProgram, tabTitle: String, notifications: List<TerminalNotification>) {
        val source = program.pane?.let { "${program.runId}:%${it.paneId}" } ?: tabId
        for (notification in notifications) {
            // Per the kitty protocol, only a notification with an id can be updated.
            val key = notification.id.ifEmpty { UUID.randomUUID().toString() }
            val tag = "terminal:$source:$key"
            // A tap also takes the card away, but Android reports only other ways to close
            // one through the delete intent, so the tap reports both.
            val tapped = KittyReport(
                tabId = tabId,
                program = program,
                kittyId = notification.id,
                activated = notification.report,
                closed = notification.closeReport,
            )
            val card = { silent: Boolean -> card(tag, tabTitle, notification, tapped, silent) }
            when {
                !notification.close -> queue.show(tag, silent = notification.silent, card = card)

                // Stands for a card dropped in a flood, which the queue needs for its report.
                notification.closeReport -> queue.drop(tag, card)

                else -> queue.close(tag)
            }
        }
    }

    /**
     * Shows the progress of each of the [tabs] as a card while the tab is connected, until
     * the tab closes, once it has taken down the cards that an earlier process left. Never returns.
     */
    suspend fun mirrorProgress(tabs: StateFlow<List<TabSession>>): Nothing = coroutineScope {
        // An ongoing card outlives the process that would have updated it.
        manager.activeNotifications
            .filter { it.notification.channelId == PROGRESS_CHANNEL_ID }
            .forEach { manager.cancel(it.tag, it.id) }
        val mirrors = mutableMapOf<String, Job>()
        tabs.collect { open ->
            (mirrors.keys - open.map { it.id }.toSet()).forEach { closed -> mirrors.remove(closed)?.cancel() }
            open.filter { it.id !in mirrors }.forEach { tab ->
                mirrors[tab.id] = launch { mirrorProgress(tab.id, tab.sessionState) { tab.cardTitle(tabs.value) } }
            }
        }
    }

    /** Mirrors the progress in [states], the state of tab [tabId], and takes the card down when cancelled. */
    suspend fun mirrorProgress(tabId: String, states: Flow<SessionState>, tabTitle: () -> String) {
        val tag = "progress:$tabId"
        try {
            states.distinctUntilChangedBy { it.shownProgress }.collect { state ->
                val progress = state.shownProgress
                if (progress == null) {
                    queue.cancel(tag)
                } else {
                    queue.show(tag, ongoing = true) { progressCard(tag, tabId, tabTitle(), progress) }
                }
            }
        } finally {
            queue.cancel(tag)
        }
    }

    /** Shows [progress] quietly: ticks must not banner or chime. */
    private fun progressCard(tag: String, tabId: String, tabTitle: String, progress: TerminalProgress): Notification {
        ensureProgressChannel()
        val text = when (progress.state) {
            TerminalProgress.SET -> context.getString(R.string.notification_progress_percent, progress.percent)
            TerminalProgress.ERROR -> context.getString(R.string.notification_progress_error)
            TerminalProgress.PAUSE -> context.getString(R.string.notification_progress_paused)
            else -> context.getString(R.string.notification_progress_running)
        }
        val card = NotificationCompat.Builder(context, PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(tabTitle)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openTab(tag, tabId))
        if (progress.state == TerminalProgress.INDETERMINATE) {
            card.setProgress(0, 0, true)
        } else if (progress.percent != null) {
            card.setProgress(100, progress.percent, false)
        }
        return card.build()
    }

    /**
     * The card of [notification]. Android cuts a title off after a line, so a notification
     * with only one text shows it below [tabTitle], where it can expand. The queue decides
     * whether it is [silent].
     */
    private fun card(
        tag: String,
        tabTitle: String,
        notification: TerminalNotification,
        tapped: KittyReport,
        silent: Boolean,
    ): Notification {
        ensureChannel()
        val texts = listOf(notification.title, notification.body).filter { it.isNotBlank() }
        val card = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSilent(silent)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (texts.size == 2) notification.title else tabTitle)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setTimeoutAfter(
                when {
                    notification.expireMs > 0 -> notification.expireMs.toLong()
                    notification.expireMs == 0 -> NEVER_TIMEOUT_MS
                    else -> DEFAULT_TIMEOUT_MS
                },
            )
            .setContentIntent(
                if (notification.focus) openTab(tag, tapped.tabId, tapped) else report(ACTION_TAPPED, tag, tapped),
            )
        if (notification.closeReport) card.setDeleteIntent(report(ACTION_CLOSED, tag, tapped.copy(activated = false)))
        texts.lastOrNull()?.let { card.setContentText(it).setStyle(NotificationCompat.BigTextStyle().bigText(it)) }
        return card.build()
    }

    /**
     * Opens tab [tabId]. The activity sends [report] itself once the tab opens, since Android
     * blocks a receiver that opens an activity. The [tag] keeps one card's intent apart from
     * another's.
     */
    private fun openTab(tag: String, tabId: String, report: KittyReport? = null): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setIdentifier(tag)
            .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        NotificationTap(tabId, report).putInto(intent)
        return PendingIntent.getActivity(context, 0, intent, PENDING_INTENT_FLAGS)
    }

    private fun report(action: String, tag: String, report: KittyReport): PendingIntent {
        val intent = Intent(context, KittyReportReceiver::class.java).setAction(action).setIdentifier(tag)
        return PendingIntent.getBroadcast(context, 0, report.putInto(intent), PENDING_INTENT_FLAGS)
    }

    private fun ensureChannel() {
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
