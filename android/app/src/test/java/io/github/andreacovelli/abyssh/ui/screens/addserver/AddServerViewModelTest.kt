package io.github.andreacovelli.abyssh.ui.screens.addserver

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.data.db.inMemoryDatabase
import io.github.andreacovelli.abyssh.data.repository.HostRepository
import io.github.andreacovelli.abyssh.data.repository.SshKeyRepository
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.service.network.LocalNetworkAccess
import io.github.andreacovelli.abyssh.service.ssh.HostKeyStore
import io.github.andreacovelli.abyssh.service.terminal.testSessionRepository
import io.github.andreacovelli.abyssh.ui.MainDispatcherRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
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
class AddServerViewModelTest {
    @get:Rule val mainDispatcher = MainDispatcherRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = inMemoryDatabase()
    private val hosts = HostRepository(db)
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val opened = mutableListOf<AddServerViewModel>()

    private fun viewModel(hostId: Long? = null, copy: Boolean = false) = AddServerViewModel(
        hostRepository = hosts,
        sshKeyRepository = SshKeyRepository(db),
        sessionRepository = testSessionRepository(db, sessionScope),
        localNetwork = LocalNetworkAccess(context),
        hostKeyStore = HostKeyStore(context.getSharedPreferences(HostKeyStore.PREFS_NAME, Context.MODE_PRIVATE)),
        copyName = { "copy of $it" },
        hostId = hostId,
        copy = copy,
    ).also { opened += it }

    private fun AddServerViewModel.fillIn() {
        updateName("web")
        updateHost("web.example")
        updateUsername("me")
    }

    @After
    fun tearDown() {
        opened.forEach { it.viewModelScope.cancel() }
        sessionScope.cancel()
        db.close()
    }

    @Test
    fun `copying a server fills in a new one under the copy's name`() = runTest {
        val original = hosts.save(HostProfile(name = "web", host = "web.example", username = "me", password = "pw"))
        val vm = viewModel(original.id, copy = true)
        vm.load.first { it == FormLoad.Ready }

        assertNull(vm.form.value.id)
        assertEquals("copy of web", vm.form.value.name)
        assertEquals("web.example", vm.form.value.host)
        assertEquals("pw", vm.form.value.password)
    }

    @Test
    fun `editing a server that is gone shows it as missing and saves nothing`() = runTest {
        val vm = viewModel(hostId = 42)
        vm.load.first { it == FormLoad.Missing }

        vm.fillIn()
        vm.save { error("saved a missing server") }

        assertFalse(vm.saving.value)
    }

    @Test
    fun `a second tap on Save saves nothing`() = runTest {
        val vm = viewModel()
        vm.fillIn()
        val saved = Channel<HostProfile>(Channel.UNLIMITED)

        vm.save(saved::trySend)
        vm.save(saved::trySend)
        saved.receive()
        advanceUntilIdle()

        assertTrue(vm.saving.value)
        assertTrue(saved.tryReceive().isFailure)
    }

    @Test
    fun `an incomplete form can't be saved`() {
        val vm = viewModel()
        vm.fillIn()
        vm.updatePort("70000")

        vm.save { error("saved an invalid port") }

        assertFalse(vm.saving.value)
    }

    @Test
    fun `editing the form clears the result of its connection test`() = runTest {
        val vm = viewModel()
        vm.fillIn()
        runCurrent()

        // The JVM has no native library, so the test fails.
        vm.testConnection()
        vm.testState.first { it.status == ConnectionTestStatus.Error }
        vm.updateHost("other.example")

        vm.testState.first { it.status == ConnectionTestStatus.Idle }
    }
}
