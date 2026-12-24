package io.github.andreacovelli.abyssh.service.terminal

/**
 * A tab's focus as its program knows it: the input view's focus listener and the window's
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
