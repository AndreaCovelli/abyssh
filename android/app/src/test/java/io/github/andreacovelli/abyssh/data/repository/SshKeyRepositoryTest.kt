package io.github.andreacovelli.abyssh.data.repository

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.data.db.AppDatabase
import io.github.andreacovelli.abyssh.data.db.SshKeyDao
import io.github.andreacovelli.abyssh.data.secure.SecretBox
import io.github.andreacovelli.abyssh.model.SshKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SshKeyRepositoryTest {
    private lateinit var db: AppDatabase
    private lateinit var dao: SshKeyDao
    private lateinit var repository: SshKeyRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.secretBox = SecretBox(SecretKeySpec(ByteArray(32) { 7 }, "AES"))
        dao = db.sshKeyDao()
        repository = SshKeyRepository(dao)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `import and save pick unique names from getAllNames even with unreadable keys present`() = runTest {
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO ssh_keys (name, algorithm, privateKeyPem, publicKeyOpenSsh, createdAtEpochMs) " +
                "VALUES ('prod', 'Ed25519', 'unreadable-ciphertext', '', 1)",
        )
        assertEquals(listOf("prod"), dao.getAllNames())

        val firstImport = repository.import("prod", SAMPLE_PEM) as ImportResult.Success
        val secondImport = repository.import("prod", SAMPLE_PEM) as ImportResult.Success
        val saved = repository.save(sampleKey("prod"))

        assertEquals("prod-2", firstImport.key.name)
        assertEquals("prod-3", secondImport.key.name)
        assertEquals("prod-4", saved.name)
        assertEquals(SAMPLE_PEM, dao.getById(saved.id)?.privateKeyPem)
        assertTrue(firstImport.key.id > 0L)
    }

    @Test
    fun `generate fails without the native library rather than crash`() = runTest {
        assertEquals(KeyGenerationResult.Failed, repository.generate("box"))
        assertTrue(dao.getAllNames().isEmpty())
    }

    @Test
    fun `save retries transient unique constraint failures and succeeds within the attempt limit`() = runTest {
        val retryingDao = RetryingSshKeyDao(db, dao, failuresRemaining = 2)
        val retryingRepo = SshKeyRepository(retryingDao)

        val saved = retryingRepo.save(sampleKey("box"))

        assertEquals(3, retryingDao.attempts)
        assertEquals("box", saved.name)
        assertEquals("box", dao.getById(saved.id)?.name)
    }

    @Test
    fun `save stops retrying after bounded attempts when constraint errors persist`() = runTest {
        val failingDao = RetryingSshKeyDao(db, dao, failuresRemaining = 10)
        val failingRepo = SshKeyRepository(failingDao)

        try {
            failingRepo.save(sampleKey("box"))
            fail("Expected SQLiteConstraintException")
        } catch (_: SQLiteConstraintException) {
            // Bounded retry limit reached.
        }

        assertEquals(5, failingDao.attempts)
    }

    private class RetryingSshKeyDao(
        db: AppDatabase,
        private val delegate: SshKeyDao,
        private var failuresRemaining: Int,
    ) : SshKeyDao(db) {
        var attempts = 0
            private set

        override suspend fun insertWithUniqueName(key: SshKey, baseName: String): SshKey {
            attempts++
            if (failuresRemaining > 0) {
                failuresRemaining--
                throw SQLiteConstraintException("UNIQUE constraint failed: ssh_keys.name")
            }
            return delegate.insertWithUniqueName(key, baseName)
        }

        override suspend fun getAllNames(): List<String> = delegate.getAllNames()

        override suspend fun rename(id: Long, name: String) = delegate.rename(id, name)

        override suspend fun deleteById(id: Long) = delegate.deleteById(id)

        override fun observeAllSealed(): Flow<List<SshKey>> = throw UnsupportedOperationException()

        override suspend fun getByIdSealed(id: Long): SshKey? = throw UnsupportedOperationException()

        override suspend fun getAllSealed(): List<SshKey> = throw UnsupportedOperationException()

        override suspend fun insertSealed(key: SshKey): Long = throw UnsupportedOperationException()

        override suspend fun updatePrivateKeySealed(id: Long, sealed: String) = throw UnsupportedOperationException()
    }

    private companion object {
        const val SAMPLE_PEM = "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----"

        fun sampleKey(name: String) = SshKey(
            name = name,
            algorithm = "Ed25519",
            privateKeyPem = SAMPLE_PEM,
            publicKeyOpenSsh = "ssh-ed25519 AAAA",
            createdAtEpochMs = 1L,
        )
    }
}
