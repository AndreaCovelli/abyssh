package io.github.andreacovelli.abyssh.model

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "host_profiles",
    indices = [Index(value = ["name"]), Index(value = ["keyId"]), Index(value = ["jumpHostId"])],
    foreignKeys = [
        ForeignKey(
            entity = SshKey::class,
            parentColumns = ["id"],
            childColumns = ["keyId"],
            onDelete = ForeignKey.SET_NULL,
        ),
        // No action on delete, so a host that others connect through can't be deleted.
        ForeignKey(
            entity = HostProfile::class,
            parentColumns = ["id"],
            childColumns = ["jumpHostId"],
        ),
    ],
)
data class HostProfile(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val host: String,
    val port: Int = 22,
    val username: String,
    val password: String = "",
    val keyId: Long? = null,
    val keyPassphrase: String = "",
    val transport: Transport = Transport.SSH,
    val authMethod: AuthMethod = AuthMethod.Password,
    @ColumnInfo(defaultValue = "0")
    val requireAuthOnConnect: Boolean = false,
    val postConnectCommand: String? = null,
    @ColumnInfo(defaultValue = "NULL")
    val multiplexer: MultiplexerType? = null,
    // Attach to tmux in control mode, so each tmux window is a tab with local scrollback.
    @ColumnInfo(defaultValue = "0")
    val tmuxControlMode: Boolean = false,
    // List the multiplexer sessions on connect and let the user pick one, instead of
    // reusing or creating one automatically.
    @ColumnInfo(defaultValue = "0")
    val chooseSessionOnConnect: Boolean = false,
    // Seconds between SSH keepalives, 0 for none. A connection that answers none of
    // three in a row is dropped and reconnected.
    @ColumnInfo(defaultValue = "30")
    val keepaliveIntervalSeconds: Int = DEFAULT_KEEPALIVE_INTERVAL_SECONDS,
    // The section the server list shows the host in; blank for none.
    @ColumnInfo(defaultValue = "''")
    val groupName: String = "",
    @ColumnInfo(defaultValue = "0")
    val favorite: Boolean = false,
    // When a session on this host last connected, or 0 for never.
    @ColumnInfo(defaultValue = "0")
    val lastConnectedAtEpochMs: Long = 0L,
    // The saved host to connect through, or null to connect directly. That host connects
    // directly itself; see canBeJumpHost.
    @ColumnInfo(defaultValue = "NULL")
    val jumpHostId: Long? = null,
) {
    // Leaves out the password and key passphrase, so logging a host can't leak them.
    override fun toString(): String =
        "HostProfile(id=$id, name=$name, host=$host, port=$port, username=$username, keyId=$keyId, " +
            "transport=$transport, authMethod=$authMethod)"
}

/**
 * Whether the host lacks what it needs to connect: a host imported from `ssh_config` may
 * have no username or no key chosen yet, and deleting a key leaves its hosts without one.
 */
val HostProfile.needsSetup: Boolean
    get() = username.isBlank() || (authMethod.usesKey && keyId == null)

/** Whether other hosts can connect through this one: a connection goes through one jump host at most. */
val HostProfile.canBeJumpHost: Boolean
    get() = jumpHostId == null && transport != Transport.LocalShell

/** Whether connecting asks the user to verify first, for this host or for [jumpHost], which it connects through. */
fun HostProfile.requiresAuthThrough(jumpHost: HostProfile?): Boolean =
    requireAuthOnConnect || jumpHost?.requireAuthOnConnect == true

const val DEFAULT_KEEPALIVE_INTERVAL_SECONDS = 30

/** The longest keepalive interval a host can set: one day. */
const val MAX_KEEPALIVE_INTERVAL_SECONDS = 24 * 60 * 60
