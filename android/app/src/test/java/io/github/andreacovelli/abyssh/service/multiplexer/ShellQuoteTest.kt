package io.github.andreacovelli.abyssh.service.multiplexer

import org.junit.Assert.assertEquals
import org.junit.Test

class ShellQuoteTest {
    @Test
    fun wrapsPlainTextInSingleQuotes() {
        assertEquals("'abyssh-1'", shellQuote("abyssh-1"))
    }

    @Test
    fun closesEscapesAndReopensEachQuote() {
        assertEquals("'it'\\''s'", shellQuote("it's"))
    }

    @Test
    fun keepsBackslashesOutsideTheQuotesWhereFishWouldReadThemAsEscapes() {
        assertEquals("'a'\\\\'b'\\\\''", shellQuote("a\\b\\"))
    }

    @Test
    fun posixShellQuotesTheScriptAndItsArguments() {
        assertEquals("exec sh -c 'ls \"\$1\"' sh 'it'\\''s'", posixShell("ls \"\$1\"", "it's"))
        assertEquals("exec sh -c 'ls' sh", posixShell("ls"))
    }

    @Test
    fun leavesShellCharactersQuoted() {
        assertEquals("'\$(rm -rf ~); `x`'", shellQuote("\$(rm -rf ~); `x`"))
    }
}
