package io.github.andreacovelli.abyssh.service.terminal

import android.util.Log
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.model.UiTextException
import io.github.andreacovelli.abyssh.model.toUiText
import io.github.andreacovelli.abyssh.service.multiplexer.RemoteMultiplexerSession
import io.github.andreacovelli.abyssh.service.multiplexer.TmuxMultiplexer
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TMUX_PAUSE_AFTER_SECONDS
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlCommands
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlEvent
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneSize
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneState
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxStartupOutput
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxWindowLayout
import io.github.andreacovelli.abyssh.service.network.LocalNetworkAccess
import io.github.andreacovelli.abyssh.service.network.NetworkWaiter
import io.github.andreacovelli.abyssh.service.ssh.HostKeyStore
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "TmuxControl"

// The view's size changes on every frame while the keyboard slides in or out, and each
// size tmux applies captures the pane again, so only the size that settles goes out.
private const val CLIENT_RESIZE_SETTLE_MS = 150L

// A reply lost to a dropped connection never arrives, so a listing gives up after this.
private const val LIST_SESSIONS_TIMEOUT_MS = 5_000L

/** How the control connection is doing; every tab of the session shows it. */
internal data class TmuxControlStatus(
    val status: SessionStatus = SessionStatus.Connecting,
    val error: UiText? = null,
    val reconnectAttempt: Int = 0,
)

/** A tab that shows one tmux window and its panes. Calls come from the control session's thread. */
internal interface TmuxPaneView {
    /** The tab now shows window [windowId]. */
    fun bindWindow(windowId: Int)

    /** The tab's window is now labelled [label], its number and name: `0:zsh`. */
    fun nameWindow(label: String)

    /**
     * The window's panes and where they sit, [activePane], which keys go to, and the process
     * tmux started in each pane, [pids]. Panes left out are gone.
     */
    fun showLayout(layout: TmuxWindowLayout, activePane: Int, pids: Map<Int, Int>)

    /** Replaces pane [paneId]'s terminal with a blank one of [size] and writes [seed] into it, as when it appears or resizes. */
    fun showPane(paneId: Int, size: TmuxPaneSize, seed: ByteArray)

    /**
     * Resizes pane [paneId]'s terminal to [state]'s height, keeping its history, and
     * draws its screens again, as [TmuxWindowPanes.resizePane] does. Calls [onMismatch]
     * when the terminal can't follow tmux, and the pane needs a full capture.
     */
    fun resizePane(
        paneId: Int,
        state: TmuxPaneState,
        historyTail: List<String>,
        normalScreen: List<String>,
        screen: List<String>,
        onMismatch: () -> Unit,
    )

    fun paneOutput(paneId: Int, data: ByteArray)

    /** Reads the notifications and progress in [data], which a capture on its way replaces on screen. */
    fun scanOutput(paneId: Int, data: ByteArray)

    /**
     * tmux left out some of pane [paneId]'s output, so a sequence the output so far left
     * unfinished doesn't go on in the next.
     */
    fun outputSkipped(paneId: Int)

    /** Tells the active pane's program that it gained or lost the focus, if it asked for focus events. */
    fun sendFocus(focused: Boolean)
}

/** What a control session asks of the tabs around it. Calls arrive on the main thread. */
internal interface TmuxControlHost {
    /** Opens a tab for window [windowId], which calls [TmuxControlSession.attach]; [select] makes it the active tab. */
    fun openWindowTab(control: TmuxControlSession, windowId: Int, select: Boolean)

    /** Closes [view]'s tab, whose window is gone. */
    fun closeWindowTab(control: TmuxControlSession, view: TmuxPaneView)

    fun selectWindowTab(control: TmuxControlSession, view: TmuxPaneView)

    /** Puts the tabs that show [views] in that order. */
    fun orderWindowTabs(control: TmuxControlSession, views: List<TmuxPaneView>)

    /** Gives the tab that shows [view] [number], the number tmux gives its window. */
    fun numberWindowTab(control: TmuxControlSession, view: TmuxPaneView, number: Int)

