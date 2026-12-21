package io.github.andreacovelli.abyssh.service.ssh

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.UiTextException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JumpHostCancelTest {
    @Test
    fun cancelWhileWaitingForTheJumpHostsBanner() {
        val address = "127.0.0.1"
        ServerSocket(0, 1, InetAddress.getByName(address)).use { server ->
            server.soTimeout = 5_000
            val jump = SshJumpHost("gateway", address, server.localPort, "me", AuthMethod.Password)
            val ssh = NativeSshService(hostKeyPolicy = HostKeyPolicy { _, _, _, _ -> false })
            val attempt = CompletableFuture.supplyAsync {
                ssh.use {
                    runCatching { it.connect("target", 22, "me", password = "", jumpHost = jump) }.exceptionOrNull()
                }
            }
            server.accept().use { socket ->
                // Wait for the client's banner, then keep the socket open without answering.
                socket.soTimeout = 5_000
                assertTrue(socket.getInputStream().read() >= 0)
                ssh.cancelConnect()
                val failure = attempt.get(3, TimeUnit.SECONDS)
                assertTrue(failure is UiTextException)
                assertEquals("Connection cancelled", failure?.message)
            }
        }
    }
}
