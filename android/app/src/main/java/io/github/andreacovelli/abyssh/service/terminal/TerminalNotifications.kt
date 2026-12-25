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
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.andreacovelli.abyssh.MainActivity
import io.github.andreacovelli.abyssh.R
import java.nio.ByteBuffer

/** A text notification a terminal program asked for through OSC 9 or OSC 777. */
internal data class TerminalNotification(val title: String, val body: String)

/** The OSC 9;4 progress of a tab: state codes match [GhosttyBridge.nativePollProgress]. */
internal data class TerminalProgress(val state: Int, val percent: Int) {
    companion object {
        const val REMOVE = 0
        const val SET = 1
        const val ERROR = 2
        const val INDETERMINATE = 3
        const val PAUSE = 4
    }
}

/**
 * A kitty (OSC 99) notification: [close] cancels the earlier one with the same [id];
 * [report] asks for an activation report when it is tapped; [closeReport] asks for
 * a close report when it is dismissed; [expireMs] is the kitty w= auto-close after
 * the given number of milliseconds (0 = whatever policy the OS applies).
 */
internal data class KittyNotification(
    val id: String,
    val title: String,
    val body: String,
    val close: Boolean,
    val report: Boolean = false,
    val closeReport: Boolean = false,
    val expireMs: Long = 0,
)

/**
 * Posts the notifications terminal programs ask for the moment they arrive, as a
 * heads-up banner over whatever is on screen — the same way desktop terminals do.
 * Every notification gets its own id, so a burst stays as several entries in the shade.
 */
internal class TerminalNotifier private constructor(private val context: Context) {
    /** One pending auto-expire per notification id; replaced on a kitty id repeat. */
    private val expireHandler = Handler(Looper.getMainLooper())
    private val expireTasks = mutableMapOf<Int, Runnable>()

    /** The kitty cards each tab has on the shade, so a tab close can take
     *  them down. */
    private val kittyIdsByTab = mutableMapOf<String, MutableSet<Int>>()

    /** Shows [notifications], falling back to the [tabTitle] when a title is missing. */
    fun post(tabTitle: String?, notifications: List<TerminalNotification>) {
        for (notification in notifications) postOne(tabTitle, notification)
    }

    // canPost() has just checked POST_NOTIFICATIONS; lint cannot see through the helper.
    @SuppressLint("MissingPermission")
    private fun postOne(tabTitle: String?, notification: TerminalNotification) {
        val manager = NotificationManagerCompat.from(context)
        if (!canPost(manager)) return
        ensureChannel(manager)
        // OSC 9 carries only a message: it becomes the title, with no description.
        // OSC 777 brings a title and a body, which are shown as they are.
        val title = when {
            notification.title.isNotBlank() -> notification.title
            notification.body.isNotBlank() -> notification.body
            !tabTitle.isNullOrBlank() -> tabTitle
            else -> context.getString(R.string.app_name)
        }
        val body = notification.title.takeIf { it.isNotBlank() }?.let { notification.body }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(tapIntent())
        if (body != null) {
            builder.setContentText(body)
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }
        manager.notify(nextNotificationId.getAndIncrement(), builder.build())
    }

