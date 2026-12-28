package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.model.MultiplexerType
import io.github.andreacovelli.abyssh.service.terminal.PlainTmuxImages.State
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TmuxImageSessionTest {
    private val spec = TabSpec(
        hostId = 12L,
        host = "example",
        username = "me",
        multiplexer = MultiplexerType.Tmux,
        multiplexerSessionName = "notes",
    )
    private val key = byteArrayOf(1, 2, 3)
    private val identity = "$4 200 321 100 /tmp/tmux-1000/default"

    @Test
    fun onlyTheSameServerSessionAndTerminalCanReuseTheImages() {
        val session = requireNotNull(TmuxImageSession.parse(spec, key, identity, 4))
        fun plain(tab: TabSpec = spec, hostKey: ByteArray = key, line: String = identity) =
            requireNotNull(TmuxImageSession.parse(tab, hostKey, line)).window(1)

        assertEquals(session.window(1), plain(spec.copy(multiplexerSessionName = "new")))
        assertNotEquals(session.window(1), plain(spec.copy(username = "someone")))
        assertNotEquals(session.window(1), plain(spec.copy(host = "alias")))
        assertNotEquals(session.window(1), plain(hostKey = byteArrayOf(2)))
        assertNotEquals(session.window(1), plain(line = identity.replace("200", "201")))
        assertNotEquals(session.window(1), plain(line = identity.replace(" 100 ", " 101 ")))
        assertNotEquals(session.window(1), plain(line = "$5" + identity.drop(2)))
        assertNotEquals(session.window(1), session.pane(4))
        assertNotEquals(session.pane(4), session.pane(5))
    }

    @Test
    fun missingOrAmbiguousIdentityIsNeverRestored() {
        assertNull(TmuxImageSession.parse(spec, null, identity))
        assertNull(TmuxImageSession.parse(spec, key, identity, 5))
        assertNull(TmuxImageSession.parse(spec, key, "$identity\n$identity"))
        assertNull(TmuxImageSession.parse(spec, key, "$4 200 321  /tmp/tmux-1000/default"))
        assertNull(TmuxImageSession.parse(spec.copy(multiplexer = null), key, identity))
    }

    private val marker = "\u001b]99997;abyssh=42\u0007"
    private val placeholder = "\uDBFB\uDEEE".toByteArray()

    @Test
    fun onlyTheTmuxBranchMarksTheLaunch() {
        val command = requireNotNull(spec.copy(multiplexerCreateIfMissing = false).multiplexerStartupCommand())
        val (missing, insideTmux, attach) = command.split("; elif ", "; else ").takeLast(3)
        assertTrue("99997;abyssh=0" in missing)
        assertFalse("99997" in insideTmux)
        assertTrue(attach.indexOf("99997;abyssh=%s") in 0..<attach.indexOf("exec tmux attach"))
    }

    private val states = mutableListOf<State>()
    private val session = requireNotNull(TmuxImageSession.parse(spec, key, identity))

    @Test
    fun onlyTheExplicitFallbackCanResetWithoutInvalidatingTmux() = runTest {
        val plain = PlainTmuxImages(spec, key, this, states::add) { error("no tmux client") }
        val shell = "\u001bc".toByteArray()
        assertArrayEquals(shell, plain.read(marker.replace("42", "0").toByteArray() + shell))
        assertEquals(State.Shell(null), states.single())
        assertFalse(plain.launched)
        val unmarked = PlainTmuxImages(spec, key, this, states::add) { error("no marker") }
        assertArrayEquals(shell, unmarked.read(shell))
        assertTrue((states.last() as State.Shell).uncertainty != null)
    }

    @Test
    fun coalescesRedrawsAndNeverWaitsForTheClientList() = runTest {
        var calls = 0
        val reply = CompletableDeferred<String>()
        val plain = PlainTmuxImages(spec, key, this, states::add) {
            calls++
            reply.await()
        }
        assertNull(plain.read(marker.take(10).toByteArray()))
        assertNull(plain.read(marker.drop(10).toByteArray()))
        advanceUntilIdle()
        assertTrue(states.isEmpty())
        val repaint = byteArrayOf(27, 91, 109, -1)
        assertArrayEquals(repaint, plain.read(repaint))
        assertTrue(plain.launched)
        repeat(100) { assertArrayEquals(placeholder, plain.read(placeholder)) }
        assertEquals(0, calls)
        advanceUntilIdle()
        assertEquals(1, calls)
        assertArrayEquals(repaint, plain.read(repaint))
        assertTrue(states.single() is State.Checking)
        reply.complete("421 @3 $identity\n42 @4 $identity\n")
        advanceUntilIdle()
        assertEquals(State.Verified(session.window(4), false), states.last())
        assertEquals(1, calls)
    }

    @Test
    fun aSlowCheckCannotUnhideANewerRedrawOrSurviveDisconnect() = runTest {
        var calls = 0
        val reply = CompletableDeferred<String>()
        val next = identity.replace("$4", "$5")
        val plain = PlainTmuxImages(spec, key, this, states::add) {
            if (++calls == 1) reply.await() else "42 @2 $next"
        }
        plain.read(marker.toByteArray() + placeholder)
        advanceUntilIdle()
        for (byte in placeholder) plain.read(byteArrayOf(byte))
        reply.complete("42 @1 $identity")
        advanceUntilIdle()
        val target = requireNotNull(TmuxImageSession.parse(spec, key, next)).window(2)
        assertEquals(State.Verified(target, true), states.filterIsInstance<State.Verified>().single())
        assertEquals(2, calls)
        plain.read(placeholder)
        plain.stop()
        advanceUntilIdle()
        assertEquals(2, calls)
    }

    @Test
    fun continuousScrollIsRateLimitedAndAnInFlightReplyDiesWithTheReadLoop() = runTest {
        val response = CompletableDeferred<String>()
        var calls = 0
        val plain = PlainTmuxImages(spec, key, this, states::add) {
            calls++
            response.await()
        }
        plain.read(marker.toByteArray() + placeholder)
        repeat(24) {
            advanceTimeBy(20)
            plain.read(placeholder)
        }
        assertEquals(0, calls)
        advanceTimeBy(500)
        assertEquals(1, calls)
        plain.stop()
        response.complete("42 @1 $identity")
        advanceUntilIdle()
        assertTrue(states.single() is State.Checking)
    }

    @Test
    fun retriesWithoutAnotherReadAndOnlyEscalatesRepeatedMisses() = runTest {
        var calls = 0
        val plain = PlainTmuxImages(spec, key, this, states::add) {
            when (++calls) {
                1 -> null
                3, 4 -> "420 @2 $identity"
                else -> "42 @1 $identity"
            }
        }
        plain.read(marker.toByteArray() + placeholder)
        advanceUntilIdle()
        assertEquals(2, calls)
        assertFalse(State.Uncertain in states)
        assertEquals(State.Verified(session.window(1), false), states.last())
        plain.read("\u001bc".toByteArray())
        advanceUntilIdle()
        assertEquals(State.Uncertain, states[states.lastIndex - 1])
        assertEquals(State.Verified(session.window(1), false), states.last())
    }

    @Test
    fun rechecksBothEndsOfSplitCommandsAndLimitsIdleRetries() = runTest {
        var calls = 0
        val plain = PlainTmuxImages(spec, key, this, states::add) {
            if (++calls > 2) null else "42 @$calls $identity"
        }
        plain.read((marker + "login").toByteArray())
        advanceUntilIdle()
        assertEquals(State.Verified(session.window(1), false), states.last())
        plain.read("ordinary text\u001b_".toByteArray())
        advanceUntilIdle()
        assertEquals(1, calls)
        plain.read("Ga=d,d=I,i=1\u001b".toByteArray())
        advanceUntilIdle()
        assertEquals(State.Verified(session.window(2), false), states.last())
        plain.read("\\".toByteArray())
        advanceUntilIdle()
        assertEquals(State.Uncertain, states.last())
        assertEquals(6, calls)
    }

    @Test
    fun onlyCompleteSessionInventoriesOrAnExplicitStoppedServerCanPurge() {
        val session = requireNotNull(TmuxImageSession.parse(spec, key, identity))
        val end = "ABYSSH_SESSIONS_END\n"
        assertNull(TmuxImageInventory.parse(spec, key, "$identity\n"))
        assertNull(TmuxImageInventory.parse(spec, key, "permission denied\n$end"))
        assertNull(TmuxImageInventory.parse(spec, key, end))
        assertEquals(session.socket to setOf(session.prefix), TmuxImageInventory.parse(spec, key, "$identity\n$end"))
        assertEquals(
            session.socket to emptySet<String>(),
            TmuxImageInventory.parse(spec, key, "no server running on /tmp/tmux-1000/default\n"),
        )
    }
}
