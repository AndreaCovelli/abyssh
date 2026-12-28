package io.github.andreacovelli.abyssh.ui.screens.terminal

import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.model.UiTextException
import io.github.andreacovelli.abyssh.model.toUiText
import io.github.andreacovelli.abyssh.service.suspendRunCatching
import io.github.andreacovelli.abyssh.service.terminal.FileTransfer
import io.github.andreacovelli.abyssh.service.terminal.ReadyToOpen
import io.github.andreacovelli.abyssh.service.terminal.ServerChangedException
import io.github.andreacovelli.abyssh.service.terminal.TransferEvent
import io.github.andreacovelli.abyssh.service.terminal.TransferKind
import io.github.andreacovelli.abyssh.service.terminal.isDirectoryMode
import io.github.andreacovelli.abyssh.service.terminal.queryOpenable
import io.github.andreacovelli.abyssh.ui.components.AbyssDialog
import io.github.andreacovelli.abyssh.ui.components.AbyssText
import io.github.andreacovelli.abyssh.ui.components.AbyssTextField
import io.github.andreacovelli.abyssh.ui.components.asString
import io.github.andreacovelli.abyssh.ui.components.copyToClipboard
import io.github.andreacovelli.abyssh.ui.screens.files.ConnectionTab
import io.github.andreacovelli.abyssh.ui.screens.files.FileBrowserActions
import io.github.andreacovelli.abyssh.ui.screens.files.FileBrowserEntry
import io.github.andreacovelli.abyssh.ui.screens.files.FileBrowserScreen
import io.github.andreacovelli.abyssh.ui.screens.files.FileEntryActions
import io.github.andreacovelli.abyssh.ui.screens.files.FileEntryType
import io.github.andreacovelli.abyssh.ui.screens.files.FileTransferActions
import io.github.andreacovelli.abyssh.ui.security.rememberPickerLauncher
import io.github.andreacovelli.abyssh.ui.theme.AbyssColors
import io.github.andreacovelli.abyssh.ui.theme.AbyssTypography
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A question the file pane is asking in a dialog. */
private sealed interface FilePaneDialog {
    /** Deletes [entry], listed from account [server]. */
    data class Delete(val entry: FileBrowserEntry, val server: String) : FilePaneDialog

    /** Renames [entry], listed from account [server]. */
    data class Rename(val entry: FileBrowserEntry, val server: String) : FilePaneDialog

    /** Creates a folder in [directory], fixed when the dialog opened. */
    data class NewFolder(val directory: UploadDirectory) : FilePaneDialog

    /** The picked files, some of which replace a file on the server. */
    data class Replace(val plan: List<PlannedUpload>) : FilePaneDialog

    /** While the stopped upload [transfer] waited, a file with mode [mode] appeared at its target. */
    data class ReplaceOnResume(val transfer: FileTransfer, val mode: Int) : FilePaneDialog
}

