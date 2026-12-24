package io.github.andreacovelli.abyssh

import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.andreacovelli.abyssh.service.ssh.NativeSshBridge
import io.github.andreacovelli.abyssh.service.ssh.RemoteTerm
import io.github.andreacovelli.abyssh.service.terminal.NativeWait
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val TIMEOUT_MS = 20_000
private const val SERVER_WAIT_MS = 60_000
private const val PROBE_TIMEOUT_MS = 2_000
private const val PROBE_INTERVAL_MS = 500L
private const val READ_BYTES = 8192
private const val PASSPHRASE = "correct horse"

// The shell echoes the typed command back, so look for what only running it prints.
private const val COMMAND = "echo abyssh-$((6*7))\n"
private const val MARKER = "abyssh-42"

/**
 * Logs in to the SSH server named by the instrumentation arguments and runs a command in
 * a shell. CI's device job starts the server on the runner; without the arguments, the
 * tests are skipped. They run in the minified build too, where they catch R8 breaking what
 * the connection reaches over JNI.
 *
 * - `sshHost`, `sshPort`, `sshUser`: where to log in.
 * - `sshKey`: a private key the server accepts, its file base64-encoded.
 * - `sshHostKey`: the server's Ed25519 key, the base64 field of its `.pub` file.
 * - `sshAuthorizedKeys`: the server's authorized keys file, where a test adds a key.
 *
 * To run them locally, start an sshd on the computer as the CI job does, forward the port
 * with `adb reverse tcp:2222 tcp:2222`, and pass `sshHost=127.0.0.1`. CI forwards it too,
 * because the emulator's Wi-Fi can drop in the middle of a test.
 *
 * They call [NativeSshBridge] rather than the app's SSH service: R8 inlines and removes
 * service methods that have one caller, but keeps every native method. Neither keys nor
 * session output go into a failure message.
 */
@RunWith(AndroidJUnit4::class)
class SshConnectionTest {
    private val bridge = NativeSshBridge()
    private lateinit var args: Bundle

    @Before
    fun readArguments() {
        args = InstrumentationRegistry.getArguments()
        assumeTrue("No sshHost argument, so no SSH server to connect to", args.getString("sshHost") != null)
        serverError?.let { throw AssertionError("The SSH server didn't answer within $SERVER_WAIT_MS ms", it) }
    }

    @Test
    fun aKeyLoginRunsACommandInAShell() = session { handle ->
        connect(handle)
        logIn(handle, String(Base64.decode(args.required("sshKey"), Base64.DEFAULT)))
        runCommandInShell(handle)
    }

    // The app encrypts the keys it makes, and libssh2 decrypts them at login.
    @Test
    fun aKeyEncryptedOnThePhoneLogsIn() {
        val (privateKey, publicKey) = checkNotNull(bridge.nativeGenerateEd25519Key("test@abyssh", PASSPHRASE))
        session { handle ->
            connect(handle)
            logIn(handle, String(Base64.decode(args.required("sshKey"), Base64.DEFAULT)))
            // Side commands run beside a shell, as in the app.
            assertSucceeded(handle, bridge.nativeOpenShell(handle, 80, 24, 0, 0, RemoteTerm.SSH))
            val authorizedKeys = args.required("sshAuthorizedKeys")
            val added = bridge.nativeRunSideCommand(handle, "echo '$publicKey' >> '$authorizedKeys'", TIMEOUT_MS)
            checkNotNull(added) { failure(handle) }
        }
        session { handle ->
            connect(handle)
            assertFalse(
                "A wrong passphrase logged in",
                bridge.nativeAuthenticatePublicKeyMemory(handle, publicKey, privateKey, "wrong"),
            )
            logIn(handle, privateKey, publicKey, PASSPHRASE)
            runCommandInShell(handle)
        }
    }

    // The server is its own jump host: it opens the second connection to itself.
    @Test
    fun aShellRunsOverAJumpHost() = session { handle ->
        connectThroughJumpHost(handle, args.required("sshPort").toInt())
        logIn(handle, String(Base64.decode(args.required("sshKey"), Base64.DEFAULT)))
        runCommandInShell(handle)
        // More than the relay reads at once.
        val data = bridge.nativeRunSideCommand(handle, "head -c 60000 /dev/zero | tr '\\0' x", TIMEOUT_MS)
        assertEquals(failure(handle), 60_000, data?.size)
    }

    @Test
    fun aJumpHostThatCannotReachTheTargetSaysSo() = session { handle ->
        assertFalse("Connected to a closed port", connectViaJump(handle, logInToJumpHost(), port = 1))
        assertTrue(failure(handle), "Jump host could not connect" in failure(handle))
    }

