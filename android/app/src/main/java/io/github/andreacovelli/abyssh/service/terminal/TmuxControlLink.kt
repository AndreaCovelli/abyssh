package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlCommands
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlEvent
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlParser
import io.github.andreacovelli.abyssh.service.ssh.HostKeyPolicy
import io.github.andreacovelli.abyssh.service.ssh.NativeSshService
import io.github.andreacovelli.abyssh.service.ssh.RemoteTerm
import io.github.andreacovelli.abyssh.service.ssh.SshLogin

private const val DETACH_TIMEOUT_MS = 200L

/** Sends commands to tmux, which answers each with a reply block in the order they were sent. */
internal interface TmuxCommandSink {
    /** Sends [command]; [onReply] gets tmux's reply. */
    fun send(command: String, onReply: (TmuxControlEvent.Reply) -> Unit = {})

    /** Sends [commands] in one write, so tmux runs them back to back; [onReplies] gets their replies in order. */
    fun sendAll(commands: List<String>, onReplies: (List<TmuxControlEvent.Reply>) -> Unit = {})
}

/**
 * The SSH channel that runs `tmux -CC`. Commands go out one per line, and tmux answers
 * each with a reply block in the order they were sent, so each reply goes to the oldest
 * callback still waiting. Every call must run on the control session's thread, which
 * [outputWaiter] blocks while the read loop waits for output.
 */
internal class TmuxControlLink(
    hostKeyPolicy: HostKeyPolicy,
    private val outputWaiter: OutputWaiter,
    private val idleLogins: IdleSshLogins<SshLogin> = IdleSshLogins.shared,
) : TmuxCommandSink {
    val ssh = NativeSshService(hostKeyPolicy = hostKeyPolicy)
    private val parser = TmuxControlParser()
    private val pacer = ReadPacer()
    private val replies = ArrayDeque<(TmuxControlEvent.Reply) -> Unit>()

    /**
     * Starts tmux in control mode on [sessionName], replacing any earlier channel, over the
     * login the multiplexer check left idle or a new one; [createIfMissing] creates the
     * session when it doesn't exist.
     */
    fun open(spec: TabSpec, sessionName: String, createIfMissing: Boolean, geometry: TerminalGeometry) {
        close()
        check(ssh.isAvailable()) { "Native SSH unavailable" }
        ssh.openReusing(idleLogins.take(spec), connect = { ssh.connect(spec) }) {
            ssh.openExecPty(
                TmuxControlCommands.attach(sessionName, createIfMissing),
                geometry.cols,
                geometry.rows,
                geometry.ptyWidthPx,
                geometry.ptyHeightPx,
                RemoteTerm.SSH,
            )
            true
        }
        ssh.setKeepalive(spec.keepaliveIntervalSeconds)
    }

    override fun send(command: String, onReply: (TmuxControlEvent.Reply) -> Unit) = sendAll(listOf(command)) {
        onReply(it.single())
    }

    override fun sendAll(commands: List<String>, onReplies: (List<TmuxControlEvent.Reply>) -> Unit) {
        if (commands.isEmpty()) return
        val collected = ArrayList<TmuxControlEvent.Reply>(commands.size)
        repeat(commands.size) {
            replies.addLast { reply ->
                collected += reply
                if (collected.size == commands.size) onReplies(collected)
            }
        }
        pacer.onInput()
        ssh.write(commands.joinToString(separator = "\n", postfix = "\n").toByteArray(Charsets.UTF_8))
    }

    /**
     * Passes tmux's notifications to [onEvent] and its replies to their callbacks until the
     * channel closes or the loop is cancelled. Before each read it waits for [awaitRoom],
     * which holds off while the panes have too much output to write. [onOutput] hears of
     * everything that arrives, before it is parsed.
     */
    suspend fun read(
        awaitRoom: suspend () -> Unit = {},
        onOutput: () -> Unit = {},
        onEvent: (TmuxControlEvent) -> Unit,
    ) {
        readSshChannel(ssh, pacer, outputWaiter, awaitRoom = awaitRoom) { chunk ->
            onOutput()
            parser.feed(chunk) { event ->
                if (event is TmuxControlEvent.Reply) replies.removeFirstOrNull()?.invoke(event) else onEvent(event)
            }
        }
    }

    /** Asks tmux to detach this client and gives it a moment to go before closing, so the session keeps running cleanly. */
    fun detachAndClose() {
        val _ = runCatching {
            ssh.write((TmuxControlCommands.DETACH + "\n").toByteArray(Charsets.UTF_8))
            val deadline = monotonicMillis() + DETACH_TIMEOUT_MS
            while (true) {
                val chunk = ssh.read(READ_CHUNK_BYTES) ?: return@runCatching
                if (ssh.isChannelEof()) return@runCatching
                if (chunk.isNotEmpty() || (ssh.hasPendingWrites && ssh.flushPendingWrites())) continue
                val remainingMs = (deadline - monotonicMillis()).toInt()
                if (remainingMs <= 0) return@runCatching
                val wait = ssh.waitReadable(remainingMs)
                if (wait == NativeWait.CANNOT_WAIT || wait == NativeWait.WOKEN) return@runCatching
            }
        }
        close()
    }

    fun close() {
        ssh.close()
        parser.reset()
        replies.clear()
    }
}
