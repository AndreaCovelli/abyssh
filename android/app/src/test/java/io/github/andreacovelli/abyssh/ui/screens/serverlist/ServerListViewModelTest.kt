package io.github.andreacovelli.abyssh.ui.screens.serverlist

import android.content.Context
import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.data.db.inMemoryDatabase
import io.github.andreacovelli.abyssh.data.repository.HostRepository
import io.github.andreacovelli.abyssh.data.repository.SettingsRepository
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.service.terminal.testSessionRepository
import io.github.andreacovelli.abyssh.ui.MainDispatcherRule
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ServerListViewModelTest {
    @get:Rule val mainDispatcher = MainDispatcherRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = inMemoryDatabase()
    private val hosts = HostRepository(db)
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val uri = Uri.parse("content://test/ssh_config")
    private val vm by lazy {
        ServerListViewModel(
            hostRepository = hosts,
            sessionRepository = testSessionRepository(db, sessionScope),
            hostListSettings = SettingsRepository(context).hostList,
            contentResolver = context.contentResolver,
        )
    }

    @After
    fun tearDown() {
        vm.viewModelScope.cancel()
        sessionScope.cancel()
        db.close()
    }

    @Test
    fun `deleting a jump host is refused with the names of the hosts behind it`() = runTest {
        val jump = hosts.save(HostProfile(name = "bastion", host = "b", username = "me"))
        hosts.save(HostProfile(name = "inner", host = "10.0.0.1", username = "me", jumpHostId = jump.id))

        vm.deleteServer(jump.id)

        assertEquals(
            UiText.Resource(R.string.server_list_delete_jump_host, "inner"),
            vm.messages.first(),
        )
    }

    @Test
    fun `the search matches the name, address and user, ignoring case`() = runTest {
        hosts.save(HostProfile(name = "Web", host = "one.example", username = "root"))
        hosts.save(HostProfile(name = "db", host = "WEB.example", username = "root"))
        hosts.save(HostProfile(name = "mail", host = "two.example", username = "webmaster"))
        hosts.save(HostProfile(name = "other", host = "three.example", username = "root"))

        vm.updateSearchQuery(" web ")

        val found = vm.hosts.first { it.size == 3 }
        assertEquals(setOf("Web", "db", "mail"), found.map { it.name }.toSet())
    }

    @Test
    fun `an ssh_config import waits for the user, then says how many hosts it added`() = runTest {
        val config = "Host web\n  HostName web.example\n  User me\n"
        shadowOf(context.contentResolver).registerInputStream(uri, config.byteInputStream())

        vm.readSshConfig(uri)
        val plan = checkNotNull(vm.sshConfigImport.first { it != null })
        assertEquals(listOf("web"), plan.hosts.map { it.name })
        assertEquals(emptyList<HostProfile>(), hosts.getAll())

        vm.confirmSshConfigImport()
        assertNull(vm.sshConfigImport.value)
        assertEquals(UiText.Plural(R.plurals.ssh_config_imported, 1), vm.messages.first())
    }

    @Test
    fun `an ssh_config file that can't be read is reported`() = runTest {
        shadowOf(context.contentResolver).registerInputStream(
            uri,
            object : InputStream() {
                override fun read(): Int = throw IOException("gone")
            },
        )

        vm.readSshConfig(uri)

        assertEquals(UiText.Resource(R.string.ssh_config_read_failed), vm.messages.first())
        assertNull(vm.sshConfigImport.value)
    }
}