    private fun connectThroughJumpHost(handle: Long, port: Int) {
        assertSucceeded(handle, connectViaJump(handle, logInToJumpHost(), port))
        val hostKey = Base64.decode(args.required("sshHostKey"), Base64.DEFAULT)
        assertArrayEquals("The server sent another host key", hostKey, bridge.nativeGetHostKey(handle))
    }

    private fun logInToJumpHost(): Long {
        val jump = bridge.nativeCreateSession()
        assertNotEquals(0L, jump)
        connect(jump)
        logIn(jump, String(Base64.decode(args.required("sshKey"), Base64.DEFAULT)))
        return jump
    }

    /** From here on the session owns the jump host's, whether or not this works. */
    private fun connectViaJump(handle: Long, jump: Long, port: Int): Boolean =
        bridge.nativeConnectViaJump(handle, jump, "127.0.0.1", port, args.required("sshUser"), "ED25519")

    private fun session(block: (handle: Long) -> Unit) {
        val handle = bridge.nativeCreateSession()
        assertNotEquals(0L, handle)
        try {
            block(handle)
        } finally {
            bridge.nativeClose(handle)
            bridge.nativeDestroySession(handle)
        }
    }

    private fun connect(handle: Long) {
        val host = args.required("sshHost")
        val port = args.required("sshPort").toInt()
        assertSucceeded(handle, bridge.nativeConnect(handle, host, port, args.required("sshUser"), "ED25519"))
        assertEquals("ED25519", bridge.nativeGetHostKeyAlgorithm(handle))
        val hostKey = Base64.decode(args.required("sshHostKey"), Base64.DEFAULT)
        assertArrayEquals("The server sent another host key", hostKey, bridge.nativeGetHostKey(handle))
    }

    private fun logIn(handle: Long, privateKey: String, publicKey: String? = null, passphrase: String? = null) {
        assertSucceeded(handle, bridge.nativeAuthenticatePublicKeyMemory(handle, publicKey, privateKey, passphrase))
    }

    private fun runCommandInShell(handle: Long) {
        assertSucceeded(handle, bridge.nativeOpenShell(handle, 80, 24, 0, 0, RemoteTerm.SSH))
        val command = COMMAND.toByteArray()
        val written = bridge.nativeWrite(handle, command, 0, command.size)
        assertEquals(failure(handle), command.size, written)
        assertTrue("The command's output didn't arrive within $TIMEOUT_MS ms", awaitOutput(handle))
    }

    /** Reads the shell until [MARKER] arrives; keeps the output to itself. */
    private fun awaitOutput(handle: Long): Boolean {
        // ISO-8859-1 maps each byte to one char, so a chunk boundary can't split the marker.
        val output = StringBuilder()
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (MARKER !in output) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return false
            check(bridge.nativeWaitReadable(handle, -1, remaining.toInt()) != NativeWait.CANNOT_WAIT) {
                failure(handle)
            }
            val chunk = checkNotNull(bridge.nativeRead(handle, READ_BYTES)) { failure(handle) }
            output.append(String(chunk, Charsets.ISO_8859_1))
        }
        return true
    }

    /** Takes the result as an argument, so the call has ended before [failure] reads its error. */
    private fun assertSucceeded(handle: Long, succeeded: Boolean) {
        if (!succeeded) fail(failure(handle))
    }

    private fun failure(handle: Long): String = bridge.nativeGetLastError(handle) ?: "No native error"
}

// Checked once: if the server never answers, only the first test waits for it.
private val serverError: IOException? by lazy { awaitServer(InstrumentationRegistry.getArguments()) }

/**
 * Waits for the server's greeting, since adb accepts connections even with no server behind
 * it. Returns the last error if none arrived in time.
 */
private fun awaitServer(args: Bundle): IOException? {
    val address = InetSocketAddress(args.required("sshHost"), args.required("sshPort").toInt())
    val deadline = SystemClock.elapsedRealtime() + SERVER_WAIT_MS
    while (true) {
        try {
            Socket().use {
                it.soTimeout = PROBE_TIMEOUT_MS
                it.connect(address, PROBE_TIMEOUT_MS)
                if (it.getInputStream().read() == -1) throw EOFException("Closed without a greeting")
            }
            return null
        } catch (e: IOException) {
            if (SystemClock.elapsedRealtime() >= deadline) return e
            SystemClock.sleep(PROBE_INTERVAL_MS)
        }
    }
}

private fun Bundle.required(name: String): String =
    requireNotNull(getString(name)) { "The $name instrumentation argument is missing" }
