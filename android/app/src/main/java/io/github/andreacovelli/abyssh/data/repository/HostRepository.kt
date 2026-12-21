package io.github.andreacovelli.abyssh.data.repository

import io.github.andreacovelli.abyssh.data.db.HostProfileDao
import io.github.andreacovelli.abyssh.data.db.SavedSecrets
import io.github.andreacovelli.abyssh.model.HostProfile
import kotlinx.coroutines.flow.Flow

class HostRepository(private val dao: HostProfileDao) {
    fun observeAll(): Flow<List<HostProfile>> = dao.observeAll()

    fun observeKeyUsageCounts(): Flow<Map<Long, Int>> = dao.observeKeyUsage()

    suspend fun getById(id: Long): HostProfile? = dao.getById(id)

    suspend fun unreadableSecrets(id: Long): SavedSecrets = dao.unreadableSecrets(id)

    /** Saves [profile]. A saved secret that can't be opened stays unless replaced or listed in [discard]. */
    suspend fun upsert(profile: HostProfile, discard: SavedSecrets = SavedSecrets()): Long =
        if (discard.any) dao.replaceDiscarding(profile, discard) else dao.insert(profile)

    /** The names of the hosts that connect through host [id], which can't be deleted while there are any. */
    suspend fun namesConnectingThrough(id: Long): List<String> =
        dao.getAll().filter { it.jumpHostId == id }.map { it.name }

    suspend fun delete(profile: HostProfile) = dao.delete(profile)

    suspend fun getAll(): List<HostProfile> = dao.getAll()

    suspend fun insertForImport(profile: HostProfile): Long = dao.insertForImport(profile)

    /** Saves the hosts [plan] adds. Run it in a transaction. */
    suspend fun insertForImport(plan: SshConfigImportPlan) {
        val ids = mutableListOf<Long>()
        plan.hosts.forEachIndexed { index, host ->
            val jumpHostId = plan.newJumpHosts[index]?.let(ids::get) ?: host.jumpHostId
            ids += dao.insertForImport(host.copy(jumpHostId = jumpHostId))
        }
    }

    suspend fun clearKeyReference(keyId: Long) = dao.clearKeyReference(keyId)
}