/** The SFTP browser for the active tab, with transfers, new folders, renames, and deletes. */
@Composable
internal fun TerminalFilesPane(vm: TerminalViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val state by vm.files.state.collectAsStateWithLifecycle()
    val transfers by vm.files.transfers.collectAsStateWithLifecycle()
    val activeTabId by vm.activeTabId.collectAsStateWithLifecycle()
    val engine = vm.activeTab.collectAsStateWithLifecycle().value?.engine
    DisposableEffect(engine) {
        engine?.attention?.setCovered(true)
        onDispose { engine?.attention?.setCovered(false) }
    }
    // Saved, because the system's save dialog may take this activity out of memory.
    var pendingDownloadTab by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDownloadPath by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDownloadServer by rememberSaveable { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<FilePaneDialog?>(null) }
    val queue = vm.files.queue

    fun startUpload(plan: List<PlannedUpload>) {
        plan.forEach { upload ->
            queue.enqueueUpload(
                tabId = upload.target.tabId,
                remotePath = upload.target.path,
                name = upload.target.name,
                localUri = upload.uri.toString(),
                size = upload.size,
                existingMode = upload.target.existingMode,
                server = upload.target.server,
            )
        }
    }

    // The file on [server], the account the listing it was picked from came from.
    fun openFile(entry: FileBrowserEntry, server: String?) {
        val tabId = activeTabId ?: return
        if (server == null) return
        val local = runCatching { Uri.fromFile(remoteFileCache(context, entry.name)) }
            .getOrElse { error ->
                context.toastFailure(resources, entry.name, error)
                return
            }
        queue.enqueueDownload(tabId, TransferKind.Open, entry.path, entry.name, local.toString(), server)
    }

    // Opens the folder or file a symlink, listed from the account [server], points to.
    fun openLink(entry: FileBrowserEntry) {
        val tabId = activeTabId ?: return
        val server = state.server ?: return
        scope.launch {
            val result = suspendRunCatching { vm.files.targetMode(tabId, entry.path, server) }
            if (vm.activeTabId.value != tabId) return@launch
            val error = result.exceptionOrNull()
            val mode = result.getOrNull()
            when {
                error is ServerChangedException -> context.toastFailure(resources, entry.name, error)
                mode == null -> context.toast(resources.getString(R.string.files_link_broken, entry.name))
                isDirectoryMode(mode) -> vm.files.openPath(entry.path)
                else -> openFile(entry, server)
            }
        }
    }

    fun resume(transfer: FileTransfer) {
        scope.launch {
            suspendRunCatching { vm.files.resumeOrFindReplaced(transfer) }.fold(
                onSuccess = { mode -> if (mode != null) dialog = FilePaneDialog.ReplaceOnResume(transfer, mode) },
                onFailure = { error -> context.toastFailure(resources, transfer.name, error) },
            )
        }
    }

    // Runs a change to the directory, and says whether it worked.
    fun change(failure: Int, onDone: () -> Unit = {}, action: suspend (tabId: String) -> Unit) {
        val tabId = activeTabId ?: return
        scope.launch(Dispatchers.IO) {
            val result = suspendRunCatching { action(tabId) }
            withContext(Dispatchers.Main) {
                result.fold(
                    onSuccess = { onDone() },
                    onFailure = { error ->
                        val message = error.toUiText(UiText.Raw("")).resolve(resources)
                        context.toast(resources.getString(failure, message), Toast.LENGTH_LONG)
                    },
                )
            }
        }
    }

    val pickUploads = rememberUploadPicker(vm.files) { uploads ->
        if (uploads.any { it.target.existingMode != null }) {
            dialog = FilePaneDialog.Replace(uploads)
        } else {
            startUpload(uploads)
        }
    }
    // The destination comes first: a file of any size then streams straight to it.
    val downloadLauncher =
        rememberPickerLauncher(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            val tabId = pendingDownloadTab
            val path = pendingDownloadPath
            val server = pendingDownloadServer
            pendingDownloadTab = null
            pendingDownloadPath = null
            pendingDownloadServer = null
            if (uri != null && tabId != null && path != null && server != null) {
                val name = path.substringAfterLast('/')
                queue.enqueueDownload(tabId, TransferKind.Download, path, name, uri.toString(), server)
            }
        }

    FileBrowserScreen(
        state = state,
        transfers = transfers,
        actions = FileBrowserActions(
            onGoUp = vm.files::goUp,
            onRefresh = vm.files::refresh,
            onSelectSort = vm.files::selectSort,
            onOpenPath = vm.files::openPath,
            onBackToTerminal = { vm.files.selectPane(ConnectionTab.Terminal) },
            onImportFile = pickUploads,
            onNewFolder = { vm.files.uploadDirectory()?.let { dialog = FilePaneDialog.NewFolder(it) } },
        ),
        entryActions = FileEntryActions(
            onCopyPath = { entry -> copyToClipboard(context, "path", entry.path, R.string.terminal_copied_path) },
            onOpen = { entry ->
                if (entry.type == FileEntryType.Symlink) openLink(entry) else openFile(entry, state.server)
            },
            onDownload = { entry ->
                pendingDownloadTab = activeTabId
                pendingDownloadPath = entry.path
                pendingDownloadServer = state.server
                downloadLauncher.launch(entry.name)
            },
            onRename = { entry -> state.server?.let { dialog = FilePaneDialog.Rename(entry, it) } },
            onDelete = { entry -> state.server?.let { dialog = FilePaneDialog.Delete(entry, it) } },
        ),
        transferActions = FileTransferActions(
            onStop = { queue.stop(it.id) },
            onResume = ::resume,
            onDiscard = { queue.discard(it.id) },
        ),
        modifier = modifier,
    )

    FilePaneDialogs(
        dialog = dialog,
        onDismiss = { dialog = null },
        onReplace = ::startUpload,
        onReplaceOnResume = { transfer, mode -> queue.resume(transfer.id, existingMode = mode) },
        onDelete = { entry, server ->
            val deleted = { context.toast(resources.getString(R.string.files_deleted, entry.name)) }
            change(R.string.files_delete_failed, deleted) { tabId -> vm.files.delete(tabId, entry, server) }
        },
        onCreateFolder = { directory, name ->
            change(R.string.files_create_folder_failed) { vm.files.createFolder(directory, name) }
        },
        onRename = { entry, name, server ->
            change(R.string.files_rename_failed) { tabId -> vm.files.rename(tabId, entry, name, server) }
        },
    )
}

