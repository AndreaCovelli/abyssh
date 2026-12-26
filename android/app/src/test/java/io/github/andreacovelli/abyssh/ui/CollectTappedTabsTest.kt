package io.github.andreacovelli.abyssh.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CollectTappedTabsTest {
    private val tappedTab = MutableStateFlow<String?>(null)
    private val opened = mutableListOf<Pair<String, Boolean>>()

    private suspend fun collect(requiresVerification: suspend (String) -> Boolean) =
        collectTappedTabs(tappedTab, requiresVerification) { tabId, required -> opened += tabId to required }

    @Test
    fun `a tap the lock screen interrupts opens its tab after the unlock`() = runTest {
        tappedTab.value = "a"
        val interrupted = launch { collect { CompletableDeferred<Boolean>().await() } }
        runCurrent()
        interrupted.cancelAndJoin()
        assertEquals("a", tappedTab.value)

        backgroundScope.launch { collect { true } }
        runCurrent()

        assertEquals(listOf("a" to true), opened)
        assertNull(tappedTab.value)
    }

    @Test
    fun `a tap whose prompt a new activity interrupts asks again`() = runTest {
        tappedTab.value = "a"
        val interrupted = launch {
            collectTappedTabs(tappedTab, { true }) { _, _ -> CompletableDeferred<Unit>().await() }
        }
        runCurrent()
        interrupted.cancelAndJoin()

        assertEquals("a", tappedTab.value)
    }

    @Test
    fun `a tap during the lookup of another opens next`() = runTest {
        val lookup = CompletableDeferred<Boolean>()
        backgroundScope.launch { collect { lookup.await() } }
        tappedTab.value = "a"
        runCurrent()
        tappedTab.value = "b"
        lookup.complete(false)
        runCurrent()

        assertEquals(listOf("a" to false, "b" to false), opened)
        assertNull(tappedTab.value)
    }
}
