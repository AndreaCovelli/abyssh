package io.github.andreacovelli.abyssh.service.ssh

import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.SshKey

/** The saved host a connection goes through, and how to log in to it. */
data class SshJumpHost(
    val name: String,
    val host: String,
    val port: Int,
    val username: String,
    val authMethod: AuthMethod,
    val password: String = "",
    val publicKeyOpenSsh: String = "",
    val privateKeyPem: String = "",
    val keyPassphrase: String = "",
    /** Whether [keyPassphrase] was typed when the tab opened, rather than saved with the host. */
    val keyPassphraseTyped: Boolean = false,
) {
    /** Whether the key's passphrase isn't saved, so connecting has to ask for it. */
    val needsPassphrase: Boolean get() = authMethod == AuthMethod.KeyWithPassphrase && keyPassphrase.isBlank()

    /** Leaves out the password, private key and passphrase, so logging a jump host can't leak them. */
    override fun toString(): String =
        "SshJumpHost(name=$name, host=$host, port=$port, username=$username, authMethod=$authMethod)"

    companion object {
        fun fromHostProfile(profile: HostProfile, key: SshKey?): SshJumpHost = SshJumpHost(
            name = profile.name,
            host = profile.host,
            port = profile.port,
            username = profile.username,
            authMethod = profile.authMethod,
            password = if (profile.authMethod == AuthMethod.Password) profile.password else "",
            publicKeyOpenSsh = key?.publicKeyOpenSsh.orEmpty(),
            privateKeyPem = key?.privateKeyPem.orEmpty(),
            keyPassphrase = profile.keyPassphrase,
        )
    }
}
