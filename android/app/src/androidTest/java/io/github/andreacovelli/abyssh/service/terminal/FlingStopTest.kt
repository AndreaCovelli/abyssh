package io.github.andreacovelli.abyssh.service.terminal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.andreacovelli.abyssh.data.secure.SecretBox
import io.github.andreacovelli.abyssh.model.Transport
import io.github.andreacovelli.abyssh.service.ssh.HostKeyStore
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Which calls to [TerminalSessionEngine] end a fling, with a shell that filled the scrollback. */
@RunWith(AndroidJUnit4::class)
class FlingStopTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fling = Job()
    private val engine by lazy {
        TerminalSessionEngine(
            publishClipboardText = {},
            publishNotifications = { _, _ -> },
            kittyImages = KittyImageStore(folder.root) { SecretBox(SecretKeySpec(ByteArray(32), "AES")) },
            scrollbackLimitBytes = { 1024 * 1024 },
            scope = scope,
            localShellService = NativeLocalShellService(context.filesDir, context.cacheDir),
            hostKeyStore = HostKeyStore(
                context.getSharedPreferences(HostKeyStore.PREFS_NAME, Context.MODE_PRIVATE),
            ),
            viewSize = TerminalViewSize(),
        )
    }

    @Before
    fun fillTheScrollback(): Unit = runBlocking {
        engine.addViewer()
        val fill = "i=0; while [ \$i -lt 500 ]; do echo \$i; i=\$((i+1)); done; echo fill''ed"
        engine.connect(TabSpec(transport = Transport.LocalShell, postConnectCommand = fill), "test")
        // The output has the word in one piece; the echo of the command doesn't.
        withTimeout(10_000) { while (engine.search("filled").size <= 1) delay(20) }
    }

    @After
    fun close() = runBlocking {
        engine.dispose()
        // Lets the session thread close the shell and the terminal first.
        withTimeout(10_000) { scope.coroutineContext.job.children.toList().joinAll() }
        scope.cancel()
    }

    /** Whether the fling still runs once the session thread took everything asked of it. */
    private fun flingRuns(): Boolean = runBlocking {
        engine.search("filled")
        fling.isActive
    }

    private fun swipeAndFling() {
        engine.scroll(-20, 0f, 0f)
        engine.scroll(-1, 0f, 0f, fling)
        assertTrue(flingRuns())
    }

    @Test
    fun goingBackToTheBottomAsKeysDoEndsTheFling() {
        swipeAndFling()
        engine.scrollToActive()
        engine.scroll(-1, 0f, 0f, fling)

        assertFalse(flingRuns())
    }

    @Test
    fun aJumpByPagesEndsTheFling() {
        swipeAndFling()
        engine.scrollBy(-1, ScrollUnit.Page)
        engine.scroll(-1, 0f, 0f, fling)

        assertFalse(flingRuns())
    }

    @Test
    fun aJumpToASearchMatchEndsTheFling() {
        swipeAndFling()
        engine.scrollToScreenRow(100)
        engine.scroll(-1, 0f, 0f, fling)

        assertFalse(flingRuns())
    }

    @Test
    fun aTabTakesNoFlingFromBeforeItWasLeft() {
        engine.scroll(-20, 0f, 0f)
        engine.removeViewer()
        engine.addViewer()
        engine.scroll(-1, 0f, 0f, fling)

        assertFalse(flingRuns())
    }

    @Test
    fun theStepThatReachesTheBottomEndsTheFling() {
        swipeAndFling()
        engine.scroll(100, 0f, 0f, fling)

        assertFalse(flingRuns())
    }
}
