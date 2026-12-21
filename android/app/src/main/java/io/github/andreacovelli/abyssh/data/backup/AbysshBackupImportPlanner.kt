package io.github.andreacovelli.abyssh.data.backup

import io.github.andreacovelli.abyssh.data.uniqueName
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.SshKey
import io.github.andreacovelli.abyssh.model.Transport

object AbysshBackupImportPlanner {
    @Throws(BackupFormatException::class)
    fun planImport(
        payload: BackupPayload,
        existingKeys: List<SshKey>,
        existingHosts: List<HostProfile>,
    ): BackupImportPlan {
        val importableHosts = payload.hosts.filterNot { it.transport == Transport.LocalShell }
        validatePayload(payload, importableHosts)

        val usedKeyNames = existingKeys.map { it.name }.toMutableSet()
        val keyActions = mutableListOf<KeyImportAction>()
        val keyRefs = mutableMapOf<Long, KeyReference>()
        val savedKeys = matchSavedKeys(payload.keys, existingKeys, importableHosts, existingHosts)

        payload.keys.forEach { backupKey ->
            val exactExisting = savedKeys[backupKey.id]
            if (exactExisting != null) {
                keyActions += KeyImportAction.Reuse(
                    exportedId = backupKey.id,
                    localId = exactExisting.id,
                    name = exactExisting.name,
                )
                keyRefs[backupKey.id] = KeyReference.Existing(exactExisting.id)
            } else {
                val importName = uniqueName(backupKey.name, usedKeyNames)
                val importKey = backupKey.toEntity(idOverride = 0L).copy(name = importName)
                keyActions += KeyImportAction.Insert(
                    exportedId = backupKey.id,
                    key = importKey,
                    renamed = importName != backupKey.name,
                )
                keyRefs[backupKey.id] = KeyReference.Insert(keyActions.lastIndex)
            }
        }

        val usedHostNames = existingHosts.map { it.name }.toMutableSet()
        fun localKeyId(backupHost: BackupHostProfile): Long? = backupHost.keyId?.let { exportedKeyId ->
            when (val ref = keyRefs[exportedKeyId]) {
                is KeyReference.Existing -> ref.localId
                is KeyReference.Insert -> null
                null -> throw BackupFormatException("Host references a missing SSH key")
            }
        }
        val existingKeysById = existingKeys.associateBy { it.id }
        val backupKeysById = payload.keys.associateBy { it.id }

        // Copies of one key connect alike, so a host saved with any of them may be the backup's.
        fun sameKey(backupHost: BackupHostProfile, host: HostProfile): Boolean {
            val backupKeyId = backupHost.keyId ?: return host.keyId == null
            val key = host.keyId?.let(existingKeysById::get) ?: return false
            return key.sameContentAs(backupKeysById.getValue(backupKeyId))
        }
        val existingHostsById = existingHosts.associateBy { it.id }
        val backupHostsById = importableHosts.associateBy { it.id }

        // Hosts at one address behind different jump hosts are different hosts. A jump host
        // connects directly itself, so comparing the two needs no further step.
        fun sameJumpHost(backupHost: BackupHostProfile, host: HostProfile): Boolean {
            val backupJumpId = backupHost.jumpHostId ?: return host.jumpHostId == null
            val jumpHost = host.jumpHostId?.let(existingHostsById::get) ?: return false
            val backupJump = backupHostsById.getValue(backupJumpId)
            return jumpHost.sameAs(backupJump) && sameKey(backupJump, jumpHost)
        }
        // Importing the same backup twice shouldn't list every host twice, and each saved
        // host stands for one backup host at most. Which copy each backup key reuses doesn't
        // change which hosts are saved, so every host an import added is found again.
        val matches = matchHosts(importableHosts, existingHosts) { backupHost, host ->
            sameKey(backupHost, host) && sameJumpHost(backupHost, host)
        }
        val alreadySaved = importableHosts.zip(matches.asList())
            .filter { (_, existing) -> existing >= 0 }
            .associate { (host, existing) -> host.id to existingHosts[existing].id }
        val hostActions = importableHosts.filterNot { it.id in alreadySaved }.map { backupHost ->
            val localKeyId = localKeyId(backupHost)
            val importName = uniqueName(backupHost.name, usedHostNames)
            val importHost = backupHost.toEntity(
                idOverride = 0L,
                keyIdOverride = localKeyId,
            ).copy(name = importName, jumpHostId = backupHost.jumpHostId?.let(alreadySaved::get))
            HostImportAction(
                exportedId = backupHost.id,
                host = importHost,
                keyActionIndex = backupHost.keyId?.let { (keyRefs[it] as? KeyReference.Insert)?.actionIndex },
                renamed = importName != backupHost.name,
                newJumpHostExportedId = backupHost.jumpHostId?.takeIf { it !in alreadySaved },
            )
        }

        return BackupImportPlan(
            keyActions = keyActions,
            // Jump hosts come before the hosts that refer to them.
            hostActions = hostActions.sortedBy { it.newJumpHostExportedId != null },
            skippedHostCount = alreadySaved.size,
        )
    }

