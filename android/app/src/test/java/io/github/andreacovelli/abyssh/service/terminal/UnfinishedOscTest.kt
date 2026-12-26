package io.github.andreacovelli.abyssh.service.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class UnfinishedOscTest {
    private val osc = UnfinishedOsc()

    private fun after(vararg output: String): String {
        osc.reset()
        output.forEach { osc.follow(it.toByteArray()) }
        return osc.bytes.decodeToString()
    }

    @Test
    fun `a sequence the output cut off is kept until it ends`() {
        assertEquals("\u001b]99;i=a;Build", after("text\u001b]99;i=a;Build"))
        assertEquals("\u001b]99;i=a;Build done", after("\u001b]99;i=a;", "Build", " done"))
        for (end in listOf("\u001b\\", "\u0007", "\u0018", "\u001a", "\u001b[m")) {
            assertEquals("", after("\u001b]99;;Build", " done$end text"))
        }
    }

    @Test
    fun `a sequence can be cut inside its start or its end`() {
        assertEquals("\u001b", after("text\u001b"))
        assertEquals("\u001b]9;Hi", after("text\u001b", "]9;Hi"))
        // Ghostty reads the sequence at the ESC, so the next parser must not see it again.
        assertEquals("\u001b", after("\u001b]9;Hi\u001b"))
        assertEquals("", after("\u001b]9;Hi\u001b", "\\"))
        assertEquals("\u001b", after("\u001b]9;Hi\u0007\u001b"))
        assertEquals("\u001b", after("\u001b\u001b"))
    }

    @Test
    fun `other output leaves nothing`() {
        assertEquals("", after("text", "\u001b[1", "m\u001b]0;title\u0007more"))
        assertEquals("\u001b]9;Two", after("\u001b]9;One\u001b]9;Two"))
    }

    @Test
    fun `a sequence too long for a notification is dropped`() {
        assertEquals("", after("\u001b]52;c;", "x".repeat(9000), "x"))
    }
}
