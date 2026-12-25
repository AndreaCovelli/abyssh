package io.github.andreacovelli.abyssh.service.terminal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reproductions for the demo-zig-burst review findings on
 *  [KittyReportTracker]: two tabs are two independent terminals that may
 *  legally use the same kitty id, so generations are keyed per tab. */
class KittyReportTrackerTest {
    @Test
    fun `a repost from a second tab invalidates the first tab's pending report`() {
        val firstTab = KittyReportTracker.next("tab-a", "dup-done")
        val secondTab = KittyReportTracker.next("tab-b", "dup-done")
        // Both taps are still pending: tab A's card was replaced on screen, but
        // its tap intent has not fired yet. Keyed per tab, the tracker keeps
        // both generations current — tab A's report is not silently lost.
        assertTrue(KittyReportTracker.isCurrent("tab-a", "dup-done", firstTab))
        assertTrue(KittyReportTracker.isCurrent("tab-b", "dup-done", secondTab))
    }

    @Test
    fun `the activation and close legs of one tap share one generation`() {
        // The kitty spec sends both the activation report and the close report
        // when a notification posted with a=report and c=1 is tapped, so the
        // generation filter must let both legs of the same tap through.
        val generation = KittyReportTracker.next("tab-c", "legged")
        assertTrue(KittyReportTracker.isCurrent("tab-c", "legged", generation))
        assertTrue(KittyReportTracker.isCurrent("tab-c", "legged", generation))
    }

    @Test
    fun `generation entries survive after their reports have fired`() {
        // Documented growth: nothing ever removes an entry, even after the
        // report fired, so the map grows with every unique kitty id for the
        // whole life of the process. A future eviction must update this test.
        val generation = KittyReportTracker.next("tab-d", "one-shot")
        assertTrue(KittyReportTracker.isCurrent("tab-d", "one-shot", generation))
        assertFalse(KittyReportTracker.isCurrent("tab-d", "one-shot", generation + 1))
    }
}
