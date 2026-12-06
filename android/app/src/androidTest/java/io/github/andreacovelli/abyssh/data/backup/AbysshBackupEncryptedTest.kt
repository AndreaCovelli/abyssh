package io.github.andreacovelli.abyssh.data.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.andreacovelli.abyssh.model.MultiplexerType
import io.github.andreacovelli.abyssh.service.backup.AbysshBackupCodec
import io.github.andreacovelli.abyssh.service.backup.NativeBackupBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Encrypted backup round-trip and tamper tests that require the native backup bridge. */
@RunWith(AndroidJUnit4::class)
class AbysshBackupEncryptedTest {
    @Before
    fun requireNativeBackup() {
        assertTrue("NativeBackupBridge must be loaded on device", NativeBackupBridge().isLoaded())
    }

    @Test
    fun encryptedBackupRoundTripPreservesAllCurrentFields() {
        val payload = samplePayload()

        val encrypted = AbysshBackupCodec.encrypt(payload, "correct horse".toCharArray())
        val decrypted = AbysshBackupCodec.decrypt(encrypted, "correct horse".toCharArray())

        assertEquals(payload, decrypted)
        assertEquals("echo hello", decrypted.hosts.single().postConnectCommand)
        assertEquals(MultiplexerType.Tmux, decrypted.hosts.single().multiplexer)
        assertFalse(String(encrypted, Charsets.ISO_8859_1).contains("PRIVATE KEY"))
    }

    @Test
    fun wrongPassphraseFailsWithoutPayload() {
        val encrypted = AbysshBackupCodec.encrypt(samplePayload(), "right".toCharArray())

        assertThrows(InvalidBackupPassphraseException::class.java) {
            AbysshBackupCodec.decrypt(encrypted, "wrong".toCharArray())
        }
    }

    @Test
    fun encryptedBackupsUseFreshSaltAndIv() {
        val payload = samplePayload()

        val first = AbysshBackupCodec.encrypt(payload, "same passphrase".toCharArray())
        val second = AbysshBackupCodec.encrypt(payload, "same passphrase".toCharArray())

        assertFalse(first.contentEquals(second))
    }

    @Test
    fun encryptedBackupRejectsCiphertextTampering() {
        val encrypted = AbysshBackupCodec.encrypt(samplePayload(), "right".toCharArray())
        encrypted[encrypted.lastIndex] = (encrypted[encrypted.lastIndex].toInt() xor 0x01).toByte()

        assertThrows(InvalidBackupPassphraseException::class.java) {
            AbysshBackupCodec.decrypt(encrypted, "right".toCharArray())
        }
    }

    @Test
    fun encryptedBackupRejectsOversizedCiphertextBeforeAllocation() {
        val encrypted = AbysshBackupCodec.encrypt(samplePayload(), "right".toCharArray())
        writeIntAt(
            encrypted,
            offset = ciphertextSizeOffset(encrypted),
            value = AbysshBackupCodec.MAX_BACKUP_SIZE_BYTES + 1,
        )

        assertThrows(BackupFormatException::class.java) {
            AbysshBackupCodec.decrypt(encrypted, "right".toCharArray())
        }
    }
}
