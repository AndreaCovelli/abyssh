package io.github.andreacovelli.abyssh.service.terminal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.model.UiTextException
import io.github.andreacovelli.abyssh.service.ssh.HostKeyPolicy
import io.github.andreacovelli.abyssh.service.ssh.HostKeyRejectedException
import io.github.andreacovelli.abyssh.service.ssh.HostKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MultiplexerPreflightTest {

    private lateinit var store: HostKeyStore
    private lateinit var policy: HostKeyPolicy
    private lateinit var preflight: MultiplexerPreflight
    private var attempts = 0

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("preflight_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        store = HostKeyStore(prefs)
        preflight = MultiplexerPreflight(store) { policy ->
            this.policy = policy
            RemoteMultiplexerProbe(hostKeyPolicy = policy)
        }
    }

    /** What the probe does on connect: refuses an untrusted key the way NativeSshService does. */
    private fun connect(): String {
        attempts++
        if (!policy.verify(HOST, PORT, ALGORITHM, KEY)) {
            throw HostKeyRejectedException()
        }
        return "session"
    }

    @Test
    fun `an accepted key is saved and the check runs again`() = runTest {
        val result = async { preflight.run { connect() } }

        val prompt = withContext(Dispatchers.Default) {
            withTimeout(TIMEOUT_MS) { preflight.hostKeyPrompt.first { it != null } }
        }
        assertEquals(HOST, prompt?.host)
        preflight.respond(true)

        assertEquals("session", withContext(Dispatchers.Default) { withTimeout(TIMEOUT_MS) { result.await() } })
        assertEquals(2, attempts)
        assertArrayEquals(KEY, store.loadKey(HOST, PORT, ALGORITHM))
        assertNull(preflight.hostKeyPrompt.value)
    }

    @Test
    fun `a rejected key fails the check and is not saved`() = runTest {
        val result = async { runCatching { preflight.run { connect() } } }

        withContext(Dispatchers.Default) {
            withTimeout(TIMEOUT_MS) { preflight.hostKeyPrompt.first { it != null } }
        }
        preflight.respond(false)

        val failure = withContext(Dispatchers.Default) { withTimeout(TIMEOUT_MS) { result.await() } }
        assertEquals("Host key rejected", failure.exceptionOrNull()?.message)
        assertEquals(1, attempts)
        assertNull(store.loadKey(HOST, PORT, ALGORITHM))
    }

    @Test
    fun `a cancel between attempts raises no prompt`() = runTest {
        val error = try {
            preflight.run {
                policy.verify(HOST, PORT, ALGORITHM, KEY)
                preflight.cancel()
                throw HostKeyRejectedException()
            }
            error("Expected IllegalStateException")
        } catch (error: IllegalStateException) {
            error
        }

        assertEquals("Disconnected while preparing the connection", error.message)
        assertNull(preflight.hostKeyPrompt.value)
        assertNull(store.loadKey(HOST, PORT, ALGORITHM))
    }

    @Test
    fun `an unrelated error after an untrusted key is not treated as a refusal`() = runTest {
        val error = try {
            preflight.run<Unit> {
                policy.verify(HOST, PORT, ALGORITHM, KEY)
                error("socket closed")
            }
            error("Expected IllegalStateException")
        } catch (error: IllegalStateException) {
            error
        }

        assertEquals("socket closed", error.message)
        assertNull(preflight.hostKeyPrompt.value)
        assertNull(store.loadKey(HOST, PORT, ALGORITHM))
    }

    @Test
    fun `a failure with no untrusted key is reported as it is`() = runTest {
        val error = try {
            preflight.run<Unit> { throw UiTextException(UiText.Raw("tmux missing"), "tmux unavailable") }
            error("Expected UiTextException")
        } catch (error: UiTextException) {
            error
        }

        assertEquals("tmux unavailable", error.message)
        assertNull(preflight.hostKeyPrompt.value)
    }

    private companion object {
        const val HOST = "devbox"
        const val PORT = 22
        const val ALGORITHM = "ssh-ed25519"
        const val TIMEOUT_MS = 5_000L
        val KEY = "host-key".toByteArray()
    }
}
