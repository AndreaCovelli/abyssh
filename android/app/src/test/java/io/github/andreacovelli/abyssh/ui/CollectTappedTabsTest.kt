package io.github.andreacovelli.abyssh.ui

import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.service.terminal.KittyReport
import io.github.andreacovelli.abyssh.service.terminal.NotificationTap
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
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CollectTappedTabsTest {
    private val tap = MutableStateFlow<NotificationTap?>(null)
    private val opened = mutableListOf<Pair<String, Boolean>>()
    private val reports = mutableListOf<KittyReport>()

    private fun tapOn(tabId: String) =
        NotificationTap(tabId, KittyReport(tabId, "run", null, "id", activated = true, closed = true))

    private suspend fun collect(
        requiresVerification: suspend (String) -> Boolean = { true },
        opens: suspend () -> Boolean = { true },
    ) = collectTappedTabs(tap, requiresVerification, reports::add) { tabId, required ->
        opened += tabId to required
        opens()
    }

    @Test
    fun `a tap the lock screen interrupts opens its tab after the unlock`() = runTest {
        tap.value = tapOn("a")
        val interrupted = launch { collect(requiresVerification = { CompletableDeferred<Boolean>().await() }) }
        runCurrent()
        interrupted.cancelAndJoin()
        assertEquals(tapOn("a"), tap.value)
        assertTrue(reports.isEmpty())

        backgroundScope.launch { collect() }
        runCurrent()

        assertEquals(listOf("a" to true), opened)
        assertNull(tap.value)
    }

    @Test
    fun `a tap whose prompt a new activity interrupts asks again`() = runTest {
        tap.value = tapOn("a")
        val interrupted = launch { collect { CompletableDeferred<Boolean>().await() } }
        runCurrent()
        interrupted.cancelAndJoin()

        assertEquals(tapOn("a"), tap.value)
        assertTrue(reports.isEmpty())
    }

    @Test
    fun `a tap during the lookup of another opens next`() = runTest {
        val lookup = CompletableDeferred<Boolean>()
        backgroundScope.launch { collect(requiresVerification = { lookup.await() }) }
        tap.value = tapOn("a")
        runCurrent()
        tap.value = tapOn("b")
        lookup.complete(false)
        runCurrent()

        assertEquals(listOf("a" to false, "b" to false), opened)
        assertNull(tap.value)
        // Whoever replaces a tap reports it.
        assertEquals(listOf(tapOn("b").report), reports)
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
    fun `a cancelled prompt reports only that the card is gone`() = runTest {
        backgroundScope.launch { collect { false } }
        tap.value = tapOn("a")
        runCurrent()

        assertEquals(listOf(tapOn("a").report?.copy(activated = false)), reports)
        assertNull(tap.value)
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
