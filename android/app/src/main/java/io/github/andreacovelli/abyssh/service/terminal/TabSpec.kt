package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.DEFAULT_KEEPALIVE_INTERVAL_SECONDS
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.MultiplexerType
import io.github.andreacovelli.abyssh.model.Transport
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.service.ssh.SshJumpHost

data class TabSpec(
    val hostId: Long? = null,
    val displayName: String = "",
    val host: String = "",
    val port: Int = 22,
    val username: String = "",
    val password: String = "",
    val authMethod: AuthMethod = AuthMethod.Password,
    val publicKeyOpenSsh: String = "",
    val privateKeyPem: String = "",
    val keyPassphrase: String = "",
    /** Whether [keyPassphrase] was typed when the tab opened, rather than saved with the host. */
    val keyPassphraseTyped: Boolean = false,
    val transport: Transport = Transport.SSH,
    val postConnectCommand: String? = null,
    val multiplexer: MultiplexerType? = null,
    val multiplexerSessionName: String? = null,
    val multiplexerCreateIfMissing: Boolean = true,
    val tmuxControlMode: Boolean = false,
    /** Whether opening the host lists its sessions to pick from, rather than picking one itself. */
    val chooseSessionOnConnect: Boolean = false,
    /** Seconds between SSH keepalives, 0 for none. */
    val keepaliveIntervalSeconds: Int = DEFAULT_KEEPALIVE_INTERVAL_SECONDS,
    /** The host the connection goes through, or null to connect directly. */
    val jumpHost: SshJumpHost? = null,
) {
    /** The host this device itself connects to: the jump host when there is one. */
    val dialedHost: String get() = jumpHost?.host ?: host

    /**
     * The same for every tab to one host: a saved host, the local shell, or an unsaved
     * target. Tabs that share it are numbered apart; see [sessionLabel].
     */
    val sessionKey: String
        get() =
            when (transport) {
                Transport.LocalShell -> "local-shell"
                else -> hostId?.let { "host:$it" } ?: "${transport.name}:$username@$host:$port"
            }

    /** The notification text for a tab: its name, then [number] when its host has several tabs. */
    fun notificationLabel(number: Int? = null): UiText {
        val suffix = number?.let { " · $it" }.orEmpty()
        if (transport == Transport.LocalShell) {
            val name = displayName.takeIf { it.isNotBlank() }?.let(UiText::Raw)
                ?: UiText.Resource(R.string.session_notification_local_shell)
            return if (number == null) name else UiText.Joined(listOf(name, UiText.Raw("$number")), " · ")
        }
        val target = "$username@$host:$port"
        return UiText.Raw(if (displayName.isNotBlank()) "$displayName$suffix  ·  $target" else "$target$suffix")
    }

    val tabLabel: String
        get() =
            when (transport) {
                Transport.LocalShell -> displayName.takeIf { it.isNotBlank() } ?: "local shell"
                else -> displayName.takeIf { it.isNotBlank() } ?: "$username@$host"
            }

    val usesRuntimeMultiplexer: Boolean
        get() =
            multiplexer?.runtimeSupported == true && transport != Transport.LocalShell

    /** Whether this tab attaches to a named multiplexer session, which outlives the connection. */
    val attachesNamedSession: Boolean
        get() = usesRuntimeMultiplexer && !multiplexerSessionName.isNullOrBlank()

    /** Whether this tab attaches to tmux in control mode, where each tmux window is a tab. */
    val usesTmuxControlMode: Boolean
        get() = tmuxControlMode && multiplexer == MultiplexerType.Tmux && usesRuntimeMultiplexer

    /** The tmux session the tab attaches to as an ordinary client, which draws the panes itself, or null. */
    val plainTmuxSessionName: String?
        get() = multiplexerSessionName?.takeIf {
            it.isNotBlank() && multiplexer == MultiplexerType.Tmux && usesRuntimeMultiplexer && !usesTmuxControlMode
        }

    /** Leaves out the password, private key and passphrase, so logging a spec can't leak them. */
    override fun toString(): String = "TabSpec(hostId=$hostId, displayName=$displayName, host=$host, port=$port, " +
        "username=$username, authMethod=$authMethod, transport=$transport, " +
        "multiplexer=$multiplexer, multiplexerSessionName=$multiplexerSessionName)"

    companion object {
        fun fromHostProfile(
            host: HostProfile,
            publicKeyOpenSsh: String = "",
            privateKeyPem: String = "",
            jumpHost: SshJumpHost? = null,
        ): TabSpec = TabSpec(
            hostId = host.id,
            displayName = host.name,
            host = host.host,
            port = host.port,
            username = host.username,
            password = host.password,
            authMethod = host.authMethod,
            publicKeyOpenSsh = publicKeyOpenSsh,
            privateKeyPem = privateKeyPem,
            keyPassphrase = host.keyPassphrase,
            transport = host.transport,
            postConnectCommand = host.postConnectCommand,
            multiplexer = host.multiplexer?.takeIf {
                it.runtimeSupported && host.transport != Transport.LocalShell
            },
            tmuxControlMode = host.tmuxControlMode,
            chooseSessionOnConnect = host.chooseSessionOnConnect,
            keepaliveIntervalSeconds = host.keepaliveIntervalSeconds,
            jumpHost = jumpHost,
        )
    }
}

