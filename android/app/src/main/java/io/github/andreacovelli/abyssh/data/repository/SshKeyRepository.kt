package io.github.andreacovelli.abyssh.data.repository

import android.database.sqlite.SQLiteConstraintException
import androidx.room.withTransaction
import io.github.andreacovelli.abyssh.data.db.AppDatabase
import io.github.andreacovelli.abyssh.data.db.SshKeyDao
import io.github.andreacovelli.abyssh.data.uniqueName
import io.github.andreacovelli.abyssh.model.SshKey
import io.github.andreacovelli.abyssh.service.ssh.Ed25519KeyGenerator
import io.github.andreacovelli.abyssh.service.ssh.SshKeyImporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

private const val DEFAULT_GENERATED_KEY_NAME = "android-ed25519"
private const val MAX_INSERT_ATTEMPTS = 5

class SshKeyRepository(
    private val db: AppDatabase,
    private val dao: SshKeyDao = db.sshKeyDao(),
    private val keyGenerator: Ed25519KeyGenerator = Ed25519KeyGenerator(),
    private val keyImporter: SshKeyImporter = SshKeyImporter(),
) {
    fun observeAll(): Flow<List<SshKey>> = dao.observeAll()

    suspend fun getById(id: Long): SshKey? = dao.getById(id)

    /** Deletes key [id], and clears it and its passphrase from the hosts that use it. */
    suspend fun delete(id: Long) = db.withTransaction {
        db.hostProfileDao().clearKeyReference(id)
        dao.deleteById(id)
    }

    /** Generates a new keypair without inserting it yet, using a currently unused name. */
    suspend fun generateUnsaved(nameHint: String, passphrase: String = ""): KeyGenerationResult {
        val base = nameHint.trim().ifBlank { DEFAULT_GENERATED_KEY_NAME }
        val name = uniqueName(base, dao.getAllNames().toHashSet())
        return try {
            KeyGenerationResult.Success(withContext(Dispatchers.Default) { keyGenerator.generate(name, passphrase) })
        } catch (_: IllegalStateException) {
            KeyGenerationResult.Failed
        }
    }

    /** Inserts [key] under a unique name based on [baseName], returning the saved key. */
    suspend fun save(key: SshKey, baseName: String = key.name): SshKey =
        insertUnique(key, baseName.trim().ifBlank { DEFAULT_GENERATED_KEY_NAME })

    suspend fun generate(nameHint: String, passphrase: String = ""): KeyGenerationResult {
        val base = nameHint.trim().ifBlank { DEFAULT_GENERATED_KEY_NAME }
        return when (val generated = generateUnsaved(base, passphrase)) {
            is KeyGenerationResult.Success -> KeyGenerationResult.Success(insertUnique(generated.key, base))
            KeyGenerationResult.Failed -> KeyGenerationResult.Failed
        }
    }

    suspend fun import(nameHint: String, privateKeyPem: String): ImportResult {
        val pem = privateKeyPem.trim()
        if (pem.isBlank()) return ImportResult.Blank
        if (!pem.contains("PRIVATE KEY")) return ImportResult.NotAPrivateKey

        val derived = withContext(Dispatchers.Default) { keyImporter.derivePublicKey(pem) }
        val base = nameHint.trim().ifBlank { "imported-key" }
        val key =
            SshKey(
                name = base,
                algorithm = derived?.algorithm?.let(::normalizeAlgorithm) ?: "imported",
                privateKeyPem = pem,
                publicKeyOpenSsh = derived?.publicKeyOpenSsh ?: "",
                createdAtEpochMs = System.currentTimeMillis(),
            )
        return ImportResult.Success(insertUnique(key, base), publicKeyDerived = derived != null)
    }

    private suspend fun insertUnique(key: SshKey, baseName: String): SshKey {
        var lastError: SQLiteConstraintException? = null
        repeat(MAX_INSERT_ATTEMPTS) {
            try {
                return dao.insertWithUniqueName(key, baseName)
            } catch (e: SQLiteConstraintException) {
                lastError = e
            }
        }
        throw checkNotNull(lastError)
    }

    suspend fun rename(id: Long, newName: String): RenameResult {
        val name = newName.trim()
        if (name.isBlank()) return RenameResult.Blank
        return try {
            dao.rename(id, name)
            RenameResult.Success
        } catch (_: SQLiteConstraintException) {
            RenameResult.NameTaken
        }
    }

    private fun normalizeAlgorithm(keytype: String): String = when {
        keytype == "ssh-ed25519" -> "Ed25519"
        keytype == "ssh-rsa" -> "RSA"
        keytype == "ssh-dss" -> "DSA"
        keytype.startsWith("ecdsa-") -> "ECDSA"
        else -> keytype
    }
}

enum class RenameResult {
    Success,
    Blank,
    NameTaken,
}

sealed interface ImportResult {
    data class Success(val key: SshKey, val publicKeyDerived: Boolean) : ImportResult

    data object Blank : ImportResult

    data object NotAPrivateKey : ImportResult
}

sealed interface KeyGenerationResult {
    data class Success(val key: SshKey) : KeyGenerationResult

    data object Failed : KeyGenerationResult
}
