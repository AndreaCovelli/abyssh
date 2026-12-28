package io.github.andreacovelli.abyssh.service.terminal

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
                notification.silent,
                notification.occasion == TerminalNotification.Occasion.Unfocused,
                notification.occasion == TerminalNotification.Occasion.Invisible,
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
            named.copy(silent = true),
            named.copy(occasion = TerminalNotification.Occasion.Unfocused),
            named.copy(occasion = TerminalNotification.Occasion.Invisible),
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
    fun `a notification shows only on the occasion its program chose`() {
        val shownAt = TerminalNotification.Occasion.entries.associateWith { occasion ->
            val notification = TerminalNotification("Done", "", id = "a", occasion = occasion)
            TerminalAttention.entries.filter { notification.forAttention(it) == notification }
        }
        assertEquals(
            mapOf(
                TerminalNotification.Occasion.Always to TerminalAttention.entries,
                TerminalNotification.Occasion.Unfocused to listOf(TerminalAttention.Hidden, TerminalAttention.Visible),
                TerminalNotification.Occasion.Invisible to listOf(TerminalAttention.Hidden),
            ),
            shownAt,
        )
    }

    @Test
    fun `a notification that isn't wanted goes away, telling only a program that asked`() {
        val unwanted = TerminalNotification("Done", "", id = "a", occasion = TerminalNotification.Occasion.Unfocused)
        assertNull(unwanted.forAttention(TerminalAttention.Focused))

        val asking = unwanted.copy(closeReport = true)
        assertEquals(asking.copy(close = true), asking.forAttention(TerminalAttention.Focused))

        val close = unwanted.copy(close = true)
        assertEquals(close, close.forAttention(TerminalAttention.Focused))
    }

    @Test
    fun `an error or a pause shows its own percentage, or else the last one`() {
        fun next(previous: TerminalProgress?, state: Int, percent: Int) =
            TerminalProgress.next(previous, state, percent)?.also { assertEquals(state, it.state) }?.percent

        val set = TerminalProgress(TerminalProgress.SET, 50)
        for (state in listOf(TerminalProgress.ERROR, TerminalProgress.PAUSE)) {
            assertEquals(80, next(set, state, 80))
            assertEquals(0, next(set, state, 0))
            assertEquals(50, next(set, state, -1))
            assertEquals(80, next(null, state, 80))
            assertNull(next(null, state, -1))
        }
        assertEquals(0, next(set, TerminalProgress.SET, -1))
        assertNull(TerminalProgress.next(set, TerminalProgress.REMOVE, -1))
    }

    @Test
    fun `progress reports apply in order, and a malformed record changes nothing`() {
        val set = TerminalProgress(TerminalProgress.SET, 50)
        fun next(vararg reports: Int) = TerminalProgress.next(set, reports)

        assertEquals(TerminalProgress(TerminalProgress.ERROR, 40), next(1, 40, 2, -1))
        assertEquals(TerminalProgress(TerminalProgress.ERROR, null), next(0, -1, 2, -1))
        assertEquals(TerminalProgress(TerminalProgress.PAUSE, 50), next(4, -1))
        for (malformed in listOf(intArrayOf(), intArrayOf(0), intArrayOf(0, -1, 2))) {
            assertEquals(set, TerminalProgress.next(set, malformed))
        }
    }
}
