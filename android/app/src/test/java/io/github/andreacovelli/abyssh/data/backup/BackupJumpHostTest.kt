package io.github.andreacovelli.abyssh.data.backup

import io.github.andreacovelli.abyssh.service.backup.AbysshBackupCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class BackupJumpHostTest {
    @Test
    fun payloadV7PreservesTheJumpHost() {
        val hosts = listOf(
            sampleHost(id = 2L, keyId = null).copy(jumpHostId = 3L),
            sampleHost(id = 3L, name = "bastion", keyId = null),
        )
        val payload = BackupPayload(keys = emptyList(), hosts = hosts.map(BackupHostProfile::fromEntity))

        val decoded = AbysshBackupCodec.decodePayload(AbysshBackupCodec.encodePayload(payload))

        assertEquals(listOf(3L, null), decoded.hosts.map { it.jumpHostId })
    }

    @Test
    fun payloadV6DefaultsTheJumpHostToNone() {
        val v7 = AbysshBackupCodec.encodePayload(samplePayload())
        writeIntAt(v7, offset = Int.SIZE_BYTES, value = 6)

        assertNull(AbysshBackupCodec.decodePayload(v7.copyOf(v7.size - V7_FIELDS_SIZE)).hosts.single().jumpHostId)
    }

    @Test
    fun importPlanRejectsMissingAndChainedJumpHosts() {
        fun plan(vararg jumpHosts: Pair<Long, Long?>) = AbysshBackupImportPlanner.planImport(
            BackupPayload(
                keys = emptyList(),
                hosts = jumpHosts.map { (id, jumpHostId) ->
                    BackupHostProfile.fromEntity(
                        sampleHost(id = id, name = "h$id", keyId = null),
                    ).copy(jumpHostId = jumpHostId)
                },
            ),
            existingKeys = emptyList(),
            existingHosts = emptyList(),
        )
        assertThrows(BackupFormatException::class.java) { plan(1L to 2L) }
        assertThrows(BackupFormatException::class.java) { plan(1L to 1L) }
        assertThrows(BackupFormatException::class.java) { plan(1L to 2L, 2L to 3L, 3L to null) }
        assertEquals(2, plan(1L to 2L, 2L to null).hostActions.size)
    }

    @Test
    fun importPlanTellsHostsApartByTheirJumpHost() {
        val savedJump = sampleHost(id = 8L, name = "site-a", keyId = null)
        val saved = sampleHost(id = 9L, name = "router", keyId = null).copy(host = "192.168.1.1", jumpHostId = 8L)
        val payload = BackupPayload(
            keys = emptyList(),
            hosts = listOf(
                savedJump.copy(id = 1L, name = "site-b", host = "b.example.com"),
                saved.copy(id = 2L, jumpHostId = 1L),
            ).map(BackupHostProfile::fromEntity),
        )

        val plan = AbysshBackupImportPlanner.planImport(payload, emptyList(), listOf(savedJump, saved))

        assertEquals(listOf("site-b", "router-2"), plan.hostActions.map { it.host.name })
        assertEquals(listOf(null, 1L), plan.hostActions.map { it.newJumpHostExportedId })
    }
}
