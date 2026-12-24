package io.github.andreacovelli.abyssh.data.repository

import android.database.sqlite.SQLiteConstraintException
import io.github.andreacovelli.abyssh.data.db.inMemoryDatabase
import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.SshKey
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HostRepositoryTest {
    private val db = inMemoryDatabase()
    private val repository = HostRepository(db)
    private val host = HostProfile(name = "a", host = "h", username = "u", authMethod = AuthMethod.Key)
    private val key = SshKey(name = "box", privateKeyPem = "pem", publicKeyOpenSsh = "", createdAtEpochMs = 0)

    // No host has this id, so the database refuses to save a host that connects through it.
    private val missingHostId = 999L

    @After
    fun tearDown() = db.close()

    @Test
    fun `a host is saved together with its new key`() = runTest {
        val saved = repository.save(host, newKey = key)

        assertEquals("box", db.sshKeyDao().getById(checkNotNull(saved.keyId))?.name)
        assertEquals(saved, repository.getById(saved.id))
    }

    @Test
    fun `a host that can't be saved leaves no key behind`() = runTest {
        val error = runCatching { repository.save(host.copy(jumpHostId = missingHostId), newKey = key) }

        assertTrue(error.exceptionOrNull() is SQLiteConstraintException)
        assertEquals(emptyList<String>(), db.sshKeyDao().getAllNames())
    }

    @Test
    fun `an ssh_config import that fails adds no hosts`() = runTest {
        val plan = SshConfigImportPlan(
            hosts = listOf(host, host.copy(name = "b", jumpHostId = missingHostId)),
            alreadySaved = 0,
            skipped = emptyList(),
            ignoredOptions = emptyList(),
        )

        val error = runCatching { repository.insertForImport(plan) }

        assertTrue(error.exceptionOrNull() is SQLiteConstraintException)
        assertEquals(emptyList<HostProfile>(), repository.getAll())
    }
}
