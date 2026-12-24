package io.github.andreacovelli.abyssh.ui.screens.knownhosts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.service.ssh.HostKeyStore
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KnownHostsViewModelTest {
    @Test
    fun `forgetting a key takes only that key off the list`() {
        val prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("known_hosts_test", Context.MODE_PRIVATE)
        val store = HostKeyStore(prefs)
        store.saveKey("a.example", 22, "ED25519", byteArrayOf(1))
        store.saveKey("b.example", 22, "ED25519", byteArrayOf(2))
        val vm = KnownHostsViewModel(store)

        vm.forget(vm.keys.value.first { it.host == "a.example" })

        assertEquals(listOf("b.example"), vm.keys.value.map { it.host })
    }
}
