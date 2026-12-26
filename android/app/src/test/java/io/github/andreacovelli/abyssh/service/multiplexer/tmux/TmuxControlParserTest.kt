package io.github.andreacovelli.abyssh.service.multiplexer.tmux

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TmuxControlParserTest {
    private fun parse(vararg chunks: String): List<TmuxControlEvent> {
        val parser = TmuxControlParser()
        val events = mutableListOf<TmuxControlEvent>()
        chunks.forEach { parser.feed(it.toByteArray(Charsets.ISO_8859_1)) { event -> events += event } }
        return events
    }

    // Recorded from tmux 3.7c attaching with -CC, then running refresh-client and list-windows.
    private val attach =
        "\u001bP1000p%begin 1793448186 280 0\r\n" +
            "%end 1793448186 280 0\r\n" +
            "%window-add @0\r\n" +
            "%sessions-changed\r\n" +
            "%session-changed \$0 abyssh-1\r\n" +
            "%window-renamed @0 tmux\r\n" +
            "%output %0 \\033[?2004h\\033[01;32mandrea\\033[00m:~\$ \r\n" +
            "%begin 1793448186 290 1\r\n" +
            "%end 1793448186 290 1\r\n" +
            "%layout-change @0 f25d,40x6,0,0,0 f25d,40x6,0,0,0 *\r\n" +
            "%begin 1793448188 294 1\r\n" +
            "@0 1 %0 40 6\r\n" +
            "%end 1793448188 294 1\r\n"

    @Test
    fun skipsTheUnsolicitedAttachBlockAndReadsNotificationsAndReplies() {
        val events = parse(attach)

        assertEquals(TmuxControlEvent.WindowsChanged, events[0])
        assertEquals(TmuxControlEvent.SessionsChanged, events[1])
        assertEquals(TmuxControlEvent.SessionChanged(0, "abyssh-1"), events[2])
        assertEquals(TmuxControlEvent.WindowRenamed(0, "tmux"), events[3])
        val output = events[4] as TmuxControlEvent.Output
        assertEquals(0, output.paneId)
        assertEquals("\u001b[?2004h\u001b[01;32mandrea\u001b[00m:~\$ ", String(output.data, Charsets.UTF_8))
        assertEquals(TmuxControlEvent.Reply(emptyList(), failed = false), events[5])
        assertEquals(TmuxControlEvent.LayoutChanged(0, "f25d,40x6,0,0,0", "f25d,40x6,0,0,0"), events[6])
        assertEquals(TmuxControlEvent.Reply(listOf("@0 1 %0 40 6"), failed = false), events[7])
        assertEquals(8, events.size)
    }

    @Test
    fun aLayoutChangeTellsWhatAZoomedWindowShowsAndHas() {
        val full = "8205,80x24,0,0{40x24,0,0,0,39x24,41,0,1}"

        assertEquals(
            listOf(
                TmuxControlEvent.LayoutChanged(0, visible = "b25d,80x24,0,0,0", full = full),
                TmuxControlEvent.LayoutChanged(0, visible = full, full = full),
            ),
            parse("%layout-change @0 $full b25d,80x24,0,0,0 *Z\r\n%layout-change @0 $full\r\n"),
        )
    }

    @Test
    fun readsTheSameStreamSplitAtEveryByte() {
        val whole = parse(attach)
        val split = parse(*attach.map { it.toString() }.toTypedArray())

        assertEquals(
            whole.filterNot {
                it is TmuxControlEvent.Output
            },
            split.filterNot { it is TmuxControlEvent.Output },
        )
        assertArrayEquals(
            (whole[4] as TmuxControlEvent.Output).data,
            (split[4] as TmuxControlEvent.Output).data,
        )
    }

    @Test
    fun treatsPercentLinesInsideABlockAsOutput() {
        val events = parse(
            "%begin 1 7 1\r\n%0 60 %1 attached\r\n%end 1 6 1\r\n%end 1 7 1\r\n",
        )

        assertEquals(listOf(TmuxControlEvent.Reply(listOf("%0 60 %1 attached", "%end 1 6 1"), failed = false)), events)
    }

    @Test
    fun reportsFailedCommands() {
        val events = parse("%begin 1 9 1\r\ncan't find window: @7\r\n%error 1 9 1\r\n")

        assertEquals(listOf(TmuxControlEvent.Reply(listOf("can't find window: @7"), failed = true)), events)
    }

    @Test
    fun readsExtendedOutputAfterTheColon() {
        val events = parse("%extended-output %3 120 : echo hi\\015\\012\r\n")

        val output = events.single() as TmuxControlEvent.Output
        assertEquals(3, output.paneId)
        assertEquals("echo hi\r\n", String(output.data, Charsets.UTF_8))
    }

    @Test
    fun keepsRawUtf8BytesAndDecodesEscapedBackslashes() {
        val raw = byteArrayOf(0xe2.toByte(), 0x94.toByte())
        val parser = TmuxControlParser()
        val events = mutableListOf<TmuxControlEvent>()
        parser.feed("%output %1 a\\134b".toByteArray() + raw + "\n".toByteArray()) { events += it }

        assertArrayEquals("a\\b".toByteArray() + raw, (events.single() as TmuxControlEvent.Output).data)
    }

    @Test
    fun readsPauseWindowChangesAndExit() {
        val events = parse(
            "%pause %4\r\n%window-close @2\r\n%unlinked-window-close @1\r\n%window-pane-changed @0 %5\r\n" +
                "%session-changed \$3 work space\r\n%exit\r\n\u001b\\",
        )

        assertEquals(
            listOf(
                TmuxControlEvent.Pause(4),
                TmuxControlEvent.WindowsChanged,
                TmuxControlEvent.WindowsChanged,
                TmuxControlEvent.WindowsChanged,
                TmuxControlEvent.SessionChanged(3, "work space"),
                TmuxControlEvent.Exit(null),
            ),
            events,
        )
    }

    @Test
    fun readsChangesToTheServersSessions() {
        val events = parse(
            "%sessions-changed\n" +
                "%session-renamed \$1 work\n" +
                "%client-session-changed /dev/pts/3 \$1 work\n" +
                "%client-detached /dev/pts/3\n",
        )

        assertEquals(
            listOf(
                TmuxControlEvent.SessionsChanged,
                TmuxControlEvent.SessionRenamed(1, "work"),
                TmuxControlEvent.SessionsChanged,
                TmuxControlEvent.SessionsChanged,
            ),
            events,
        )
    }

    @Test
    fun readsARenameToANameWithSpaces() {
        assertEquals(listOf(TmuxControlEvent.SessionRenamed(4, "my work")), parse("%session-renamed \$4 my work\n"))
    }

    @Test
    fun passesShellOutputBeforeControlModeStartsOnAsText() {
        val events = parse("Last login: today\r\nwelcome %user\r\n\u001bP1000p%exit server exited\r\n")

        assertEquals(
            listOf(
                TmuxControlEvent.Text("Last login: today"),
                TmuxControlEvent.Text("welcome %user"),
                TmuxControlEvent.Exit("server exited"),
            ),
            events,
        )
    }

    @Test
    fun readsAWindowRenameToANameWithSpaces() {
        assertEquals(listOf(TmuxControlEvent.WindowRenamed(3, "build logs")), parse("%window-renamed @3 build logs\n"))
    }

    @Test
    fun theStartCommandsFailureComesAsText() {
        val events = parse("\u001bP1000p%begin 1 2 0\r\ncan't find session: work\r\n%error 1 2 0\r\n")

        assertEquals(listOf(TmuxControlEvent.Text("can't find session: work")), events)
    }

    @Test
    fun theStartCommandsOutputIsSkippedWhenItSucceeds() {
        assertTrue(parse("%begin 1 2 0\nsome output\n%end 1 2 0\n").isEmpty())
    }

    @Test
    fun dropsLinesOverTheLimit() {
        val parser = TmuxControlParser()
        val events = mutableListOf<TmuxControlEvent>()
        val long = ByteArray(TMUX_MAX_LINE_BYTES + 10) { 'a'.code.toByte() }
        parser.feed("%output %1 ".toByteArray() + long) { events += it }
        parser.feed("\n%pause %1\n".toByteArray()) { events += it }

        assertEquals(listOf<TmuxControlEvent>(TmuxControlEvent.Pause(1)), events)
    }

    @Test
    fun leavesInvalidEscapesAlone() {
        assertArrayEquals("\\9x\\0".toByteArray(), unescapeOutput("\\9x\\0".toByteArray()))
        assertTrue(unescapeOutput("\\033".toByteArray()).contentEquals(byteArrayOf(0x1b)))
    }

    @Test
    fun aBlockEndsOnlyAtAGuardThatMatchesItsBegin() {
        val events = parse(
            "%begin 1793448188 300 1\r\n" +
                "%end 1793448188 300 0\r\n" +
                "%end 1793448100 300 1\r\n" +
                "%error 1793448188 301 1\r\n" +
                "captured\r\n" +
                "%end 1793448188 300 1\r\n",
        )

        assertEquals(
            listOf(
                TmuxControlEvent.Reply(
                    listOf("%end 1793448188 300 0", "%end 1793448100 300 1", "%error 1793448188 301 1", "captured"),
                    failed = false,
                ),
            ),
            events,
        )
    }

    @Test
    fun readsSubscriptionChanges() {
        // The first is recorded from tmux 3.8a; a pane's subscription also names where it is.
        val events = parse(
            "%subscription-changed focus-events $0 - - - : 1\r\n" +
                "%subscription-changed title $0 @1 0 %2 : a : b\r\n" +
                "%subscription-changed broken $0 - - -\r\n",
        )

        assertEquals(
            listOf(
                TmuxControlEvent.SubscriptionChanged("focus-events", "1"),
                TmuxControlEvent.SubscriptionChanged("title", "a : b"),
            ),
            events,
        )
    }

    @Test
    fun readsWhichSessionsWindowChanged() {
        val events = parse("%session-window-changed $1 @2\r\n%session-window-changed $1\r\n")

        assertEquals(listOf(TmuxControlEvent.SessionWindowChanged(sessionId = 1, windowId = 2)), events)
    }
}
