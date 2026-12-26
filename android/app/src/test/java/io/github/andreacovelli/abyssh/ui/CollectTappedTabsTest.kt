package io.github.andreacovelli.abyssh.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.service.terminal.KittyReport
import io.github.andreacovelli.abyssh.service.terminal.NotificationTap
import io.github.andreacovelli.abyssh.service.terminal.TerminalProgram
import io.github.andreacovelli.abyssh.service.terminal.replaceWith
import io.github.andreacovelli.abyssh.ui.security.AppLockState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CollectTappedTabsTest {
    @get:Rule
    val mainDispatcher = MainDispatcherRule()

    private val tap = MutableStateFlow<NotificationTap?>(null)
    private val opened = mutableListOf<String>()
    private val reports = mutableListOf<KittyReport>()

    private fun tapOn(tabId: String) =
        NotificationTap(tabId, KittyReport(tabId, TerminalProgram("run"), "id", activated = true, closed = true))

    private suspend fun collect(opens: Boolean = true, verify: suspend (NotificationTap) -> Boolean = { true }) =
        collectTappedTabs(tap, reports::add, verify) { tapped ->
            opened += tapped.tabId
            opens
        }

    @Test
    fun `a tap whose check the lock screen or a new activity cancels asks again`() = runTest {
        tap.value = tapOn("a")
        val interrupted = launch { collect { CompletableDeferred<Boolean>().await() } }
        runCurrent()
        interrupted.cancelAndJoin()
        assertEquals(tapOn("a"), tap.value)
        assertTrue(opened.isEmpty() && reports.isEmpty())

        backgroundScope.launch { collect() }
        runCurrent()

        assertEquals(listOf("a"), opened)
        assertNull(tap.value)
    }

    @Test
    fun `of two taps only the later one's tab opens`() = runTest {
        val lookup = CompletableDeferred<Boolean>()
        backgroundScope.launch { collect { lookup.await() } }
        tap.replaceWith(tapOn("a"), reports::add)
        runCurrent()
        tap.replaceWith(tapOn("b"), reports::add)
        lookup.complete(true)
        runCurrent()

        assertEquals(listOf("b"), opened)
        assertNull(tap.value)
        assertEquals(listOf(tapOn("a").report?.withoutTap, tapOn("b").report), reports)
    }

    @Test
    fun `closing the app while a tap waits reports only that its card is gone`() {
        tap.value = tapOn("a")

        tap.replaceWith(null, reports::add)
        tap.replaceWith(null, reports::add)

        assertNull(tap.value)
        assertEquals(listOf(tapOn("a").report?.withoutTap), reports)
    }

    @Test
    fun `the program hears of the tap only once the tab opened`() = runTest {
        val prompt = CompletableDeferred<Boolean>()
        backgroundScope.launch { collect { prompt.await() } }
        tap.value = tapOn("a")
        runCurrent()
        assertTrue(reports.isEmpty())

        prompt.complete(true)
        runCurrent()

        assertEquals(listOf(tapOn("a").report), reports)
    }

    @Test
    fun `a refused check or a tab that can't open reports only that the card is gone`() = runTest {
        for (collecting in listOf(launch { collect { false } }, launch { collect(opens = false) })) {
            tap.value = tapOn("a")
            runCurrent()
            assertNull(tap.value)
            collecting.cancelAndJoin()
        }

        assertEquals(List(2) { tapOn("a").report?.withoutTap }, reports)
    }

    @Test
    fun `a check waits for the app to be on screen and still unlocked`() = runTest {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        val lock = AppLockState().apply { markUnlocked() }
        var ran = 0
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        backgroundScope.launch { owner.lifecycle.whenUnlocked(lock, MutableStateFlow(true)) { ran++ } }
        runCurrent()

        // The user leaves and comes back.
        lock.stopped()
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        runCurrent()
        assertEquals(0, ran)

        lock.markUnlocked()
        runCurrent()
        assertEquals(1, ran)
    }

    @Test
    fun `a deleted host asks to verify, and otherwise the host or its jump host decides`() = runTest {
        fun host(id: Long, asks: Boolean = false, jump: Long? = null) =
            HostProfile(id = id, name = "", host = "h", username = "me", requireAuthOnConnect = asks, jumpHostId = jump)
        val hosts = listOf(host(1), host(2, asks = true), host(3, jump = 2)).associateBy { it.id }
        suspend fun asks(id: Long?) = hostRequiresVerification(id) { hosts[it] }

        assertFalse(asks(null))
        assertFalse(asks(1))
        assertTrue(asks(2))
        assertTrue(asks(3))
        assertTrue(asks(4))
    }
}
