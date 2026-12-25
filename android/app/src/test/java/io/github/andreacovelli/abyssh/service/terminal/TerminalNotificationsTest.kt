package io.github.andreacovelli.abyssh.service.terminal

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalNotificationsTest {
    private fun encode(vararg notifications: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        fun int(value: Int) {
            out.write(value ushr 24)
            out.write(value ushr 16)
            out.write(value ushr 8)
            out.write(value and 0xff)
        }
        fun text(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            int(bytes.size)
            out.write(bytes)
        }
        int(notifications.size)
        for ((title, body) in notifications) {
            text(title)
            text(body)
        }
        return out.toByteArray()
    }

    @Test
    fun `decodes title and body pairs`() {
        val decoded = decodeTerminalNotifications(encode("Done" to "build finished", "" to "OSC 9 body"))
        assertEquals(
            listOf(TerminalNotification("Done", "build finished"), TerminalNotification("", "OSC 9 body")),
            decoded,
        )
    }

    @Test
    fun `decodes multibyte utf-8 bodies`() {
        val decoded = decodeTerminalNotifications(encode("Готово" to "сборка ✅ завершена"))
        assertEquals(listOf(TerminalNotification("Готово", "сборка ✅ завершена")), decoded)
    }

    @Test
    fun `empty buffer decodes to nothing`() {
        assertTrue(decodeTerminalNotifications(ByteArray(0)).isEmpty())
        assertTrue(decodeTerminalNotifications(ByteArray(2)).isEmpty())
    }

    @Test
    fun `a truncated tail keeps the decoded prefix`() {
        val bytes = encode("one" to "first", "two" to "second")
        val decoded = decodeTerminalNotifications(bytes.copyOfRange(0, bytes.size - 3))
        assertEquals(listOf(TerminalNotification("one", "first")), decoded)
    }

    @Test
    fun `an impossible length stops the decode`() {
        val out = ByteArrayOutputStream()
        out.write(0)
        out.write(0)
        out.write(0)
        out.write(1)
        out.write(0)
        out.write(0)
        out.write(4)
        out.write('o'.code)
        val decoded = decodeTerminalNotifications(out.toByteArray())
        assertTrue(decoded.isEmpty())
    }

    private fun encodeKitty(vararg records: Triple<String, String, Boolean>, expireMs: Long = 0): ByteArray {
        val out = ByteArrayOutputStream()
        fun int(value: Int) {
            out.write(value ushr 24)
            out.write(value ushr 16)
            out.write(value ushr 8)
            out.write(value and 0xff)
        }
        fun text(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            int(bytes.size)
            out.write(bytes)
        }
        int(records.size)
        for ((id, text, close) in records) {
            out.write(if (close) 1 else 0)
            text(id)
            val (title, body) = text.split("\n")
            text(title)
            text(body)
            int(expireMs.toInt())
        }
        return out.toByteArray()
    }

    @Test
    fun `decodes kitty records with close flags`() {
        val decoded = decodeKittyNotifications(
            encodeKitty(
                Triple("build-1", "Build done\n finished", false),
                Triple("old", "\n", true),
            ),
        )
        assertEquals(listOf(KittyNotification("build-1", "Build done", " finished", false)), decoded.dropLast(1))
        assertEquals(KittyNotification("old", "", "", true), decoded.last())
    }

    @Test
    fun `empty kitty buffer decodes to nothing`() {
        assertTrue(decodeKittyNotifications(ByteArray(0)).isEmpty())
    }

    @Test
    fun `decodes the exact bytes the zig drain emits`() {
        // The native side writes count, then per record: close flag,
        // length-prefixed id, title, body, and the trailing auto-expire (Be32).
        val golden = byteArrayOf(
            0, 0, 0, 1,
            0,
            0, 0, 0, 3, 'k'.code.toByte(), 'i'.code.toByte(), 't'.code.toByte(),
            0, 0, 0, 5, 'K'.code.toByte(), 'i'.code.toByte(), 't'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(),
            0, 0, 0, 4, 'b'.code.toByte(), 'o'.code.toByte(), 'd'.code.toByte(), 'y'.code.toByte(),
            0, 0, 0, 0,
        )
        assertEquals(listOf(KittyNotification("kit", "Kitty", "body", false)), decodeKittyNotifications(golden))
    }

    @Test
    fun `decodes activation and close report flags`() {
        // bit 0 close request, bit 1 activation report, bit 2 close report request.
        val golden = byteArrayOf(
            0, 0, 0, 1,
            6,
            0, 0, 0, 3, 't'.code.toByte(), 'a'.code.toByte(), 'p'.code.toByte(),
            0, 0, 0, 1, 'T'.code.toByte(),
            0, 0, 0, 0,
            0, 0, 0, 0,
        )
        assertEquals(
            listOf(KittyNotification("tap", "T", "", close = false, report = true, closeReport = true)),
            decodeKittyNotifications(golden),
        )
    }

    @Test
    fun `decodes the auto-expire after the body`() {
        val decoded = decodeKittyNotifications(
            encodeKitty(Triple("w1", "Fast\nbody", false), expireMs = 3000),
        )
        assertEquals(listOf(KittyNotification("w1", "Fast", "body", false, expireMs = 3000)), decoded)
    }

    @Test
    fun `an absent expire rides the wire as -1 (OS policy)`() {
        // The G1 wire contract, pinned on the decoding side: an absent w and
        // a ghostty-clamped negative ride as -1; the decoder must keep the
        // sign, since only positives schedule a local expiry timer.
        val decoded = decodeKittyNotifications(encodeKitty(Triple("w3", "T\nB", false), expireMs = -1))
        assertEquals(listOf(KittyNotification("w3", "T", "B", false, expireMs = -1)), decoded)
    }

    @Test
    fun `a truncated expire decodes as no timer`() {
        val full = encodeKitty(Triple("w2", "T\nB", false), expireMs = 3000)
        val decoded = decodeKittyNotifications(full.copyOfRange(0, full.size - 2))
        assertEquals(listOf(KittyNotification("w2", "T", "B", false)), decoded)
    }

    @Test
    fun `decodes the no-focus flag`() {
        val golden = byteArrayOf(0, 0, 0, 1, 8, 0, 0, 0, 0, 0, 0, 0, 1, 'T'.code.toByte(), 0, 0, 0, 0, -1, -1, -1, -1)
        assertEquals(
            listOf(KittyNotification("", "T", "", close = false, focus = false, expireMs = -1)),
            decodeKittyNotifications(golden),
        )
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
