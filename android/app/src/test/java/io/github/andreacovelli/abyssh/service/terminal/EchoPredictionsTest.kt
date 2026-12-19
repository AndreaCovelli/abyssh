package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.model.EchoPredictionMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class EchoPredictionsTest {
    @Test
    fun `showing and removing predictions publishes no new bells to the tmux window`() = runTest {
        var screen = textSnapshot("$ ", cols = 8, cursorX = 2, cursorVisible = true)
        val pane = MutableStateFlow(SessionState(snapshot = screen))
        val bells = mutableListOf<Int>()
        val predictions = EchoPredictions(
            scope = backgroundScope,
            dispatcher = StandardTestDispatcher(testScheduler),
            mode = { EchoPredictionMode.Always },
            isShown = { true },
            currentScreen = { screen },
            state = pane,
            onPublished = { bells += pane.value.bellCount },
        )
        predictions.enabled = true
        predictions.onInput("a".toByteArray())
        screen = textSnapshot("$ a", cols = 8, cursorX = 3, cursorVisible = true)
        pane.value = SessionState(snapshot = predictions.onSnapshot(screen), bellCount = 1)
        bells.clear()

        predictions.onInput("b".toByteArray())
        assertEquals(4, pane.value.snapshot?.cursorX)
        predictions.onInput("\u007f".toByteArray())

        assertSame(screen, pane.value.snapshot)
        assertEquals(listOf(0, 0), bells)
    }
}
