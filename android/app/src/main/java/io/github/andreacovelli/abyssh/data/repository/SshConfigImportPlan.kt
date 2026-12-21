package io.github.andreacovelli.abyssh.data.repository

import io.github.andreacovelli.abyssh.data.uniqueName
import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.QuickConnectTarget
import io.github.andreacovelli.abyssh.model.canBeJumpHost
import io.github.andreacovelli.abyssh.model.needsSetup
import io.github.andreacovelli.abyssh.service.ssh.SshConfig
import io.github.andreacovelli.abyssh.service.ssh.SshConfigHost

/** What importing an `ssh_config` file would do. */
data class SshConfigImportPlan(
    /** The hosts to add. A jump host comes before the hosts that connect through it. */
    val hosts: List<HostProfile>,
    /** Hosts in the file with the same address, user and jump host as a saved host. */
    val alreadySaved: Int,
    val skipped: List<String>,
    val ignoredOptions: List<String>,
    /**
     * The jump hosts that this import adds too: the index in [hosts] of a host, to that of
     * its jump host. A host whose jump host was saved before has its id set already.
     */
    val newJumpHosts: Map<Int, Int> = emptyMap(),
    /** Added hosts whose `ProxyJump` names no usable host, as `alias: value`; they connect directly. */
    val unresolvedJumps: List<String> = emptyList(),
) {
    val needsSetup: Int get() = hosts.count { it.needsSetup }
}

/**
 * Plans new hosts for [config] alongside the [existing] ones. A host with an `IdentityFile`
 * uses key authentication with no key yet, for the user to pick from the keys in the app.
 * `ProxyJump` sets the jump host when it names one host, in the file or saved, that
 * connects directly itself.
 */
fun planSshConfigImport(config: SshConfig, existing: List<HostProfile>): SshConfigImportPlan =
    SshConfigImportPlanner(config, existing).plan()

private class SshConfigImportPlanner(private val config: SshConfig, private val existing: List<HostProfile>) {
    /** Where a host is: saved before, or at an index in the plan. */
    private sealed interface Place {
        data class Saved(val id: Long) : Place
        data class New(val index: Int) : Place
    }

    private class Known(val name: String, val place: Place, val jump: Place?)

    private val usedNames = existing.mapTo(mutableSetOf()) { it.name }
    private val known = existing
        .groupBy({ Triple(it.host, it.port, it.username) }) {
            Known(it.name, Place.Saved(it.id), savedPlace(it.jumpHostId))
        }
        .mapValuesTo(mutableMapOf()) { (_, hosts) -> hosts.toMutableList() }

    // Where each host of the file that connects directly ended up, by alias.
    private val directPlaces = mutableMapOf<String, Place?>()

    private val hosts = mutableListOf<HostProfile>()
    private val newJumpHosts = mutableMapOf<Int, Int>()
    private val unresolvedJumps = mutableListOf<String>()
    private var alreadySaved = 0

    fun plan(): SshConfigImportPlan {
        val (direct, jumping) = config.hosts.partition { it.connectsDirectly }
        direct.forEach { directPlaces[it.alias] = add(it, jump = null) }
        jumping.forEach { host ->
            val jump = findJumpHost(host.proxyJump.orEmpty())
            val added = hosts.size
            val _ = add(host, jump)
            if (jump == null && hosts.size > added) unresolvedJumps += "${host.alias}: ${host.proxyJump}"
        }
        return SshConfigImportPlan(
            hosts,
            alreadySaved,
            config.skipped,
            config.ignoredOptions,
            newJumpHosts,
            unresolvedJumps,
        )
    }

    // A ProxyJump above the first Host line applies to the jump host too, which can't go through itself.
    private val SshConfigHost.connectsDirectly: Boolean get() = proxyJump == null || proxyJump == alias

    private fun savedPlace(id: Long?): Place? = id?.let(Place::Saved)

    /** Plans [host], unless it is there already. Returns null when several saved hosts match. */
    private fun add(host: SshConfigHost, jump: Place?): Place? {
        val username = host.user.orEmpty()
        val sameAddress = known.getOrPut(Triple(host.hostName, host.port, username)) { mutableListOf() }
        // A direct connection and one through a jump host can reach different machines.
        val sameRoute = sameAddress.filter { it.jump == jump }
        if (sameRoute.isNotEmpty()) {
            alreadySaved += 1
            return (sameRoute.singleOrNull() ?: sameRoute.singleOrNull { it.name == host.alias })?.place
        }
        val index = hosts.size
        hosts += HostProfile(
            name = uniqueName(host.alias, usedNames),
            host = host.hostName,
            port = host.port,
            username = username,
            authMethod = if (host.hasIdentityFile) AuthMethod.Key else AuthMethod.Password,
            jumpHostId = (jump as? Place.Saved)?.id,
        )
        if (jump is Place.New) newJumpHosts[index] = jump.index
        val place = Place.New(index)
        sameAddress += Known(host.alias, place, jump)
        return place
    }

    /** The host that a `ProxyJump` [value] names, or null when there is none or it can't be a jump host. */
    private fun findJumpHost(value: String): Place? {
        // A chain of several, which a connection here can't go through.
        if (',' in value) return null
        val address = value.removePrefix("ssh://")
        val target = QuickConnectTarget.parse(address) ?: return null
        val port = target.port.takeIf { address.endsWith(":$it") }
        fun matches(user: String, hostPort: Int) =
            (target.username.isEmpty() || target.username == user) && (port == null || port == hostPort)

        config.hosts.firstOrNull { it.alias == target.host }?.let { inFile ->
            if (!matches(inFile.user.orEmpty(), inFile.port)) return null
            return directPlaces[inFile.alias]
        }
        val usable = existing.filter { it.canBeJumpHost && matches(it.username, it.port) }
        val matching = usable.filter { it.name == target.host }.ifEmpty {
            usable.filter { it.host == target.host && it.port == target.port }
        }
        return savedPlace(matching.singleOrNull()?.id)
    }
}
