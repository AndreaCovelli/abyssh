package io.github.andreacovelli.abyssh.ui.screens.terminal

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.data.db.inMemoryDatabase
import io.github.andreacovelli.abyssh.data.repository.HostRepository
import io.github.andreacovelli.abyssh.data.repository.SettingsRepository
import io.github.andreacovelli.abyssh.data.repository.SshKeyRepository
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.service.terminal.SessionState
import io.github.andreacovelli.abyssh.service.terminal.SessionStatus
import io.github.andreacovelli.abyssh.service.terminal.TabSpec
import io.github.andreacovelli.abyssh.service.terminal.TmuxWindowAction
import io.github.andreacovelli.abyssh.service.terminal.testSessionRepository
import io.github.andreacovelli.abyssh.ui.MainDispatcherRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TerminalViewModelTest {
    @get:Rule val mainDispatcher = MainDispatcherRule()

    private val db = inMemoryDatabase()
    private val hosts = HostRepository(db)
    private val settings = SettingsRepository(ApplicationProvider.getApplicationContext<Context>())
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val sessions by lazy { testSessionRepository(db, sessionScope) }
    private val vm by lazy { TerminalViewModel(sessions, hosts, SshKeyRepository(db), settings) }

    @After
    fun tearDown() {
        vm.viewModelScope.cancel()
        sessions.disconnect()
        sessionScope.cancel()
        settings.setRequireAuthOnConnect(false)
        db.close()
    }

    @Test
    fun `a host's active tab is kept, and its newest tab is chosen from another host`() {
        val first = vm.openTab(TabSpec(hostId = 1, username = "me", host = "one"))
        val newest = vm.openTab(TabSpec(hostId = 1, username = "me", host = "one"))
        val other = vm.openTab(TabSpec(hostId = 2, username = "me", host = "two"))

        assertEquals(other.id, vm.activeTabId.value)
        assertEquals(newest, vm.selectTabForHost(1))
        vm.selectTab(first.id)
        assertEquals(first, vm.selectTabForHost(1))
        assertNull(vm.selectTabForHost(3))
        assertEquals(first.id, vm.activeTabId.value)
    }

    @Test
    fun `duplicating a tab opens another with the same settings`() {
        val tab = vm.openTab(TabSpec(hostId = 1, username = "me", host = "one"))

        val copy = checkNotNull(vm.duplicateTab(tab.id))

        assertEquals(tab.spec, copy.spec)
        assertEquals(listOf(tab, copy), vm.tabs.value)
        assertNull(vm.duplicateTab("closed"))
    }

    @Test
    fun `a tmux window dialog names its tab and window`() {
        val shown = SessionState(status = SessionStatus.Connected, title = "2:vim: notes")

        assertEquals(TmuxWindowPrompt("tab", "vim: notes"), tmuxWindowPrompt("tab", shown))
    }

    @Test
    fun `without a connection, asking about a tmux window says to wait and opens no dialog`() = runTest {
        vm.openTab(TabSpec(hostId = 1, username = "me", host = "one"))
        val notices = mutableListOf<UiText>()
        backgroundScope.launch { vm.notices.collect { notices += it } }
        runCurrent()
        val overlay = TerminalOverlayState()

        runTmuxCommand(vm, overlay, TmuxWindowAction.KillWindow)
        runTmuxCommand(vm, overlay, action = null)
        runCurrent()

        assertNull(overlay.killingWindow)
        assertNull(overlay.renamingWindow)
        val wait = UiText.Resource(R.string.tmux_action_needs_connection)
        assertEquals(listOf<UiText>(wait, wait), notices)
    }

    @Test
    fun `opening a tab asks to verify when the host, its jump host or the setting does`() = runTest {
        suspend fun verifies(host: HostProfile) = checkNotNull(vm.prepareTabOpenForHost(host.id)).requiresVerification
        val open = hosts.save(HostProfile(name = "open", host = "o", username = "me"))
        val guarded = hosts.save(
            HostProfile(name = "guarded", host = "g", username = "me", requireAuthOnConnect = true),
        )
        val behind = hosts.save(HostProfile(name = "behind", host = "b", username = "me", jumpHostId = guarded.id))

        assertFalse(verifies(open))
        assertTrue(verifies(guarded))
        assertTrue(verifies(behind))
        settings.setRequireAuthOnConnect(true)
        assertTrue(verifies(open))
        assertNull(vm.prepareTabOpenForHost(hostId = 999))
    }
}
