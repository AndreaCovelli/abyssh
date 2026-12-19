package io.github.andreacovelli.abyssh.ui.screens.terminal

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.service.terminal.TerminalSessionRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalSearchControllerTest {
    @Test
    fun `opening an open bar asks for focus and keeps the query`() = runTest(UnconfinedTestDispatcher()) {
        val repository = TerminalSessionRepository.getInstance(ApplicationProvider.getApplicationContext<Application>())
        val search = TerminalSearchController(repository, backgroundScope)

        search.open()
        assertEquals(0, search.focusRequests.value)
        search.setQuery("abc")
        search.open()
        assertEquals(1, search.focusRequests.value)
        assertEquals("abc", search.state.value?.query)

        search.close()
        assertNull(search.state.value)
        search.open()
        assertEquals(1, search.focusRequests.value)
        assertEquals("", search.state.value?.query)
    }
}
