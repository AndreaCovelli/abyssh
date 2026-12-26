package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlCommands
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val PID = 4021

class TmuxPaneReportsTest {
    private val sink = FakeTmuxSink()
    private var nowMs = 0L
    private val reports = TmuxPaneReports(sink, onThread = { it() }) { nowMs }

    /** What reached a pane, in order. */
    private val keys: List<String> get() = sink.sent.filter { it.startsWith("send-keys") }

    private fun report(id: Int, run: String = "run", pid: Int? = PID) =
        reports.send(run, TmuxPaneProcess(1, pid), byteArrayOf(id.toByte()))

    private fun key(id: Int) = "send-keys -t %1 -H 0$id"

    /** Answers the oldest question about the pane's process; tmux has an empty line for a pane that is gone. */
    private fun answer(pid: Int?) = sink.answer(
        TmuxControlCommands.panePid(1),
        listOf(TmuxControlEvent.Reply(listOf(pid?.toString().orEmpty()), failed = false)),
    )

    @Test
    fun `a report made while connected goes out once tmux confirms the process`() {
        reports.resume("run")
        report(1)
        assertTrue(keys.isEmpty())

        answer(PID)

        assertEquals(listOf(key(1)), keys)
    }

    @Test
    fun `reports made before tmux identifies the session wait and keep their order`() {
        report(1)
        report(2)
        assertTrue(sink.sent.isEmpty())

        reports.resume("run")
        answer(PID)
        answer(PID)

        assertEquals(listOf(key(1), key(2)), keys)
    }

    @Test
    fun `another session or a restarted server gets no report`() {
        report(1)
        reports.resume("other")
        report(2)
        reports.hold()
        reports.resume("run")

        assertTrue(sink.sent.isEmpty())
    }

    @Test
    fun `a closed or respawned pane, or one whose process tmux never told, gets no report`() {
        reports.resume("run")
        report(1)
        answer(null)
        report(2)
        answer(PID + 1)
        report(3, pid = null)
        answer(PID)

        assertTrue(keys.isEmpty())
    }

    @Test
    fun `a report expires after a minute`() {
        report(1)
        nowMs = 1
        report(2)
        nowMs = 60_001

        reports.resume("run")
        answer(PID)

        assertEquals(listOf(key(2)), keys)
    }

    @Test
    fun `a report whose question a dropped connection swallowed goes out after the next`() {
        reports.resume("run")
        report(1)
        reports.hold()
        reports.resume("run")
        answer(PID)
        answer(PID)

        assertEquals(listOf(key(1)), keys)

        reports.hold()
        reports.resume("run")
        assertEquals(1, keys.size)
        assertEquals(2, sink.sent.count { it == TmuxControlCommands.panePid(1) })
    }

    @Test
    fun `a report expires while tmux or a busy thread keeps it waiting`() {
        reports.resume("run")
        report(1)
        nowMs = 60_001
        answer(PID)

        val queued = mutableListOf<() -> Unit>()
        val busy = TmuxPaneReports(sink, onThread = { queued += it }) { nowMs }
        busy.send("run", TmuxPaneProcess(1, PID), byteArrayOf(2))
        nowMs += 60_001
        queued.single()()
        busy.resume("run")

        assertTrue(keys.isEmpty())
        assertEquals(1, sink.sent.size)
    }

    @Test
    fun `an answer after tmux left the session sends nothing until it is back`() {
        reports.resume("run")
        report(1)
        reports.hold()
        answer(PID)
        assertTrue(keys.isEmpty())

        reports.resume("run")
        answer(PID)
        assertEquals(listOf(key(1)), keys)

        report(2)
        reports.hold()
        reports.resume("other")
        answer(PID)
        assertEquals(listOf(key(1)), keys)
    }

    @Test
    fun `only the newest reports wait`() {
        repeat(65) { reports.send("run", TmuxPaneProcess(1, PID), byteArrayOf(it.toByte())) }

        reports.resume("run")
        repeat(64) { answer(PID) }

        assertEquals(64, keys.size)
        assertEquals(key(1), keys.first())
    }
}
