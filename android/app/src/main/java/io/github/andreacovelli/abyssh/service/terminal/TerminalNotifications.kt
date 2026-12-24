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

/** A kitty (OSC 99) notification: [close] cancels the earlier one with the same [id]. */
internal data class KittyNotification(val id: String, val title: String, val body: String, val close: Boolean) {
    companion object {
        const val REMOVE = 0
        const val SET = 1
        const val ERROR = 2
        const val INDETERMINATE = 3
        const val PAUSE = 4
    }
}

/**
 * Posts the notifications terminal programs ask for the moment they arrive, as a
 * heads-up banner over whatever is on screen — the same way desktop terminals do.
 * Every notification gets its own id, so a burst stays as several entries in the shade.
 */
internal class TerminalNotifier private constructor(private val context: Context) {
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

    /** Posts kitty notifications: [KittyNotification.close] cancels the id, the rest show as heads-up. */
    // canPost() has just checked POST_NOTIFICATIONS; lint cannot see through the helper.
    @SuppressLint("MissingPermission")
    fun postKitty(tabTitle: String?, notifications: List<KittyNotification>) {
        val manager = NotificationManagerCompat.from(context)
        if (!canPost(manager)) return
        ensureChannel(manager)
        for (notification in notifications) {
            val id = kittyNotificationId(notification.id)
            if (notification.close) {
                manager.cancel(id)
                continue
            }
            // Kitty spec: a notification without a title uses its body as the title.
            val title = when {
                notification.title.isNotBlank() -> notification.title
                notification.body.isNotBlank() -> notification.body
                else -> tabTitle?.takeIf { it.isNotBlank() } ?: context.getString(R.string.app_name)
            }
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setContentIntent(tapIntent())
            if (notification.title.isNotBlank() && notification.body.isNotBlank()) {
                builder.setContentText(notification.body)
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(notification.body))
            }
            // A repeat of the same kitty id replaces the notification on screen.
            manager.notify(id, builder.build())
        }
    }

    // Kitty ids live in their own positive id range, away from the counter ids
    // and from the negative progress ids.
    private fun kittyNotificationId(id: String): Int = ((id.hashCode() and 0x7fffffff) ushr 1) + 0x40000000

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

    private fun tapIntent(): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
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
 * then per record the close flag and the length-prefixed id, title, and body. A
 * malformed tail keeps what decoded before it.
 */
internal fun decodeKittyNotifications(bytes: ByteArray): List<KittyNotification> {
    val buffer = ByteBuffer.wrap(bytes)
    if (buffer.remaining() < Int.SIZE_BYTES) return emptyList()
    val count = buffer.int.coerceIn(0, 64)
    val result = ArrayList<KittyNotification>(count)
    repeat(count) {
        if (buffer.remaining() < 1) return result
        val close = buffer.get().toInt() == 1
        val id = readLengthPrefixed(buffer) ?: return result
        val title = readLengthPrefixed(buffer) ?: return result
        val body = readLengthPrefixed(buffer) ?: return result
        result += KittyNotification(id, title, body, close)
    }
    return result
}
