package io.github.andreacovelli.abyssh.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDemandKeyboardTest {

    @Test
    fun `asking again puts the keyboard away`() {
        val keyboard = OnDemandKeyboard()
        keyboard.toggle()
        assertTrue(keyboard.active.value)
        keyboard.toggle()
        assertFalse(keyboard.active.value)
    }

    @Test
    fun `the keyboard not up yet keeps the request`() {
        val keyboard = OnDemandKeyboard()
        keyboard.toggle()
        keyboard.onImeVisibilityChanged(false)
        assertTrue(keyboard.active.value)
    }

    @Test
    fun `the keyboard hiding after it showed ends the request`() {
        val keyboard = OnDemandKeyboard()
        keyboard.toggle()
        keyboard.onImeVisibilityChanged(true)
        keyboard.onImeVisibilityChanged(false)
        assertFalse(keyboard.active.value)
    }

    @Test
    fun `a keyboard hidden before the last request doesn't end it`() {
        val keyboard = OnDemandKeyboard()
        keyboard.toggle()
        keyboard.onImeVisibilityChanged(true)
        keyboard.end()
        keyboard.toggle()
        keyboard.onImeVisibilityChanged(false)
        assertTrue(keyboard.active.value)
    }

    @Test
    fun `the keyboard showing without a request changes nothing`() {
        val keyboard = OnDemandKeyboard()
        keyboard.onImeVisibilityChanged(true)
        keyboard.toggle()
        keyboard.onImeVisibilityChanged(false)
        assertTrue(keyboard.active.value)
    }
}
