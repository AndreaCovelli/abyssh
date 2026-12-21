package io.github.andreacovelli.abyssh.ui.screens.terminal

import android.content.Context
import android.content.res.Resources
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.Transport
import io.github.andreacovelli.abyssh.service.terminal.ReconnectPassphrases
import io.github.andreacovelli.abyssh.service.terminal.TabSpec
import io.github.andreacovelli.abyssh.ui.components.AbyssDialog
import io.github.andreacovelli.abyssh.ui.components.AbyssText
import io.github.andreacovelli.abyssh.ui.components.AbyssTextField
import io.github.andreacovelli.abyssh.ui.screens.files.ConnectionTab
import io.github.andreacovelli.abyssh.ui.security.verifySessionAccessThen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Opens tabs from the terminal screen. A host may first ask for device verification,
 * and a key whose passphrase isn't saved asks for it before the tab opens.
 */
@Stable
internal class TerminalTabLauncher(
    private val vm: TerminalViewModel,
    private val context: Context,
    private val resources: Resources,
    private val lifecycle: Lifecycle,
    private val scope: CoroutineScope,
) {
    /** The tab waiting for a key passphrase, or null when no prompt shows. */
    var pendingSpec by mutableStateOf<TabSpec?>(null)
        private set

    /** The jump host whose passphrase the prompt asks for, or null when it asks for the host's own. */
    val pendingJumpHost: String? get() = pendingSpec?.jumpHost?.takeIf { it.needsPassphrase }?.name

    // Whether cancelling the prompt leaves the screen: true for the tab the route opens.
    private var leaveOnCancel = false

    // Whether the pending tab starts a new multiplexer session instead of picking one.
    private var newSession = false

    /**
     * Opens a tab on [spec]. With [newSession], a multiplexer host gets a new multiplexer
     * session, as when duplicating a tab, rather than attaching to a detached one, unless
     * the host asks which session to use. [onCancel] runs when the user cancels verification.
     */
    fun open(
        spec: TabSpec,
        requiresVerification: Boolean,
        leaveOnCancel: Boolean = false,
        newSession: Boolean = false,
        onCancel: () -> Unit = {},
    ) {
        verifySessionAccessThen(
            context = context,
            resources = resources,
            required = requiresVerification,
            localShell = spec.transport == Transport.LocalShell,
            onCancel = onCancel,
        ) {
            if (!requiresVerification || lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                openOrPrompt(spec, leaveOnCancel, newSession)
            }
        }
    }

    /** Opens a tab on saved host [hostId]. */
    fun openHost(hostId: Long) {
        scope.launch {
            val prepared = withContext(Dispatchers.IO) { vm.prepareTabOpenForHost(hostId) } ?: return@launch
            open(prepared.spec, prepared.requiresVerification)
        }
    }

    /** Opens another tab like the active one, or a first tab on [hostId] when none is open. */
    fun openAnotherSession(hostId: Long?) {
        when {
            vm.activeTab.value != null -> {
                vm.duplicateTab()
                vm.files.selectPane(ConnectionTab.Terminal)
            }

            hostId != null -> openHost(hostId)
        }
    }

    fun confirm(typed: String) {
        val spec = pendingSpec
        val fresh = newSession
        val leave = leaveOnCancel
        val jumpHost = spec?.jumpHost?.takeIf { it.needsPassphrase }
        reset()
        when {
            spec == null -> Unit

            jumpHost == null -> launch(spec.copy(keyPassphrase = typed, keyPassphraseTyped = true), fresh)

            // The host itself may need one too.
            else -> openOrPrompt(
                spec.copy(jumpHost = jumpHost.copy(keyPassphrase = typed, keyPassphraseTyped = true)),
                leave,
                fresh,
            )
        }
    }

    fun dismiss(onBack: () -> Unit) {
        val leave = leaveOnCancel
        reset()
        if (leave) onBack()
    }

    fun reset() {
        pendingSpec = null
        leaveOnCancel = false
        newSession = false
    }

    private fun openOrPrompt(spec: TabSpec, leaveOnCancel: Boolean, newSession: Boolean) {
        val needsPassphrase = spec.authMethod == AuthMethod.KeyWithPassphrase && spec.keyPassphrase.isBlank()
        if (needsPassphrase || spec.jumpHost?.needsPassphrase == true) {
            this.leaveOnCancel = leaveOnCancel
            this.newSession = newSession
            pendingSpec = spec
        } else {
            launch(spec, newSession)
        }
    }

    private fun launch(spec: TabSpec, newSession: Boolean) {
        when {
            !spec.usesRuntimeMultiplexer -> vm.openTab(spec)

            // A host that asks which session to use shows its sessions instead; cancelling
            // that keeps the tabs that are already open.
            newSession && spec.chooseSessionOnConnect -> vm.multiplexer.open(spec, leaveOnCancel = false)

            newSession -> vm.multiplexer.duplicate(spec)

            else -> vm.multiplexer.open(spec)
        }
    }
}

@Composable
internal fun rememberTerminalTabLauncher(vm: TerminalViewModel): TerminalTabLauncher {
    val context = LocalContext.current
    val resources = LocalResources.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    return remember(vm, context, resources, lifecycle, scope) {
        TerminalTabLauncher(vm, context, resources, lifecycle, scope)
    }
}

@Composable
internal fun TerminalPassphraseDialog(launcher: TerminalTabLauncher, onBack: () -> Unit) {
    val spec = launcher.pendingSpec ?: return
    key(spec) {
        KeyPassphraseDialog(launcher.pendingJumpHost, launcher::confirm) { launcher.dismiss(onBack) }
    }
}

/** Reconnects can start in the editor or server list and continue after navigation. */
@Composable
internal fun ReconnectPassphraseDialog(requests: ReconnectPassphrases) {
    val pending by requests.pending.collectAsStateWithLifecycle()
    val prompt = pending ?: return
    key(prompt) {
        KeyPassphraseDialog(prompt.jumpHostName, { requests.confirm(prompt, it) }, requests::cancel)
    }
}

@Composable
private fun KeyPassphraseDialog(jumpHostName: String?, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var passphrase by remember { mutableStateOf("") }
    val submit = { onConfirm(passphrase) }
    AbyssDialog(
        title = stringResource(R.string.terminal_key_passphrase_title),
        confirmLabel = stringResource(R.string.action_connect),
        onConfirm = submit,
        onDismiss = onDismiss,
    ) {
        jumpHostName?.let { name ->
            AbyssText(stringResource(R.string.terminal_key_passphrase_jump_host, name))
        }
        AbyssTextField(
            value = passphrase,
            onValueChange = { passphrase = it },
            label = stringResource(R.string.key_passphrase_label),
            singleLine = true,
            secret = true,
            onSubmit = submit,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
