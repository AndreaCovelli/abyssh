package io.github.andreacovelli.abyssh.service.backup

import io.github.andreacovelli.abyssh.data.backup.BackupFormatException
import io.github.andreacovelli.abyssh.data.backup.BackupHostProfile
import io.github.andreacovelli.abyssh.data.backup.BackupPayload
import io.github.andreacovelli.abyssh.data.backup.BackupSshKey
import io.github.andreacovelli.abyssh.data.backup.InvalidBackupPassphraseException
import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.DEFAULT_KEEPALIVE_INTERVAL_SECONDS
import io.github.andreacovelli.abyssh.model.MAX_KEEPALIVE_INTERVAL_SECONDS
import io.github.andreacovelli.abyssh.model.MultiplexerType
import io.github.andreacovelli.abyssh.model.Transport
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.text.Normalizer

/**
 * Backup files: a payload encoded here, encrypted by the native library. The container
 * format, key derivation and cipher are described in `abyssh_backup.zig`.
 */
object AbysshBackupCodec {
    const val PAYLOAD_VERSION: Int = 7
    const val MAX_BACKUP_SIZE_BYTES: Int = 32 * 1024 * 1024

    /** Version 1 containers keyed the passphrase as typed; later ones key its NFC form. */
    private const val LEGACY_CONTAINER_VERSION: Int = 1

    private const val PAYLOAD_MAGIC: Int = 0x4348504c // CHPL
    private const val MAX_ITEMS: Int = 100_000
    private const val MAX_STRING_BYTES: Int = 4 * 1024 * 1024

    private val nativeBridge = NativeBackupBridge()

    fun encrypt(payload: BackupPayload, passphrase: CharArray): ByteArray {
        require(passphrase.isNotEmpty()) { "Backup passphrase must not be empty" }
        val plaintext = encodePayload(payload)
        val normalized = nfc(passphrase)
        return try {
            if (!nativeBridge.isLoaded()) throw BackupFormatException("Native backup encryption is unavailable")
            val result = nativeBridge.nativeEncrypt(plaintext, normalized)
                ?: throw BackupFormatException("Native backup encryption failed")
            decodeNativeResult(result, allowInvalidPassphrase = false)
        } finally {
            plaintext.fill(0)
            normalized.fill('\u0000')
        }
    }

