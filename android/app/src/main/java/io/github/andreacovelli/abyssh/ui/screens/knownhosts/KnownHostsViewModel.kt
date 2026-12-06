package io.github.andreacovelli.abyssh.ui.screens.knownhosts

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.andreacovelli.abyssh.service.ssh.HostKeyStore
import io.github.andreacovelli.abyssh.service.ssh.KnownHostKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class KnownHostsViewModel(application: Application) : AndroidViewModel(application) {
    private val store =
        HostKeyStore(application.getSharedPreferences(HostKeyStore.PREFS_NAME, Application.MODE_PRIVATE))

    private val _keys = MutableStateFlow(store.knownHostKeys())
    val keys: StateFlow<List<KnownHostKey>> = _keys.asStateFlow()

    fun forget(key: KnownHostKey) {
        store.forget(key.host, key.port, key.algorithm)
        _keys.value = store.knownHostKeys()
    }

    companion object {
        fun factory(application: Application): ViewModelProvider.Factory =
            viewModelFactory {
                initializer { KnownHostsViewModel(application) }
            }
    }
}
