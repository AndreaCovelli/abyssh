package io.github.andreacovelli.abyssh.ui.screens.terminal

import android.view.KeyEvent
import io.github.andreacovelli.abyssh.ui.terminal.GhosttyKey
import io.github.andreacovelli.abyssh.ui.terminal.GhosttyMods
import io.github.andreacovelli.abyssh.ui.terminal.KeyMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalViewKeyTest {
    @Test
    fun shiftPageKeysScrollTheScrollbackOnTheNormalScreen() {
        assertEquals(
            TerminalViewKey.ScrollPages(-1),
            viewKey(GhosttyKey.pageUp, 0, GhosttyMods.SHIFT, alternate = false),
        )
        assertEquals(
            TerminalViewKey.ScrollPages(1),
            viewKey(GhosttyKey.pageDown, 0, GhosttyMods.SHIFT, alternate = false),
        )
    }

    @Test
    fun pageKeysReachTheProgramOnTheAlternateScreenOrWithoutShift() {
        assertNull(viewKey(GhosttyKey.pageUp, 0, GhosttyMods.SHIFT, alternate = true))
        assertNull(viewKey(GhosttyKey.pageUp, 0, 0, alternate = false))
        assertNull(viewKey(GhosttyKey.pageUp, 0, GhosttyMods.SHIFT or GhosttyMods.CTRL, alternate = false))
    }

    @Test
    fun ctrlPlusMinusAndZeroChangeTheFontSizeOnEitherScreen() {
        val ctrlShift = GhosttyMods.CTRL or GhosttyMods.SHIFT
        listOf(true, false).forEach { alternate ->
            assertEquals(TerminalViewKey.FontSize(1), viewKey(GhosttyKey.equal, '='.code, GhosttyMods.CTRL, alternate))
            assertEquals(TerminalViewKey.FontSize(1), viewKey(GhosttyKey.equal, '='.code, ctrlShift, alternate))
            assertEquals(TerminalViewKey.FontSize(-1), viewKey(GhosttyKey.minus, '-'.code, GhosttyMods.CTRL, alternate))
            assertEquals(
                TerminalViewKey.ResetFontSize,
                viewKey(GhosttyKey.digit0, '0'.code, GhosttyMods.CTRL, alternate),
            )
        }
    }

    @Test
    fun otherChordsAreLeftAlone() {
        assertNull(viewKey(GhosttyKey.equal, '='.code, 0, alternate = false))
        assertNull(viewKey(GhosttyKey.minus, '-'.code, GhosttyMods.CTRL or GhosttyMods.ALT, alternate = false))
        assertNull(viewKey(GhosttyKey.digit0, '0'.code, GhosttyMods.CTRL or GhosttyMods.SHIFT, alternate = false))
    }

    @Test
    fun theKeysFollowTheItalianLayout() {
        // Plus and minus sit where US layouts have the right bracket and the slash.
        assertEquals(TerminalViewKey.FontSize(1), hardwareKey(KeyEvent.KEYCODE_RIGHT_BRACKET, '+'))
        assertEquals(TerminalViewKey.FontSize(1), hardwareKey(KeyEvent.KEYCODE_RIGHT_BRACKET, '+', ctrlShift))
        assertEquals(TerminalViewKey.FontSize(-1), hardwareKey(KeyEvent.KEYCODE_SLASH, '-'))
        assertEquals(TerminalViewKey.ResetFontSize, hardwareKey(KeyEvent.KEYCODE_0, '0'))
        // Where US layouts have minus, the Italian layout has the apostrophe.
        assertNull(hardwareKey(KeyEvent.KEYCODE_MINUS, '\''))
    }

    @Test
    fun theUsLayoutKeepsItsKeys() {
        assertEquals(TerminalViewKey.FontSize(1), hardwareKey(KeyEvent.KEYCODE_EQUALS, '='))
        assertEquals(TerminalViewKey.FontSize(1), hardwareKey(KeyEvent.KEYCODE_EQUALS, '=', ctrlShift))
        assertEquals(TerminalViewKey.FontSize(-1), hardwareKey(KeyEvent.KEYCODE_MINUS, '-'))
        assertEquals(TerminalViewKey.ResetFontSize, hardwareKey(KeyEvent.KEYCODE_0, '0'))
    }

    @Test
    fun theDedicatedPlusKeyZoomsIn() {
        assertEquals(TerminalViewKey.FontSize(1), hardwareKey(KeyEvent.KEYCODE_PLUS, '+'))
        assertEquals(TerminalViewKey.FontSize(1), hardwareKey(KeyEvent.KEYCODE_NUMPAD_ADD, '+'))
    }

    private val ctrlShift = KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON

    private fun viewKey(key: Int, codepoint: Int, mods: Int, alternate: Boolean) =
        terminalViewKey(key, codepoint, mods, alternateScreen = alternate)

    /**
     * A key as [KeyMapper] reports it when it types [base] without modifiers. Android
     * types no character while Ctrl is held, as a Pixel 9 showed.
     */
    private fun hardwareKey(keyCode: Int, base: Char, metaState: Int = KeyEvent.META_CTRL_ON): TerminalViewKey? {
        val mapped = KeyMapper.map(keyCode, 0, metaState, base.code)!!
        return terminalViewKey(mapped.key, mapped.codepoint, mapped.mods, alternateScreen = false)
    }
}
