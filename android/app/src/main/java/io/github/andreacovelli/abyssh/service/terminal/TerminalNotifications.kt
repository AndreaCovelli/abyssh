package io.github.andreacovelli.abyssh.service.terminal

import android.Manifest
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

    private fun postOne(tabTitle: String?, notification: TerminalNotification) {
        val manager = NotificationManagerCompat.from(context)
        val notificationPermissionGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        if (!notificationPermissionGranted || !manager.areNotificationsEnabled()) return
        ensureChannel(manager)
        val tapIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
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
            .setContentIntent(tapIntent)
        if (body != null) {
            builder.setContentText(body)
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }
        manager.notify(nextNotificationId.getAndIncrement(), builder.build())
    }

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

    companion object {
        private const val CHANNEL_ID = "terminal_notifications_v2"
        private const val CHANNEL_ID_V1 = "terminal_notifications"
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