/**
 * This tab's spec after its host was edited. [updated] comes from the saved host,
 * so it lacks the multiplexer session the tab attached to at connect time; keep that
 * while the multiplexer is the same. A saved key passphrase wins. Without one, a passphrase
 * typed when the tab opened stays while the key does, but a saved one that was cleared
 * is cleared for the tab too. The jump host's passphrase follows the same rules.
 */
internal fun TabSpec.withHostUpdate(updated: TabSpec): TabSpec {
    val sameMultiplexer = updated.multiplexer != null && updated.multiplexer == multiplexer
    val keepTyped = updated.keyPassphrase.isEmpty() && keyPassphraseTyped &&
        updated.privateKeyPem == privateKeyPem && updated.authMethod == authMethod
    return updated.copy(
        keyPassphrase = if (keepTyped) keyPassphrase else updated.keyPassphrase,
        keyPassphraseTyped = keepTyped,
        jumpHost = updated.jumpHost?.keepingTypedPassphrase(jumpHost),
        multiplexerSessionName = if (sameMultiplexer) multiplexerSessionName else null,
        multiplexerCreateIfMissing = if (sameMultiplexer) multiplexerCreateIfMissing else true,
    )
}

private fun SshJumpHost.keepingTypedPassphrase(current: SshJumpHost?): SshJumpHost {
    val keepTyped = current != null && current.keyPassphraseTyped && needsPassphrase &&
        privateKeyPem == current.privateKeyPem
    return if (keepTyped) copy(keyPassphrase = current.keyPassphrase, keyPassphraseTyped = true) else this
}

/**
 * What an automatic retry of this tab connects with after its host was edited: the
 * [updated] connection settings, with this tab's multiplexer and session kept, since a
 * different multiplexer changes what the tab shows and waits for an explicit reconnect.
 */
internal fun TabSpec.forRetry(updated: TabSpec): TabSpec = updated.copy(
    multiplexer = multiplexer,
    multiplexerSessionName = multiplexerSessionName,
    multiplexerCreateIfMissing = multiplexerCreateIfMissing,
    tmuxControlMode = tmuxControlMode,
)

/** An edit can leave a background retry waiting for input that only a manual reconnect can collect. */
internal fun TabSpec.loginError(): UiText? = when {
    transport != Transport.LocalShell && username.isBlank() -> UiText.Resource(R.string.error_username_required)
    jumpHost?.needsPassphrase == true -> UiText.Resource(R.string.error_jump_host_passphrase_required, jumpHost.name)
    else -> null
}

/**
 * Whether a running session would connect differently with [other]. The names don't
 * count, nor does choosing a session on connect, which only applies to new tabs, nor
 * whether the passphrase was typed or saved.
 */
internal fun TabSpec.connectsDifferentlyThan(other: TabSpec): Boolean = copy(
    displayName = other.displayName,
    chooseSessionOnConnect = other.chooseSessionOnConnect,
    keyPassphraseTyped = other.keyPassphraseTyped,
    jumpHost = other.jumpHost?.let { jumpHost?.copy(name = it.name, keyPassphraseTyped = it.keyPassphraseTyped) }
        ?: jumpHost,
) != other
