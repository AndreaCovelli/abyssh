package io.github.andreacovelli.abyssh.data.repository

import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.service.ssh.SshConfig
import io.github.andreacovelli.abyssh.service.ssh.SshConfigHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SshConfigImportTest {
    private fun config(vararg hosts: SshConfigHost) =
        SshConfig(hosts.toList(), listOf("Host *"), listOf("ForwardAgent"))

    private val existing = HostProfile(id = 1, name = "web", host = "example.org", port = 22, username = "me")

    @Test
    fun `a host with an identity file waits for a key to be chosen`() {
        val plan = planSshConfigImport(config(SshConfigHost("db", "db.example.org", 22, "me", true)), emptyList())
        val host = plan.hosts.single()
        assertEquals(AuthMethod.Key, host.authMethod)
        assertNull(host.keyId)
        assertEquals(1, plan.needsSetup)
    }

    @Test
    fun `a host with neither a key nor a user needs only the user`() {
        val plan = planSshConfigImport(config(SshConfigHost("db", "db.example.org", 22, null, false)), emptyList())
        assertEquals(AuthMethod.Password, plan.hosts.single().authMethod)
        assertEquals("", plan.hosts.single().username)
        assertEquals(1, plan.needsSetup)
    }

    @Test
    fun `hosts saved already, or twice in the file, are counted and not added`() {
        val plan = planSshConfigImport(
            config(
                SshConfigHost("saved", "example.org", 22, "me", false),
                SshConfigHost("a", "new.example.org", 22, "me", false),
                SshConfigHost("b", "new.example.org", 22, "me", false),
            ),
            listOf(existing),
        )
        assertEquals(listOf("a"), plan.hosts.map { it.name })
        assertEquals(2, plan.alreadySaved)
    }

    @Test
    fun `a name in use gets a number`() {
        val plan =
            planSshConfigImport(config(SshConfigHost("web", "other.example.org", 22, "me", false)), listOf(existing))
        assertEquals("web-2", plan.hosts.single().name)
    }

    @Test
    fun `the plan keeps what the file left out`() {
        val plan = planSshConfigImport(config(), emptyList())
        assertEquals(listOf("Host *"), plan.skipped)
        assertEquals(listOf("ForwardAgent"), plan.ignoredOptions)
    }

    private fun host(alias: String, address: String, jump: String? = null, user: String = "me", port: Int = 22) =
        SshConfigHost(alias, address, port, user, false, jump)

    @Test
    fun `ProxyJump links a host of the file, which is added first`() {
        val plan = planSshConfigImport(
            config(
                host("db", "10.0.0.5", jump = "bastion"),
                host("bastion", "bastion.example.org"),
                host("web", "10.0.0.6", jump = "ssh://me@bastion:22"),
            ),
            emptyList(),
        )
        assertEquals(listOf("bastion", "db", "web"), plan.hosts.map { it.name })
        assertEquals(mapOf(1 to 0, 2 to 0), plan.newJumpHosts)
        assertTrue(plan.unresolvedJumps.isEmpty())
    }

    @Test
    fun `ProxyJump links a saved host by name, address, or its entry in the file`() {
        val plan = planSshConfigImport(
            config(
                host("a", "10.0.0.1", jump = "web"),
                host("b", "10.0.0.2", jump = "me@example.org"),
                host("bastion", "example.org"),
                host("c", "10.0.0.3", jump = "bastion"),
            ),
            listOf(existing),
        )
        assertEquals(listOf("a" to 1L, "b" to 1L, "c" to 1L), plan.hosts.map { it.name to it.jumpHostId })
        assertEquals(1, plan.alreadySaved)
        assertTrue(plan.newJumpHosts.isEmpty())
    }

    @Test
    fun `a ProxyJump that names no usable host is reported and left out`() {
        val behindWeb = HostProfile(id = 2, name = "inner", host = "10.0.0.9", username = "me", jumpHostId = 1)
        val plan = planSshConfigImport(
            config(
                host("unknown", "10.0.0.1", jump = "nowhere"),
                host("chain", "10.0.0.2", jump = "web,inner"),
                host("nested", "10.0.0.3", jump = "inner"),
                host("loop-a", "10.0.0.4", jump = "loop-b"),
                host("loop-b", "10.0.0.5", jump = "loop-a"),
                host("user", "10.0.0.6", jump = "root@web"),
                host("port", "10.0.0.7", jump = "web:2222"),
            ),
            listOf(existing, behindWeb),
        )
        assertEquals(7, plan.hosts.size)
        assertTrue(plan.hosts.all { it.jumpHostId == null })
        assertTrue(plan.newJumpHosts.isEmpty())
        assertEquals(
            listOf(
                "unknown: nowhere",
                "chain: web,inner",
                "nested: inner",
                "loop-a: loop-b",
                "loop-b: loop-a",
                "user: root@web",
                "port: web:2222",
            ),
            plan.unresolvedJumps,
        )
    }

    @Test
    fun `a ProxyJump above every host leaves the jump host itself direct`() {
        val plan = planSshConfigImport(
            config(host("bastion", "example.net", jump = "bastion"), host("db", "10.0.0.5", jump = "bastion")),
            emptyList(),
        )
        assertEquals(mapOf(1 to 0), plan.newJumpHosts)
        assertTrue(plan.unresolvedJumps.isEmpty())
    }

    @Test
    fun `one address behind two jump hosts is two hosts`() {
        val plan = planSshConfigImport(
            config(
                host("site-a", "a.example.org"),
                host("site-b", "b.example.org"),
                host("router-a", "192.168.1.1", jump = "site-a"),
                host("router-b", "192.168.1.1", jump = "site-b"),
                host("again", "192.168.1.1", jump = "site-b"),
            ),
            emptyList(),
        )
        assertEquals(listOf("site-a", "site-b", "router-a", "router-b"), plan.hosts.map { it.name })
        assertEquals(1, plan.alreadySaved)
    }
}
