package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.MultiplexerType
import io.github.andreacovelli.abyssh.service.ssh.SshJumpHost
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
        keyPassphrase = "old",
        multiplexer = MultiplexerType.Tmux,
    )
    private val running = saved.copy(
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
    fun `tab keeps its multiplexer session`() {
        val next = running.withHostUpdate(saved.copy(port = 2222))
        assertEquals("abyssh-2", next.multiplexerSessionName)
        assertFalse(next.multiplexerCreateIfMissing)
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
    fun `clearing the saved passphrase clears it for the tab, even with the same key`() {
        val next = running.withHostUpdate(saved.copy(keyPassphrase = ""))
        assertEquals("", next.keyPassphrase)
    }

    @Test
    fun `a new saved passphrase replaces the old one`() {
        val next = running.withHostUpdate(saved.copy(keyPassphrase = "new"))
        assertEquals("new", next.keyPassphrase)
    }

    private val unsaved = saved.copy(keyPassphrase = "")
    private val typed = running.copy(keyPassphrase = "typed", keyPassphraseTyped = true)

    @Test
    fun `renaming the host keeps a passphrase typed for the tab, with no reconnect`() {
        val next = typed.withHostUpdate(unsaved.copy(displayName = "renamed"))
        assertEquals("typed", next.keyPassphrase)
        assertTrue(next.keyPassphraseTyped)
        assertFalse(typed.connectsDifferentlyThan(next))
    }

    @Test
    fun `a typed passphrase stays only with its key`() {
        val next = typed.withHostUpdate(unsaved.copy(privateKeyPem = "OTHER KEY"))
        assertEquals("", next.keyPassphrase)
        assertFalse(next.keyPassphraseTyped)
    }

    @Test
    fun `a passphrase saved later replaces a typed one`() {
        val next = typed.withHostUpdate(unsaved.copy(keyPassphrase = "saved"))
        assertEquals("saved", next.keyPassphrase)
        assertFalse(next.keyPassphraseTyped)
    }

    @Test
    fun `saving the typed passphrase asks for no reconnect`() {
        val next = typed.withHostUpdate(unsaved.copy(keyPassphrase = "typed"))
        assertFalse(next.keyPassphraseTyped)
        assertFalse(typed.connectsDifferentlyThan(next))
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

    private val jump = SshJumpHost(
        name = "bastion",
        host = "bastion.example.org",
        port = 22,
        username = "me",
        authMethod = AuthMethod.KeyWithPassphrase,
        privateKeyPem = "JUMP KEY",
    )

    @Test
    fun `another jump host asks for a reconnect, but a renamed one doesn't`() {
        val current = saved.copy(jumpHost = jump)
        assertTrue(saved.connectsDifferentlyThan(current))
        assertTrue(current.connectsDifferentlyThan(saved))
        assertTrue(current.connectsDifferentlyThan(saved.copy(jumpHost = jump.copy(port = 2222))))
        assertFalse(current.connectsDifferentlyThan(saved.copy(jumpHost = jump.copy(name = "gateway"))))
    }

    @Test
    fun `a jump host's typed passphrase stays while its key does`() {
        val current = saved.copy(jumpHost = jump.copy(keyPassphrase = "typed", keyPassphraseTyped = true))
        assertEquals("typed", current.withHostUpdate(saved.copy(jumpHost = jump)).jumpHost?.keyPassphrase)
        val otherKey = saved.copy(jumpHost = jump.copy(privateKeyPem = "NEW"))
        assertEquals("", current.withHostUpdate(otherKey).jumpHost?.keyPassphrase)
        assertNull(current.withHostUpdate(saved).jumpHost)
    }

    @Test
    fun `the phone dials the jump host`() {
        assertEquals("10.0.0.2", saved.dialedHost)
        assertEquals("bastion.example.org", saved.copy(jumpHost = jump).dialedHost)
    }

    @Test
    fun `a spec with a jump host prints none of its secrets`() {
        val secrets = jump.copy(password = "hunter2", keyPassphrase = "correct horse")
        val text = "$secrets ${saved.copy(jumpHost = secrets)}"
        listOf("hunter2", "correct horse", "JUMP KEY").forEach { assertFalse(it in text) }
    }
}
