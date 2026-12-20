package io.github.andreacovelli.abyssh.ui.screens.terminal

import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.model.UiTextException
import io.github.andreacovelli.abyssh.model.toUiText
import io.github.andreacovelli.abyssh.service.terminal.FileTransfer
import io.github.andreacovelli.abyssh.service.terminal.FileTransferQueue
import io.github.andreacovelli.abyssh.service.terminal.SftpSession
import io.github.andreacovelli.abyssh.service.terminal.TerminalSessionRepository
import io.github.andreacovelli.abyssh.service.terminal.TransferEvent
import io.github.andreacovelli.abyssh.ui.screens.files.ConnectionTab
import io.github.andreacovelli.abyssh.ui.screens.files.FileBrowserEntry
import io.github.andreacovelli.abyssh.ui.screens.files.FileBrowserUiState
import io.github.andreacovelli.abyssh.ui.screens.files.FileEntryType
import io.github.andreacovelli.abyssh.ui.screens.files.FileSort
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The SFTP file browser beside each terminal tab: which pane the tab shows, the directory
 * it lists, and the changes made to it. Transfers run in [FileTransferQueue].
 */
class TerminalFileBrowser internal constructor(
    private val sessionRepository: TerminalSessionRepository,
    private val scope: CoroutineScope,
) {
    private val activeTabId = sessionRepository.activeTabId
    private val connectionTabByTab = MutableStateFlow<Map<String, ConnectionTab>>(emptyMap())
    private val stateByTab = MutableStateFlow<Map<String, FileBrowserUiState>>(emptyMap())
    private val homeByTab = ConcurrentHashMap<String, String>()

    // One in-flight job per tab for each operation; launching a new one cancels
    // the previous, so stale responses can never overwrite newer state.
    private val refreshJobs = ConcurrentHashMap<String, Job>()
    private val resolverJobs = ConcurrentHashMap<String, Job>()

    val queue: FileTransferQueue = sessionRepository.fileTransfers

    /** Whether the active tab shows its terminal or its files. */
    val selectedPane: StateFlow<ConnectionTab> =
        combine(activeTabId, connectionTabByTab) { id, map ->
            if (id == null) ConnectionTab.Terminal else map[id] ?: ConnectionTab.Terminal
        }.stateIn(scope, SharingStarted.Eagerly, ConnectionTab.Terminal)

    val state: StateFlow<FileBrowserUiState> =
        combine(activeTabId, stateByTab) { id, map ->
            if (id == null) FileBrowserUiState() else map[id] ?: FileBrowserUiState()
        }.stateIn(scope, SharingStarted.Eagerly, FileBrowserUiState())

    /** The active tab's transfers. */
    val transfers: StateFlow<List<FileTransfer>> =
        combine(activeTabId, queue.transfers) { id, rows -> rows.filter { it.tabId == id } }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    init {
        scope.launch {
            queue.events.collect { event ->
                if (event is TransferEvent.Uploaded) refresh(event.tabId)
            }
        }
    }

    fun selectPane(pane: ConnectionTab) {
        val id = activeTabId.value ?: return
        connectionTabByTab.value += id to pane
        if (pane == ConnectionTab.Files) {
            val state = stateByTab.value[id]
            if (state == null || state.entries.isEmpty()) {
                resolveInitialPathAndRefresh(id)
            }
        }
    }

    /** Drops everything kept for a closed tab. */
    fun forget(tabId: String) {
        connectionTabByTab.value -= tabId
        stateByTab.value -= tabId
        homeByTab.remove(tabId)
        resolverJobs.remove(tabId)?.cancel()
        refreshJobs.remove(tabId)?.cancel()
    }

    fun refresh() {
        val tabId = activeTabId.value ?: return
        refresh(tabId)
    }

    fun goUp() {
        val tabId = activeTabId.value ?: return
        val current = stateByTab.value[tabId]?.currentPath ?: return
        openPath(parentPath(current))
    }

    fun openPath(path: String) {
        val tabId = activeTabId.value ?: return
        updateState(tabId) { it.copy(currentPath = path) }
        refresh()
    }

    fun selectSort(sort: FileSort) {
        val tabId = activeTabId.value ?: return
        updateState(tabId) { it.copy(sort = sort) }
        refresh()
    }

    /**
     * The active tab's directory on the account it was listed from, where uploads started now
     * go, or null without one.
     */
    fun uploadDirectory(): UploadDirectory? {
        val tabId = activeTabId.value ?: return null
        val current = stateByTab.value[tabId] ?: return null
        return UploadDirectory(tabId, current.currentPath, current.server ?: return null)
    }

    /** Where [fileName] lands in [directory], and the mode of any file already there. */
    suspend fun uploadTarget(directory: UploadDirectory, fileName: String): UploadTarget? {
        val name = uploadFileName(fileName)
        val path = directory.path.trimEnd('/') + "/" + name
        val mode = withServer(directory.tabId, directory.server) { it.stat(path) ?: MISSING_MODE } ?: return null
        val existingMode = mode.takeIf { it != MISSING_MODE }
        return UploadTarget(directory.tabId, path, name, existingMode = existingMode, server = directory.server)
    }

    /**
     * The mode of what [path] on [server] points to, following symlinks, or null when nothing
     * is there.
     */
    suspend fun targetMode(tabId: String, path: String, server: String): Int? =
        withServer(tabId, server) { it.stat(path) }

    /** Deletes [entry], listed from [server]. */
    suspend fun delete(tabId: String, entry: FileBrowserEntry, server: String) {
        withServer(tabId, server) { it.delete(entry.path, entry.type == FileEntryType.Directory) }
        withContext(Dispatchers.Main) { refresh() }
    }

    /** Creates the folder [name] in the directory tab [tabId] shows, on the account it was listed from. */
    suspend fun createFolder(tabId: String, name: String) {
        val current = stateByTab.value[tabId] ?: return
        val server = current.server ?: throw notConnected()
        val path = current.currentPath.trimEnd('/') + "/" + name
        withServer(tabId, server) { sftp ->
            if (sftp.stat(path) != null) throw nameTaken(name)
            sftp.makeDirectory(path)
        }
        withContext(Dispatchers.Main) { refresh(tabId) }
    }

    /**
     * Renames [entry], listed from [server], within its directory, and never over something
     * already called [newName].
     */
    suspend fun rename(tabId: String, entry: FileBrowserEntry, newName: String, server: String) {
        val path = parentPath(entry.path).trimEnd('/') + "/" + newName
        withServer(tabId, server) { sftp ->
            if (sftp.stat(path) != null) throw nameTaken(newName)
            sftp.move(entry.path, path)
        }
        withContext(Dispatchers.Main) { refresh(tabId) }
    }

    /**
     * Runs [operation] on tab [tabId]'s connection while it reaches [server], the account a
     * listing came from, so an edited host that now reaches another can't act on its files.
     */
    private suspend fun <T> withServer(tabId: String, server: String, operation: suspend (SftpSession) -> T): T? =
        sessionRepository.withSftp(tabId) { operation(it.boundTo(server)) }

    private fun notConnected() =
        UiTextException(UiText.Resource(R.string.error_session_not_connected), "Session closed")

    private fun nameTaken(name: String) =
        UiTextException(UiText.Resource(R.string.files_name_taken, name), "Name already exists")

    private fun updateState(id: String, transform: (FileBrowserUiState) -> FileBrowserUiState) {
        stateByTab.update { current ->
            val previous = current[id] ?: FileBrowserUiState()
            current + (id to transform(previous))
        }
    }

    private fun tabExists(tabId: String): Boolean = sessionRepository.tabs.value.any { it.id == tabId }

    private fun sessionPwd(tabId: String): String? = sessionRepository.tabs.value
        .firstOrNull { it.id == tabId }
        ?.sessionState
        ?.value
        ?.pwd
        ?.takeIf { it.isNotBlank() }

    // SFTP errors come from native code as many exception types; an unreachable cwd falls
    // back to home or root.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun resolveRealpath(tabId: String, path: String): String? = try {
        sessionRepository.withSftp(tabId) { it.realpath(path) }?.takeIf { it.isNotBlank() }
    } catch (err: CancellationException) {
        throw err
    } catch (_: Exception) {
        null
    }

    /** Starts at the shell's working directory, else the SFTP home, else `/`. */
    private fun resolveInitialPathAndRefresh(tabId: String) {
        if (!tabExists(tabId)) return
        val known = sessionPwd(tabId)?.also { pwd ->
            updateState(tabId) { it.copy(currentPath = pwd, resolvedHomePath = pwd) }
        } ?: homeByTab[tabId]?.also { home ->
            updateState(tabId) { it.copy(currentPath = home) }
        }
        if (known != null) {
            refresh(tabId)
            return
        }
        resolverJobs.remove(tabId)?.cancel()
        val job = scope.launch(Dispatchers.IO) {
            val home = resolveRealpath(tabId, ".") ?: resolveRealpath(tabId, "~") ?: "/"
            if (!isActive || !tabExists(tabId)) return@launch
            val initial = sessionPwd(tabId) ?: home
            homeByTab[tabId] = home
            updateState(tabId) { it.copy(currentPath = initial, resolvedHomePath = initial) }
            refresh(tabId)
        }
        resolverJobs[tabId] = job
        job.invokeOnCompletion { resolverJobs.remove(tabId, job) }
    }

    // SFTP errors come from native code as many exception types; the broad catch shows them
    // in the browser state.
    @Suppress("TooGenericExceptionCaught")
    private fun refresh(tabId: String) {
        if (!tabExists(tabId)) return
        val pwd = sessionPwd(tabId) ?: "/"
        val targetPath = stateByTab.value[tabId]?.currentPath?.ifBlank { pwd } ?: pwd
        refreshJobs.remove(tabId)?.cancel()
        updateState(tabId) { it.copy(currentPath = targetPath, isLoading = true, error = null) }
        val job = scope.launch(Dispatchers.IO) {
            try {
                val (rows, server) = sessionRepository.withSftp(tabId) { sftp ->
                    val server = sftp.account() ?: throw notConnected()
                    sftp.boundTo(server).listDirectory(targetPath) to server
                } ?: (emptyList<String>() to null)
                val sort = stateByTab.value[tabId]?.sort ?: FileSort.Name
                val entries = parseDirectoryListing(rows, targetPath, ::formatMtime).sortedFor(sort)
                if (isActive && stateByTab.value[tabId]?.currentPath == targetPath) {
                    updateState(tabId) { it.copy(entries = entries, isLoading = false, error = null, server = server) }
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                if (isActive && stateByTab.value[tabId]?.currentPath == targetPath) {
                    updateState(tabId) {
                        it.copy(isLoading = false, error = err.toUiText(UiText.Resource(R.string.files_list_failed)))
                    }
                }
            }
        }
        refreshJobs[tabId] = job
        job.invokeOnCompletion { refreshJobs.remove(tabId, job) }
    }

    private fun formatMtime(epochSeconds: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(epochSeconds * MILLIS_PER_SECOND))

    private companion object {
        const val MILLIS_PER_SECOND = 1000L
        const val MISSING_MODE = -1
    }
}

