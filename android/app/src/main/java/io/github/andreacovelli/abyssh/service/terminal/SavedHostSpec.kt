package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.data.repository.HostRepository
import io.github.andreacovelli.abyssh.data.repository.SshKeyRepository
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.service.ssh.SshJumpHost

/** The spec for a tab on saved [host], with its key and its jump host. */
suspend fun loadTabSpec(host: HostProfile, hosts: HostRepository, keys: SshKeyRepository): TabSpec {
    val key = host.keyId?.let { keys.getById(it) }
    return TabSpec.fromHostProfile(
        host = host,
        publicKeyOpenSsh = key?.publicKeyOpenSsh.orEmpty(),
        privateKeyPem = key?.privateKeyPem.orEmpty(),
        jumpHost = host.jumpHostId?.let { loadJumpHost(it, hosts, keys) },
    )
}

/** Saved host [id] as a jump host. Fails when it is gone, since connecting directly instead isn't what was asked. */
suspend fun loadJumpHost(id: Long, hosts: HostRepository, keys: SshKeyRepository): SshJumpHost {
    val host = checkNotNull(hosts.getById(id)) { "The jump host is no longer saved" }
    return SshJumpHost.fromHostProfile(host, host.keyId?.let { keys.getById(it) })
}
