package io.github.andreacovelli.abyssh.data.backup

import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.DEFAULT_KEEPALIVE_INTERVAL_SECONDS
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.MultiplexerType
import io.github.andreacovelli.abyssh.model.SshKey
import io.github.andreacovelli.abyssh.model.Transport

internal const val ENCODED_BOOLEAN_SIZE = 1

// What payload v5 added after v4's fields: the keepalive interval.
internal const val V5_FIELDS_SIZE = Int.SIZE_BYTES

// What payload v6 added after v5's fields, when empty: the group and the favourite flag.
internal const val V6_FIELDS_SIZE = Int.SIZE_BYTES + ENCODED_BOOLEAN_SIZE

// What payload v7 added after v6's fields, for a host with no jump host.
internal const val V7_FIELDS_SIZE = ENCODED_BOOLEAN_SIZE

internal fun samplePayload(
    tmuxControlMode: Boolean = false,
    chooseSessionOnConnect: Boolean = false,
    keepaliveIntervalSeconds: Int = DEFAULT_KEEPALIVE_INTERVAL_SECONDS,
): BackupPayload = BackupPayload(
    keys = listOf(BackupSshKey.fromEntity(sampleKey())),
    hosts = listOf(
        BackupHostProfile.fromEntity(
            sampleHost().copy(
                tmuxControlMode = tmuxControlMode,
                chooseSessionOnConnect = chooseSessionOnConnect,
                keepaliveIntervalSeconds = keepaliveIntervalSeconds,
            ),
        ),
    ),
)

internal fun sampleKey(
    id: Long = 1L,
    name: String = "main",
    privateKeyPem: String = "-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----",
): SshKey = SshKey(
    id = id,
    name = name,
    algorithm = "ED25519",
    privateKeyPem = privateKeyPem,
    publicKeyOpenSsh = "ssh-ed25519 AAAA test",
    createdAtEpochMs = 1234L,
)

internal fun sampleHost(
    id: Long = 2L,
    name: String = "server",
    keyId: Long? = 1L,
    authMethod: AuthMethod = AuthMethod.KeyWithPassphrase,
    transport: Transport = Transport.SSH,
): HostProfile = HostProfile(
    id = id,
    name = name,
    host = "example.com",
    port = 2222,
    username = "salem",
    password = "saved-password",
    keyId = keyId,
    keyPassphrase = "key-passphrase",
    transport = transport,
    authMethod = authMethod,
    requireAuthOnConnect = true,
    postConnectCommand = "echo hello",
    multiplexer = MultiplexerType.Tmux,
)

internal fun ciphertextSizeOffset(bytes: ByteArray): Int {
    // Magic, version, the KDF fields (two for v1, four for v2) and the cipher id.
    val headerInts = if (readIntAt(bytes, Int.SIZE_BYTES) == 1) 5 else 7
    var offset = Int.SIZE_BYTES * headerInts
    val saltSize = readIntAt(bytes, offset)
    offset += Int.SIZE_BYTES + saltSize
    val ivSize = readIntAt(bytes, offset)
    offset += Int.SIZE_BYTES + ivSize
    return offset
}

internal fun readIntAt(bytes: ByteArray, offset: Int): Int = ((bytes[offset].toInt() and 0xff) shl 24) or
    ((bytes[offset + 1].toInt() and 0xff) shl 16) or
    ((bytes[offset + 2].toInt() and 0xff) shl 8) or
    (bytes[offset + 3].toInt() and 0xff)

internal fun writeIntAt(bytes: ByteArray, offset: Int, value: Int) {
    bytes[offset] = (value ushr 24).toByte()
    bytes[offset + 1] = (value ushr 16).toByte()
    bytes[offset + 2] = (value ushr 8).toByte()
    bytes[offset + 3] = value.toByte()
}
