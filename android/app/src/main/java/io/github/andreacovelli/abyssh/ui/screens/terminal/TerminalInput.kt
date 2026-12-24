package io.github.andreacovelli.abyssh.ui.screens.terminal

import io.github.andreacovelli.abyssh.service.terminal.ScrollUnit
import io.github.andreacovelli.abyssh.service.terminal.TerminalGeometry
import io.github.andreacovelli.abyssh.service.terminal.TerminalMouseAction
import io.github.andreacovelli.abyssh.service.terminal.TerminalMouseButton
import io.github.andreacovelli.abyssh.service.terminal.TerminalSessionEngine
import io.github.andreacovelli.abyssh.service.terminal.TerminalSessionRepository
import io.github.andreacovelli.abyssh.ui.terminal.CustomActionModifier
import io.github.andreacovelli.abyssh.ui.terminal.GhosttyKey
import io.github.andreacovelli.abyssh.ui.terminal.GhosttyKeyAction
import io.github.andreacovelli.abyssh.ui.terminal.KeyText
import io.github.andreacovelli.abyssh.ui.terminal.ModifierState
import io.github.andreacovelli.abyssh.ui.terminal.TerminalCustomAction
import io.github.andreacovelli.abyssh.ui.terminal.TerminalSpecialKey
import io.github.andreacovelli.abyssh.ui.terminal.decodeCustomActionValue
import io.github.andreacovelli.abyssh.ui.terminal.modifierStateForCustomAction
import io.github.andreacovelli.abyssh.ui.terminal.toGhosttyKey

/** Sends keys, text, mouse events, size, focus, and colors to the active terminal. */
class TerminalInput internal constructor(private val sessionRepository: TerminalSessionRepository) {
    /** How many times the shell has been typed in: keys pressed, text, and pastes. Releases don't type. */
    var typedCount = 0L
        private set

    fun onCanvasSizeChanged(
        cols: Int,
        rows: Int,
        cellWidth: Int,
        cellHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
    ) {
        if (cols > 0 && rows > 0 && cellWidth > 0 && cellHeight > 0) {
            // Kept for the tabs that open later, which have no engine to size yet.
            sessionRepository.viewSize.set(
                TerminalGeometry(cols, rows, cellWidth, cellHeight, screenWidth, screenHeight),
            )
        }
        activeEngine?.resize(cols, rows, cellWidth, cellHeight, screenWidth, screenHeight)
    }

    /**
     * Whether the keyboard was asked for and isn't up yet. A connection that is about to
     * open waits for it, so it opens at the size the terminal has above the keyboard.
     */
    fun onKeyboardPending(pending: Boolean) {
        sessionRepository.viewSize.setKeyboardPending(pending)
    }

    fun onScroll(delta: Int, x: Float, y: Float, momentum: Boolean) {
        activeEngine?.scroll(delta, x, y, momentum)
    }

    /** Brings the view back to the live output. */
    fun scrollToBottom() {
        activeEngine?.scrollToActive()
    }

    /** Scrolls the scrollback [pages] pages up (negative) or down, without sending the program anything. */
    fun scrollPages(pages: Int) {
        activeEngine?.scrollBy(pages, ScrollUnit.Page)
    }

    /** Scrolls [delta] shell prompts up (negative) or down. */
    fun scrollToPrompt(delta: Int) {
        activeEngine?.scrollBy(delta, ScrollUnit.Prompt)
    }

    fun onPrimaryMouseClick(mods: Int, x: Float, y: Float) {
        sendMouseEvent(TerminalMouseButton.Left, TerminalMouseAction.Press, x, y, trackLastCell = false, mods = mods)
        sendMouseEvent(TerminalMouseButton.Left, TerminalMouseAction.Release, x, y, trackLastCell = false, mods = mods)
    }

    fun onSecondaryMouseClick(mods: Int, x: Float, y: Float) {
        sendMouseEvent(TerminalMouseButton.Right, TerminalMouseAction.Press, x, y, trackLastCell = false, mods = mods)
        sendMouseEvent(TerminalMouseButton.Right, TerminalMouseAction.Release, x, y, trackLastCell = false, mods = mods)
    }

    /** Press, motion or release of a non-left button from a physical mouse, with [mods] held. */
    fun onMouseButton(button: Int, action: Int, mods: Int, x: Float, y: Float) {
        sendMouseEvent(
            button,
            action,
            x,
            y,
            trackLastCell = true,
            held = action != TerminalMouseAction.Release,
            mods = mods,
        )
    }