/**
 * Opens the system picker for files to upload into the active tab's directory, fixed before
 * the picker opens so the listing changing meanwhile moves none of them, and hands their
 * plan to [onPlanned].
 */
@Composable
private fun rememberUploadPicker(files: TerminalFileBrowser, onPlanned: (List<PlannedUpload>) -> Unit): () -> Unit {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var pendingUpload by rememberSaveable(stateSaver = UploadDirectorySaver) { mutableStateOf<UploadDirectory?>(null) }
    val launcher = rememberPickerLauncher(ActivityResultContracts.GetMultipleContents()) { uris ->
        val directory = pendingUpload
        pendingUpload = null
        if (uris.isEmpty()) return@rememberPickerLauncher
        scope.launch(Dispatchers.IO) {
            val plan = suspendRunCatching { planUploads(context, files, directory, uris) }
            withContext(Dispatchers.Main) {
                plan.fold(
                    onSuccess = onPlanned,
                    onFailure = { error ->
                        context.toast(
                            error.toUiText(UiText.Raw(error.javaClass.simpleName)).resolve(resources),
                            Toast.LENGTH_LONG,
                        )
                    },
                )
            }
        }
    }
    return {
        pendingUpload = files.uploadDirectory()
        launcher.launch("*/*")
    }
}

@Composable
private fun FilePaneDialogs(
    dialog: FilePaneDialog?,
    onDismiss: () -> Unit,
    onReplace: (List<PlannedUpload>) -> Unit,
    onReplaceOnResume: (FileTransfer, mode: Int) -> Unit,
    onDelete: (FileBrowserEntry, server: String) -> Unit,
    onCreateFolder: (UploadDirectory, name: String) -> Unit,
    onRename: (FileBrowserEntry, name: String, server: String) -> Unit,
) {
    when (dialog) {
        null -> Unit

        is FilePaneDialog.Replace -> ReplaceRemoteFilesDialog(
            names = dialog.plan.filter { it.target.existingMode != null }.map { it.target.name },
            onConfirm = {
                onDismiss()
                onReplace(dialog.plan)
            },
            onDismiss = onDismiss,
        )

        is FilePaneDialog.ReplaceOnResume -> ReplaceRemoteFilesDialog(
            names = listOf(dialog.transfer.name),
            onConfirm = {
                onDismiss()
                onReplaceOnResume(dialog.transfer, dialog.mode)
            },
            onDismiss = onDismiss,
        )

        is FilePaneDialog.Delete -> DeleteRemoteFileDialog(
            entry = dialog.entry,
            onConfirm = {
                onDismiss()
                onDelete(dialog.entry, dialog.server)
            },
            onDismiss = onDismiss,
        )

        is FilePaneDialog.NewFolder -> FileNameDialog(
            title = stringResource(R.string.files_new_folder),
            label = stringResource(R.string.files_folder_name),
            confirmLabel = stringResource(R.string.files_create_folder),
            initial = "",
            onConfirm = { name ->
                onDismiss()
                onCreateFolder(dialog.directory, name)
            },
            onDismiss = onDismiss,
        )

        is FilePaneDialog.Rename -> FileNameDialog(
            title = stringResource(R.string.files_rename_title, dialog.entry.name),
            label = stringResource(R.string.files_new_name),
            confirmLabel = stringResource(R.string.action_rename),
            initial = dialog.entry.name,
            onConfirm = { name ->
                onDismiss()
                if (name != dialog.entry.name) onRename(dialog.entry, name, dialog.server)
            },
            onDismiss = onDismiss,
        )
    }
}

