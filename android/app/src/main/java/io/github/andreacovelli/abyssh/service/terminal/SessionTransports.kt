package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.Transport
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.service.ssh.HostKeyPolicy
import io.github.andreacovelli.abyssh.service.ssh.NativeSshService
import io.github.andreacovelli.abyssh.service.ssh.RemoteTerm
import io.github.andreacovelli.abyssh.service.ssh.SshLogin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

internal const val READ_CHUNK_BYTES = 65536

// Idle thresholds and the poll delay for each tier.
private const val ACTIVE_WINDOW_MS = 50L
private const val NEAR_IDLE_WINDOW_MS = 500L
private const val IDLE_WINDOW_MS = 3_000L
private const val MIN_READ_DELAY_MS = 2L
private const val NEAR_IDLE_DELAY_MS = 8L
private const val IDLE_DELAY_MS = 24L
private const val MAX_READ_DELAY_MS = 64L

/**
 * Read-loop poll interval as a function of how long the session has been idle: MIN while
 * data is flowing (snappy echo), ramping to MAX once quiet so an idle terminal stops
 * spinning. The first byte after idle restores MIN within one MAX interval.
 */
internal fun idleReadDelayMs(idleForMs: Long): Long = when {
    idleForMs < ACTIVE_WINDOW_MS -> MIN_READ_DELAY_MS
    idleForMs < NEAR_IDLE_WINDOW_MS -> NEAR_IDLE_DELAY_MS
    idleForMs < IDLE_WINDOW_MS -> IDLE_DELAY_MS
    else -> MAX_READ_DELAY_MS
}

/**
 * Paces a read loop with [idleReadDelayMs], and cuts the wait short when the user sends
 * input, so the reply is read at the active cadence instead of after a long idle sleep.
 */
internal class ReadPacer(private val clock: () -> Long = ::monotonicMillis) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var lastActivityMs = clock()

    /** Output arrived, or a read loop started. */
    fun onActivity() {
        lastActivityMs = clock()
    }

    /** Input was sent; wakes a loop that is waiting in [idle]. */
    fun onInput() {
        onActivity()
        wake.trySend(Unit)
    }

    /** Waits for the next poll, or until [onInput]. */
    suspend fun idle() {
        withTimeoutOrNull(idleReadDelayMs(clock() - lastActivityMs)) { wake.receive() }
    }
}

/**
 * The SSH and local shell services behind one session, and which of them the session
 * uses. Every call must run on the session thread, which [outputWaiter] blocks
 * while the SSH or local shell read loop waits for output.
 */
