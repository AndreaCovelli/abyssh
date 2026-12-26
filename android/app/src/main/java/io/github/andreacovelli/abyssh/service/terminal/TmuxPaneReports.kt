package io.github.andreacovelli.abyssh.service.terminal

import android.os.SystemClock
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlCommands

// Covers the first five reconnect attempts, which wait 31 seconds in total.
private const val REPORT_LIFETIME_MS = 60_000L

// More than the cards the app shows at once, which the user can dismiss together.
private const val MAX_WAITING_REPORTS = 64

/**
 * Sends programs in tmux panes the reports about their notifications, in order and each at
 * most once. A report made while the connection is down, or before tmux has said which
 * session it shows, waits in memory for [REPORT_LIFETIME_MS] at most. It then goes out only
 * if that is the program's session and the pane still runs the same process; a program
 * started later from the same shell can't be told apart. [send] gets onto the control
 * session's thread through [onThread]; the other calls must already be on it.
 */
internal class TmuxPaneReports(
    private val link: TmuxCommandSink,
    private val onThread: (() -> Unit) -> Unit,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private class Report(val runId: String, val pane: TmuxPaneProcess, val data: ByteArray, val madeAtMs: Long)

    // The reports not sent yet, oldest first.
    private val waiting = ArrayDeque<Report>()

    // The session tmux shows, or null while reports wait for it.
    private var runId: String? = null

    /** Sends [data] to the process in [pane] of the session [runId] names, now or after [resume]. */
    fun send(runId: String, pane: TmuxPaneProcess, data: ByteArray) {
        // A reconnect can keep the thread busy, and that time counts too.
        val report = Report(runId, pane, data, now())
        onThread {
            val current = this.runId
            if (current != null && current != runId) return@onThread
            if (waiting.size == MAX_WAITING_REPORTS) waiting.removeFirst()
            waiting += report
            if (current != null) deliver(report)
        }
    }

    /** The connection dropped, or tmux may show another session: reports wait for [resume]. */
    fun hold() {
        runId = null
    }

    /** tmux shows the session [runId] names: its reports go out, and other sessions' and expired ones are dropped. */
    fun resume(runId: String) {
        this.runId = runId
        waiting.removeAll { it.runId != runId || expired(it) }
        waiting.toList().forEach(::deliver)
    }

    /** Sends [report] once tmux says that its pane still runs its process, and otherwise drops it. */
    private fun deliver(report: Report) {
        val paneId = report.pane.paneId
        link.send(TmuxControlCommands.panePid(paneId)) { reply ->
            // tmux may show another session by now, so [resume] asks again or drops the report.
            if (runId == null) return@send
            // A report asked about twice gets two replies.
            if (!waiting.remove(report) || reply.failed || expired(report)) return@send
            val pid = reply.lines.singleOrNull()?.toIntOrNull() ?: return@send
            if (pid == report.pane.pid) link.sendAll(TmuxControlCommands.sendKeys(paneId, report.data))
        }
    }

    private fun expired(report: Report): Boolean = now() - report.madeAtMs > REPORT_LIFETIME_MS
}
