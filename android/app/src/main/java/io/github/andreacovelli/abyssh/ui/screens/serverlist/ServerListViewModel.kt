package io.github.andreacovelli.abyssh.ui.screens.serverlist

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.data.db.AppDatabase
import io.github.andreacovelli.abyssh.data.repository.HostListSettings
import io.github.andreacovelli.abyssh.data.repository.HostRepository
import io.github.andreacovelli.abyssh.data.repository.HostSort
import io.github.andreacovelli.abyssh.data.repository.SettingsRepository
import io.github.andreacovelli.abyssh.data.repository.SshConfigImportPlan
import io.github.andreacovelli.abyssh.data.repository.planSshConfigImport
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.Transport
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.service.ssh.SshConfigParser
import io.github.andreacovelli.abyssh.service.terminal.OpenTab
import io.github.andreacovelli.abyssh.service.terminal.TabSession
import io.github.andreacovelli.abyssh.service.terminal.TerminalSessionRepository
import io.github.andreacovelli.abyssh.service.terminal.sessionLabel
import io.github.andreacovelli.abyssh.ui.components.readTextFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Far more than any real ssh_config, so a wrong pick can't fill memory.
private const val MAX_SSH_CONFIG_BYTES = 1024 * 1024

@OptIn(ExperimentalCoroutinesApi::class)
class ServerListViewModel(
    private val hostRepository: HostRepository,
    private val sessionRepository: TerminalSessionRepository,
    private val hostListSettings: HostListSettings,
    private val contentResolver: ContentResolver,
) : ViewModel() {
    private val searchQuery = MutableStateFlow("")

    private val allHosts: StateFlow<List<HostProfile>> = hostRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val hosts: StateFlow<List<HostProfile>> = allHosts
        .combine(searchQuery) { hosts, query ->
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@combine hosts
            hosts.filter { host ->
                host.name.contains(trimmed, ignoreCase = true) ||
                    host.host.contains(trimmed, ignoreCase = true) ||
                    host.username.contains(trimmed, ignoreCase = true)
            }
        }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            emptyList(),
        )

    val sort: StateFlow<HostSort> = hostListSettings.sort

    val collapsedSections: StateFlow<Set<String>> = hostListSettings.collapsedSections

    internal val sections: StateFlow<List<HostSection>> = hosts
        .combine(sort, ::organizeHosts)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _sshConfigImport = MutableStateFlow<SshConfigImportPlan?>(null)

    /** The import waiting for the user to confirm it. */
    val sshConfigImport: StateFlow<SshConfigImportPlan?> = _sshConfigImport.asStateFlow()

    private val _messages = MutableSharedFlow<UiText>(extraBufferCapacity = 4)
    val messages: SharedFlow<UiText> = _messages.asSharedFlow()

    fun setSort(sort: HostSort) = hostListSettings.setSort(sort)

    fun toggleSection(key: String) = hostListSettings.toggleSection(key)

    fun setFavorite(id: Long, favorite: Boolean) {
        viewModelScope.launch { hostRepository.setFavorite(id, favorite) }
    }

    /** Reads the `ssh_config` file at [uri] and plans the import for the user to confirm. */
    fun readSshConfig(uri: Uri) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) { readTextFile(contentResolver, uri, MAX_SSH_CONFIG_BYTES) }
            if (text == null) {
                _messages.tryEmit(UiText.Resource(R.string.ssh_config_read_failed))
                return@launch
            }
            val config = withContext(Dispatchers.Default) { SshConfigParser.parse(text) }
            _sshConfigImport.value = planSshConfigImport(config, hostRepository.getAll())
        }
    }

    fun confirmSshConfigImport() {
        val plan = _sshConfigImport.value ?: return
        _sshConfigImport.value = null
        viewModelScope.launch {
            hostRepository.insertForImport(plan)
            _messages.tryEmit(UiText.Plural(R.plurals.ssh_config_imported, plan.hosts.size))
        }
    }

    fun dismissSshConfigImport() {
        _sshConfigImport.value = null
    }

    /** Hosts with at least one connected tab. */
    val connectedHostIds: StateFlow<Set<Long>> = sessionRepository.connectedHostIds

    /** The tabs open per host and on the local shell, with each tab's terminal title. */
    val openSessions: StateFlow<OpenSessions> = sessionRepository.tabs
        .flatMapLatest { tabs ->
            if (tabs.isEmpty()) {
                flowOf(OpenSessions())
            } else {
                combine(tabs.map { tab -> tab.sessionState.map { it.title }.distinctUntilChanged() }) { titles ->
                    openSessionsOf(tabs, titles.toList())
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OpenSessions())

    fun updateSearchQuery(value: String) {
        searchQuery.value = value
    }

    /** Retries the host's failed tabs before the terminal screen shows them again. */
    fun prepareConnect(id: Long) {
        sessionRepository.reconnectIdleTabsForHost(id)
    }

    /** Closes every tab connected to the host. */
    fun disconnectHost(id: Long) {
        closeTabsWhere { it.spec.hostId == id }
    }

    /**
     * Closes one session of the host, leaving the others open. A tmux control-mode
     * session detaches with all its windows' tabs, and keeps running on the server.
     */
    fun closeSession(tabId: String) {
        sessionRepository.disconnectTabs(listOf(tabId))
    }

    /** Closes every local shell tab. */
    fun disconnectLocalShell() {
        closeTabsWhere { it.spec.transport == Transport.LocalShell }
    }

    private fun closeTabsWhere(predicate: (TabSession) -> Boolean) {
        sessionRepository.disconnectTabs(sessionRepository.tabs.value.filter(predicate).map { it.id })
    }

    /** The host [host] connects through, even when the search leaves it out, or null. */
    fun jumpHostOf(host: HostProfile): HostProfile? =
        host.jumpHostId?.let { id -> allHosts.value.firstOrNull { it.id == id } }

    /** Runs [onAllowed], unless other hosts connect through host [id]: then tells the user which. */
    fun checkDelete(id: Long, onAllowed: () -> Unit) {
        viewModelScope.launch { if (!refuseDeleteOfJumpHost(id)) onAllowed() }
    }

    private suspend fun refuseDeleteOfJumpHost(id: Long): Boolean {
        val names = hostRepository.namesConnectingThrough(id)
        if (names.isEmpty()) return false
        _messages.tryEmit(UiText.Resource(R.string.server_list_delete_jump_host, names.joinToString(", ")))
        return true
    }

    fun deleteServer(id: Long) {
        viewModelScope.launch {
            if (refuseDeleteOfJumpHost(id)) return@launch
            val host = hostRepository.getById(id) ?: return@launch
            withContext(NonCancellable + Dispatchers.IO) {
                hostRepository.delete(host)
                sessionRepository.kittyImages.forget("$id-")
            }
        }
    }

    val search: StateFlow<String> = searchQuery.asStateFlow()

    companion object {
        fun factory(application: Application): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ServerListViewModel(
                    hostRepository = HostRepository(AppDatabase.getInstance(application)),
                    sessionRepository = TerminalSessionRepository.getInstance(application),
                    hostListSettings = SettingsRepository.getInstance(application).hostList,
                    contentResolver = application.contentResolver,
                )
            }
        }
    }
}

