package io.github.andreacovelli.abyssh.service.ssh

import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.model.UiTextException
import io.github.andreacovelli.abyssh.model.toUiText

/** Logs in to [jumpHost] and returns its native session, which the caller owns. */
// Whatever stops the login, the session must not leak, and the error must say which of the
// two hosts it is about.
@Suppress("TooGenericExceptionCaught")
internal fun NativeSshBridge.loginToJumpHost(
    jumpHost: SshJumpHost,
    hostKeyPolicy: HostKeyPolicy,
    cancellation: ConnectionCancel,
    cancelFd: Int,
): Long {
    val handle = nativeCreateSession()
    check(handle != 0L) { "Failed to create native SSH session" }
    try {
        nativeSetCancelFd(handle, cancelFd)
        logIn(handle, jumpHost, hostKeyPolicy, cancellation)
        return handle
    } catch (e: HostKeyRejectedException) {
        destroy(handle)
        throw e
    } catch (e: Exception) {
        destroy(handle)
        if (cancellation.requested) throw e
        val reason = e.toUiText(UiText.Resource(R.string.terminal_connection_failed))
        throw UiTextException(
            UiText.Resource(R.string.error_jump_host, jumpHost.name, reason),
            "Jump host: ${e.message}",
            e,
        )
    }
}

private fun NativeSshBridge.logIn(
    handle: Long,
    jumpHost: SshJumpHost,
    hostKeyPolicy: HostKeyPolicy,
    cancellation: ConnectionCancel,
) = with(jumpHost) {
    if (username.isBlank()) {
        throw UiTextException(UiText.Resource(R.string.error_username_required), "Username required")
    }
    val hostKeyTypes = hostKeyPolicy.trustedAlgorithms(host, port).joinToString(",")
    if (!nativeConnect(handle, host, port, username, hostKeyTypes)) {
        connectFailure(handle, cancellation, "Native SSH connect failed")
    }
    verifyHostKey(handle, hostKeyPolicy, host, port)
    authenticate(handle, SshCredentials(authMethod, password, publicKeyOpenSsh, privateKeyPem, keyPassphrase))
}

internal fun NativeSshBridge.destroy(handle: Long) {
    nativeClose(handle)
    nativeDestroySession(handle)
}

/** Throws the native connect error, or "Connection cancelled" when [cancellation] asked for it. */
internal fun NativeSshBridge.connectFailure(handle: Long, cancellation: ConnectionCancel, fallback: String): Nothing {
    if (cancellation.requested) {
        throw UiTextException(UiText.Resource(R.string.error_connection_cancelled), "Connection cancelled")
    }
    error(nativeGetLastError(handle) ?: fallback)
}