    /** Posts kitty notifications: [KittyNotification.close] cancels the id, the rest show as heads-up.
     *  A tap on a notification posted with a report request tells the program the kitty id. */
    // canPost() has just checked POST_NOTIFICATIONS; lint cannot see through the helper.
    @SuppressLint("MissingPermission")
    fun postKitty(tabId: String?, tabTitle: String?, notifications: List<KittyNotification>) {
        val manager = NotificationManagerCompat.from(context)
        if (!canPost(manager)) return
        ensureChannel(manager)
        for (notification in notifications) {
            val id = if (notification.id.isEmpty()) {
                // Spec: with no i key no updating may take place — every
                // unnamed notification is unique, so it gets a fresh id
                // instead of a (tab, kitty id) hash that would collide.
                nextNotificationId.getAndIncrement()
            } else {
                kittyNotificationId(tabId, notification.id)
            }
            if (notification.close) {
                cancelExpire(id)
                manager.cancel(id)
                kittyIdsByTab[tabId.orEmpty()]?.remove(id)
                continue
            }
            // Kitty spec: a notification without a title uses its body as the title.
            val title = when {
                notification.title.isNotBlank() -> notification.title
                notification.body.isNotBlank() -> notification.body
                else -> tabTitle?.takeIf { it.isNotBlank() } ?: context.getString(R.string.app_name)
            }
            val generation = KittyReportTracker.next(tabId, notification.id)
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setContentIntent(
                    if (notification.report) {
                        reportAndOpenIntent(tabId, notification.id, generation, id)
                    } else {
                        tapIntent(tabId)
                    },
                )
            if (notification.closeReport) {
                // Fires on dismissal and on tap (autoCancel); the receiver only
                // reports the latest generation of the kitty id.
                builder.setDeleteIntent(
                    kittyReportPendingIntent(
                        tabId,
                        notification.id,
                        generation,
                        id,
                        activation = false,
                    ),
                )
            }
            if (notification.title.isNotBlank() && notification.body.isNotBlank()) {
                builder.setContentText(notification.body)
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(notification.body))
            }
            // A repeat of the same kitty id replaces the notification on screen
            // and restarts its auto-expire timer.
            kittyIdsByTab.getOrPut(tabId.orEmpty()) { mutableSetOf() }.add(id)
            manager.notify(id, builder.build())
            scheduleExpire(id, notification.expireMs)
        }
    }

    /** Cancels a kitty notification when its w= auto-expire runs out; the OS
     *  policy applies when the program sent no positive w. */
    private fun scheduleExpire(id: Int, expireMs: Long) {
        cancelExpire(id)
        if (expireMs <= 0) return
        val task = Runnable {
            expireTasks.remove(id)
            NotificationManagerCompat.from(context).cancel(id)
        }
        expireTasks[id] = task
        expireHandler.postDelayed(task, expireMs)
    }

    private fun cancelExpire(id: Int) {
        expireTasks.remove(id)?.let { expireHandler.removeCallbacks(it) }
    }

    /** A closed tab takes its notifications down: the ongoing progress card,
     *  every kitty card it posted, their pending expiry timers, and its
     *  pending report generations. An ongoing card cannot be swiped away, so
     *  this hook is the only path that can take it down. */
    @Synchronized
    fun tabClosed(tabId: String) {
        val progress = progressId(tabId)
        lastProgressPercent.remove(progress)
        NotificationManagerCompat.from(context).cancel(progress)
        val cards = kittyIdsByTab.remove(tabId)
        if (cards != null) {
            for (id in cards) {
                cancelExpire(id)
                NotificationManagerCompat.from(context).cancel(id)
            }
        }
        KittyReportTracker.dropTab(tabId)
    }

    // Kitty ids map into their own positive id range — kittyNotificationId.

    /**
     * Mirrors a tab's OSC 9;4 progress as a quiet notification that updates in
     * place: progress ticks must not banner or chime. [TerminalProgress.REMOVE]
     * takes the notification down.
     */
    // canPost() has just checked POST_NOTIFICATIONS; lint cannot see through the helper.
    @SuppressLint("MissingPermission")
    @Synchronized
    fun postProgress(tabId: String, tabTitle: String?, progress: TerminalProgress) {
        val manager = NotificationManagerCompat.from(context)
        if (!canPost(manager)) return
        ensureProgressChannel(manager)
        val id = progressId(tabId)
        if (progress.state == TerminalProgress.REMOVE) {
            lastProgressPercent.remove(id)
            manager.cancel(id)
            return
        }
        if (progress.state == TerminalProgress.SET && progress.percent >= 0) {
            lastProgressPercent[id] = progress.percent
        }
        val title = tabTitle?.takeIf { it.isNotBlank() } ?: context.getString(R.string.app_name)
        val text = when (progress.state) {
            TerminalProgress.SET -> context.getString(
                R.string.notification_progress_percent,
                lastProgressPercent[id] ?: 0,
            )

            TerminalProgress.ERROR -> context.getString(R.string.notification_progress_error)

            TerminalProgress.PAUSE -> context.getString(R.string.notification_progress_paused)

            else -> context.getString(R.string.notification_progress_running)
        }
        val builder = NotificationCompat.Builder(context, PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(tapIntent())
        when (progress.state) {
            TerminalProgress.INDETERMINATE -> builder.setProgress(0, 0, true)
            else -> builder.setProgress(100, lastProgressPercent[id] ?: 0, false)
        }
        manager.notify(id, builder.build())
    }

    private fun canPost(manager: NotificationManagerCompat): Boolean {
        val permissionGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        return permissionGranted && manager.areNotificationsEnabled()
    }

    private fun tapActivityIntent(): Intent = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }

    private fun tapIntent(): PendingIntent = tapIntent(null)

    /** A tap on a card that asks for no report still surfaces the tab that
     *  posted it — focus is the kitty default action. */
    private fun tapIntent(tabId: String?): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        if (tabId == null) {
            tapActivityIntent()
        } else {
            tapActivityIntent().putExtra(KittyReportReceiver.EXTRA_TAB_ID, tabId)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Opens the app; the activity itself reports the tapped kitty id to the
     *  program — no receiver trampoline, which Android 12+ blocks. */
    private fun reportAndOpenIntent(tabId: String?, kittyId: String, generation: Int, id: Int): PendingIntent =
        PendingIntent.getActivity(
            context,
            id,
            tapActivityIntent()
                .putExtra(KittyReportReceiver.EXTRA_TAB_ID, tabId)
                .putExtra(KittyReportReceiver.EXTRA_KITTY_ID, kittyId)
                .putExtra(KittyReportReceiver.EXTRA_GENERATION, generation)
                .putExtra(KittyReportReceiver.EXTRA_ACTIVATION, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun kittyReportIntent(tabId: String?, kittyId: String, generation: Int, activation: Boolean): Intent =
        Intent(context, KittyReportReceiver::class.java)
            .setAction(KittyReportReceiver.ACTION_REPORT)
            .putExtra(KittyReportReceiver.EXTRA_TAB_ID, tabId)
            .putExtra(KittyReportReceiver.EXTRA_KITTY_ID, kittyId)
            .putExtra(KittyReportReceiver.EXTRA_GENERATION, generation)
            .putExtra(KittyReportReceiver.EXTRA_ACTIVATION, activation)

    private fun kittyReportPendingIntent(
        tabId: String?,
        kittyId: String,
        generation: Int,
        id: Int,
        activation: Boolean,
    ): PendingIntent = PendingIntent.getBroadcast(
        context,
        id,
        kittyReportIntent(tabId, kittyId, generation, activation),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun ensureChannel(manager: NotificationManagerCompat) {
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

    private fun ensureProgressChannel(manager: NotificationManagerCompat) {
        if (manager.getNotificationChannel(PROGRESS_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            PROGRESS_CHANNEL_ID,
            context.getString(R.string.notification_channel_terminal_progress),
            NotificationManager.IMPORTANCE_LOW,
        )
        channel.description = context.getString(R.string.notification_channel_terminal_progress_description)
        manager.createNotificationChannel(channel)
    }

    private val lastProgressPercent = mutableMapOf<Int, Int>()

    private fun progressId(tabId: String): Int = -(tabId.hashCode() and 0x7fffffff) - 1

    companion object {
        private const val CHANNEL_ID = "terminal_notifications_v2"
        private const val CHANNEL_ID_V1 = "terminal_notifications"
        private const val PROGRESS_CHANNEL_ID = "terminal_progress_v1"
        private val nextNotificationId = java.util.concurrent.atomic.AtomicInteger(1)

        @Volatile private var instance: TerminalNotifier? = null

        /** The app-wide singleton; notifications outlive any single tab. */
        fun getInstance(context: Context): TerminalNotifier = instance
            ?: synchronized(this) {
                instance ?: TerminalNotifier(context.applicationContext).also { instance = it }
            }
    }
}

/**
 * Decodes the buffer [GhosttyBridge.nativeDrainNotifications] returns: the count,
 * then per notification the big-endian length-prefixed UTF-8 title and body. A
 * malformed tail keeps what decoded before it.
 */
internal fun decodeTerminalNotifications(bytes: ByteArray): List<TerminalNotification> {
    val buffer = ByteBuffer.wrap(bytes)
    if (buffer.remaining() < Int.SIZE_BYTES) return emptyList()
    val count = buffer.int.coerceIn(0, 64)
    val result = ArrayList<TerminalNotification>(count)
    repeat(count) {
        val title = readLengthPrefixed(buffer) ?: return result
        val body = readLengthPrefixed(buffer) ?: return result
        result += TerminalNotification(title, body)
    }
    return result
}

private fun readLengthPrefixed(buffer: ByteBuffer): String? {
    if (buffer.remaining() < Int.SIZE_BYTES) return null
    val length = buffer.int
    if (length < 0 || length > buffer.remaining()) return null
    val chunk = ByteArray(length)
    buffer.get(chunk)
    return String(chunk, Charsets.UTF_8)
}

/**
 * Decodes the buffer [GhosttyBridge.nativeDrainKittyNotifications] returns: the count,
 * then per record the flags byte (bit 0 close request, bit 1 activation report,
 * bit 2 close report request) and the length-prefixed id, title, and body. A
 * malformed tail keeps what decoded before it.
 */
internal fun decodeKittyNotifications(bytes: ByteArray): List<KittyNotification> {
    val buffer = ByteBuffer.wrap(bytes)
    if (buffer.remaining() < Int.SIZE_BYTES) return emptyList()
    val count = buffer.int.coerceIn(0, 64)
    val result = ArrayList<KittyNotification>(count)
    repeat(count) {
        if (buffer.remaining() < 1) return result
        val flags = buffer.get().toInt()
        val id = readLengthPrefixed(buffer) ?: return result
        val title = readLengthPrefixed(buffer) ?: return result
        val body = readLengthPrefixed(buffer) ?: return result
        // The trailing auto-expire in milliseconds as a signed i32: an
        // explicit w=0 (never expire) encodes as 0, an absent w and a
        // ghostty-clamped negative encode as -1 (OS policy); neither
        // schedules a local timer. A truncated tail decodes as no timer.
        val expireMs = if (buffer.remaining() >= Int.SIZE_BYTES) buffer.int.toLong() else 0L
        result += KittyNotification(
            id,
            title,
            body,
            close = flags and 1 != 0,
            report = flags and 2 != 0,
            closeReport = flags and 4 != 0,
            expireMs = expireMs,
        )
    }
    return result
}

/**
 * Maps a tab id and a kitty id to the notification id the pair posts under:
 * its own positive range, away from the counter ids and from the negative
 * progress ids. Two tabs are two independent terminals that may legally use
 * the same kitty id, so the tab id takes part in the hash and each tab keeps
 * its own card. Only the top hash bits fold, which needs hashes 2^30 apart to
 * collide — outside the ids programs actually use.
 */
internal fun kittyNotificationId(tabId: String?, id: String): Int =
    ((tabId.orEmpty().hashCode() * 31 + id.hashCode()) and 0x3fffffff) + 0x20000000