    @Throws(BackupFormatException::class, InvalidBackupPassphraseException::class)
    fun decrypt(bytes: ByteArray, passphrase: CharArray): BackupPayload {
        require(passphrase.isNotEmpty()) { "Backup passphrase must not be empty" }
        if (!nativeBridge.isLoaded()) throw BackupFormatException("Native backup decryption is unavailable")
        val key = if (containerVersion(bytes) == LEGACY_CONTAINER_VERSION) passphrase.copyOf() else nfc(passphrase)
        val result =
            try {
                nativeBridge.nativeDecrypt(bytes, key) ?: throw BackupFormatException("Native backup decryption failed")
            } finally {
                key.fill('\u0000')
            }
        val plaintext = decodeNativeResult(result, allowInvalidPassphrase = true)
        return try {
            decodePayload(plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    @Throws(BackupFormatException::class)
    fun encodePayload(payload: BackupPayload): ByteArray {
        val backupHosts = payload.hosts.filterNot { it.transport == Transport.LocalShell }
        validateItemCount(payload.keys.size, "key count")
        validateItemCount(backupHosts.size, "host count")

        val writer = ByteWriter()
        fun writeStringField(value: String, label: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_STRING_BYTES) throw BackupFormatException("$label is too large")
            writer.writeInt(bytes.size)
            writer.writeBytes(bytes)
        }

        fun writeNullableStringField(value: String?, label: String) {
            writer.writeBoolean(value != null)
            if (value != null) writeStringField(value, label)
        }

        writer.writeInt(PAYLOAD_MAGIC)
        writer.writeInt(PAYLOAD_VERSION)
        writer.writeInt(payload.keys.size)
        payload.keys.forEach { key ->
            writer.writeLong(key.id)
            writeStringField(key.name, "key name")
            writeStringField(key.algorithm, "key algorithm")
            writeStringField(key.privateKeyPem, "private key")
            writeStringField(key.publicKeyOpenSsh, "public key")
            writer.writeLong(key.createdAtEpochMs)
        }

        writer.writeInt(backupHosts.size)
        backupHosts.forEach { host ->
            writer.writeLong(host.id)
            writeStringField(host.name, "host name")
            writeStringField(host.host, "host")
            writer.writeInt(host.port)
            writeStringField(host.username, "username")
            writeStringField(host.password, "password")
            writer.writeNullableLong(host.keyId)
            writeStringField(host.keyPassphrase, "key passphrase")
            writeStringField(host.transport.name, "transport")
            writeStringField(host.authMethod.name, "auth method")
            writer.writeBoolean(host.requireAuthOnConnect)
            writeNullableStringField(host.postConnectCommand, "post-connect command")
            writeNullableStringField(host.multiplexer?.id, "multiplexer")
            writer.writeBoolean(host.tmuxControlMode)
            writer.writeBoolean(host.chooseSessionOnConnect)
            writer.writeInt(host.keepaliveIntervalSeconds)
            writeStringField(host.groupName, "group")
            writer.writeBoolean(host.favorite)
            writer.writeNullableLong(host.jumpHostId)
        }

        val encoded = writer.toByteArray()
        if (encoded.size > MAX_BACKUP_SIZE_BYTES) throw BackupFormatException("Backup payload is too large")
        return encoded
    }

    @Throws(BackupFormatException::class)
    fun decodePayload(bytes: ByteArray): BackupPayload {
        val reader = ByteReader(bytes)
        fun readStringField(label: String): String {
            val size = reader.readPositiveInt("$label length")
            if (size > MAX_STRING_BYTES) throw BackupFormatException("$label is too large")
            return String(reader.readExactBytes(size, label), Charsets.UTF_8)
        }

        fun readNullableStringField(label: String): String? = if (reader.readBoolean()) readStringField(label) else null

        fun <T : Enum<T>> readEnumField(label: String, values: Array<T>): T {
            val value = readStringField(label)
            return values.firstOrNull { it.name == value } ?: throw BackupFormatException("Unknown $label")
        }

        fun readNullableMultiplexerField(label: String): MultiplexerType? {
            val value = readNullableStringField(label) ?: return null
            return MultiplexerType.fromPersistedValue(value) ?: throw BackupFormatException("Unknown $label")
        }

        if (reader.readInt() != PAYLOAD_MAGIC) throw BackupFormatException("Invalid backup payload")
        val version = reader.readInt()
        if (version !in 1..PAYLOAD_VERSION) throw BackupFormatException("Unsupported backup payload version")

        val keyCount = reader.readPositiveInt("key count")
        validateItemCount(keyCount, "key count")
        val keys = buildList(keyCount) {
            repeat(keyCount) {
                add(
                    BackupSshKey(
                        id = reader.readLong(),
                        name = readStringField("key name"),
                        algorithm = readStringField("key algorithm"),
                        privateKeyPem = readStringField("private key"),
                        publicKeyOpenSsh = readStringField("public key"),
                        createdAtEpochMs = reader.readLong(),
                    ),
                )
            }
        }

        val hostCount = reader.readPositiveInt("host count")
        validateItemCount(hostCount, "host count")
        val hosts = buildList(hostCount) {
            repeat(hostCount) {
                val id = reader.readLong()
                val name = readStringField("host name")
                val host = readStringField("host")
                val port = reader.readInt()
                val username = readStringField("username")
                val password = readStringField("password")
                val keyId = reader.readNullableLong()
                val keyPassphrase = readStringField("key passphrase")
                val transport = transportFromBackup(readStringField("transport"))
                val authMethod = readEnumField("auth method", enumValues<AuthMethod>())
                val requireAuthOnConnect = reader.readBoolean()
                val postConnectCommand = readNullableStringField("post-connect command")
                val multiplexer = if (version >= 2) {
                    readNullableMultiplexerField("multiplexer")
                } else {
                    null
                }
                val tmuxControlMode = version >= 3 && reader.readBoolean()
                val chooseSessionOnConnect = version >= 4 && reader.readBoolean()
                val keepaliveIntervalSeconds = if (version >= 5) {
                    reader.readInt().also {
                        if (it !in
                            0..MAX_KEEPALIVE_INTERVAL_SECONDS
                        ) {
                            throw BackupFormatException("Invalid keepalive interval")
                        }
                    }
                } else {
                    DEFAULT_KEEPALIVE_INTERVAL_SECONDS
                }
                val groupName = if (version >= 6) readStringField("group") else ""
                val favorite = version >= 6 && reader.readBoolean()
                val jumpHostId = if (version >= 7) reader.readNullableLong() else null
                if (transport != Transport.LocalShell) {
                    add(
                        BackupHostProfile(
                            id = id,
                            name = name,
                            host = host,
                            port = port,
                            username = username,
                            password = password,
                            keyId = keyId,
                            keyPassphrase = keyPassphrase,
                            transport = transport,
                            authMethod = authMethod,
                            requireAuthOnConnect = requireAuthOnConnect,
                            postConnectCommand = postConnectCommand,
                            multiplexer = multiplexer,
                            tmuxControlMode = tmuxControlMode,
                            chooseSessionOnConnect = chooseSessionOnConnect,
                            keepaliveIntervalSeconds = keepaliveIntervalSeconds,
                            groupName = groupName,
                            favorite = favorite,
                            jumpHostId = jumpHostId,
                        ),
                    )
                }
            }
        }

        if (!reader.isEof()) throw BackupFormatException("Unexpected trailing payload data")
        return BackupPayload(keys = keys, hosts = hosts)
    }

    /**
     * The passphrase in Unicode NFC, so the same passphrase typed on keyboards that
     * compose accents differently opens the same backup.
     */
    internal fun nfc(passphrase: CharArray): CharArray =
        Normalizer.normalize(String(passphrase), Normalizer.Form.NFC).toCharArray()

    /** The container format version, the big-endian int after the 4-byte magic, or -1. */
    internal fun containerVersion(bytes: ByteArray): Int {
        if (bytes.size < 2 * Int.SIZE_BYTES) return -1
        return ByteBuffer.wrap(bytes).getInt(Int.SIZE_BYTES)
    }

    private fun decodeNativeResult(result: ByteArray, allowInvalidPassphrase: Boolean): ByteArray {
        if (result.isEmpty()) throw BackupFormatException("Invalid native backup response")
        val status = result[0].toInt() and 0xff
        val payload = result.copyOfRange(1, result.size)
        return when (status) {
            NativeBackupBridge.STATUS_OK -> payload

            NativeBackupBridge.STATUS_INVALID_PASSPHRASE -> {
                if (allowInvalidPassphrase) throw InvalidBackupPassphraseException()
                throw BackupFormatException("Native backup encryption rejected passphrase")
            }

            NativeBackupBridge.STATUS_FORMAT_ERROR -> {
                val message = String(payload, Charsets.UTF_8).ifBlank { "Invalid backup file" }
                throw BackupFormatException(message)
            }

            else -> {
                val message = String(payload, Charsets.UTF_8).ifBlank { "Native backup failure" }
                throw BackupFormatException(message)
            }
        }
    }

    private class ByteWriter {
        private val out = ByteArrayOutputStream(256)
        private val data = DataOutputStream(out)

        fun writeInt(value: Int) {
            requireRoom(Int.SIZE_BYTES)
            data.writeInt(value)
        }

        fun writeLong(value: Long) {
            requireRoom(Long.SIZE_BYTES)
            data.writeLong(value)
        }

        fun writeBoolean(value: Boolean) {
            requireRoom(1)
            data.writeBoolean(value)
        }

        fun writeBytes(value: ByteArray) {
            requireRoom(value.size)
            data.write(value)
        }

        fun writeNullableLong(value: Long?) {
            writeBoolean(value != null)
            if (value != null) writeLong(value)
        }

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun requireRoom(extra: Int) {
            if (extra < 0 || extra > MAX_BACKUP_SIZE_BYTES - out.size()) {
                throw BackupFormatException("Backup payload is too large")
            }
        }
    }

    private class ByteReader(bytes: ByteArray) {
        private val buffer = ByteBuffer.wrap(bytes)

        fun readInt(): Int {
            ensureRemaining(Int.SIZE_BYTES, "int")
            return buffer.getInt()
        }

        fun readLong(): Long {
            ensureRemaining(Long.SIZE_BYTES, "long")
            return buffer.getLong()
        }

        fun readBoolean(): Boolean {
            ensureRemaining(1, "boolean")
            return buffer.get().toInt() != 0
        }

        fun readNullableLong(): Long? = if (readBoolean()) readLong() else null

        fun readPositiveInt(label: String): Int {
            val value = readInt()
            if (value < 0) throw BackupFormatException("Invalid $label")
            return value
        }

        fun readExactBytes(size: Int, label: String): ByteArray {
            ensureRemaining(size, label)
            return ByteArray(size).also(buffer::get)
        }

        fun isEof(): Boolean = !buffer.hasRemaining()

        private fun ensureRemaining(required: Int, label: String) {
            if (required < 0 || buffer.remaining() < required) {
                throw BackupFormatException("Truncated backup $label")
            }
        }
    }

    private fun validateItemCount(count: Int, label: String) {
        if (count > MAX_ITEMS) throw BackupFormatException("$label is too large")
    }
}

/**
 * The transport a backup names. Mosh was removed, so its hosts, from backups made
 * before, open over SSH, the connection Mosh started from.
 */
internal fun transportFromBackup(name: String): Transport = if (name == "Mosh") {
    Transport.SSH
} else {
    Transport.entries.firstOrNull { it.name == name } ?: throw BackupFormatException("Unknown transport")
}
