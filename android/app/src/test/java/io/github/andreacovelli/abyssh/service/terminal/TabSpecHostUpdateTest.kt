package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.MultiplexerType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TabSpecHostUpdateTest {
    private val saved = TabSpec(
        hostId = 1,
        displayName = "box",
        host = "10.0.0.2",
        username = "me",
        authMethod = AuthMethod.KeyWithPassphrase,
        privateKeyPem = "KEY",
        multiplexer = MultiplexerType.Tmux,
    )
    private val running = saved.copy(
        keyPassphrase = "typed",
        multiplexerSessionName = "abyssh-2",
        multiplexerCreateIfMissing = false,
    )

    @Test
    fun `new host address replaces the old one`() {
        val next = running.withHostUpdate(saved.copy(host = "10.0.0.3"))
        assertEquals("10.0.0.3", next.host)
        assertTrue(running.connectsDifferentlyThan(next))
    }

    @Test
    fun `tab keeps its multiplexer session and passphrase`() {
        val next = running.withHostUpdate(saved.copy(port = 2222))
        assertEquals("abyssh-2", next.multiplexerSessionName)
        assertFalse(next.multiplexerCreateIfMissing)
        assertEquals("typed", next.keyPassphrase)
    }

    @Test
    fun `renaming the host alone needs no reconnect`() {
        val next = running.withHostUpdate(saved.copy(displayName = "renamed"))
        assertEquals("renamed", next.displayName)
        assertFalse(running.connectsDifferentlyThan(next))
    }

    @Test
    fun `choosing the session on connect needs no reconnect`() {
        val next = running.withHostUpdate(saved.copy(chooseSessionOnConnect = true))
        assertTrue(next.chooseSessionOnConnect)
        assertFalse(running.connectsDifferentlyThan(next))
    }

    @Test
    fun `different multiplexer drops the old session name`() {
        val next = running.withHostUpdate(saved.copy(multiplexer = null))
        assertNull(next.multiplexerSessionName)
        assertTrue(next.multiplexerCreateIfMissing)
        assertTrue(running.connectsDifferentlyThan(next))
    }

    @Test
    fun `different key drops the typed passphrase`() {
        val next = running.withHostUpdate(saved.copy(privateKeyPem = "OTHER"))
        assertEquals("", next.keyPassphrase)
    }

    @Test
    fun `automatic retry takes the new address but keeps the multiplexer session`() {
        val retry = running.forRetry(running.withHostUpdate(saved.copy(port = 2222, multiplexer = null)))
        assertEquals(2222, retry.port)
        assertEquals(MultiplexerType.Tmux, retry.multiplexer)
        assertEquals("abyssh-2", retry.multiplexerSessionName)
        assertFalse(retry.multiplexerCreateIfMissing)
    }

    @Test
    fun `spec from a profile carries its saved passphrase`() {
        val profile = HostProfile(
            id = 1,
            name = "box",
            host = "10.0.0.2",
            username = "me",
            keyId = 7,
            keyPassphrase = "saved",
            authMethod = AuthMethod.KeyWithPassphrase,
        )
        assertEquals("saved", TabSpec.fromHostProfile(profile, privateKeyPem = "KEY").keyPassphrase)
    }
}