    fun onAppSelectionDrag(action: Int, mods: Int, x: Float, y: Float) {
        sendMouseEvent(
            TerminalMouseButton.Left,
            action,
            x,
            y,
            trackLastCell = true,
            held = action != TerminalMouseAction.Release,
            mods = mods,
        )
    }

    private fun sendMouseEvent(
        button: Int,
        action: Int,
        x: Float,
        y: Float,
        trackLastCell: Boolean,
        held: Boolean = false,
        mods: Int = 0,
    ) {
        activeEngine?.sendMouseEvent(
            action = action,
            button = button,
            mods = mods,
            x = x,
            y = y,
            anyButtonPressed = held,
            trackLastCell = trackLastCell,
        )
    }

    fun onHardwareKey(key: Int, codepoint: Int, mods: Int, action: Int, charCode: Int = 0) {
        if (action != GhosttyKeyAction.Release) {
            activeEngine?.scrollToActive()
        }
        val text = KeyText.of(codepoint, mods, action, charCode)
        if (action != GhosttyKeyAction.Release) typedCount++
        activeEngine?.writeKey(key, codepoint, mods, action, text.utf8, text.consumedMods)
    }

    fun onTextInput(text: String) {
        activeEngine?.scrollToActive()
        typedCount++
        activeEngine?.writeText(text)
    }

    /**
     * Types [text] with [modifierState] held: characters with a key of their own go as key
     * presses, so Ctrl and Alt apply to them, and the rest go as text.
     */
    fun sendText(text: String, modifierState: ModifierState) {
        val mods = modifierState.terminalMods()
        // By code point, so an emoji's surrogate pair goes as one character, not two halves.
        var index = 0
        while (index < text.length) {
            val codepoint = text.codePointAt(index)
            val charCount = Character.charCount(codepoint)
            val key = if (charCount == 1) {
                when (val char = text[index]) {
                    '\r', '\n' -> GhosttyKey.enter
                    '\t' -> GhosttyKey.tab
                    else -> char.toGhosttyKey()
                }
            } else {
                null
            }
            if (key == null) {
                onTextInput(modifierState.applyToText(text.substring(index, index + charCount)))
            } else {
                val keyCodepoint = if (key == GhosttyKey.enter || key == GhosttyKey.tab) 0 else codepoint
                val charCode = shiftedLetter(codepoint, modifierState)
                onHardwareKey(key, keyCodepoint, mods, GhosttyKeyAction.Press, charCode)
                onHardwareKey(key, keyCodepoint, mods, GhosttyKeyAction.Release, charCode)
            }
            index += charCount
        }
    }

    /**
     * The capital a sticky Shift types for the letter [codepoint], as a hardware Shift
     * does, or 0 for other characters, which keep the Shift bit for apps that read it.
     */
    private fun shiftedLetter(codepoint: Int, modifierState: ModifierState): Int =
        if (modifierState.shift && codepoint in 'a'.code..'z'.code) codepoint - ('a' - 'A') else 0

    fun sendCustomAction(action: TerminalCustomAction) {
        val input = CustomActionInput.of(action)
        sendText(input.text, input.modifiers)
    }

    fun onSpecialKeyInput(key: TerminalSpecialKey, mods: Int) {
        activeEngine?.scrollToActive()
        typedCount++
        activeEngine?.writeKey(key.engineKey, 0, mods, GhosttyKeyAction.Press)
        activeEngine?.writeKey(key.engineKey, 0, mods, GhosttyKeyAction.Release)
    }

    fun onPasteText(text: String) {
        if (text.isEmpty()) return
        activeEngine?.scrollToActive()
        typedCount++
        activeEngine?.writePaste(text)
    }

    fun onFocusChanged(focused: Boolean) {
        lastFocused = focused
        val engine = activeEngine ?: return
        // A report that lands while another tab is still the reported one, as across a
        // tab switch, blurs that tab first: it holds the state the reports left. tmux
        // blurs a tab of its own session, so only those two blurs pair.
        val reported = reportedEngine
        if (reported != null && reported != engine) {
            reportTo(reported, false, send = !tmuxReportsSwitchTo(reported, engine))
        }
        // The report that lands with the switch is also the one select-window earns:
        // while it is owed, tmux's own focus-in is the one the program hears.
        reportTo(engine, focused, send = reported == null || !tmuxReportsSwitchTo(null, engine))
    }