/**
 * Says how transfers ended, wherever in the terminal screen the user is by then, and
 * hands downloaded files to another app one at a time, each once the screen is in front.
 */
@Composable
internal fun FileTransferNotices(vm: TerminalViewModel) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val queue = vm.files.queue
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var failedOpen by remember { mutableStateOf<FailedOpen?>(null) }
    var openAttempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(queue, lifecycle, openAttempt) {
        // One file each time the screen resumes: opening one leaves this screen, so the next
        // waits until the user is back. A file whose viewer didn't launch stays first in line
        // until the user retries or dismisses it.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (failedOpen == null) {
                val open = queue.readyToOpen.first { it.isNotEmpty() }.first()
                runCatching {
                    val view = viewCachedFile(context, open.localUri)
                    context.startActivity(Intent.createChooser(view, resources.getString(R.string.terminal_open_with)))
                }.fold(
                    onSuccess = { queue.consumeOpen(open) },
                    onFailure = { error ->
                        failedOpen = FailedOpen(open, error.toUiText(UiText.Raw(error.javaClass.simpleName)))
                    },
                )
            }
            awaitCancellation()
        }
    }
    failedOpen?.let { failed ->
        FailedOpenDialog(
            failed = failed,
            onRetry = {
                failedOpen = null
                openAttempt += 1
            },
            onDismiss = {
                queue.consumeOpen(failed.open)
                deleteCachedFile(failed.open.localUri)
                failedOpen = null
                openAttempt += 1
            },
        )
    }
    LaunchedEffect(vm) {
        vm.files.queue.events.collect { event ->
            when (event) {
                is TransferEvent.Uploaded -> Unit

                is TransferEvent.UploadsFinished ->
                    context.toast(resources.getQuantityString(R.plurals.terminal_uploaded, event.count, event.count))

                is TransferEvent.Downloaded -> context.toast(
                    resources.getString(R.string.terminal_downloaded, event.name),
                )

                is TransferEvent.Failed -> context.toast(
                    resources.getString(R.string.files_transfer_failed, event.name, event.error.resolve(resources)),
                    Toast.LENGTH_LONG,
                )
            }
        }
    }
}

/** A downloaded file whose viewer didn't launch, and why. */
private data class FailedOpen(val open: ReadyToOpen, val error: UiText)

/** Offers to try a file's viewer again, or to drop the file so the next one can open. */
@Composable
private fun FailedOpenDialog(failed: FailedOpen, onRetry: () -> Unit, onDismiss: () -> Unit) {
    AbyssDialog(
        title = stringResource(R.string.files_open_failed_title, failed.open.name),
        confirmLabel = stringResource(R.string.action_retry),
        dismissLabel = stringResource(R.string.action_dismiss),
        onConfirm = onRetry,
        onDismiss = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = false),
    ) {
        AbyssText(failed.error.asString(), style = AbyssTypography.current.body)
    }
}

/** Asks for one name, and explains what's wrong with it rather than accept a bad one. */
@Composable
private fun FileNameDialog(
    title: String,
    label: String,
    confirmLabel: String,
    initial: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initial) }
    var invalid by remember { mutableStateOf(false) }
    val submit = {
        val trimmed = name.trim()
        if (isValidFileName(trimmed)) onConfirm(trimmed) else invalid = true
    }
    AbyssDialog(title = title, confirmLabel = confirmLabel, onConfirm = submit, onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AbyssTextField(
                value = name,
                onValueChange = {
                    name = it
                    invalid = false
                },
                label = label,
                singleLine = true,
                monospace = true,
                onSubmit = submit,
            )
            if (invalid) {
                AbyssText(
                    stringResource(R.string.files_invalid_name),
                    style = AbyssTypography.current.bodySmall,
                    color = AbyssColors.current.error,
                )
            }
        }
    }
}