/**
 * One session as the server list shows it: a tab, with its numbered label and terminal
 * title, or a tmux control-mode session, whose [tmuxWindows] tabs share one row that
 * [tabId] stands for.
 */
data class OpenSession(val tabId: String, val label: String, val title: String?, val tmuxWindows: Int = 0)

/** The open tabs shown on the server list. */
data class OpenSessions(val localShellTabs: Int = 0, val sessionsByHost: Map<Long, List<OpenSession>> = emptyMap()) {
    val hasLocalShell: Boolean get() = localShellTabs > 0

    fun sessionsFor(hostId: Long): List<OpenSession> = sessionsByHost[hostId].orEmpty()

    fun tabsFor(hostId: Long): Int = sessionsFor(hostId).size
}

/**
 * Groups [tabs] by saved host, with one row for each tmux control-mode session however
 * many windows it has; [titles] holds each tab's terminal title, in the same order.
 */
internal fun openSessionsOf(tabs: List<OpenTab>, titles: List<String?>): OpenSessions {
    val sessionsByHost = tabs.withIndex()
        .mapNotNull { indexed -> indexed.value.spec.hostId?.let { it to indexed } }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, hostTabs) ->
            // LinkedHashMap keeps the rows in the order of each session's first tab.
            hostTabs.groupBy { (_, tab) -> tab.tmuxSessionKey() ?: tab.id }.values.map { group ->
                val (i, tab) = group.first()
                val tmuxSession = tab.tmuxSessionKey()?.second
                if (tmuxSession != null) {
                    OpenSession(tab.id, "${tab.spec.tabLabel} · $tmuxSession", title = null, tmuxWindows = group.size)
                } else {
                    OpenSession(tab.id, tab.sessionLabel(tabs), titles.getOrNull(i)?.takeIf(String::isNotBlank))
                }
            }
        }
    return OpenSessions(
        localShellTabs = tabs.count { it.spec.transport == Transport.LocalShell },
        sessionsByHost = sessionsByHost,
    )
}

/** The host and tmux session that a tmux control-mode tab shows a window of, or null for any other tab. */
private fun OpenTab.tmuxSessionKey(): Pair<String, String>? {
    val name = spec.multiplexerSessionName?.takeIf { spec.usesTmuxControlMode && it.isNotBlank() } ?: return null
    return spec.sessionKey to name
}