    /**
     * tmux left control mode, because the session ended, another client detached this
     * one, or the server stopped; the session's status says so, and it can attach again.
     */
    fun controlEnded(control: TmuxControlSession)

    /** The client now shows session [name], so new connections should attach to it. */
    fun sessionRenamed(control: TmuxControlSession, name: String)

    /** The sessions on [control]'s tmux server changed, so a list of them is out of date. */
    fun sessionsChanged(control: TmuxControlSession)
}

/**
 * One `tmux -CC` connection to a session. Each window of the session is a tab that shows
 * the window's panes, each with its own terminal: filled in from `capture-pane` when the
 * pane appears, then fed the pane's output. Calls return at once and run in order
 * on the session's own thread; [host] hears about window changes on the main thread.
 */
internal class TmuxControlSession(
    spec: TabSpec,
    private val scope: CoroutineScope,
    private val host: TmuxControlHost,
    hostKeyStore: HostKeyStore,
    private val localNetwork: LocalNetworkAccess?,
    // The size of the terminal view on screen, which the client gives tmux when it attaches.
    private val viewSize: TerminalViewSize,
    private val network: NetworkWaiter = NetworkWaiter.None,
    private val kittyImages: KittyImageStore,
) : TmuxSessionLister {
    private val thread = SessionThread(name = "tmux-control")
    private val dispatcher: CoroutineDispatcher = thread.dispatcher

    val hostKeys = HostKeyVerifier(hostKeyStore)
    private val link = TmuxControlLink(hostKeys, thread)

    /** SFTP over the control session's SSH connection. */
    val sftp = SftpSession(link.ssh, dispatcher)

    private val probe = KeepaliveProbe(scope, dispatcher, link.ssh) { !disposed && readJob?.isActive == true }

    /** Checks the control connection, which every window's tab shares, when it may have died unnoticed. */
    val keepaliveProbe = SharedKeepaliveProbe(scope, dispatcher, probe)

    /** Pane output the tabs haven't written yet; the read loop waits while there is too much. */
    val paneBacklog = TmuxPaneBacklog()

    private val _status = MutableStateFlow(TmuxControlStatus())
    val status: StateFlow<TmuxControlStatus> = _status.asStateFlow()

    @Volatile var spec: TabSpec = spec

    private val identity = TmuxSessionIdentity(spec.multiplexerSessionName.orEmpty())

    /** The tmux session the client shows, which can change when someone runs `switch-client`. */
    val sessionName: String get() = identity.name

    @Volatile private var disposed = false
    private var exited = false
    private var attached = false
    var imageAuthority: String? = null
        private set
    var imageSession: TmuxImageSession? = null
        private set

    /** The [TabConnection.runId] of the session's tabs: the last session's until tmux says which one it shows. */
    @Volatile var runId: String = UUID.randomUUID().toString()
        private set
    private var readJob: Job? = null
    private var reconnectJob: Job? = null
    private var resizeJob: Job? = null
    private val reconnectWait = ReconnectWait()
    private var clientGeometry: TerminalGeometry? = null

    private val attempts = ReconnectAttempts()
    private var sentClientSize: TmuxPaneSize? = null

    // What the shell and tmux printed before tmux attached, which says why it didn't.
    private val startupOutput = TmuxStartupOutput()

    private val windows =
        TmuxWindowBindings(
            link = link,
            tabs = object : TmuxWindowTabs {
                override fun open(windowId: Int, select: Boolean) =
                    post { openWindowTab(this@TmuxControlSession, windowId, select) }

                override fun close(view: TmuxPaneView) = post { closeWindowTab(this@TmuxControlSession, view) }

                override fun select(view: TmuxPaneView) = post { selectWindowTab(this@TmuxControlSession, view) }

                override fun order(views: List<TmuxPaneView>) = post { orderWindowTabs(this@TmuxControlSession, views) }

                override fun number(view: TmuxPaneView, number: Int) = post {
                    numberWindowTab(this@TmuxControlSession, view, number)
                }
            },
            attached = { attached },
            onThread = ::onThread,
        )

    /** Reports for the programs in the session's panes. */
    val reports = TmuxPaneReports(link, onThread = ::onThread)

    /** Commands on the session's windows and their panes. */
    val windowControl = TmuxWindowControl(link, windows, attached = { attached }, onThread = ::onThread)

    fun start() = onThread {
        attempts.reset()
        connect()
    }

    /** Reconnects now, as when the user taps reconnect. */
    fun reconnect() {
        if (_status.value.status != SessionStatus.Connected) link.ssh.cancelConnect()
        onThread {
            if (_status.value.status == SessionStatus.Connected) return@onThread
            reconnectJob?.cancel()
            reconnectJob = null
            attempts.reset()
            connect()
        }
    }

    /**
     * Binds [view] to window [windowId], or to a window that has no tab yet when null.
     * Unless [shown], its panes are captured only once [setWindowVisibility] says it is, and
     * with [pauseHiddenOutput] on tmux sends nothing for them until then.
     */
    fun attach(view: TmuxPaneView, windowId: Int?, shown: Boolean, pauseHiddenOutput: Boolean) = onThread {
        windows.attach(view, windowId, shown, pauseHiddenOutput)
        reconnectWait.setHidden(windows.allQuiet)
    }

    fun detach(view: TmuxPaneView) = onThread {
        windows.detach(view)
        reconnectWait.setHidden(windows.allQuiet)
    }

    /** The size the app's terminal view has, which tmux gives the session's windows once it settles. */
    fun resizeClient(geometry: TerminalGeometry) = onThread {
        clientGeometry = geometry
        resizeJob?.cancel()
        resizeJob = scope.launch(dispatcher) {
            delay(CLIENT_RESIZE_SETTLE_MS)
            if (attached) sendClientSize()
        }
    }

    /**
     * With [pauseHiddenOutput] on, pauses the panes of [view]'s window until it has been
     * [shown], and while [quiet], then resumes and captures them. While every tab is quiet, the
     * connection sends keepalives less often and a failed reconnect waits for one to be shown.
     */
    fun setWindowVisibility(view: TmuxPaneView, shown: Boolean, quiet: Boolean, pauseHiddenOutput: Boolean) = onThread {
        if (shown) windows.show(view)
        windows.setQuiet(view, quiet, pauseHiddenOutput)
        link.ssh.setQuiet(windows.allQuiet)
        reconnectWait.setHidden(windows.allQuiet)
    }

    /** [view]'s tab became the active one, or none of this session's tabs did when null. */
    fun focus(view: TmuxPaneView?) = onThread { windows.focus(view) }

    /** Sends [data] to pane [paneId] of [view]'s window. */
    fun sendKeys(view: TmuxPaneView, paneId: Int, data: ByteArray) = onThread {
        if (!attached || data.isEmpty() || !windows.has(view, paneId)) return@onThread
        link.sendAll(TmuxControlCommands.sendKeys(paneId, data))
    }

    /** Makes [paneId] the active pane of [view]'s window. */
    fun selectPane(view: TmuxPaneView, paneId: Int) = onThread {
        if (attached) windows.selectPane(view, paneId)
    }

    /**
     * Shows session [name] instead; its windows replace this session's tabs. Runs
     * [onUnavailable] on the main thread when tmux can't, as when the session is gone.
     */
    fun switchSession(name: String, onUnavailable: () -> Unit) = onThread {
        if (!attached) return@onThread
        link.send(TmuxControlCommands.LIST_SESSION_IDS) { listed ->
            val id = TmuxMultiplexer.parseSessionId(listed.lines, name)
            if (id == null) {
                post { onUnavailable() }
            } else {
                link.send(TmuxControlCommands.switchClient(id)) { if (it.failed) post { onUnavailable() } }
            }
        }
    }

    /**
     * The sessions on this connection's tmux server, or null when the client isn't
     * attached, tmux reports an error, or no reply arrives in time.
     */
    override suspend fun listSessions(): List<RemoteMultiplexerSession>? {
        if (disposed) return null
        val reply = CompletableDeferred<TmuxControlEvent.Reply?>()
        onThread {
            if (attached) link.send(TmuxControlCommands.LIST_SESSIONS) { reply.complete(it) } else reply.complete(null)
        }
        val result = withTimeoutOrNull(LIST_SESSIONS_TIMEOUT_MS) { reply.await() }
        if (result == null || result.failed) return null
        return TmuxMultiplexer.parseSessions(result.lines.joinToString("\n"))
    }

    /** Detaches from tmux, leaving the session running, and stops the session's thread. */
    fun dispose() {
        if (disposed) return
        disposed = true
        hostKeys.cancel()
        link.ssh.cancelConnect()
        scope.launch(dispatcher) {
            readJob?.cancel()
            reconnectJob?.cancel()
            resizeJob?.cancel()
            probe.cancel()
            if (attached) link.detachAndClose() else link.close()
            attached = false
        }
        thread.close()
    }

    /** Makes attempt [ReconnectAttempts.current], which is 0 for the first connect. */
    private fun connect() {
        readJob?.cancel()
        readJob = null
        attached = false
        exited = false
        val reconnectAttempt = attempts.current
        startupOutput.clear()
        _status.value = TmuxControlStatus(
            status = if (reconnectAttempt > 0) SessionStatus.Reconnecting else SessionStatus.Connecting,
            reconnectAttempt = reconnectAttempt,
            error = _status.value.error.takeIf { reconnectAttempt > 0 },
        )
        val current = spec
        current.loginError()?.let { error ->
            _status.value = TmuxControlStatus(SessionStatus.Error, error)
            return
        }
        val failure = open(current)
        if (failure != null) {
            // A failed first connect shows its error rather than retrying.
            val next = if (reconnectAttempt > 0) attempts.next() else null
            if (next != null) {
                scheduleReconnect(failure, next)
            } else {
                _status.value = TmuxControlStatus(SessionStatus.Error, failure)
            }
            return
        }
        // Every pane is captured again once tmux reports the session.
        windows.forgetPanes()
        readJob = scope.launch(dispatcher) {
            // tmux lays its windows out for the size the client gives as it attaches, which
            // happens once this reads what tmux says. Waiting for the view to settle first
            // keeps the windows from being laid out again as soon as they show.
            viewSize.awaitSettled()?.let { clientGeometry = it }
            read()
        }
    }

    /** Logs in and starts tmux; returns why that failed, or null when it started. */
    // Connecting crosses JNI and the network, which throw many exception types; each failure
    // becomes the status the session's tabs show.
    @Suppress("TooGenericExceptionCaught")
    private fun open(spec: TabSpec): UiText? = try {
        when {
            !link.ssh.isAvailable() -> UiText.Resource(R.string.error_native_ssh_unavailable)

            localNetwork?.blocks(spec.dialedHost) == true -> UiText.Resource(R.string.error_local_network_denied)

            else -> {
                // Once tmux has attached, a reconnect must find the same session: creating it
                // again would show an empty session where the user expects theirs.
                val createIfMissing = spec.multiplexerCreateIfMissing && !identity.attachedOnce
                link.open(spec, sessionName, createIfMissing, clientGeometry ?: viewSize.current ?: TerminalGeometry())
                null
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: LinkageError) {
        Log.e(TAG, "Connect failed", e)
        UiText.Resource(R.string.error_native_terminal_backend, e.reason())
    } catch (e: Exception) {
        Log.e(TAG, "Connect failed", e)
        (e as? UiTextException)?.text ?: e.reason()
    }

    // Reading crosses JNI and the network, which throw many exception types; each failure
    // moves the session to onConnectionLost.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun read() {
        val failure = try {
            link.read(paneBacklog::awaitRoom, probe::onOutput, ::onEvent)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Read loop failed", e)
            e
        }
        if (disposed || !currentCoroutineContext().isActive) return
        onConnectionLost(failure)
    }

    /** The connection dropped, or a command on it failed with [failure]. */
    private fun onConnectionLost(failure: Exception?) {
        readJob?.cancel()
        readJob = null
        link.close()
        val wasAttached = attached
        attached = false
        reports.hold()
        if (exited) return
        if (!wasAttached && failure == null) {
            // The channel closed before tmux came up, so trying again would fail the same way.
            _status.value = TmuxControlStatus(SessionStatus.Error, startFailure())
            return
        }
        val reason = failure?.let { UiText.Resource(R.string.error_connection_interrupted_reason, it.reason()) }
            ?: UiText.Resource(R.string.error_connection_interrupted)
        attempts.dropped()
        val attempt = attempts.next()
        if (attempt == null) {
            _status.value = TmuxControlStatus(SessionStatus.Error, reason)
        } else {
            scheduleReconnect(reason, attempt)
        }
    }

    private fun scheduleReconnect(reason: UiText, attempt: Int) {
        if (disposed) return
        _status.value = TmuxControlStatus(SessionStatus.Reconnecting, reason, attempt)
        reconnectJob = scope.launch(dispatcher) {
            reconnectWait.awaitAttempt(attempt)
            // An attempt made offline fails at once, so time without a network uses none up.
            network.awaitNetwork()
            connect()
        }
    }

    private fun onEvent(event: TmuxControlEvent) {
        when (event) {
            is TmuxControlEvent.Output -> windows.output(event.paneId, event.data)

            is TmuxControlEvent.SessionChanged -> onSessionChanged(event.sessionId, event.name)

            is TmuxControlEvent.SessionRenamed -> {
                identity.rename(event.sessionId, event.name)?.let {
                    post { sessionRenamed(this@TmuxControlSession, it) }
                }
                post { sessionsChanged(this@TmuxControlSession) }
            }

            TmuxControlEvent.WindowsChanged -> if (attached) windows.listWindows()

            is TmuxControlEvent.WindowRenamed -> windows.windowRenamed(event.windowId, event.name)

            is TmuxControlEvent.LayoutChanged -> windows.layoutChanged(event.windowId, event.visible, event.full)

            is TmuxControlEvent.Pause -> windows.paused(event.paneId)

            is TmuxControlEvent.SubscriptionChanged ->
                when (event.name) {
                    TmuxControlCommands.FOCUS_EVENTS -> windows.focusReports.fromTmux = event.value == "1"
                    TmuxControlCommands.PANE_PIDS -> windows.listWindows()
                }

            is TmuxControlEvent.SessionWindowChanged ->
                if (event.sessionId == identity.id) windows.focusReports.windowChanged(event.windowId)

            TmuxControlEvent.SessionsChanged -> {
                if (attached) TmuxImageInventory.check(spec, link, kittyImages)
                post { sessionsChanged(this@TmuxControlSession) }
            }

            is TmuxControlEvent.Exit -> onExit()

            is TmuxControlEvent.Text -> if (!attached) startupOutput.add(event.line)

            is TmuxControlEvent.Reply -> Unit
        }
    }

    /**
     * tmux left control mode. Before it attached, that is because it couldn't, as when
     * the session doesn't exist. After, tmux says nothing of why: a detach from another
     * client, the session ending, and the server stopping all look the same.
     */
    private fun onExit() {
        exited = true
        if (disposed) return
        TmuxImageInventory.check(spec, link.ssh, kittyImages)
        if (!attached) {
            _status.value = TmuxControlStatus(SessionStatus.Error, startFailure())
            return
        }
        windows.forgetWindows()
        _status.value =
            TmuxControlStatus(SessionStatus.Disconnected, UiText.Resource(R.string.tmux_control_ended, sessionName))
        post { controlEnded(this@TmuxControlSession) }
    }

    /**
     * Why tmux didn't attach: what it or the shell printed, or else, after an earlier
     * attach, that the session is gone.
     */
    private fun startFailure(): UiText {
        startupOutput.text()?.let { return UiText.Resource(R.string.tmux_control_not_started_output, it) }
        return if (identity.attachedOnce) {
            UiText.Resource(R.string.tmux_control_session_gone, sessionName)
        } else {
            UiText.Resource(R.string.tmux_control_not_started)
        }
    }

    private fun onSessionChanged(id: Int, name: String) {
        val firstAttach = !attached
        imageAuthority = TmuxImageSession.authority(spec, link.ssh.serverKey)
        imageSession = null
        reports.hold()
        if (!firstAttach) windows.forgetPanes()
        // tmux answers in order, before list-windows and any pane captures it starts.
        link.send("display-message -p '${TmuxImageSession.FORMAT}'") { reply ->
            if (!reply.failed) {
                imageSession = TmuxImageSession.parse(spec, link.ssh.serverKey, reply.lines.singleOrNull(), id)
            }
            // A session that can't be told from another counts as a new one.
            runId = imageSession?.prefix ?: UUID.randomUUID().toString()
            reports.resume(runId)
        }
        TmuxImageInventory.check(spec, link, kittyImages)
        attached = true
        identity.attached(id, name)?.let { post { sessionRenamed(this@TmuxControlSession, it) } }
        if (firstAttach) {
            attempts.opened()
            _status.value = TmuxControlStatus(SessionStatus.Connected)
            sentClientSize = null
            sendClientSize()
            link.send(TmuxControlCommands.pauseAfter(TMUX_PAUSE_AFTER_SECONDS))
        }
        // A subscription ends with the client, so each attach starts it again.
        link.send(TmuxControlCommands.SUBSCRIBE_FOCUS_EVENTS)
        link.send(TmuxControlCommands.SUBSCRIBE_PANE_PIDS)
        windows.listWindows()
        if (firstAttach) {
            windows.selectFocused()
            // As a plain SSH tab does after each connect, types the host's post-connect
            // command into the pane the user sees: tmux runs commands in order, so after
            // select-window.
            val command = spec.postConnectCommand?.trim().orEmpty()
            if (command.isNotEmpty()) {
                link.sendAll(TmuxControlCommands.sendKeysToActivePane("$command\n".toByteArray(Charsets.UTF_8)))
            }
        }
    }

    private fun sendClientSize() {
        val geometry = clientGeometry ?: return
        val size = TmuxPaneSize(geometry.cols, geometry.rows)
        if (size == sentClientSize) return
        sentClientSize = size
        link.send(TmuxControlCommands.clientSize(size.cols, size.rows))
    }

    // Commands cross the SSH channel, which throws many exception types once dead; failures
    // trigger onConnectionLost from the session thread.
    @Suppress("TooGenericExceptionCaught")
    private fun onThread(block: () -> Unit) {
        if (disposed) return
        scope.launch(dispatcher) {
            if (disposed) return@launch
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Commands go out over the SSH channel, whose writes throw once it is dead.
                Log.e(TAG, "Control session work failed", e)
                if (!disposed) onConnectionLost(e)
            }
        }
    }

    private fun post(action: TmuxControlHost.() -> Unit) {
        scope.launch { if (!disposed) host.action() }
    }
}

/**
 * The tmux session a control client shows: the name reconnects attach to, and whether the
 * client has attached to it yet.
 */
private class TmuxSessionIdentity(name: String) {
    @Volatile var name: String = name
        private set
    var attachedOnce = false
        private set

    // The session's id, by which tmux names it when another client changes it.
    var id: Int? = null
        private set

    /** The client attached to session [id], called [name]. Returns the new name if that renames it. */
    fun attached(id: Int, name: String): String? {
        this.id = id
        attachedOnce = true
        return rename(id, name)
    }

    /** Session [id] is now called [newName]. Returns that name if it is the client's session, renamed. */
    fun rename(id: Int, newName: String): String? {
        if (id != this.id || newName.isEmpty() || newName == name) return null
        name = newName
        return newName
    }
}

private fun Throwable.reason(): UiText = toUiText(UiText.Resource(R.string.error_unknown))
