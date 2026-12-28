package io.github.andreacovelli.abyssh.service.terminal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.andreacovelli.abyssh.data.secure.SecretBox
import io.github.andreacovelli.abyssh.model.Transport
import io.github.andreacovelli.abyssh.service.ssh.HostKeyStore
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Which shell gets what [TerminalSessionEngine.sendToRun] sends, seen by the notifications it makes the shell post. */
@RunWith(AndroidJUnit4::class)
class SendToRunTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val posted = LinkedBlockingQueue<Pair<String, String>>()
    private val engine by lazy {
        TerminalSessionEngine(
            publishClipboardText = {},
            publishNotifications = { program, notifications ->
                notifications.forEach { posted += program.runId to it.body }
            },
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
    fun close() {
        engine.dispose()
        scope.cancel()
    }

    private fun connect(message: String): String {
        engine.connect(TabSpec(transport = Transport.LocalShell, postConnectCommand = notify(message)), "test")
        val (runId, body) = nextPosted()
        assertEquals(message, body)
        return runId
    }

    private fun notify(message: String) = "printf '\\033]9;$message\\033\\\\\\\\'"

    private fun nextPosted() = checkNotNull(posted.poll(10, TimeUnit.SECONDS)) { "No notification arrived" }

    private fun notifyOn(occasion: String, message: String) = "printf '\\033]99;o=$occasion:p=body;$message\\033\\\\'\n"

    /** What the shell posts when it asks for an unfocused, an invisible, and a plain notification. */
    private fun bodiesPosted(run: String): List<String> {
        val script = notifyOn("unfocused", "unfocused") + notifyOn("invisible", "invisible") + "${notify("end")}\n"
        engine.sendToRun(run, script.toByteArray())
        return generateSequence { nextPosted().second }.takeWhile { it != "end" }.toList()
    }

    @Test
    fun aProgramHearsOfTheTabsFocusAndVisibilityThroughWhatItMayPost() {
        val run = connect("shell")
        assertEquals(listOf("unfocused", "invisible"), bodiesPosted(run))
        engine.addViewer()
        assertEquals(listOf("unfocused"), bodiesPosted(run))
        engine.reportFocus(true)
        assertEquals(emptyList<String>(), bodiesPosted(run))
        engine.attention.setCovered(true)
        assertEquals(listOf("unfocused", "invisible"), bodiesPosted(run))
        engine.attention.setCovered(false)
        assertEquals(emptyList<String>(), bodiesPosted(run))
        engine.reportFocus(false)
        assertEquals(listOf("unfocused"), bodiesPosted(run))
    }

    @Test
    fun aReportForAnEarlierShellNeverReachesTheNextOne() {
        val first = connect("first shell")
        engine.sendToRun(first, "${notify("same shell")}\n".toByteArray())
        assertEquals(first to "same shell", nextPosted())

        val second = connect("second shell")
        assertNotEquals(first, second)
        engine.sendToRun(first, "${notify("too late")}\n".toByteArray())
        engine.sendToRun(second, "${notify("on time")}\n".toByteArray())

        assertEquals(second to "on time", nextPosted())
    }
}
