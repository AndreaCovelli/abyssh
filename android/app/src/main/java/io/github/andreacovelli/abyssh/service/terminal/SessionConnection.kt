package io.github.andreacovelli.abyssh.service.terminal

import android.util.Log
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.Transport
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.model.UiTextException
import io.github.andreacovelli.abyssh.model.toUiText
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxClientPane
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxClientPanes
import io.github.andreacovelli.abyssh.service.network.LocalNetworkAccess
import io.github.andreacovelli.abyssh.service.network.NetworkWaiter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "TerminalSession"
private const val MAX_PTY_DRAINS = 8

// How long a drag waits for tmux to list its panes before it goes on without them.
private const val TMUX_PANES_TIMEOUT_MS = 1_500

/** How a read loop ended. */
private class ReadOutcome(val failed: Boolean = false, val shellExited: Boolean = false)

/**
 * Opens a session's transport, runs its read loop, and reconnects when the link drops.
 * [connect] and [disconnect] may be called from any thread; every other call must run on
 * the session thread, [dispatcher].
 */
internal class SessionConnection(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val state: MutableStateFlow<SessionState>,
    private val emulator: TerminalEmulator,
    private val transports: SessionTransports,
    private val multiplexers: RemoteMultiplexerProbe,
    private val kittyImages: KittyImageStore,
    // Checks the SSH connection when it may have died unnoticed.
    private val keepaliveProbe: KeepaliveProbe,
    viewSize: TerminalViewSize,
    private val localNetwork: LocalNetworkAccess?,
    private val network: NetworkWaiter = NetworkWaiter.None,
    private val onShellExited: () -> Unit,
    // The tab's spec as last saved, which each automatic reconnect attempt reads.
    private val savedSpec: () -> TabSpec? = { null },
) : TabConnection {
    @Volatile private var spec: TabSpec? = null

    @Volatile private var disconnectRequested = false

    // The attempt that connect() started, until it opens or fails.
    @Volatile private var connectJob: Job? = null
    private var readJob: Job? = null

    @Volatile private var reconnectJob: Job? = null

    // The spec the terminal was last opened for, on the session thread.
    private var openedSpec: TabSpec? = null
    private var plainImages: PlainTmuxImages? = null

    private val reconnectWait = ReconnectWait()

    private val attempts = ReconnectAttempts()

    override val activity: TabActivity get() = keepaliveProbe

    override var runId: String = UUID.randomUUID().toString()
        private set

    private val resizer =
        SessionResize(scope, dispatcher, emulator, viewSize, transports::resize, ::flushPtyWrites, ::onResizeFailed)

    override fun connect(spec: TabSpec, sessionKey: String) {
        // A Retry shouldn't queue behind an attempt that is still waiting on the network.
        transports.cancelConnect()
        multiplexers.cancel()
        disconnectRequested = false
        this.spec = spec
        val previous = connectJob
        previous?.cancel()
        connectJob = scope.launch(dispatcher) {
            // Two attempts at once would share the transports, so the last one wins.
            previous?.join()
            reconnectJob?.cancel()
            reconnectJob = null
            stopReadLoop()
            attempts.reset()
            state.update {
                it.copy(status = SessionStatus.Connecting, error = null, reconnectAttempt = 0, sessionKey = sessionKey)
            }
            val failure = preconditionFailure(spec) ?: openOrFailure(spec)
            // A Retry or disconnect while this attempt was failing owns the state now.
            currentCoroutineContext().ensureActive()
            if (failure == null) {
                onOpened(spec)
            } else {
                state.update { it.copy(status = SessionStatus.Error, error = failure) }
            }
        }
    }

    override fun disconnect(onClosed: () -> Unit) {
        disconnectRequested = true
        transports.cancelConnect()
        multiplexers.cancel()
        connectJob?.cancel()
        reconnectJob?.cancel()
        reconnectJob = null
        spec = null
        scope.launch(dispatcher) {
            stopReadLoop()
            resizer.cancel()
            transports.closeAll()
            onClosed()
        }
    }

    override fun resize(geometry: TerminalGeometry) = resizer.onViewResized(geometry)

    // User input is best-effort: a dropped transport ends the read loop, which then
    // reports the error or reconnects, so a failed write needs no handling here.
    override fun writeBestEffort(data: ByteArray) {
        val _ = runCatching { transports.write(data) }
    }

    // SSH stretches its keepalive interval, and pauses the shell's output when the user
    // asked for it. A quiet tab also stops retrying a failed
    // reconnect until it is shown.
    override fun setQuiet(quiet: Boolean) {
        transports.setQuiet(quiet)
        reconnectWait.setHidden(quiet)
    }

    override fun setPauseHiddenOutput(enabled: Boolean) = transports.setPauseHiddenOutput(enabled)

    override fun listTmuxPanes(): List<TmuxClientPane>? {
        val sessionName = spec?.plainTmuxSessionName ?: return null
        if (!transports.usesSsh || state.value.status != SessionStatus.Connected) return null
        val output = transports.ssh.runSideCommand(TmuxClientPanes.command(sessionName), TMUX_PANES_TIMEOUT_MS)
        return output?.let(TmuxClientPanes::parse)
    }

    // Writing PTY output crosses JNI and the network, which throw many exception types.
    @Suppress("TooGenericExceptionCaught")
    override fun flushPtyWrites() {
        repeat(MAX_PTY_DRAINS) {
            val ptyWrites = emulator.alerts.drainReplies() + emulator.drainPtyWrites()
            if (ptyWrites.isEmpty()) return
            try {
                transports.write(ptyWrites)
            } catch (e: Exception) {
                Log.e(TAG, "flushPtyWrites failed: ${e.message}")
                scope.launch(dispatcher) {
                    state.update {
                        it.copy(
                            status = SessionStatus.Error,
                            error = UiText.Resource(R.string.error_connection_lost, e.reason()),
                        )
                    }
                }
                return
            }
        }
    }

    private suspend fun preconditionFailure(spec: TabSpec): UiText? {
        val bridge = emulator.bridge
        val remote = spec.transport != Transport.LocalShell
        val loginError = spec.loginError()
        return when {
            !bridge.isLoaded() -> UiText.Resource(R.string.error_native_terminal_unavailable, bridge.nativeStatus())

            transports.unavailableReason(spec.transport) != null -> transports.unavailableReason(spec.transport)

            loginError != null -> loginError

            // Checked before the multiplexer probe, which already connects to the host.
            remote && localNetwork != null && scope.offSessionThread { localNetwork.blocks(spec.dialedHost) } ->
                UiText.Resource(R.string.error_local_network_denied)

            else -> scope.offSessionThread { multiplexers.availability(spec) }.errorMessage(spec.multiplexer)
        }
    }

    /** Opens the session; returns why it failed, or null when it opened. */
    // Connecting crosses JNI and the network, which throw many exception types; each failure
    // becomes the session's error state.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun openOrFailure(spec: TabSpec): UiText? = try {
        open(spec)
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: LinkageError) {
        Log.e(TAG, "Connect failed", e)
        UiText.Resource(R.string.error_native_terminal_backend, e.reason())
    } catch (e: Exception) {
        Log.e(TAG, "Connect failed", e)
        (e as? UiTextException)?.text ?: UiText.Raw("${e::class.simpleName}: ${e.message}")
    }

    private suspend fun open(spec: TabSpec) {
        resizer.remoteClosed()
        transports.closeAll()
        // A multiplexer session outlives the connection, and its programs still count on
        // the images they sent, so attaching to it again keeps them.
        val carry = emulator.isOpen && spec == openedSpec && spec.attachesNamedSession &&
            (spec.plainTmuxSessionName == null || plainImages?.launched == true)
        // Not their notifications: nothing says yet whether the session is still the same one.
        emulator.alerts.forget()
        // Don't let a resize or a returning viewer publish the blank grid over the last screen.
        emulator.open(carry = carry, imagePrefix = emulator.imagePrefix.takeIf { carry }, drawn = false)
        runId = UUID.randomUUID().toString()
        openedSpec = spec
        emulator.echoPredictions.enabled = spec.transport == Transport.SSH || spec.transport == Transport.TailscaleSSH
        resizer.opened(transports.open(spec, resizer::awaitOpeningSize))
    }

    private fun CoroutineScope.plainTmux(spec: TabSpec): PlainTmuxImages? {
        if (spec.plainTmuxSessionName == null) return null
        val key = transports.ssh.serverKey
        suspend fun query(command: String): String? = key?.let {
            withContext(Dispatchers.IO) { runCatching { multiplexers.imageQuery(spec, it, command) }.getOrNull() }
        }
        return PlainTmuxImages(spec, key, this, update = { result ->
            val changed = result is PlainTmuxImages.State.Verified && result.prefix != emulator.imagePrefix
            emulator.identifyTmux(result)
            if (key != null && (changed || result is PlainTmuxImages.State.Shell)) {
                launch {
                    val output = query(TmuxImageInventory.COMMAND) ?: return@launch
                    val (socket, live) = TmuxImageInventory.parse(spec, key, output) ?: return@launch
                    kittyImages.retainSessions(socket, live)
                }
            }
        }, query = ::query)
    }

    private fun onOpened(spec: TabSpec) {
        attempts.opened()
        state.update { it.copy(status = SessionStatus.Connected, error = null, reconnectAttempt = 0) }
        emulator.drawn = true
        emulator.requestSnapshot(force = true)
        // The view may have changed size while the transport was opening.
        resizer.sync()
        startReadLoop(spec)
        sendPostConnectCommand(spec.postConnectCommand)
    }

    // A multiplexer starts through openExecPty before this runs; later writes on that pty
    // follow the exec request, so the attached session reads the command.
    // Writing the command crosses the SSH transport, which throws many exception types.
    @Suppress("TooGenericExceptionCaught")
    private fun sendPostConnectCommand(command: String?) {
        val trimmed = command?.trim().orEmpty()
        if (trimmed.isEmpty()) return
        try {
            transports.write("$trimmed\n".toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            Log.e(TAG, "post-connect command failed", e)
        }
    }

    private fun startReadLoop(spec: TabSpec) {
        stopReadLoop()
        readJob = scope.launch(dispatcher) {
            val plain = plainTmux(spec)
            plainImages = plain
            val outcome = read(spec.transport)
            plain?.stop()
            // A cancelled SSH or local shell loop returns instead of throwing; whoever
            // cancelled it decides what happens next.
            currentCoroutineContext().ensureActive()
            onReadLoopEnded(spec.transport, outcome)
        }
    }

    private fun stopReadLoop() {
        readJob?.cancel()
        readJob = null
    }

    // Reading crosses JNI and the network, which throw many exception types; each failure
    // goes to onReadLoopEnded.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun read(transport: Transport): ReadOutcome = try {
        when (transport) {
            Transport.LocalShell -> {
                transports.readLocalShell(::feed)
                ReadOutcome(shellExited = currentCoroutineContext().isActive)
            }

            else -> ReadOutcome(
                shellExited = transports.readSsh(onWritable = resizer::onTransportWritable) { chunk ->
                    keepaliveProbe.onOutput()
                    feed(chunk)
                },
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "Read loop failed", e)
        if (transport == Transport.LocalShell && !disconnectRequested) {
            state.update {
                it.copy(
                    status = SessionStatus.Error,
                    error = UiText.Resource(R.string.error_local_shell_failed, e.reason()),
                )
            }
        }
        ReadOutcome(failed = true)
    }

    private fun onReadLoopEnded(transport: Transport, outcome: ReadOutcome) {
        resizer.remoteClosed()
        if (plainImages != null && outcome.shellExited && !disconnectRequested) {
            openedSpec?.let { TmuxImageInventory.check(it, transports.ssh, kittyImages) }
        }
        when (readLoopExitAction(transport, outcome.shellExited && !outcome.failed)) {
            ReadLoopExitAction.Disconnect -> {
                if (transport == Transport.LocalShell) transports.localShell.close() else transports.ssh.close()
                if (!disconnectRequested && !outcome.failed) {
                    state.update { it.copy(status = SessionStatus.Disconnected) }
                    if (outcome.shellExited) onShellExited()
                }
            }

            ReadLoopExitAction.AutomaticReconnect ->
                scheduleReconnect(UiText.Resource(R.string.error_connection_interrupted))
        }
    }

    private fun onResizeFailed(error: Exception) {
        resizer.remoteClosed()
        val transport = spec?.transport
        val reconnects = !disconnectRequested &&
            transport != null &&
            readLoopExitAction(transport) == ReadLoopExitAction.AutomaticReconnect
        if (reconnects) {
            scheduleReconnect(UiText.Resource(R.string.error_connection_interrupted_reason, error.reason()))
            return
        }
        state.update {
            it.copy(status = SessionStatus.Error, error = UiText.Resource(R.string.error_resize_failed, error.reason()))
        }
    }

    private fun scheduleReconnect(reason: UiText) {
        val spec = spec
        if (disconnectRequested || spec == null) {
            updateStatus(SessionStatus.Disconnected)
            return
        }
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch(dispatcher) { reconnect(reason) }
    }

    // Each attempt reads the saved spec again, so a host edited meanwhile applies to the next one.
    private suspend fun reconnect(reason: UiText) {
        stopReadLoop()
        attempts.dropped()
        var done = false
        while (!done && currentCoroutineContext().isActive && !disconnectRequested) {
            val attempt = attempts.next()
            if (attempt == null) {
                state.update { it.copy(status = SessionStatus.Error, error = reason) }
                return
            }
            state.update { it.copy(status = SessionStatus.Reconnecting, reconnectAttempt = attempt, error = reason) }
            reconnectWait.awaitAttempt(attempt)
            val running = spec ?: return
            // An attempt made offline fails at once, so time without a network uses none up.
            if (running.transport != Transport.LocalShell) network.awaitNetwork()
            // Read after the wait, so an edit made while offline applies to this attempt.
            val spec = savedSpec()?.let(running::forRetry) ?: running
            done = reconnectOnce(spec, attempt)
        }
    }

    /** One reconnect attempt; returns true when there is nothing left to try. */
    // Reconnecting crosses JNI and the network, which throw many exception types; failures
    // feed the retry loop or final error state.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun reconnectOnce(spec: TabSpec, attempt: Int): Boolean {
        spec.loginError()?.let { error ->
            state.update { it.copy(status = SessionStatus.Error, error = error) }
            return true
        }
        return try {
            open(spec)
            onOpened(spec)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Reconnect attempt $attempt failed", e)
            val exhausted = attempts.exhausted
            if (exhausted) {
                state.update {
                    it.copy(
                        status = SessionStatus.Error,
                        error = UiText.Resource(R.string.error_reconnect_failed, e.reason()),
                    )
                }
            }
            exhausted
        }
    }

    private fun feed(chunk: ByteArray) {
        if (!emulator.isOpen) return
        val plain = plainImages
        val data = if (plain == null) {
            chunk
        } else {
            plain.read(chunk) ?: return
        }
        val wasImageLoading = emulator.isImageLoading()
        flushPtyWrites()
        emulator.writeRemote(data)
        flushPtyWrites()
        val isImageLoading = emulator.isImageLoading()
        when {
            wasImageLoading && !isImageLoading -> emulator.requestSnapshot(force = true)
            !isImageLoading -> emulator.requestSnapshot()
        }
    }

    private fun updateStatus(status: SessionStatus) {
        state.update { if (it.status == status) it else it.copy(status = status) }
    }
}

/**
 * Runs [block], which looks up a host or logs in, on another thread, so the session
 * thread stays free. A cancelled caller returns at once and leaves [block] to finish.
 */
private suspend fun <T> CoroutineScope.offSessionThread(block: () -> T): T =
    async(Dispatchers.IO) { runCatching(block) }.await().getOrThrow()

/** The cause to show after a failure's prefix, such as "Reconnect failed: …". */
private fun Throwable.reason(): UiText = toUiText(UiText.Resource(R.string.error_unknown))
