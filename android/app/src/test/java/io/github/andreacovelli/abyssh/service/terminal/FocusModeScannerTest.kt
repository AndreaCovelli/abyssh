package io.github.andreacovelli.abyssh.service.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class FocusModeScannerTest {
    private val scanner = FocusModeScanner()

    @Test
    fun outputWithoutASwitchIsNull() {
        assertEquals(null, scanner.feed("hello".toByteArray()))
        assertEquals(null, scanner.feed("\u001b[?2004h".toByteArray()))
        assertEquals(null, scanner.feed("\u001b[2J".toByteArray()))
    }

    @Test
    fun aSequenceTurnsReportingOnAndOff() {
        assertEquals(true, scanner.feed("\u001b[?1004h".toByteArray()))
        assertEquals(false, scanner.feed("\u001b[?1004l".toByteArray()))
    }

    @Test
    fun theLatestSwitchWins() {
        assertEquals(false, scanner.feed("\u001b[?1004h in \u001b[?1004l out".toByteArray()))
        assertEquals(true, scanner.feed("\u001b[?1004l out \u001b[?1004h in".toByteArray()))
    }

    @Test
    fun aSwitchAmongOtherParametersCounts() {
        assertEquals(false, scanner.feed("\u001b[?1004;2004l".toByteArray()))
        assertEquals(true, scanner.feed("\u001b[?2004;1004h".toByteArray()))
        assertEquals(null, scanner.feed("\u001b[?1234h".toByteArray()))
    }

    @Test
    fun aSequenceSplitAcrossChunksCompletesOnTheNextOne() {
        assertEquals(null, scanner.feed("tail \u001b[?100".toByteArray()))
        assertEquals(true, scanner.feed("4h".toByteArray()))
        assertEquals(null, scanner.feed("\u001b[?10".toByteArray()))
        assertEquals(false, scanner.feed("04l".toByteArray()))
    }

    @Test
    fun anEscAloneAtAChunksEndWaits() {
        assertEquals(null, scanner.feed("out \u001b".toByteArray()))
        assertEquals(true, scanner.feed("[?1004h".toByteArray()))
    }

    @Test
    fun junkAfterAnUnfinishedSequenceResumesScanning() {
        assertEquals(null, scanner.feed("\u001b[?1004".toByteArray()))
        assertEquals(false, scanner.feed("x \u001b[?1004l".toByteArray()))
    }

    @Test
    fun anEndlessParameterDropsThePendingSequence() {
        assertEquals(null, scanner.feed(("\u001b[?" + "9".repeat(40)).toByteArray()))
        assertEquals(true, scanner.feed("\u001b[?1004h".toByteArray()))
    }
}
