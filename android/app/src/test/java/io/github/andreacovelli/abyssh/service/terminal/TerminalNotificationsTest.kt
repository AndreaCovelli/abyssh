package io.github.andreacovelli.abyssh.service.terminal

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalNotificationsTest {
    private val named = TerminalNotification("Готово", "сборка ✅", id = "a", report = true, closeReport = true)

    /** What the native side sends for [notifications]. */
    private fun encode(vararg notifications: TerminalNotification): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        out.writeInt(notifications.size)
        for (notification in notifications) {
            val flags = listOf(
                notification.close,
                notification.report,
                notification.closeReport,
                !notification.focus,
            )
            out.writeByte(flags.withIndex().sumOf { (bit, set) -> if (set) 1 shl bit else 0 })
            for (text in listOf(notification.id, notification.title, notification.body)) {
                out.writeInt(text.toByteArray().size)
                out.write(text.toByteArray())
            }
            out.writeInt(notification.expireMs)
        }
        return bytes.toByteArray()
    }

    @Test
    fun `reads the bytes the native side writes`() {
        val bytes = "00000001" + "0a" + "00000001" + "61" + "00000002" + "4869" + "00000000" + "00000bb8"
        val expected = TerminalNotification("Hi", "", id = "a", report = true, focus = false, expireMs = 3000)
        assertEquals(listOf(expected), decodeTerminalNotifications(bytes.hexToByteArray()))
    }

    @Test
    fun `decodes every option of each notification in order`() {
        val notifications = arrayOf(
            TerminalNotification("", "OSC 9 body"),
            named,
            TerminalNotification("", "", id = "a", close = true),
            TerminalNotification("T", "", focus = false, expireMs = 0),
        )
        assertEquals(notifications.toList(), decodeTerminalNotifications(encode(*notifications)))
    }

    @Test
    fun `a buffer cut anywhere keeps the whole notifications before the cut`() {
        val first = encode(named)
        val both = encode(named, named)
        for (size in both.indices) {
            val expected = if (size < first.size) emptyList() else listOf(named)
            assertEquals("cut to $size bytes", expected, decodeTerminalNotifications(both.copyOf(size)))
        }
    }

    @Test
    fun `an impossible count or length stops the decode`() {
        for (bytes in listOf("ffffffff", "7fffffff", "00000001" + "00" + "ffffffff", "00000001" + "00" + "7fffffff")) {
            assertEquals(emptyList<TerminalNotification>(), decodeTerminalNotifications(bytes.hexToByteArray()))
        }
    }

    @Test
    fun `only a set report moves the progress`() {
        val set = TerminalProgress.next(null, TerminalProgress.SET, 50)
        assertEquals(TerminalProgress(TerminalProgress.SET, 50), set)
        assertEquals(
            TerminalProgress(TerminalProgress.ERROR, 50),
            TerminalProgress.next(set, TerminalProgress.ERROR, -1),
        )
        assertEquals(
            TerminalProgress(TerminalProgress.PAUSE, 50),
            TerminalProgress.next(set, TerminalProgress.PAUSE, 25),
        )
        assertEquals(TerminalProgress(TerminalProgress.SET, 0), TerminalProgress.next(set, TerminalProgress.SET, -1))
        assertEquals(null, TerminalProgress.next(set, TerminalProgress.REMOVE, -1))
    }
}
