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
}
