package io.github.andreacovelli.abyssh.service.terminal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Output and callbacks run on the session thread. Only [query] leaves it. */
internal class PlainTmuxImages(
    private val spec: TabSpec,
    private val key: ByteArray?,
    private val scope: CoroutineScope,
    private val update: (State) -> Unit,
    private val query: suspend (String) -> String?,
) {
    sealed interface State {
        data class Shell(val uncertainty: ImageScope?) : State
        data class Checking(val uncertainty: ImageScope?) : State
        data class Verified(val prefix: String, val mixed: Boolean) : State
        data object Uncertain : State
    }

    private var pending = byteArrayOf()
    private var starting = true
    private var pid: Long? = null
    private var tail = 0
    private var graphics = false
    private val uncertainty = TmuxImageSession.authority(spec, key)?.let { ImageScope(it, "-plain-") }
    private var verification: Job? = null
    private var revision = 0L

    // Keep evidence of a conflicting owner even across exhausted retry batches.
    private var observed: String? = null
    private var mixed = false
    val launched: Boolean get() = pid != null && pid != 0L

    fun read(chunk: ByteArray): ByteArray? {
        val first = starting
        val data = if (first) stripMarker(chunk) ?: return null else chunk
        val client = pid
        if (client == null || client == 0L) {
            // Zero explicitly selects the fallback shell. Its resets belong to the shell.
            if (first) update(State.Shell(if (client == null) uncertainty else null))
        } else if (imageTraffic(data) || first) {
            revision++
            if (verification?.isActive != true) {
                update(State.Checking(uncertainty))
                verification = scope.launch { verify(client) }
            }
        }
        return data
    }

    fun stop() {
        verification?.cancel()
    }

    // One request at a time, with a trailing check for anything that arrived in
    // flight. A stale answer may prove that we switched, never that we stayed.
    private suspend fun verify(client: Long) {
        var failures = 0
        while (true) {
            if (failures < 2) awaitPause() else delay(RETRY_MS)
            val requested = revision
            val prefix = lookup(client)
            if (prefix == null) {
                failures++
                if (failures == 2) update(State.Uncertain)
                if (failures >= MAX_FAILURES && requested == revision) return
            } else {
                failures = 0
                if (observed != null && observed != prefix) mixed = true
                observed = prefix
                if (requested == revision) {
                    update(State.Verified(prefix, mixed))
                    observed = null
                    mixed = false
                    return
                }
            }
        }
    }

    // Scroll bursts frequently span many reads. Prefer one lookup at the
    // end, but still sample switches during continuous output.
    private suspend fun awaitPause() {
        repeat(MAX_INTERVALS) {
            val before = revision
            delay(COALESCE_MS)
            if (before == revision) return
        }
    }

    private suspend fun lookup(client: Long): String? {
        val line = query(CLIENTS)?.lineSequence()?.singleOrNull { it.startsWith("$client @") } ?: return null
        val window = line.substringAfter('@').substringBefore(' ').toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val identity = line.substringAfter(' ').substringAfter(' ')
        return TmuxImageSession.parse(spec, key, identity)?.window(window)
    }

    private fun stripMarker(chunk: ByteArray): ByteArray? {
        val bytes = if (pending.isEmpty()) chunk else pending + chunk
        val head = bytes.decodeToString(0, minOf(bytes.size, MAX_PREFIX))
        val end = head.indexOf('\u0007')
        if (head.startsWith(MARKER) || MARKER.startsWith(head)) {
            if ((end < 0 && bytes.size < MAX_PREFIX) || end == bytes.lastIndex) {
                pending = bytes
                return null
            }
            if (end >= MARKER.length) pid = head.substring(MARKER.length, end).toLongOrNull()?.takeIf { it >= 0 }
        }
        starting = false
        pending = byteArrayOf()
        return if (pid != null) bytes.copyOfRange(end + 1, bytes.size) else bytes
    }

    // A read can end inside the introducer, the payload or the terminator.
    // Include the end so a query started before a split command cannot clear it.
    private fun imageTraffic(data: ByteArray): Boolean {
        var found = false
        for (byte in data) {
            tail = (tail shl 8) or (byte.toInt() and 0xff)
            when {
                tail and 0xffffff == KITTY -> graphics = true
                graphics && tail and 0xffff == END -> graphics = false
                tail != PLACEHOLDER && tail and 0xffff != RESET -> continue
            }
            found = true
        }
        return found
    }

    private companion object {
        const val MAX_PREFIX = 64
        const val MARKER = "\u001b]99997;abyssh="
        const val CLIENTS = "tmux list-clients -F '#{client_pid} #{window_id} ${TmuxImageSession.FORMAT}'"
        const val PLACEHOLDER = 0xf48ebbae.toInt() // U+10EEEE in UTF-8
        const val KITTY = 0x1b5f47 // ESC _ G
        const val RESET = 0x1b63 // RIS
        const val END = 0x1b5c
        const val COALESCE_MS = 100L
        const val MAX_INTERVALS = 5
        const val RETRY_MS = 1_000L
        const val MAX_FAILURES = 4
    }
}
