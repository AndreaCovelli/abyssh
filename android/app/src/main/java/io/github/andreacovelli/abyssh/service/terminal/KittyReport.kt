package io.github.andreacovelli.abyssh.service.terminal

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/** The tab a notification was posted in, which every notification of a terminal program carries. */
internal const val EXTRA_TAB_ID = "tabId"

private const val EXTRA_RUN_ID = "runId"
private const val EXTRA_PANE_ID = "paneId"
private const val EXTRA_PANE_PID = "panePid"
private const val EXTRA_KITTY_ID = "kittyId"
private const val EXTRA_ACTIVATED = "activated"
private const val EXTRA_CLOSED = "closed"

// What the kitty protocol allows in an id, at the length Ghostty's reader cuts it to.
private val KITTY_ID = Regex("[a-zA-Z0-9_+.-]{0,512}")

/**
 * What a kitty notification tells the [program] that posted it in tab [tabId]: that the
 * user [activated] it, that it [closed], or both.
 */
internal data class KittyReport(
    val tabId: String,
    val program: TerminalProgram,
    val kittyId: String,
    val activated: Boolean,
    val closed: Boolean,
) {
    val isEmpty: Boolean get() = !activated && !closed

    /** What the program hears when the tap on its notification opened nothing. */
    val withoutTap: KittyReport get() = copy(activated = false)

    /** The bytes for the program. A notification without an id reports as `0`. */
    fun encode(): ByteArray {
        val id = kittyId.ifEmpty { "0" }
        return buildString {
            if (activated) append("\u001b]99;i=$id;\u001b\\")
            if (closed) append("\u001b]99;i=$id:p=close;\u001b\\")
        }.toByteArray(Charsets.US_ASCII)
    }

    fun putInto(intent: Intent): Intent = intent
        .putExtra(EXTRA_TAB_ID, tabId)
        .putExtra(EXTRA_RUN_ID, program.runId)
        .putExtra(EXTRA_KITTY_ID, kittyId)
        .putExtra(EXTRA_ACTIVATED, activated)
        .putExtra(EXTRA_CLOSED, closed)
        .apply {
            program.pane?.let { putExtra(EXTRA_PANE_ID, it.paneId) }
            program.pane?.pid?.let { putExtra(EXTRA_PANE_PID, it) }
        }

    companion object {
        /**
         * The report [intent] carries, or null. Any app can start the exported activity that
         * reads this, so an id that could smuggle in other bytes is refused.
         */
        fun from(intent: Intent): KittyReport? {
            val tabId = intent.getStringExtra(EXTRA_TAB_ID) ?: return null
            val runId = intent.getStringExtra(EXTRA_RUN_ID) ?: return null
            val kittyId = intent.getStringExtra(EXTRA_KITTY_ID)?.takeIf(KITTY_ID::matches) ?: return null
            return KittyReport(
                tabId = tabId,
                program = TerminalProgram(
                    runId,
                    intent.intExtra(EXTRA_PANE_ID)?.let { TmuxPaneProcess(it, intent.intExtra(EXTRA_PANE_PID)) },
                ),
                kittyId = kittyId,
                activated = intent.getBooleanExtra(EXTRA_ACTIVATED, false),
                closed = intent.getBooleanExtra(EXTRA_CLOSED, false),
            )
        }
    }
}

private fun Intent.intExtra(name: String): Int? = if (hasExtra(name)) getIntExtra(name, 0) else null

/** A tap on a notification posted in tab [tabId], and the [report] its program gets, if it is a kitty one. */
internal data class NotificationTap(val tabId: String, val report: KittyReport?) {
    fun putInto(intent: Intent): Intent {
        report?.putInto(intent)
        return intent.putExtra(EXTRA_TAB_ID, tabId)
    }

    companion object {
        /** The tap [intent] carries, or null. */
        fun from(intent: Intent): NotificationTap? =
            intent.getStringExtra(EXTRA_TAB_ID)?.let { NotificationTap(it, KittyReport.from(intent)) }
    }
}

/**
 * Puts [next] in place of a tap that still waits for its tab, which then stays closed. That
 * tap's card is gone too, which its program may wait to hear through [report].
 */
internal fun MutableStateFlow<NotificationTap?>.replaceWith(next: NotificationTap?, report: (KittyReport) -> Unit) {
    getAndUpdate { next }?.report?.let { report(it.withoutTap) }
}

/**
 * The tab to open for [tap]: the one that shows its program's tmux pane now, which may have
 * moved to another window, or else the one the notification was posted in, if still open.
 */
internal fun List<TabSession>.tabFor(tap: NotificationTap): TabSession? {
    val program = tap.report?.program
    return firstOrNull { program != null && it.engine.tmuxView?.shows(program) == true }
        ?: firstOrNull { it.id == tap.tabId }
}

/**
 * Sends [report] to the program that posted the notification. In a tmux pane that is up to
 * the control session of any tab, since the pane may have moved. Otherwise the report is
 * dropped if the tab closed or connected again since.
 */
internal fun TerminalSessionRepository.sendKittyReport(report: KittyReport) {
    if (report.isEmpty) return
    val (runId, pane) = report.program
    if (pane == null) {
        tabs.value.firstOrNull { it.id == report.tabId }?.engine?.sendToRun(runId, report.encode())
    } else {
        tabs.value.mapNotNull { it.engine.tmuxControl }
            .filter { it.runId == runId }
            .minByOrNull { it.status.value.status != SessionStatus.Connected }
            ?.reports?.send(runId, pane, report.encode())
    }
}

/** Reports a kitty notification that went away, or a tap on one that doesn't open the app. */
class KittyReportReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val report = KittyReport.from(intent) ?: return
        val app = context.applicationContext as? Application ?: return
        TerminalSessionRepository.getInstance(app).sendKittyReport(report)
    }
}