    /**
     * The active tab changed: the tab that carried the reports hears a blur, and the
     * tab that becomes active hears the focus it inherits, as if the reports had
     * crossed the switch themselves. A tab that is still waiting hears its focus from
     * the live report instead, which runs once it has a terminal to receive it.
     */
    fun onActiveTabChanged(live: Boolean) {
        val newEngine = activeEngine ?: return
        val old = reportedEngine
        if (old != null && old != newEngine) reportTo(old, false, send = !tmuxReportsSwitchTo(old, newEngine))
        if (!live) return
        val focused = lastFocused ?: return
        // The gate hears the state either way. A select-window that changes the window
        // makes tmux report the switch itself, whose focus-in is the one the program
        // hears; returning to a tmux tab from an SSH tab selects its current window,
        // tmux stays silent, and the app's report is the only one that reaches it.
        reportTo(newEngine, focused, send = !tmuxReportsSwitchTo(null, newEngine))
    }

    /** Reports [focused] to [engine] through its gate, and remembers it as the reported tab. */
    private fun reportTo(engine: TerminalSessionEngine, focused: Boolean, send: Boolean = true) {
        reportedEngine = engine
        // The first report to the selected tab, sent or held back, is the moment the
        // switch is done being reported; later reports of the tab are plain again.
        val control = engine.tmuxControl
        if (control != null && control.pendingSelectWindowId == engine.tmuxView?.windowId) {
            control.pendingSelectWindowId = null
        }
        // One gate per tab: the state a switch left behind belongs to the tab it was
        // sent to, not to the tab that is active now.
        if (!focusGates.getOrPut(engine) { FocusGate() }.pass(focused)) return
        if (send) engine.sendFocusEvent(focused)
    }

    /**
     * Whether tmux itself reports switching from [old] to [engine]: both tabs share one
     * control session, focus-events is on, and the select-window the switch sent
     * changes the session's current window, which is the only switch tmux answers with
     * focus. [old] is the tab whose blur the question decides, or null for [engine]'s
     * own focus.
     */
    private fun tmuxReportsSwitchTo(old: TerminalSessionEngine?, engine: TerminalSessionEngine): Boolean {
        val control = engine.tmuxControl ?: return false
        if (old != null && old.tmuxControl !== control) return false
        return control.focusEvents && control.pendingSelectWindowId == engine.tmuxView?.windowId
    }

    fun onColorSchemeChanged(isDark: Boolean) {
        sessionRepository.tabs.value.forEach { it.engine.setColorScheme(isDark) }
    }

    fun onDefaultColorsChanged(fg: IntArray?, bg: IntArray?, cursor: IntArray?, palette: ByteArray?) {
        sessionRepository.tabs.value.forEach { it.engine.setDefaultColors(fg, bg, cursor, palette) }
    }

    // Reports come from the input view's focus listener and from the window's focus.
    // A new tab carries its own gate, so a session opening a new terminal starts clean.
    private val focusGates = mutableMapOf<TerminalSessionEngine, FocusGate>()

    // The focus the last report carried and the tab it went to, for a tab switch.
    private var lastFocused: Boolean? = null
    private var reportedEngine: TerminalSessionEngine? = null

    private val activeEngine: TerminalSessionEngine?
        get() = sessionRepository.activeTab.value?.engine
}

/** The text a custom action types and the modifiers it holds while typing it. */
internal data class CustomActionInput(val text: String, val modifiers: ModifierState) {
    companion object {
        fun of(action: TerminalCustomAction): CustomActionInput {
            val decoded = decodeCustomActionValue(action.payload)
            val enter = if (CustomActionModifier.Enter in decoded.modifiers) "\n" else ""
            return CustomActionInput(decoded.text + enter, modifierStateForCustomAction(decoded.modifiers))
        }
    }
}

/**
 * The terminal-facing focus state: the input view's focus listener and the window's
 * focus both report, often both for one real change, so only the transitions pass.
 */
internal class FocusGate {
    private var sent: Boolean? = null

    /** Whether [focused] is a transition from the last state passed, which it then becomes. */
    fun pass(focused: Boolean): Boolean {
        if (sent == focused) return false
        sent = focused
        return true
    }
}
