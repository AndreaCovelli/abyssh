package io.github.andreacovelli.abyssh.ui.screens.keys

import androidx.lifecycle.viewModelScope
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.data.db.inMemoryDatabase
import io.github.andreacovelli.abyssh.data.repository.HostRepository
import io.github.andreacovelli.abyssh.data.repository.ImportResult
import io.github.andreacovelli.abyssh.data.repository.SshKeyRepository
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.ui.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeysViewModelTest {
    @get:Rule val mainDispatcher = MainDispatcherRule()

    private val db = inMemoryDatabase()
    private val vm by lazy { KeysViewModel(SshKeyRepository(db), HostRepository(db)) }
    private val pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----"

    @After
    fun tearDown() {
        vm.viewModelScope.cancel()
        db.close()
    }

    @Test
    fun `a second tap on Import adds nothing, and a later import works`() = runTest {
        val events = Channel<KeysEvent>(Channel.UNLIMITED)
        backgroundScope.launch { vm.events.collect(events::send) }
        runCurrent()

        vm.import("first", pem)
        vm.import("second tap", pem)
        assertEquals(KeysEvent.Imported("first", publicKeyDerived = false), events.receive())

        vm.import("later", pem)
        assertEquals(KeysEvent.Imported("later", publicKeyDerived = false), events.receive())
    }

    @Test
    fun `a name that is taken is reported with the name`() = runTest {
        val keys = SshKeyRepository(db)
        keys.import("taken", pem)
        val other = keys.import("other", pem) as ImportResult.Success

        vm.rename(other.key.id, " taken ")

        assertEquals(
            KeysEvent.RenameFailed(UiText.Resource(R.string.keys_rename_duplicate, "taken")),
            vm.events.first(),
        )
    }
}
