package io.github.andreacovelli.abyssh.ui.screens.terminal

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.service.terminal.SessionState
import io.github.andreacovelli.abyssh.service.terminal.SessionStatus
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalConnectionStatusTest {
    @get:Rule
    val compose = createComposeRule()

    private val failure = UiText.Raw("Socket connection failed")
    private val failed = SessionState(status = SessionStatus.Error, error = failure)
    private val retry = MultiplexerUiState(preflightLoading = true, reconnectRecovery = true, recoveryTabId = "a")

    @Test
    fun `a failed tab keeps its screen through multiplexer checks and the login that follows`() {
        val checking = TerminalConnectionStatus(failed, retry, "a")
        assertTrue(checking.showLastScreen)
        assertEquals(null, checking.message)
        assertFalse(TerminalConnectionStatus(failed, retry, "b").showLastScreen)
        assertFalse(TerminalConnectionStatus(failed, MultiplexerUiState(preflightLoading = true), "a").showLastScreen)
        val connecting = SessionState(status = SessionStatus.Connecting)
        assertTrue(TerminalConnectionStatus(connecting, MultiplexerUiState(), "a").showLastScreen)
    }

    @Test
    fun `a failed connection and repeated multiplexer failures appear only on the recovery screen`() {
        val state = mutableStateOf(TerminalConnectionStatus(failed, MultiplexerUiState(), "a"))
        val notices = MutableSharedFlow<UiText>(extraBufferCapacity = 2)
        compose.setContent { TerminalNoticeEffects(state.value, notices) }
        compose.waitForIdle()
        assertTrue(state.value.showLastScreen)
        assertEquals(failure, state.value.message)
        val error = UiText.Raw("Multiplexer unavailable")
        repeat(2) {
            state.value = TerminalConnectionStatus(failed, retry, "a")
            compose.waitForIdle()
            val result = retry.copy(preflightLoading = false, preflightError = error)
            state.value = TerminalConnectionStatus(failed, result, "a")
            compose.waitForIdle()
            assertTrue(state.value.showLastScreen)
            assertEquals(error, state.value.message)
        }
        notices.tryEmit(error)
        compose.waitForIdle()
        assertEquals(0, ShadowToast.shownToastCount())
        notices.tryEmit(UiText.Raw("Other notice"))
        compose.waitForIdle()
        assertEquals(1, ShadowToast.shownToastCount())
    }

    @Test
    fun `a multiplexer failure for another tab still gets a toast`() {
        val result = retry.copy(preflightLoading = false, preflightError = failure)
        val other = TerminalConnectionStatus(SessionState(status = SessionStatus.Connected), result, "b")
        compose.setContent { TerminalNoticeEffects(other, emptyFlow()) }
        compose.waitForIdle()
        assertEquals(null, other.message)
        assertEquals(1, ShadowToast.shownToastCount())
    }
}
