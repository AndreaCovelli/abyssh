package io.github.andreacovelli.abyssh.ui.components

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The on-screen keyboard asked for while a physical keyboard keeps it away, for voice
 * typing, emoji, or a script the physical keyboard can't type. It lasts until the user
 * asks again, or until the keyboard it brought hides: dismissed, or gone with the app.
 * It waits for the keyboard to show before it watches for it to hide, since the keyboard
 * takes a moment to come up.
 */
internal class OnDemandKeyboard {
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    private var shown = false

    fun toggle() {
        if (_active.value) end() else start()
    }

    fun end() {
        _active.value = false
        shown = false
    }

    fun onImeVisibilityChanged(visible: Boolean) {
        if (!_active.value) return
        if (visible) {
            shown = true
        } else if (shown) {
            end()
        }
    }

    private fun start() {
        shown = false
        _active.value = true
    }
}
