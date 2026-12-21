package io.github.andreacovelli.abyssh.ui.terminal

import android.view.KeyCharacterMap
import android.view.KeyEvent

object KeyMapper {
    /**
     * Maps an Android key to a Ghostty key. [codepoint] is what the key types with
     * [metaState] held, and [baseCodepoint] what it types with no modifiers in the active
     * layout (`KeyEvent.getUnicodeChar(0)`), or 0 when unknown.
     */
    fun map(keyCode: Int, codepoint: Int, metaState: Int, baseCodepoint: Int = 0): MappedKey? {
        val mods = translateMods(metaState)
        val mapped = when (keyCode) {
            // Navigation and editing keys
            KeyEvent.KEYCODE_DPAD_UP -> MappedKey(key = TerminalSpecialKey.Up.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_DPAD_DOWN -> MappedKey(key = TerminalSpecialKey.Down.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_DPAD_LEFT -> MappedKey(key = TerminalSpecialKey.Left.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_DPAD_RIGHT -> MappedKey(
                key = TerminalSpecialKey.Right.engineKey,
                codepoint = 0,
                mods = mods,
            )

            KeyEvent.KEYCODE_PAGE_UP -> MappedKey(key = TerminalSpecialKey.PageUp.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_PAGE_DOWN -> MappedKey(
                key = TerminalSpecialKey.PageDown.engineKey,
                codepoint = 0,
                mods = mods,
            )

            KeyEvent.KEYCODE_MOVE_HOME -> MappedKey(key = TerminalSpecialKey.Home.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_MOVE_END -> MappedKey(key = TerminalSpecialKey.End.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_INSERT -> MappedKey(key = TerminalSpecialKey.Insert.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_FORWARD_DEL -> MappedKey(
                key = TerminalSpecialKey.Delete.engineKey,
                codepoint = 0,
                mods = mods,
            )

            KeyEvent.KEYCODE_DEL -> MappedKey(key = GhosttyKey.backspace, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_TAB -> MappedKey(key = TerminalSpecialKey.Tab.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_ESCAPE -> MappedKey(key = TerminalSpecialKey.Escape.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> MappedKey(
                key = GhosttyKey.enter,
                codepoint = 0,
                mods = mods,
            )

            KeyEvent.KEYCODE_SPACE -> MappedKey(key = GhosttyKey.space, codepoint = 0, mods = mods)

            // Function keys
            KeyEvent.KEYCODE_F1 -> MappedKey(key = TerminalSpecialKey.F1.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_F2 -> MappedKey(key = TerminalSpecialKey.F2.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_F3 -> MappedKey(key = TerminalSpecialKey.F3.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_F4 -> MappedKey(key = TerminalSpecialKey.F4.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_F5 -> MappedKey(key = TerminalSpecialKey.F5.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_F6 -> MappedKey(key = TerminalSpecialKey.F6.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_F7 -> MappedKey(key = TerminalSpecialKey.F7.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_F8 -> MappedKey(key = TerminalSpecialKey.F8.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_F9 -> MappedKey(key = TerminalSpecialKey.F9.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_F10 -> MappedKey(key = TerminalSpecialKey.F10.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_F11 -> MappedKey(key = TerminalSpecialKey.F11.engineKey, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_F12 -> MappedKey(key = TerminalSpecialKey.F12.engineKey, codepoint = 0, mods = mods)

            // Letter keys (A-Z) — mapped to Ghostty's physical key codes
            KeyEvent.KEYCODE_A -> MappedKey(key = GhosttyKey.keyA, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_B -> MappedKey(key = GhosttyKey.keyB, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_C -> MappedKey(key = GhosttyKey.keyC, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_D -> MappedKey(key = GhosttyKey.keyD, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_E -> MappedKey(key = GhosttyKey.keyE, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_F -> MappedKey(key = GhosttyKey.keyF, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_G -> MappedKey(key = GhosttyKey.keyG, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_H -> MappedKey(key = GhosttyKey.keyH, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_I -> MappedKey(key = GhosttyKey.keyI, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_J -> MappedKey(key = GhosttyKey.keyJ, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_K -> MappedKey(key = GhosttyKey.keyK, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_L -> MappedKey(key = GhosttyKey.keyL, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_M -> MappedKey(key = GhosttyKey.keyM, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_N -> MappedKey(key = GhosttyKey.keyN, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_O -> MappedKey(key = GhosttyKey.keyO, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_P -> MappedKey(key = GhosttyKey.keyP, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_Q -> MappedKey(key = GhosttyKey.keyQ, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_R -> MappedKey(key = GhosttyKey.keyR, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_S -> MappedKey(key = GhosttyKey.keyS, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_T -> MappedKey(key = GhosttyKey.keyT, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_U -> MappedKey(key = GhosttyKey.keyU, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_V -> MappedKey(key = GhosttyKey.keyV, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_W -> MappedKey(key = GhosttyKey.keyW, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_X -> MappedKey(key = GhosttyKey.keyX, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_Y -> MappedKey(key = GhosttyKey.keyY, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_Z -> MappedKey(key = GhosttyKey.keyZ, codepoint = 0, mods = mods)

            // Digit keys (0-9) — mapped to Ghostty's physical key codes
            KeyEvent.KEYCODE_0 -> MappedKey(key = GhosttyKey.digit0, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_1 -> MappedKey(key = GhosttyKey.digit1, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_2 -> MappedKey(key = GhosttyKey.digit2, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_3 -> MappedKey(key = GhosttyKey.digit3, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_4 -> MappedKey(key = GhosttyKey.digit4, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_5 -> MappedKey(key = GhosttyKey.digit5, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_6 -> MappedKey(key = GhosttyKey.digit6, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_7 -> MappedKey(key = GhosttyKey.digit7, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_8 -> MappedKey(key = GhosttyKey.digit8, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_9 -> MappedKey(key = GhosttyKey.digit9, codepoint = 0, mods = mods)

            // Punctuation keys
            KeyEvent.KEYCODE_GRAVE -> MappedKey(key = GhosttyKey.backquote, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_MINUS -> MappedKey(key = GhosttyKey.minus, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_EQUALS -> MappedKey(key = GhosttyKey.equal, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_LEFT_BRACKET -> MappedKey(key = GhosttyKey.bracketLeft, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_RIGHT_BRACKET -> MappedKey(key = GhosttyKey.bracketRight, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_BACKSLASH -> MappedKey(key = GhosttyKey.backslash, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_SEMICOLON -> MappedKey(key = GhosttyKey.semicolon, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_APOSTROPHE -> MappedKey(key = GhosttyKey.quote, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_COMMA -> MappedKey(key = GhosttyKey.comma, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_PERIOD -> MappedKey(key = GhosttyKey.period, codepoint = 0, mods = mods)

            KeyEvent.KEYCODE_SLASH -> MappedKey(key = GhosttyKey.slash, codepoint = 0, mods = mods)

            in NUMPAD_DIGITS -> {
                // Without Num Lock these keys move the cursor: unhandled, Android sends
                // their fallback key, such as an arrow for 8.
                if (metaState and KeyEvent.META_NUM_LOCK_ON == 0) return null
                numpadKey(keyCode, codepoint, mods)
            }

            // Mapped here rather than by what they type, which Android leaves empty while
            // Ctrl is held, so Ctrl with them reaches the terminal too.
            in NUMPAD_KEYS -> numpadKey(keyCode, codepoint, mods)

            else -> {
                // Android types nothing while Ctrl is held, so fall back to what the key
                // types alone: Ctrl with a dedicated + key still reaches the terminal.
                val typed = if (codepoint != 0) codepoint else typedAlone(baseCodepoint)
                if (typed == 0) return null
                MappedKey(key = 0, codepoint = typed, mods = mods)
            }
        }

        val layoutBase = asciiBase(baseCodepoint)
        if (mapped.codepoint != 0) {
            return mapped.copy(codepoint = if (layoutBase != 0) layoutBase else mapped.codepoint, charCode = codepoint)
        }
        // The layout's own character wins over the US table, so a JIS or German key
        // reports what it is labelled with. Keys outside the table, such as Enter, keep 0.
        val usBase = unshiftedCodepointFor(keyCode)
        val unshiftedCodepoint = if (usBase != 0 && layoutBase != 0) layoutBase else usBase
        return if (unshiftedCodepoint != 0) {
            mapped.copy(codepoint = unshiftedCodepoint, charCode = codepoint)
        } else {
            mapped.copy(charCode = codepoint)
        }
    }

    /**
     * [codepoint] when it is a printable ASCII character, otherwise 0. Letters from layouts
     * such as Russian stay on the US table, so Ctrl+W and similar still reach programs that
     * use the Kitty keyboard protocol as the Latin key.
     */
    private fun asciiBase(codepoint: Int): Int = if (codepoint in PRINTABLE_ASCII) codepoint else 0

    private val PRINTABLE_ASCII = 0x21..0x7e

    private fun unshiftedCodepointFor(keyCode: Int): Int = when (keyCode) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ->
            'a'.code + (keyCode - KeyEvent.KEYCODE_A)

        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
            '0'.code + (keyCode - KeyEvent.KEYCODE_0)

        KeyEvent.KEYCODE_SPACE -> ' '.code

        KeyEvent.KEYCODE_GRAVE -> '`'.code

        KeyEvent.KEYCODE_MINUS -> '-'.code

        KeyEvent.KEYCODE_EQUALS -> '='.code

        KeyEvent.KEYCODE_LEFT_BRACKET -> '['.code

        KeyEvent.KEYCODE_RIGHT_BRACKET -> ']'.code

        KeyEvent.KEYCODE_BACKSLASH -> '\\'.code

        KeyEvent.KEYCODE_SEMICOLON -> ';'.code

        KeyEvent.KEYCODE_APOSTROPHE -> '\''.code

        KeyEvent.KEYCODE_COMMA -> ','.code

        KeyEvent.KEYCODE_PERIOD -> '.'.code

        KeyEvent.KEYCODE_SLASH -> '/'.code

        else -> 0
    }

    /** Up for Volume Up and Down for Volume Down, for the setting that turns them into arrows. */
    fun volumeArrow(keyCode: Int, metaState: Int): MappedKey? {
        val key = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> TerminalSpecialKey.Up.engineKey
            KeyEvent.KEYCODE_VOLUME_DOWN -> TerminalSpecialKey.Down.engineKey
            else -> return null
        }
        return MappedKey(key = key, codepoint = 0, mods = translateMods(metaState))
    }

    /**
     * The text an AltGr (right Alt) chord types, or null when it isn't one.
     *
     * Layouts such as Italian or German put characters like @, #, [ and { on
     * AltGr. Android reports AltGr as right Alt, which would otherwise reach the
     * terminal as an Alt chord (ESC + key). [unicodeChar] is what the key types
     * with the full meta state and [plainUnicodeChar] what it types without Alt;
     * when they differ, the layout defines an AltGr character to send as text.
     */
    fun altGrText(metaState: Int, unicodeChar: Int, plainUnicodeChar: Int): String? {
        if (metaState and KeyEvent.META_ALT_RIGHT_ON == 0) return null
        if (metaState and (KeyEvent.META_ALT_LEFT_ON or KeyEvent.META_CTRL_ON or KeyEvent.META_META_ON) != 0) {
            return null
        }
        if (unicodeChar == 0 || unicodeChar and KeyCharacterMap.COMBINING_ACCENT != 0) return null
        if (unicodeChar == plainUnicodeChar) return null
        return StringBuilder().appendCodePoint(unicodeChar).toString()
    }

    /**
     * The number pad key, or plain text when the layout types another character on it,
     * such as `,` on the German decimal key. Ghostty sends its own fixed character for a
     * number pad key, so the text would be lost.
     */
    private fun numpadKey(keyCode: Int, codepoint: Int, mods: Int): MappedKey {
        val (key, char) = NUMPAD_KEYS.getValue(keyCode)
        if (codepoint != 0 && codepoint != char.code) return MappedKey(key = 0, codepoint = codepoint, mods = mods)
        return MappedKey(key = key, codepoint = char.code, mods = mods)
    }

    /** [baseCodepoint] when it is a character, otherwise 0, as for a dead key. */
    private fun typedAlone(baseCodepoint: Int): Int =
        if (baseCodepoint > 0 && Character.isValidCodePoint(baseCodepoint)) baseCodepoint else 0

    /** Number pad keys, as Ghostty's own number pad keys and the character each types. */
    private val NUMPAD_KEYS = mapOf(
        KeyEvent.KEYCODE_NUMPAD_0 to (GhosttyKey.numpad0 to '0'),
        KeyEvent.KEYCODE_NUMPAD_1 to (GhosttyKey.numpad1 to '1'),
        KeyEvent.KEYCODE_NUMPAD_2 to (GhosttyKey.numpad2 to '2'),
        KeyEvent.KEYCODE_NUMPAD_3 to (GhosttyKey.numpad3 to '3'),
        KeyEvent.KEYCODE_NUMPAD_4 to (GhosttyKey.numpad4 to '4'),
        KeyEvent.KEYCODE_NUMPAD_5 to (GhosttyKey.numpad5 to '5'),
        KeyEvent.KEYCODE_NUMPAD_6 to (GhosttyKey.numpad6 to '6'),
        KeyEvent.KEYCODE_NUMPAD_7 to (GhosttyKey.numpad7 to '7'),
        KeyEvent.KEYCODE_NUMPAD_8 to (GhosttyKey.numpad8 to '8'),
        KeyEvent.KEYCODE_NUMPAD_9 to (GhosttyKey.numpad9 to '9'),
        KeyEvent.KEYCODE_NUMPAD_DOT to (GhosttyKey.numpadDecimal to '.'),
        KeyEvent.KEYCODE_NUMPAD_ADD to (GhosttyKey.numpadAdd to '+'),
        KeyEvent.KEYCODE_NUMPAD_SUBTRACT to (GhosttyKey.numpadSubtract to '-'),
        KeyEvent.KEYCODE_NUMPAD_MULTIPLY to (GhosttyKey.numpadMultiply to '*'),
        KeyEvent.KEYCODE_NUMPAD_DIVIDE to (GhosttyKey.numpadDivide to '/'),
        KeyEvent.KEYCODE_NUMPAD_EQUALS to (GhosttyKey.numpadEqual to '='),
        KeyEvent.KEYCODE_NUMPAD_COMMA to (GhosttyKey.numpadComma to ','),
        KeyEvent.KEYCODE_NUMPAD_LEFT_PAREN to (GhosttyKey.numpadParenLeft to '('),
        KeyEvent.KEYCODE_NUMPAD_RIGHT_PAREN to (GhosttyKey.numpadParenRight to ')'),
    )

    /** The number pad keys that type only with Num Lock on. */
    private val NUMPAD_DIGITS =
        (KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9).toSet() + KeyEvent.KEYCODE_NUMPAD_DOT

    private fun translateMods(metaState: Int): Int {
        var mods = 0
        if (metaState and KeyEvent.META_SHIFT_ON != 0) mods = mods or GhosttyMods.SHIFT
        if (metaState and KeyEvent.META_CTRL_ON != 0) mods = mods or GhosttyMods.CTRL
        if (metaState and KeyEvent.META_ALT_ON != 0) mods = mods or GhosttyMods.ALT
        if (metaState and KeyEvent.META_META_ON != 0) mods = mods or GhosttyMods.SUPER
        return mods
    }
}

data class MappedKey(val key: Int, val codepoint: Int, val mods: Int, val charCode: Int = 0)
