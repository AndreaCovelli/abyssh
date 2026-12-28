package io.github.andreacovelli.abyssh.service.multiplexer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TmuxMultiplexerTest {
    @Test
    fun launchCreatesOrSwitchesOutsideTmuxAndSwitchesClientInsideTmux() {
        val command = TmuxMultiplexer.launchCommand(
            sessionName = "abyssh-1",
            createIfMissing = true,
            trustedRemoteName = false,
        )

        assertEquals(
            "if [ -n \"\$TMUX\" ]; then tmux switch-client -t '=abyssh-1'; else exec tmux new-session -A -s 'abyssh-1'; fi",
            command,
        )
    }

    @Test
    fun launchRejectsUngeneratedUntrustedNames() {
        assertThrows(IllegalArgumentException::class.java) {
            TmuxMultiplexer.launchCommand(
                sessionName = "work'space",
                createIfMissing = true,
                trustedRemoteName = false,
            )
        }
    }

    @Test
    fun launchQuotesTrustedRemoteNames() {
        val command = TmuxMultiplexer.launchCommand(
            sessionName = "work'space; rm -rf /",
            createIfMissing = true,
            trustedRemoteName = true,
        )

        assertEquals(
            "if [ -n \"\$TMUX\" ]; then tmux switch-client -t '=work'\\''space; rm -rf /'; else exec tmux new-session -A -s 'work'\\''space; rm -rf /'; fi",
            command,
        )
    }

    @Test
    fun listSessionsCommandChecksExecutableBeforeTreatingNoServerAsEmptySuccess() {
        val command = TmuxMultiplexer.listSessionsCommand()

        assertEquals(
            "if ! command -v tmux >/dev/null 2>&1; then printf 'tmux executable not found\\n' >&2; (exit 127); " +
                "else tmux -u list-sessions -F '#{session_attached} #{session_name}' 2>/dev/null; " +
                "rc=\$?; if [ \"\$rc\" -eq 1 ]; then true; else [ \"\$rc\" -eq 0 ]; fi; fi",
            command,
        )
    }

    @Test
    fun existingSessionsAreFoundByTheirExactQuotedName() {
        val name = "it's; rm -rf /"
        val find = TmuxMultiplexer.findSession(shellQuote(name))

        assertTrue(find, "if [ \"\${line#* }\" = 'it'\\''s; rm -rf /' ]" in find)
        assertTrue(TmuxMultiplexer.killSessionCommand(name).startsWith("$find; "))
        val launch = TmuxMultiplexer.launchCommand(name, createIfMissing = false, trustedRemoteName = true)
        assertTrue(launch.startsWith("$find; "))
    }

    @Test
    fun parsesSessionListWithAttachedClientCountsAndNamesContainingSpaces() {
        val sessions = TmuxMultiplexer.parseSessions("0 work\n1 main\n2 work space\n")

        assertEquals(
            listOf(
                RemoteMultiplexerSession(name = "work", clients = 0),
                RemoteMultiplexerSession(name = "main", clients = 1),
                RemoteMultiplexerSession(name = "work space", clients = 2),
            ),
            sessions,
        )
    }

    @Test
    fun skipsMalformedSessionListLines() {
        val sessions = TmuxMultiplexer.parseSessions("missing-separator\n1 \n")

        assertEquals(
            emptyList<RemoteMultiplexerSession>(),
            sessions,
        )
    }
}