    @Throws(BackupFormatException::class)
    private fun validatePayload(payload: BackupPayload, importableHosts: List<BackupHostProfile>) {
        val keyIds = mutableSetOf<Long>()
        payload.keys.forEach { key ->
            if (key.id <= 0L) throw BackupFormatException("Invalid SSH key id")
            if (!keyIds.add(key.id)) throw BackupFormatException("Duplicate SSH key id")
            if (key.name.isBlank()) throw BackupFormatException("SSH key name is required")
            if (key.privateKeyPem.isBlank()) throw BackupFormatException("SSH private key is required")
            // An imported key whose public half couldn't be derived is saved without one.
        }

        val hostIds = mutableSetOf<Long>()
        importableHosts.forEach { host ->
            if (host.id <= 0L) throw BackupFormatException("Invalid host id")
            if (!hostIds.add(host.id)) throw BackupFormatException("Duplicate host id")
            if (host.name.isBlank()) throw BackupFormatException("Host name is required")
            if (host.host.isBlank()) throw BackupFormatException("Host address is required")
            if (host.port !in 1..65535) throw BackupFormatException("Invalid host port")
            if (host.keyId != null && host.keyId !in keyIds) {
                throw BackupFormatException("Host references a missing SSH key")
            }
        }
        val hostsById = importableHosts.associateBy { it.id }
        importableHosts.forEach { host ->
            val jumpHostId = host.jumpHostId ?: return@forEach
            val jumpHost = hostsById[jumpHostId] ?: throw BackupFormatException("Host references a missing jump host")
            // This also rules out a host that is its own jump host.
            if (jumpHost.jumpHostId != null) throw BackupFormatException("Jump host has a jump host itself")
        }
    }

    /**
     * The saved key each backup key is, by exported id, which the hosts it adds use. An
     * earlier import may have saved the same key under several names, each with its own
     * hosts. Among the backup keys that hold one key and its saved copies, each backup key
     * takes its own copy, chosen so that as many of their hosts as can be are saved with the
     * copy they get; then so that most of those hosts have the very names, and most keys too.
     */
    private fun matchSavedKeys(
        backupKeys: List<BackupSshKey>,
        existingKeys: List<SshKey>,
        backupHosts: List<BackupHostProfile>,
        existingHosts: List<HostProfile>,
    ): Map<Long, SshKey> {
        val hostsByKey = backupHosts.groupBy { it.keyId }
        // Each part outweighs every smaller one summed over all the pairs.
        val nameWeight = backupKeys.size + 1L
        val hostWeight = (backupHosts.size + 1L) * nameWeight
        fun weight(backupKey: BackupSshKey, key: SshKey): Long {
            val hosts = hostsByKey[backupKey.id].orEmpty()
            val keyHosts = existingHosts.filter { it.keyId == key.id }
            // Every one of these hosts uses a copy of the key, so only the rest of them can differ.
            val saved = matchHosts(hosts, keyHosts) { _, _ -> true }.count { it >= 0 }
            val exact = matchHosts(hosts, keyHosts, exactNamesOnly = true) { _, _ -> true }.count { it >= 0 }
            return saved * hostWeight + exact * nameWeight + if (key.name == backupKey.name) 1 else 0
        }
        val matches = mutableMapOf<Long, SshKey>()
        backupKeys.groupBy { it.content() }.values.forEach { group ->
            val copies = existingKeys.filter { it.sameContentAs(group.first()) }
            if (copies.isEmpty()) return@forEach
            val weights = group.map { backupKey -> LongArray(copies.size) { weight(backupKey, copies[it]) } }
            val assignment = maxWeightAssignment(weights)
            group.forEachIndexed { index, backupKey ->
                // More backup keys than saved copies: the rest share their best one rather than
                // save the key again.
                val copy = assignment[index].takeIf { it >= 0 } ?: weights[index].indices.maxBy { weights[index][it] }
                matches[backupKey.id] = copies[copy]
            }
        }
        return matches
    }

