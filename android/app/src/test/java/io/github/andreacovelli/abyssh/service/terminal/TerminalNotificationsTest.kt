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

    private fun encodeKitty(vararg records: Triple<String, String, Boolean>): ByteArray {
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
        // length-prefixed id, title, and body.
        val golden = byteArrayOf(
            0, 0, 0, 1,
            0,
            0, 0, 0, 3, 'k'.code.toByte(), 'i'.code.toByte(), 't'.code.toByte(),
            0, 0, 0, 5, 'K'.code.toByte(), 'i'.code.toByte(), 't'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(),
            0, 0, 0, 4, 'b'.code.toByte(), 'o'.code.toByte(), 'd'.code.toByte(), 'y'.code.toByte(),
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
        )
        assertEquals(
            listOf(KittyNotification("tap", "T", "", close = false, report = true, closeReport = true)),
            decodeKittyNotifications(golden),
        )
    }

    @Test
    fun `kitty notification ids keep ids apart that differ in a low bit`() {
        // "S1" and "S2" hash to 2622 and 2623; compressing the hash dropped the
        // differing bit and the second notification replaced the first on screen.
        assertTrue(kittyNotificationId("S1") != kittyNotificationId("S2"))
        assertTrue(kittyNotificationId("A1") != kittyNotificationId("A2"))
        for (id in listOf("S1", "S2", "S3", "A1", "A2", "A3", "LOG1", "DEMO01")) {
            assertTrue(kittyNotificationId(id) >= 0x20000000)
        }
    }
}
