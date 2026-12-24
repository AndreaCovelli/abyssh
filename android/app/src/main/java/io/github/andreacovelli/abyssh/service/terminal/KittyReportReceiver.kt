package io.github.andreacovelli.abyssh.service.terminal

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Tracks the latest posted generation per kitty id so the delete intent of a
 *  replaced notification, firing late, does not report a stale close. */
internal object KittyReportTracker {
    private val generations = mutableMapOf<String, Int>()

    fun next(kittyId: String): Int = synchronized(generations) {
        val next = (generations[kittyId] ?: 0) + 1
        generations[kittyId] = next
        next
    }

    fun isCurrent(kittyId: String, generation: Int): Boolean = synchronized(generations) {
        generations[kittyId] == generation
    }
}

/** Delivers kitty notification reports to the tab that posted the notification:
 *  an activation report (the user tapped it) or a close report (it was
 *  dismissed). The tab id travels in the intent extras; an empty kitty id is
 *  reported as i=0 per the kitty spec. */
class KittyReportReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val tabId = intent.getStringExtra(EXTRA_TAB_ID) ?: return
        val kittyId = intent.getStringExtra(EXTRA_KITTY_ID) ?: return
        val generation = intent.getIntExtra(EXTRA_GENERATION, Int.MIN_VALUE)
        if (!KittyReportTracker.isCurrent(kittyId, generation)) return
        val app = context.applicationContext as? Application ?: return
        TerminalSessionRepository.getInstance(app).sendKittyReport(
            tabId,
            kittyId.ifEmpty { "0" },
            intent.getBooleanExtra(EXTRA_ACTIVATION, false),
        )
    }

    companion object {
        const val ACTION_REPORT = "io.github.andreacovelli.abyssh.action.KITTY_REPORT"
        const val EXTRA_TAB_ID = "tabId"
        const val EXTRA_KITTY_ID = "kittyId"
        const val EXTRA_GENERATION = "generation"
        const val EXTRA_ACTIVATION = "activation"
    }
}
