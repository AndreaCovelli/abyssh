package io.github.andreacovelli.abyssh.service.terminal

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Tracks the latest posted generation per tab and kitty id: two tabs are
 *  two independent terminals that may legally use the same kitty id, so a
 *  tap in one tab must never invalidate a pending report of another. */
internal object KittyReportTracker {
    private val generations = mutableMapOf<String, MutableMap<String, Int>>()

    fun next(tabId: String?, kittyId: String): Int = synchronized(generations) {
        val perTab = generations.getOrPut(tabId.orEmpty()) { mutableMapOf() }
        val next = (perTab[kittyId] ?: 0) + 1
        perTab[kittyId] = next
        next
    }

    fun isCurrent(tabId: String?, kittyId: String, generation: Int): Boolean = synchronized(generations) {
        generations[tabId.orEmpty()]?.get(kittyId) == generation
    }

    /** Drops everything a closed tab still had pending. */
    fun dropTab(tabId: String?) {
        synchronized(generations) { generations.remove(tabId.orEmpty()) }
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
        if (!KittyReportTracker.isCurrent(tabId, kittyId, generation)) return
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
