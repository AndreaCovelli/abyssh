package io.github.andreacovelli.abyssh.service.ssh

import io.github.andreacovelli.abyssh.model.SshKey

class Ed25519KeyGenerator(private val bridge: NativeSshBridge = NativeSshBridge()) {
    /** Throws [IllegalStateException] when the native library is missing or generation fails. */
    fun generate(name: String, passphrase: String = ""): SshKey {
        val normalizedName = name.trim().ifBlank { "android-ed25519" }
        val comment = "$normalizedName@abyssh"
        val effectivePassphrase = passphrase.ifBlank { null }

        check(bridge.isLoaded()) { "Native SSH library is not loaded" }
        val result = bridge.nativeGenerateEd25519Key(comment, effectivePassphrase)
            ?: error("Native Ed25519 key generation failed")

        return SshKey(
            name = normalizedName,
            algorithm = "Ed25519",
            privateKeyPem = result[0],
            publicKeyOpenSsh = result[1].trimEnd(),
            createdAtEpochMs = System.currentTimeMillis(),
        )
    }
}