internal class SessionTransports(
    hostKeyPolicy: HostKeyPolicy,
    val localShell: NativeLocalShellService,
    private val outputWaiter: OutputWaiter,
    private val idleLogins: IdleSshLogins<SshLogin> = IdleSshLogins.shared,
) {
    val ssh = NativeSshService(hostKeyPolicy = hostKeyPolicy)
    private val pacer = ReadPacer()
    private var transport: Transport = Transport.SSH
    private val outputPause = HiddenOutputPause(ssh::setOutputPaused)

    /** Whether the session runs over its own SSH connection, rather than a local shell. */
    val usesSsh: Boolean get() = transport == Transport.SSH || transport == Transport.TailscaleSSH

    /** Why [transport]'s native library can't run, or null when it can. */
    fun unavailableReason(transport: Transport): UiText? = when {
        transport.runsRemoteCommands && !ssh.isAvailable() -> UiText.Resource(R.string.error_native_ssh_unavailable)
        else -> null
    }

    /** Cancels an SSH connection that is still connecting. Safe from any thread. */
    fun cancelConnect() = ssh.cancelConnect()

    /**
     * Whether nothing shows the session. A quiet SSH shell pauses its output when
     * [setPauseHiddenOutput] asked for it.
     */
    fun setQuiet(quiet: Boolean) {
        ssh.setQuiet(quiet)
        outputPause.setQuiet(quiet)
    }

    /** Whether a quiet SSH shell pauses its output, so programs writing to it wait. */
    fun setPauseHiddenOutput(enabled: Boolean) = outputPause.setEnabled(enabled)

    fun closeAll() {
        outputPause.onShellClosed()
        ssh.close()
        localShell.close()
    }

    /**
     * Opens [spec]'s shell or multiplexer at the size [geometry] returns, and returns that
     * size. [geometry] is asked once nothing else is left to wait for, so it may take the
     * time the view needs to settle on a size.
     */
    suspend fun open(spec: TabSpec, geometry: suspend () -> TerminalGeometry): TerminalGeometry {
        outputPause.onShellClosed()
        transport = spec.transport
        return when (spec.transport) {
            Transport.LocalShell ->
                geometry().also { localShell.start(it.cols, it.rows, it.screenWidth, it.screenHeight) }

            else -> openSsh(spec, geometry)
        }
    }

    fun write(data: ByteArray) {
        pacer.onInput()
        when (transport) {
            Transport.LocalShell -> localShell.write(data)
            else -> ssh.write(data)
        }
    }

    /** Gives the far end [geometry]; false when an SSH connection is too busy to take it now. */
    fun resize(geometry: TerminalGeometry): Boolean {
        if (transport != Transport.LocalShell) {
            return ssh.resize(geometry.cols, geometry.rows, geometry.ptyWidthPx, geometry.ptyHeightPx)
        }
        localShell.resize(geometry.cols, geometry.rows, geometry.ptyWidthPx, geometry.ptyHeightPx)
        return true
    }

    /** Feeds SSH output to [onChunk]; returns true when the remote shell ended on its own (exit, Ctrl+D). */
    suspend fun readSsh(onWritable: () -> Unit = {}, onChunk: (ByteArray) -> Unit): Boolean =
        readSshChannel(ssh, pacer, outputWaiter, onWritable = onWritable, onChunk = onChunk)

    /** Feeds the local shell's output to [onChunk] until the shell ends or the loop is cancelled. */
    suspend fun readLocalShell(onChunk: (ByteArray) -> Unit) {
        pacer.onActivity()
        while (currentCoroutineContext().isActive) {
            val chunk = localShell.read(READ_CHUNK_BYTES) ?: break
            if (chunk.isNotEmpty()) {
                pacer.onActivity()
                onChunk(chunk)
                yield()
            } else {
                awaitOutput { wakeFd -> localShell.waitReadable(wakeFd, MAX_OUTPUT_WAIT_MS) }
            }
        }
    }

    /** Blocks until output or other work for the session thread, or polls when it can't. */
    private suspend fun awaitOutput(wait: (wakeFd: Int) -> Int) {
        if (!outputWaiter.awaitOutput(wait)) pacer.idle()
    }

    /** Opens the shell, or the multiplexer, over the login a multiplexer check left idle or a new one. */
    private suspend fun openSsh(spec: TabSpec, geometry: suspend () -> TerminalGeometry): TerminalGeometry {
        check(ssh.isAvailable()) { "Native SSH unavailable" }
        val startupCommand = spec.multiplexerStartupCommand()?.trim().orEmpty()
        // Logs in before asking for the size: the view often settles while that runs.
        val reused = idleLogins.take(spec)?.let(ssh::adopt) == true
        if (!reused) ssh.connect(spec)
        val size = geometry()
        val open = {
            if (startupCommand.isNotEmpty()) {
                ssh.openExecPty(startupCommand, size.cols, size.rows, size.ptyWidthPx, size.ptyHeightPx, RemoteTerm.SSH)
            } else {
                ssh.openShell(size.cols, size.rows, size.ptyWidthPx, size.ptyHeightPx, RemoteTerm.SSH)
            }
            true
        }
        // open() returns true or throws, so openAdopted() does too.
        val _ = if (reused) ssh.openAdopted(connect = { ssh.connect(spec) }, open) else open()
        ssh.setKeepalive(spec.keepaliveIntervalSeconds)
        outputPause.onShellOpened()
        return size
    }
}

/** Reads SSH channel output through [onChunk] until EOF, disconnect, or cancellation. */
internal suspend fun readSshChannel(
    ssh: NativeSshService,
    pacer: ReadPacer,
    outputWaiter: OutputWaiter,
    awaitRoom: suspend () -> Unit = {},
    onWritable: () -> Unit = {},
    onChunk: (ByteArray) -> Unit,
): Boolean {
    pacer.onActivity()
    while (currentCoroutineContext().isActive) {
        awaitRoom()
        val hadPendingWrites = ssh.hasPendingWrites
        val chunk = ssh.read(READ_CHUNK_BYTES) ?: return false
        if (hadPendingWrites && !ssh.hasPendingWrites) onWritable()
        when {
            chunk.isNotEmpty() -> {
                pacer.onActivity()
                onChunk(chunk)
                // Output can arrive faster than it is read, so give queued input,
                // resizes, and disconnects a turn on the session thread.
                yield()
            }

            // The native read reports a closed channel the same way as "no data
            // yet", so check EOF here; otherwise a finished shell is polled forever.
            ssh.isChannelEof() -> return true

            // The read may have taken in the window adjust that lets queued input
            // out; once the channel is full again, the wait returns when it frees up.
            ssh.hasPendingWrites && ssh.flushPendingWrites() -> {
                pacer.onActivity()
                if (!ssh.hasPendingWrites) onWritable()
            }

            else -> {
                var waitResult = NativeWait.TIMEOUT
                val waited =
                    outputWaiter.awaitOutput { wakeFd ->
                        ssh.waitReadable(wakeFd, MAX_OUTPUT_WAIT_MS).also { waitResult = it }
                    }
                if (!waited) {
                    pacer.idle()
                } else if (waitResult == NativeWait.READY) {
                    onWritable()
                }
            }
        }
    }
    return false
}
