package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.model.MultiplexerType
import io.github.andreacovelli.abyssh.service.multiplexer.TmuxMultiplexer
import io.github.andreacovelli.abyssh.service.ssh.NativeSshService
import java.security.MessageDigest

internal data class ImageScope(val authority: String, val terminal: String)

private fun hash(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHexString()

/** A session ID survives renames, but is unique only within one running tmux server. */
internal class TmuxImageSession private constructor(val socket: String, val prefix: String) {
    fun window(id: Int): String = "${prefix}plain-w$id-"
    fun pane(id: Int): String = "${prefix}pane$id-"

    companion object {
        const val FORMAT = TmuxMultiplexer.IDENTITY_FORMAT
        private val fields = Regex("""[$]([0-9]+) [0-9]+ [0-9]+ [0-9]+ (/[^\r\n]+)""")

        fun authority(spec: TabSpec, serverKey: ByteArray?): String? {
            if (serverKey == null || serverKey.isEmpty() || spec.multiplexer != MultiplexerType.Tmux) return null
            val parts =
                listOf(spec.transport.name, spec.host, spec.port.toString(), spec.username, serverKey.toHexString())
            if (parts.any { '\u0000' in it }) return null
            return "${spec.hostId ?: 0}-${hash(parts.joinToString("\u0000"))}-"
        }

        fun parse(spec: TabSpec, serverKey: ByteArray?, line: String?, expectedId: Int? = null): TmuxImageSession? {
            val authority = authority(spec, serverKey) ?: return null
            val match = fields.matchEntire(line ?: return null) ?: return null
            if (expectedId != null && match.groupValues[1].toIntOrNull() != expectedId) return null
            val socket = authority + hash(match.groupValues[2]) + "-"
            return TmuxImageSession(socket, socket + hash(line) + "-")
        }
    }
}

/** A detach, a missing name, and a failed lookup all leave images alone. Only a complete
 * inventory from the same socket, or tmux's explicit no-server report, can retire IDs. */
internal object TmuxImageInventory {
    const val LIST = "list-sessions -F '${TmuxImageSession.FORMAT}'"
    private const val END = "ABYSSH_SESSIONS_END"

    // A stopped server reports its socket on stderr and exits nonzero. Keep
    // that diagnostic for parse(), which also requires END for a normal list.
    const val COMMAND = "LC_ALL=C tmux $LIST 2>&1 && printf '$END\\n' || :"
    private val absent = Regex("""no server running on (/[^\r\n]+)""")

    fun check(spec: TabSpec, link: TmuxControlLink, store: KittyImageStore) {
        link.send(LIST) { reply ->
            if (!reply.failed) {
                complete(spec, link.ssh.serverKey, reply.lines)?.let { (socket, live) ->
                    store.retainSessions(socket, live)
                }
            }
        }
    }

    fun check(spec: TabSpec, ssh: NativeSshService, store: KittyImageStore) {
        val key = ssh.serverKey ?: return
        val output = runCatching { ssh.runSideCommand(COMMAND, 1500) }.getOrNull() ?: return
        val snapshot = parse(spec, key, output) ?: return
        store.retainSessions(snapshot.first, snapshot.second)
    }

    fun parse(spec: TabSpec, key: ByteArray, output: String): Pair<String, Set<String>>? {
        val lines = output.trimEnd('\n').lines()
        val path = lines.singleOrNull()?.let { absent.matchEntire(it)?.groupValues?.get(1) }
        if (path != null) {
            val authority = TmuxImageSession.authority(spec, key) ?: return null
            return authority + hash(path) + "-" to emptySet()
        }
        if (lines.last() != END) return null
        return complete(spec, key, lines.dropLast(1))
    }

    fun complete(spec: TabSpec, key: ByteArray?, lines: List<String>): Pair<String, Set<String>>? {
        val sessions = lines.map { TmuxImageSession.parse(spec, key, it) ?: return null }
        val socket = sessions.map { it.socket }.distinct().singleOrNull() ?: return null
        return socket to sessions.mapTo(mutableSetOf()) { it.prefix }
    }
}
