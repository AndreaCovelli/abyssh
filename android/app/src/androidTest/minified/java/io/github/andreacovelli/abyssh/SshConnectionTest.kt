package io.github.andreacovelli.abyssh

import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.andreacovelli.abyssh.service.ssh.NativeSshBridge
import io.github.andreacovelli.abyssh.service.ssh.RemoteTerm
import io.github.andreacovelli.abyssh.service.terminal.NativeWait
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val TIMEOUT_MS = 20_000L
private const val READ_BYTES = 8192

// The shell echoes the typed command back, so look for what only running it prints.
private const val COMMAND = "echo abyssh-$((6*7))\n"
private const val MARKER = "abyssh-42"

/**
 * Logs in with an Ed25519 key to the SSH server named by the instrumentation arguments and
 * runs a command in a shell. CI's device job starts the server on the runner; without the
 * arguments, the test is skipped. It runs in the minified build too, where it catches R8
 * breaking what the connection reaches over JNI.
 *
 * - `sshHost`, `sshPort`, `sshUser`: where to log in.
 * - `sshKey`: the private key file, base64-encoded.
 * - `sshHostKey`: the server's Ed25519 key, the base64 field of its `.pub` file.
 *
 * On a phone, start an sshd on the computer as the CI job does, forward the port with
 * `adb reverse tcp:2222 tcp:2222`, and pass `sshHost=127.0.0.1`.
 *
 * It calls [NativeSshBridge] rather than the app's SSH service: R8 inlines and removes
 * service methods that have one caller, but keeps every native method. Neither the key
 * nor the session output goes into a failure message.
 */
@RunWith(AndroidJUnit4::class)
class SshConnectionTest {
    @Test
    fun aKeyLoginRunsACommandInAShell() {
        val args = InstrumentationRegistry.getArguments()
        val host = args.getString("sshHost")
        assumeTrue("No sshHost argument, so no SSH server to connect to", host != null)
        val port = args.required("sshPort").toInt()
        val user = args.required("sshUser")
        val privateKey = String(Base64.decode(args.required("sshKey"), Base64.DEFAULT))
        val hostKey = Base64.decode(args.required("sshHostKey"), Base64.DEFAULT)

        val bridge = NativeSshBridge()
        val handle = bridge.nativeCreateSession()
        assertNotEquals(0L, handle)
        try {
            assertTrue(bridge.failure(handle), bridge.nativeConnect(handle, host!!, port, user, "ED25519"))
            assertEquals("ED25519", bridge.nativeGetHostKeyAlgorithm(handle))
            assertArrayEquals("The server sent another host key", hostKey, bridge.nativeGetHostKey(handle))
            assertTrue(bridge.failure(handle), bridge.nativeAuthenticatePublicKeyMemory(handle, null, privateKey, null))
            assertTrue(bridge.failure(handle), bridge.nativeOpenShell(handle, 80, 24, 0, 0, RemoteTerm.SSH))

            val command = COMMAND.toByteArray()
            assertEquals(bridge.failure(handle), command.size, bridge.nativeWrite(handle, command, 0, command.size))
            assertTrue("The command's output didn't arrive within $TIMEOUT_MS ms", bridge.awaitOutput(handle))
        } finally {
            bridge.nativeClose(handle)
            bridge.nativeDestroySession(handle)
        }
    }
}

private fun Bundle.required(name: String): String =
    requireNotNull(getString(name)) { "The $name instrumentation argument is missing" }

private fun NativeSshBridge.failure(handle: Long): String = nativeGetLastError(handle) ?: "No native error"

/** Reads the shell until [MARKER] arrives; keeps the output to itself. */
private fun NativeSshBridge.awaitOutput(handle: Long): Boolean {
    // ISO-8859-1 maps each byte to one char, so a chunk boundary can't split the marker.
    val output = StringBuilder()
    val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
    while (MARKER !in output) {
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0) return false
        check(nativeWaitReadable(handle, -1, remaining.toInt()) != NativeWait.CANNOT_WAIT) { failure(handle) }
        val chunk = checkNotNull(nativeRead(handle, READ_BYTES)) { failure(handle) }
        output.append(String(chunk, Charsets.ISO_8859_1))
    }
    return true
}
