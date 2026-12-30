package io.github.andreacovelli.abyssh.service.terminal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.andreacovelli.abyssh.data.secure.SecretBox
import io.github.andreacovelli.abyssh.model.Transport
import io.github.andreacovelli.abyssh.service.ssh.HostKeyStore
import io.github.andreacovelli.abyssh.ui.terminal.visibleScreenText
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReconnectScreenTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engine by lazy {
        TerminalSessionEngine(
            publishClipboardText = {},
            publishNotifications = { _, _ -> },
            kittyImages = KittyImageStore(folder.root) { SecretBox(SecretKeySpec(ByteArray(32), "AES")) },
            scrollbackLimitBytes = { 0 },
            scope = scope,
            localShellService = NativeLocalShellService(context.filesDir, context.cacheDir),
            hostKeyStore = HostKeyStore(
                context.getSharedPreferences(HostKeyStore.PREFS_NAME, Context.MODE_PRIVATE),
            ),
            viewSize = TerminalViewSize(),
        )
    }

    @After
    fun close() = runBlocking {
        engine.dispose()
        // Lets the session thread close the shell and the terminal first.
        withTimeout(10_000) { scope.coroutineContext.job.children.toList().joinAll() }
        scope.cancel()
    }

    @Test
    fun failedRetryAndResizeKeepThePreviousScreenUntilAnotherShellOpens(): Unit = runBlocking {
        withTimeout(15_000) {
            engine.addViewer()
            val shell = TabSpec(transport = Transport.LocalShell, postConnectCommand = "echo prev''ious")
            engine.connect(shell, "test")
            engine.state.first { it.shows("previous") }

            // Refuse the connection locally, after the new blank grid has been created.
            engine.connect(TabSpec(host = "127.0.0.1", port = 1, username = "test"), "test")
            val failed = engine.state.first { it.status == SessionStatus.Error }
            assertTrue(failed.shows("previous"))
            engine.resize(60, 20, 8, 16, 480, 320)
            engine.search("") // Wait for the session thread to handle the resize.
            assertTrue(engine.state.value.shows("previous"))

            engine.connect(shell.copy(postConnectCommand = "echo rep''laced"), "test")
            engine.state.first { it.shows("replaced") }
        }
    }

    private fun SessionState.shows(marker: String) = snapshot?.let { marker in visibleScreenText(it) } == true
}
