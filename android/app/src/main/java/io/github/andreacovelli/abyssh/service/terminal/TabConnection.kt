package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxClientPane

/**
 * What feeds a tab's terminal: its own SSH or local shell connection, or one
 * window of a tmux control session. [connect] and [disconnect] may be called from any
 * thread; every other call runs on the tab's session thread.
 */
internal interface TabConnection {
    fun connect(spec: TabSpec, sessionKey: String)

    /** Closes the connection; [onClosed] runs on the session thread once it is closed. */
    fun disconnect(onClosed: () -> Unit)

    /** Applies [geometry] to the terminal and the far end. */
    fun resize(geometry: TerminalGeometry)

    /** Sends user input; a lost connection shows up in the session state, not here. */
    fun writeBestEffort(data: ByteArray)

    /** Sends the terminal's replies to the far end, such as answers to size queries. */
    fun flushPtyWrites()

    /**
     * Stops or resumes the traffic that only keeps a hidden tab up to date, so its radio
     * can sleep; the tab catches up once [quiet] is false again. While quiet, a failed
     * reconnect attempt waits for [quiet] to be false before the next one. Applies to
     * later connections too.
     */
    fun setQuiet(quiet: Boolean)

    /** Hears what the user does with the tab that bears on whether its connection still works. */
    val activity: TabActivity

    /**
     * Names the programs the tab shows for as long as they can be the same ones: until it
     * connects again, or in a tmux window until the tmux session ends.
     */
    val runId: String

    /**
     * Whether a quiet tab also pauses its output until it is shown. Programs writing to a
     * shell over the tab's own SSH connection then wait; in a tmux window they keep running,
     * and the tab catches up from tmux's history. A local shell doesn't pause.
     */
    fun setPauseHiddenOutput(enabled: Boolean) {}

    /**
     * The panes of the tmux window the tab shows, on the screen plain tmux draws, or null
     * when the tab doesn't attach to tmux itself or tmux can't say. Blocks for a round trip
     * to the host; call it on the session thread.
     */
    fun listTmuxPanes(): List<TmuxClientPane>? = null
}

/**
 * What the user does with a tab that an SSH connection takes as a reason to check that
 * its server still answers, as [KeepaliveProbe] describes. Calls run on the tab's session
 * thread.
 */
internal interface TabActivity {
    /** Whether anything shows the tab now. */
    fun setVisible(visible: Boolean)

    /** The user typed into the tab. */
    fun onTyped()
}
