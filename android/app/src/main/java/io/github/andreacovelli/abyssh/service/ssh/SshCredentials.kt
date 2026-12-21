package io.github.andreacovelli.abyssh.service.ssh

import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.model.UiTextException

/** What logs a session in. Not a data class, so its toString can't print the secrets. */
internal class SshCredentials(
    val authMethod: AuthMethod,
    val password: String,
    val publicKeyOpenSsh: String,
    val privateKeyPem: String,
    val keyPassphrase: String,
)

/** Checks the key the server at [host]:[port] sent [handle] with [policy], and throws when it is refused. */
internal fun NativeSshBridge.verifyHostKey(handle: Long, policy: HostKeyPolicy, host: String, port: Int) {
    val algorithm = nativeGetHostKeyAlgorithm(handle) ?: error("Missing server host key algorithm")
    val keyBytes = nativeGetHostKey(handle) ?: error("Missing server host key")
    if (!policy.verify(host, port, algorithm, keyBytes)) throw HostKeyRejectedException()
}

/** Logs [handle] in with [credentials], or throws why the server refused. */
internal fun NativeSshBridge.authenticate(handle: Long, credentials: SshCredentials) {
    when (credentials.authMethod) {
        AuthMethod.None ->
            if (!nativeAuthenticateNone(handle)) {
                error(nativeGetLastError(handle) ?: "Server did not accept none authentication")
            }

        AuthMethod.Password ->
            if (!nativeAuthenticatePassword(handle, credentials.password)) {
                throw passwordAuthFailure(nativeGetLastError(handle))
            }

        AuthMethod.Key ->
            if (!authenticateWithKey(handle, credentials, passphrase = null)) {
                error(nativeGetLastError(handle) ?: "Native SSH public key auth failed")
            }

        AuthMethod.KeyWithPassphrase -> {
            check(credentials.keyPassphrase.isNotBlank()) { "Missing key passphrase for encrypted private key" }
            if (!authenticateWithKey(handle, credentials, credentials.keyPassphrase)) {
                throw encryptedKeyAuthFailure(nativeGetLastError(handle))
            }
        }
    }
}

private fun NativeSshBridge.authenticateWithKey(
    handle: Long,
    credentials: SshCredentials,
    passphrase: String?,
): Boolean {
    check(credentials.privateKeyPem.isNotBlank()) { "Missing in-app private key for key auth" }
    return nativeAuthenticatePublicKeyMemory(
        handle,
        credentials.publicKeyOpenSsh.ifBlank { null },
        credentials.privateKeyPem,
        passphrase,
    )
}

private fun passwordAuthFailure(nativeError: String?): Exception = when {
    nativeError.isNullOrBlank() -> IllegalStateException("Native SSH password auth failed")

    nativeError.contains("Keyboard-interactive auth failed", ignoreCase = true) -> UiTextException(
        UiText.Resource(R.string.error_ssh_password_auth_disabled, nativeError),
        nativeError,
    )

    else -> IllegalStateException(nativeError)
}

private fun encryptedKeyAuthFailure(nativeError: String?): Exception {
    val wrongPassphrase =
        nativeError?.contains("Callback returned error", ignoreCase = true) == true ||
            nativeError?.contains("Public key memory auth failed", ignoreCase = true) == true
    if (!wrongPassphrase) return IllegalStateException(nativeError ?: "Native SSH public key auth failed")
    return UiTextException(
        UiText.Resource(R.string.error_ssh_key_passphrase),
        "Encrypted key authentication failed: $nativeError",
    )
}
