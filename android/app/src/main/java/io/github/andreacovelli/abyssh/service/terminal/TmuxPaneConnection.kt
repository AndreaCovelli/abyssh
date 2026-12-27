package io.github.andreacovelli.abyssh.service.terminal

import android.util.Log
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.model.toUiText
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneSize
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneState
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxWindowLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "TmuxPane"

/**
 * A tab that shows one window of [control], with a terminal per pane kept at the pane's
 * size, whatever the view's. The terminals' replies to programs are dropped, since tmux
 * already answered, except to kitty notification queries, which tmux passes on unanswered.
 * Those and what the user does go to a pane through `send-keys`.
 */
internal class TmuxPaneConnection(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val state: MutableStateFlow<SessionState>,
    newEmulator: (paneId: Int, MutableStateFlow<SessionState>, (bells: Int) -> Unit) -> TerminalEmulator,
    val control: TmuxControlSession,
    windowId: Int?,
    snapshotIntervalMs: () -> Long = { DEFAULT_SNAPSHOT_INTERVAL_MS },
) : TabConnection,
    TmuxPaneView {
    /** The window this tab shows, or null until the control session gives it one. */
    @Volatile var windowId: Int? = windowId
        private set

    /** The window's panes, which take the tab's input. */
    val panes = TmuxWindowPanes(
        scope = scope,
        dispatcher = dispatcher,
        state = state,
        newEmulator = newEmulator,
        sendKeys = { paneId, data -> control.sendKeys(this, paneId, data) },
        selectPane = { paneId -> control.selectPane(this, paneId) },
        snapshotIntervalMs = snapshotIntervalMs,
        onShown = ::onShown,
    )

    private var statusJob: Job? = null
    private var attached = false
    private var quiet = false
    private var pauseHiddenOutput = false

    // Whether anything has shown the tab yet; until then its panes aren't captured.
    private var shown = false

    // Whether anything shows the tab now.
    private var visible = false

    // The control session's connection carries every window, so it is hidden only while
    // all of its tabs are.
    override val activity =
        object : TabActivity {
            override fun setVisible(visible: Boolean) {
                this@TmuxPaneConnection.visible = visible
                if (attached) control.keepaliveProbe.setVisible(this@TmuxPaneConnection, visible)
            }

            override fun onTyped() {
                if (attached) control.keepaliveProbe.onTyped()
            }
        }

    override val runId: String get() = control.runId

    // The window's panes, which a tap on a notification looks up from the main thread.
    @Volatile private var paneIds: Set<Int> = emptySet()

    /** Whether the tab's window holds the pane [program] runs in, as tmux last reported. */
    fun shows(program: TerminalProgram): Boolean =
        program.runId == runId && program.pane != null && program.pane.paneId in paneIds

    override fun connect(spec: TabSpec, sessionKey: String) {
        scope.launch(dispatcher) {
            if (attached) {
                control.reconnect()
                return@launch
            }
            attached = true
            state.update { it.copy(sessionKey = sessionKey) }
            statusJob = scope.launch(dispatcher) {
                control.status.collect { status ->
                    state.update {
                        it.copy(
                            status = status.status,
                            error = status.error,
                            reconnectAttempt = status.reconnectAttempt,
                            progress = it.progress.takeIf { status.status == SessionStatus.Connected },
                        )
                    }
                }
            }
            control.attach(this@TmuxPaneConnection, windowId, shown, pauseHiddenOutput)
            if (quiet) updateVisibility()
            if (visible) control.keepaliveProbe.setVisible(this@TmuxPaneConnection, true)
        }
    }

    override fun disconnect(onClosed: () -> Unit) {
        control.detach(this)
        control.keepaliveProbe.setVisible(this, false)
        scope.launch(dispatcher) {
            statusJob?.cancel()
            statusJob = null
            attached = false
            onClosed()
        }
    }

    override fun resize(geometry: TerminalGeometry) {
        panes.resize(geometry)
        control.resizeClient(geometry)
    }

    override fun writeBestEffort(data: ByteArray) {
        panes.focused()?.send?.invoke(data)
    }

    override fun flushPtyWrites() {
        panes.focused()?.flush?.invoke()
    }

    // Pauses this window's panes rather than the control session's connection, which
    // carries every window.
    override fun setPauseHiddenOutput(enabled: Boolean) {
        pauseHiddenOutput = enabled
        updateVisibility()
    }

    override fun setQuiet(quiet: Boolean) {
        this.quiet = quiet
        updateVisibility()
    }

    private fun onShown() {
        if (shown) return
        shown = true
        updateVisibility()
    }

    private fun updateVisibility() {
        if (attached) control.setWindowVisibility(this, shown, quiet, pauseHiddenOutput)
    }

    override fun bindWindow(windowId: Int) {
        this.windowId = windowId
    }

    override fun nameWindow(label: String) {
        onSessionThread { panes.nameWindow(label) }
    }

    override fun showLayout(layout: TmuxWindowLayout, activePane: Int, pids: Map<Int, Int>) {
        val runId = control.runId
        paneIds = layout.paneIds
        onSessionThread { panes.showLayout(layout, activePane, runId, pids) }
    }

    override fun showPane(paneId: Int, size: TmuxPaneSize, seed: ByteArray) {
        val prefix = control.imageSession?.pane(paneId)
        val uncertain = if (prefix == null) control.imageAuthority?.let { ImageScope(it, "-pane$paneId-") } else null
        onSessionThread { panes.showPane(paneId, size, seed, prefix, uncertain) }
    }

    override fun resizePane(
        paneId: Int,
        state: TmuxPaneState,
        historyTail: List<String>,
        normalScreen: List<String>,
        screen: List<String>,
        onMismatch: () -> Unit,
    ) {
        onSessionThread {
            if (!panes.resizePane(paneId, state, historyTail, normalScreen, screen)) onMismatch()
        }
    }

    override fun paneOutput(paneId: Int, data: ByteArray) = queueOutput(data) { panes.paneOutput(paneId, data) }

    override fun scanOutput(paneId: Int, data: ByteArray) = queueOutput(data) { panes.scanOutput(paneId, data) }

    override fun outputSkipped(paneId: Int) {
        onSessionThread { panes.outputSkipped(paneId) }
    }

    private fun queueOutput(data: ByteArray, write: () -> Unit) {
        val backlog = control.paneBacklog
        backlog.add(data.size)
        // Also runs when the tab's thread closed before the output was written.
        onSessionThread(write).invokeOnCompletion { backlog.remove(data.size) }
    }

    override fun sendFocus(focused: Boolean) {
        onSessionThread {
            val target = panes.focused() ?: return@onSessionThread
            val encoded = target.emulator.bridge.nativeEncodeFocus(target.emulator.handle, focused)
            encoded?.takeIf { it.isNotEmpty() }?.let(target.send)
        }
    }

    // A pane's terminal crosses JNI, which throws many exception types; the failure
    // becomes the tab's error instead of ending the app.
    @Suppress("TooGenericExceptionCaught")
    private fun onSessionThread(block: () -> Unit): Job = scope.launch(dispatcher) {
        if (!attached) return@launch
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Pane update failed", e)
            state.update {
                it.copy(
                    status = SessionStatus.Error,
                    error = UiText.Resource(
                        R.string.error_native_terminal_backend,
                        e.toUiText(UiText.Resource(R.string.error_unknown)),
                    ),
                )
            }
        }
    }
}
