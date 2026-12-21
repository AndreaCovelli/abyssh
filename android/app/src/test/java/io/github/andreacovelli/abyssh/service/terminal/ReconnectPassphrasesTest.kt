package io.github.andreacovelli.abyssh.service.terminal

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.service.ssh.SshJumpHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReconnectPassphrasesTest {
    private val sessions = TerminalSessionRepository.getInstance(
        ApplicationProvider.getApplicationContext<Application>(),
    )
    private val requests = sessions.reconnectPassphrases
    private val jump = SshJumpHost("gateway", "gateway.example", 22, "me", AuthMethod.KeyWithPassphrase)
    private val target = TabSpec(hostId = 1, username = "me", host = "target", keyPassphrase = "target-only")

    @After
    fun tearDown() {
        sessions.disconnect()
    }

    @Test
    fun `one answer after an edit goes only to the tabs being reconnected`() {
        val first = sessions.openTab(target)
        val second = sessions.openTab(target)
        val other = sessions.openTab(target)
        sessions.applyHostUpdate(target.copy(jumpHost = jump))
        assertNotNull(first.spec.loginError())

        sessions.reconnectTabs(listOf(first, second))
        val prompt = checkNotNull(requests.pending.value)
        assertEquals(jump.name, prompt.jumpHostName)
        requests.confirm(prompt, "answer")

        assertNull(requests.pending.value)
        listOf(first, second).forEach { tab ->
            assertNull(tab.spec.loginError())
            assertEquals(jump.copy(keyPassphrase = "answer", keyPassphraseTyped = true), tab.spec.jumpHost)
            assertEquals(target.keyPassphrase, tab.spec.keyPassphrase)
        }
        assertEquals(jump, other.spec.jumpHost)
    }

    @Test
    fun `cancelling leaves the connection alone and discards a late answer`() {
        val tab = sessions.openTab(target.copy(jumpHost = jump))
        var reconnected = false
        requests.whenReady(listOf(tab)) { reconnected = true }
        val prompt = checkNotNull(requests.pending.value)
        requests.cancel()
        requests.confirm(prompt, "late")
        assertFalse(reconnected)
        assertEquals(jump, tab.spec.jumpHost)
        assertNull(requests.pending.value)
    }

    @Test
    fun `closed or edited tabs are skipped and a saved passphrase is kept`() {
        val closed = sessions.openTab(target.copy(jumpHost = jump))
        val edited = sessions.openTab(target.copy(jumpHost = jump))
        val saved = sessions.openTab(target.copy(jumpHost = jump.copy(keyPassphrase = "saved")))
        var reconnected = emptyList<TabSession>()
        requests.whenReady(listOf(closed, edited, saved)) { reconnected = it }
        assertTrue(reconnected.isEmpty())
        sessions.endTab(closed.id)
        edited.spec = target
        requests.confirm(checkNotNull(requests.pending.value), "answer")
        assertEquals(listOf(saved), reconnected)
        assertEquals(jump, closed.spec.jumpHost)
        assertNull(edited.spec.jumpHost)
        assertEquals("saved", saved.spec.jumpHost?.keyPassphrase)
    }
}
