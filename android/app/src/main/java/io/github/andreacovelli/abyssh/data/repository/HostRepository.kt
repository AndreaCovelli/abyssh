package io.github.andreacovelli.abyssh.data.repository

import androidx.room.withTransaction
import io.github.andreacovelli.abyssh.data.db.AppDatabase
import io.github.andreacovelli.abyssh.data.db.SavedSecrets
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.SshKey
import kotlinx.coroutines.flow.Flow

class HostRepository(private val db: AppDatabase) {
    private val dao = db.hostProfileDao()
    private val keys = SshKeyRepository(db)

    fun observeAll(): Flow<List<HostProfile>> = dao.observeAll()

    fun observeKeyUsageCounts(): Flow<Map<Long, Int>> = dao.observeKeyUsage()

    suspend fun getById(id: Long): HostProfile? = dao.getById(id)

    suspend fun unreadableSecrets(id: Long): SavedSecrets = dao.unreadableSecrets(id)

    /**
     * Saves [profile], together with [newKey] as its key when there is one, and returns it with
     * its ids. A saved secret that can't be opened stays unless replaced or listed in [discard].
     */
    suspend fun save(
        profile: HostProfile,
        newKey: SshKey? = null,
        discard: SavedSecrets = SavedSecrets(),
    ): HostProfile = db.withTransaction {
        val toSave = if (newKey == null) profile else profile.copy(keyId = keys.save(newKey).id)
        val id = if (discard.any) dao.replaceDiscarding(toSave, discard) else dao.insert(toSave)
        toSave.copy(id = id)
    }

    suspend fun setFavorite(id: Long, favorite: Boolean) = db.hostOrganizationDao().setFavorite(id, favorite)

    /** The names of the hosts that connect through host [id], which can't be deleted while there are any. */
    suspend fun namesConnectingThrough(id: Long): List<String> =
        dao.getAll().filter { it.jumpHostId == id }.map { it.name }

    suspend fun delete(profile: HostProfile) = dao.delete(profile)

    suspend fun getAll(): List<HostProfile> = dao.getAll()

    /** Saves the hosts [plan] adds: all of them, or none if one fails. */
    suspend fun insertForImport(plan: SshConfigImportPlan) = db.withTransaction {
        val ids = mutableListOf<Long>()
        plan.hosts.forEachIndexed { index, host ->
            val jumpHostId = plan.newJumpHosts[index]?.let(ids::get) ?: host.jumpHostId
            ids += dao.insertForImport(host.copy(jumpHostId = jumpHostId))
        }
    }
}