/** A directory on account [server], reached through tab [tabId], that uploads go to. */
data class UploadDirectory(val tabId: String, val path: String, val server: String)

/** A file an upload writes on account [server], and the mode of the file it replaces, if there is one. */
data class UploadTarget(
    val tabId: String,
    val path: String,
    val name: String,
    val existingMode: Int?,
    val server: String,
)

private const val LISTING_FIELDS = 4

/** The last path segment of a picked file's display name, which a provider may fill with anything. */
internal fun uploadFileName(displayName: String): String =
    displayName.substringAfterLast('/').takeUnless { it.isBlank() || it == "." || it == ".." } ?: "upload"

/** Whether [name] can name one file or folder inside a directory. */
internal fun isValidFileName(name: String): Boolean = name.isNotBlank() && '/' !in name && name != "." && name != ".."

/** The parent of [path], or `/` at the top. */
internal fun parentPath(path: String): String = path.substringBeforeLast('/', "").ifBlank { "/" }

/**
 * Parses the native SFTP listing of [directory]: one row per entry with the kind (`dir`,
 * `file`, `link`, or other), size in bytes, modification time in epoch seconds, and
 * name, separated by tabs. The name comes last because it may hold tabs itself.
 */
internal fun parseDirectoryListing(
    rows: List<String>,
    directory: String,
    formatMtime: (Long) -> String,
): List<FileBrowserEntry> {
    val base = directory.trimEnd('/')
    return rows.mapNotNull { row ->
        val parts = row.split('\t', limit = LISTING_FIELDS)
        if (parts.size < LISTING_FIELDS) return@mapNotNull null
        val name = parts[3]
        val size = parts[1].toLongOrNull()
        val mtime = parts[2].toLongOrNull()
        FileBrowserEntry(
            name = name,
            path = "$base/$name",
            type = when (parts[0]) {
                "dir" -> FileEntryType.Directory
                "file" -> FileEntryType.File
                "link" -> FileEntryType.Symlink
                else -> FileEntryType.Other
            },
            sizeBytes = size?.takeIf { it > 0L },
            modifiedAtText = mtime?.takeIf { it > 0L }?.let(formatMtime),
        )
    }
}

/** Folders first, then everything else, each in the order [sort] asks for. */
internal fun List<FileBrowserEntry>.sortedFor(sort: FileSort): List<FileBrowserEntry> = when (sort) {
    FileSort.Name -> sortedBy { it.name.lowercase() }

    FileSort.Size -> sortedByDescending { it.sizeBytes ?: -1L }

    // The timestamp text is year first, so text order is time order.
    FileSort.Modified -> sortedByDescending { it.modifiedAtText.orEmpty() }
}.sortedBy { it.type != FileEntryType.Directory }