@Composable
private fun DeleteRemoteFileDialog(entry: FileBrowserEntry, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AbyssDialog(
        title = stringResource(R.string.files_delete_title, entry.name),
        confirmLabel = stringResource(R.string.action_delete),
        dismissLabel = stringResource(R.string.action_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    ) {
        AbyssText(stringResource(R.string.files_delete_note), style = AbyssTypography.current.body)
    }
}

@Composable
private fun ReplaceRemoteFilesDialog(names: List<String>, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AbyssDialog(
        title = pluralStringResource(R.plurals.files_replace_title, names.size, names.size),
        confirmLabel = stringResource(R.string.files_replace),
        dismissLabel = stringResource(R.string.action_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AbyssText(stringResource(R.string.files_replace_note), style = AbyssTypography.current.body)
            AbyssText(names.joinToString("\n"), style = AbyssTypography.current.code)
        }
    }
}

private fun Context.toast(message: String, duration: Int = Toast.LENGTH_SHORT) {
    Toast.makeText(this, message, duration).show()
}

private fun Context.toastFailure(resources: Resources, name: String, error: Throwable) {
    val message = error.toUiText(UiText.Raw(error.javaClass.simpleName)).resolve(resources)
    toast(resources.getString(R.string.files_transfer_failed, name, message), Toast.LENGTH_LONG)
}

/**
 * Where a remote file called [name] is cached while another app opens it: a directory
 * of its own, so a file with the same name from elsewhere never replaces it.
 */
private fun remoteFileCache(context: Context, name: String): File {
    val dir = File(File(context.cacheDir, REMOTE_FILES_DIR), UUID.randomUUID().toString())
    check(dir.mkdirs()) { "Cannot create $dir" }
    return localFileIn(dir, name)
}

/** Deletes the cached file at [localUri] and the directory [remoteFileCache] made for it. */
private fun deleteCachedFile(localUri: String) {
    localUri.toUri().path?.let { File(it).parentFile?.deleteRecursively() }
}

/** An intent that views the cached file at [localUri] through the FileProvider. */
private fun viewCachedFile(context: Context, localUri: String): Intent {
    val file = File(checkNotNull(localUri.toUri().path))
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val mime = MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(file.name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"
    return Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

/**
 * Resumes [transfer], unless a file appeared at a new upload's target, on its own account,
 * while it was stopped: then returns that file's mode, for the user to approve replacing.
 * If its tab reaches another account by then, it stops for good instead.
 */
private suspend fun TerminalFileBrowser.resumeOrFindReplaced(transfer: FileTransfer): Int? {
    val mode = if (transfer.kind == TransferKind.Upload && transfer.existingMode == null) {
        try {
            targetMode(transfer.tabId, transfer.remotePath, transfer.server)
        } catch (_: ServerChangedException) {
            // Even if the tab reaches its account again before it would run.
            queue.stopForServerChange(transfer.id)
            return null
        }
    } else {
        null
    }
    if (mode == null) queue.resume(transfer.id)
    return mode
}

// Kept across the system picker, which may take this activity out of memory.
private val UploadDirectorySaver = listSaver<UploadDirectory?, String>(
    save = { listOfNotNull(it?.tabId, it?.path, it?.server) },
    restore = { saved ->
        saved.takeIf { it.size == 3 }?.let { (tabId, path, server) -> UploadDirectory(tabId, path, server) }
    },
)

/** A picked file and where it goes. */
private data class PlannedUpload(val uri: Uri, val target: UploadTarget, val size: Long)

/**
 * Names each picked file and checks whether the server already has a file by that name.
 * Only the first of several picked files with one name may replace a file there: the
 * others stop when they find it, rather than replace each other.
 */
private suspend fun planUploads(
    context: Context,
    files: TerminalFileBrowser,
    directory: UploadDirectory?,
    uris: List<Uri>,
): List<PlannedUpload> {
    val notConnected = { UiTextException(UiText.Resource(R.string.error_session_not_connected), "No active SFTP tab") }
    if (directory == null) throw notConnected()
    val planned = mutableSetOf<String>()
    return uris.mapIndexed { index, uri ->
        val meta = context.contentResolver.queryOpenable(uri)
        val fileName = meta.name ?: uri.lastPathSegment ?: "uploaded_$index"
        val target = files.uploadTarget(directory, fileName) ?: throw notConnected()
        val first = planned.add(target.path)
        PlannedUpload(uri, if (first) target else target.copy(existingMode = null), meta.size)
    }
}