    /**
     * The saved host each of [backupHosts] is, by index into [existingHosts], or -1: each
     * saved host stands for one backup host at most, one with exactly its name first. A
     * saved host can be a backup host only if [sameKey] says it uses the backup host's key.
     */
    private fun matchHosts(
        backupHosts: List<BackupHostProfile>,
        existingHosts: List<HostProfile>,
        exactNamesOnly: Boolean = false,
        sameKey: (BackupHostProfile, HostProfile) -> Boolean,
    ): IntArray {
        val edges = backupHosts.map { backupHost ->
            existingHosts.indices.filter {
                existingHosts[it].sameAs(backupHost) &&
                    sameKey(backupHost, existingHosts[it])
            }
        }
        val exactEdges = edges.mapIndexed { index, candidates ->
            candidates.filter { existingHosts[it].name == backupHosts[index].name.trim() }
        }
        val match = IntArray(backupHosts.size) { -1 }
        growMatching(match, existingHosts.size, exactEdges)
        if (!exactNamesOnly) growMatching(match, existingHosts.size, edges)
        return match
    }

    private fun BackupSshKey.content() = listOf(algorithm, privateKeyPem, publicKeyOpenSsh, createdAtEpochMs)

    /**
     * Whether this is the key [backupKey] holds, whatever it's called now: an earlier
     * import may have renamed it to avoid a clash, and the user may have renamed it since.
     */
    private fun SshKey.sameContentAs(backupKey: BackupSshKey): Boolean = algorithm == backupKey.algorithm &&
        privateKeyPem == backupKey.privateKeyPem &&
        publicKeyOpenSsh == backupKey.publicKeyOpenSsh &&
        createdAtEpochMs == backupKey.createdAtEpochMs

    /**
     * Whether this host connects the way [backupHost] does, but for the key and the jump host,
     * which the caller compares. Where the list shows a host and when it last connected don't make it another
     * host, nor does the `-2` an earlier import of [backupHost] added to its name.
     */
    private fun HostProfile.sameAs(backupHost: BackupHostProfile): Boolean = isNameOrCopyOf(name, backupHost.name) &&
        withoutKeyOrOrganization() ==
        backupHost.toEntity(idOverride = id, keyIdOverride = null).copy(name = name).withoutKeyOrOrganization()

    /** Whether [name] is [base] or a name [uniqueName] made from it, such as `base-2`. */
    private fun isNameOrCopyOf(name: String, base: String): Boolean {
        val trimmed = base.trim()
        if (name == trimmed) return true
        if (!name.startsWith("$trimmed-")) return false
        val suffix = name.substring(trimmed.length + 1)
        return suffix.toIntOrNull()?.let { it >= 2 && it.toString() == suffix } == true
    }

    private fun HostProfile.withoutKeyOrOrganization(): HostProfile =
        copy(keyId = null, jumpHostId = null, groupName = "", favorite = false, lastConnectedAtEpochMs = 0L)
}

data class BackupImportPlan(
    val keyActions: List<KeyImportAction>,
    val hostActions: List<HostImportAction>,
    /** Hosts left out because an identical host is already saved. */
    val skippedHostCount: Int = 0,
) {
    val keyInsertCount: Int get() = keyActions.count { it is KeyImportAction.Insert }
    val keyReuseCount: Int get() = keyActions.count { it is KeyImportAction.Reuse }
    val renamedKeyCount: Int get() = keyActions.count { it is KeyImportAction.Insert && it.renamed }
    val renamedHostCount: Int get() = hostActions.count { it.renamed }
}

sealed interface KeyImportAction {
    val exportedId: Long

    data class Reuse(override val exportedId: Long, val localId: Long, val name: String) : KeyImportAction

    data class Insert(override val exportedId: Long, val key: SshKey, val renamed: Boolean) : KeyImportAction
}

data class HostImportAction(
    val exportedId: Long,
    val host: HostProfile,
    val keyActionIndex: Int?,
    val renamed: Boolean,
    /** The jump host this import adds too, by exported id; [host] already names one that was saved before. */
    val newJumpHostExportedId: Long? = null,
)

private sealed interface KeyReference {
    data class Existing(val localId: Long) : KeyReference
    data class Insert(val actionIndex: Int) : KeyReference
}
