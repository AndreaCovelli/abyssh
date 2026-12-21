package io.github.andreacovelli.abyssh.ui.terminal

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KeyMapperNumpadTest {
    private val numLock = KeyEvent.META_NUM_LOCK_ON

    @Test
    fun `number pad keys map to Ghostty's number pad keys and type as before`() {
        val keys = listOf(
            Triple(KeyEvent.KEYCODE_NUMPAD_5, GhosttyKey.numpad5, '5'),
            Triple(KeyEvent.KEYCODE_NUMPAD_DOT, GhosttyKey.numpadDecimal, '.'),
            Triple(KeyEvent.KEYCODE_NUMPAD_ADD, GhosttyKey.numpadAdd, '+'),
            Triple(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, GhosttyKey.numpadSubtract, '-'),
            Triple(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, GhosttyKey.numpadMultiply, '*'),
            Triple(KeyEvent.KEYCODE_NUMPAD_DIVIDE, GhosttyKey.numpadDivide, '/'),
        )
        for ((keyCode, key, char) in keys) {
            // Android's key maps leave the digits' base empty: without Num Lock they fall back.
            val base = if (keyCode == KeyEvent.KEYCODE_NUMPAD_5 ||
                keyCode == KeyEvent.KEYCODE_NUMPAD_DOT
            ) {
                0
            } else {
                char.code
            }
            val mapped = KeyMapper.map(keyCode, char.code, numLock, base)!!
            assertEquals("key for $char", key, mapped.key)
            assertEquals("codepoint for $char", char.code, mapped.codepoint)
            assertEquals(
                char.toString(),
                KeyText.of(mapped.codepoint, mapped.mods, GhosttyKeyAction.Press, mapped.charCode).utf8,
            )
        }
    }

    @Test
    fun `ctrl with a number pad key reaches the terminal`() {
        // Android types nothing while Ctrl is held, as a Pixel 9 showed.
        val add = KeyMapper.map(KeyEvent.KEYCODE_NUMPAD_ADD, 0, KeyEvent.META_CTRL_ON, '+'.code)!!
        assertEquals(MappedKey(GhosttyKey.numpadAdd, '+'.code, GhosttyMods.CTRL), add)

        val digit = KeyMapper.map(KeyEvent.KEYCODE_NUMPAD_0, 0, KeyEvent.META_CTRL_ON or numLock, 0)!!
        assertEquals(MappedKey(GhosttyKey.numpad0, '0'.code, GhosttyMods.CTRL), digit)
    }

    @Test
    fun `a number pad key typing another character sends that character`() {
        // The German decimal key types a comma, which Ghostty's number pad decimal would
        // replace with a period.
        val mapped = KeyMapper.map(KeyEvent.KEYCODE_NUMPAD_DOT, ','.code, numLock, 0)!!
        assertEquals(MappedKey(0, ','.code, 0, charCode = ','.code), mapped)
        assertEquals(",", KeyText.of(mapped.codepoint, mapped.mods, GhosttyKeyAction.Press, mapped.charCode).utf8)
    }

    @Test
    fun `without Num Lock the digits are left to Android's fallback keys`() {
        assertNull(KeyMapper.map(KeyEvent.KEYCODE_NUMPAD_8, 0, 0, 0))
        assertNull(KeyMapper.map(KeyEvent.KEYCODE_NUMPAD_DOT, 0, KeyEvent.META_CTRL_ON, 0))
    }
}
