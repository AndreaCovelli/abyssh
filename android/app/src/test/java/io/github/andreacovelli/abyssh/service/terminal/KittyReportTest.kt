package io.github.andreacovelli.abyssh.service.terminal

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KittyReportTest {
    private val tap =
        KittyReport("tab", runId = "run", paneId = 3, kittyId = "build-1", activated = true, closed = true)

    @Test
    fun `a tap reports the activation, then the close`() {
        assertEquals("\u001b]99;i=build-1;\u001b\\\u001b]99;i=build-1:p=close;\u001b\\", tap.encode().decodeToString())
    }

    @Test
    fun `a notification without an id reports as 0`() {
        val report = tap.copy(kittyId = "", activated = false)
        assertEquals("\u001b]99;i=0:p=close;\u001b\\", report.encode().decodeToString())
    }

    @Test
    fun `a report survives its intent`() {
        for (report in listOf(tap, tap.copy(paneId = null, kittyId = "", closed = false), tap.copy(paneId = 0))) {
            assertEquals(report, KittyReport.from(report.putInto(Intent())))
        }
    }

    @Test
    fun `a tap survives its intent, with or without a report`() {
        for (tapped in listOf(NotificationTap("tab", tap), NotificationTap("tab", null))) {
            assertEquals(tapped, NotificationTap.from(tapped.putInto(Intent())))
        }
        assertNull(NotificationTap.from(Intent()))
    }

    @Test
    fun `an id that kitty does not allow is refused`() {
        for (id in listOf("a;b", "a\u001b\\", "a\n", "a b", "x".repeat(513))) {
            assertNull(KittyReport.from(tap.copy(kittyId = id).putInto(Intent())))
        }
    }

    @Test
    fun `an intent without a report has none`() {
        assertNull(KittyReport.from(Intent()))
        assertNull(KittyReport.from(Intent().putExtra(EXTRA_TAB_ID, "tab")))
        assertNull(KittyReport.from(tap.putInto(Intent()).apply { removeExtra("runId") }))
    }
}
