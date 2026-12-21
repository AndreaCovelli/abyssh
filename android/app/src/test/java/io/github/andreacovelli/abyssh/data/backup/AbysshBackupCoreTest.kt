package io.github.andreacovelli.abyssh.data.backup

import io.github.andreacovelli.abyssh.model.AuthMethod
import io.github.andreacovelli.abyssh.model.DEFAULT_KEEPALIVE_INTERVAL_SECONDS
import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.MultiplexerType
import io.github.andreacovelli.abyssh.model.SshKey
import io.github.andreacovelli.abyssh.model.Transport
import io.github.andreacovelli.abyssh.service.backup.AbysshBackupCodec
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AbysshBackupCoreTest {
    @Test
    fun payloadEncodeRejectsOversizedStrings() {
        val oversizedName = "x".repeat((4 * 1024 * 1024) + 1)
        val payload = samplePayload().copy(
            keys = listOf(BackupSshKey.fromEntity(sampleKey(name = oversizedName))),
        )

        assertThrows(BackupFormatException::class.java) {
            AbysshBackupCodec.encodePayload(payload)
        }
    }

    @Test
    fun importPlanReusesIdenticalKeysAndRenamesConflictingKeys() {
        val existing = sampleKey(id = 50L, name = "main")
        val conflicting = sampleKey(id = 1L, name = "main", privateKeyPem = "DIFFERENT")
        val identical = BackupSshKey.fromEntity(existing.copy(id = 2L))
        val payload = BackupPayload(
            keys = listOf(identical, BackupSshKey.fromEntity(conflicting)),
            hosts = emptyList(),
        )

        val plan = AbysshBackupImportPlanner.planImport(
            payload = payload,
            existingKeys = listOf(existing),
            existingHosts = emptyList(),
        )

        assertEquals(1, plan.keyReuseCount)
        assertEquals(1, plan.keyInsertCount)
        val insert = plan.keyActions.filterIsInstance<KeyImportAction.Insert>().single()
        assertEquals("main-2", insert.key.name)
        assertEquals(0L, insert.key.id)
        assertTrue(insert.renamed)
    }

    @Test
    fun importPlanNeverPreservesExportedPrimaryKeys() {
        val payload = BackupPayload(
            keys = listOf(BackupSshKey.fromEntity(sampleKey(id = 10L, name = "new", privateKeyPem = "OTHER"))),
            hosts = listOf(BackupHostProfile.fromEntity(sampleHost(id = 10L, keyId = 10L))),
        )

        val plan = AbysshBackupImportPlanner.planImport(
            payload = payload,
            existingKeys = listOf(sampleKey(id = 10L, name = "local")),
            existingHosts = listOf(sampleHost(id = 10L, name = "local-host", keyId = null)),
        )

        val insertKey = plan.keyActions.filterIsInstance<KeyImportAction.Insert>().single()
        val insertHost = plan.hostActions.single()
        assertEquals(0L, insertKey.key.id)
        assertEquals(0L, insertHost.host.id)
        assertEquals("new", insertKey.key.name)
        assertEquals("server", insertHost.host.name)
    }

    @Test
    fun importPlanRemapsHostsToReusedLocalKeyIds() {
        val existing = sampleKey(id = 77L, name = "main")
        val payload = BackupPayload(
            keys = listOf(BackupSshKey.fromEntity(existing.copy(id = 1L))),
            hosts = listOf(BackupHostProfile.fromEntity(sampleHost(id = 2L, keyId = 1L))),
        )

        val plan = AbysshBackupImportPlanner.planImport(
            payload = payload,
            existingKeys = listOf(existing),
            existingHosts = emptyList(),
        )

        assertEquals(77L, plan.hostActions.single().host.keyId)
        assertNull(plan.hostActions.single().keyActionIndex)
    }

    @Test
    fun importPlanTracksInsertedKeyForDeferredHostRemap() {
        val payload = BackupPayload(
            keys = listOf(BackupSshKey.fromEntity(sampleKey(id = 1L, name = "main"))),
            hosts = listOf(BackupHostProfile.fromEntity(sampleHost(id = 2L, keyId = 1L))),
        )

        val plan = AbysshBackupImportPlanner.planImport(
            payload = payload,
            existingKeys = emptyList(),
            existingHosts = emptyList(),
        )

        assertNull(plan.hostActions.single().host.keyId)
        assertEquals(0, plan.hostActions.single().keyActionIndex)
    }

    @Test
    fun importPlanSkipsHostsAlreadySaved() {
        val localKey = sampleKey(id = 77L, name = "main")
        val saved = sampleHost(id = 9L, keyId = 77L)
        val payload = BackupPayload(
            keys = listOf(BackupSshKey.fromEntity(localKey.copy(id = 1L))),
            hosts = listOf(
                BackupHostProfile.fromEntity(sampleHost(id = 2L, keyId = 1L)),
                BackupHostProfile.fromEntity(sampleHost(id = 3L, keyId = 1L).copy(port = 22)),
            ),
        )

        val plan = AbysshBackupImportPlanner.planImport(
            payload = payload,
            existingKeys = listOf(localKey),
            existingHosts = listOf(saved),
        )

        assertEquals(1, plan.skippedHostCount)
        val added = plan.hostActions.single()
        assertEquals(22, added.host.port)
        assertEquals("server-2", added.host.name)
    }

    @Test
    fun importPlanKeepsHostsWhoseKeyIsNew() {
        val payload = BackupPayload(
            keys = listOf(BackupSshKey.fromEntity(sampleKey(id = 1L, name = "other"))),
            hosts = listOf(BackupHostProfile.fromEntity(sampleHost(id = 2L, keyId = 1L))),
        )

        val plan = AbysshBackupImportPlanner.planImport(
            payload = payload,
            existingKeys = emptyList(),
            existingHosts = listOf(sampleHost(id = 9L, keyId = null)),
        )

        assertEquals(0, plan.skippedHostCount)
        assertEquals(1, plan.hostActions.size)
    }

    @Test
    fun keyWithoutPublicKeyRoundTrips() {
        // An imported key whose public half couldn't be derived is saved with none.
        val key = sampleKey().copy(publicKeyOpenSsh = "")
        val payload = BackupPayload(
            keys = listOf(BackupSshKey.fromEntity(key)),
            hosts = listOf(BackupHostProfile.fromEntity(sampleHost(keyId = key.id))),
        )

        val restored = AbysshBackupCodec.decodePayload(AbysshBackupCodec.encodePayload(payload))
        val plan = AbysshBackupImportPlanner.planImport(
            restored,
            existingKeys = emptyList(),
            existingHosts = emptyList(),
        )

        assertEquals("", plan.keyActions.filterIsInstance<KeyImportAction.Insert>().single().key.publicKeyOpenSsh)
        assertEquals(1, plan.hostActions.size)
    }

    @Test
    fun importingTheSameBackupAgainAfterNameClashesAddsNothing() {
        val payload = BackupPayload(
            keys = listOf(BackupSshKey.fromEntity(sampleKey(id = 1L, name = "work"))),
            hosts = listOf(
                BackupHostProfile.fromEntity(sampleHost(id = 2L, name = "server", keyId = 1L)),
                BackupHostProfile.fromEntity(sampleHost(id = 3L, name = "plain", keyId = null)),
            ),
        )
        val clashingKey = sampleKey(id = 10L, name = "work", privateKeyPem = "OTHER")
        val clashingHosts = listOf(
            sampleHost(id = 20L, name = "server", keyId = 10L),
            sampleHost(id = 21L, name = "plain", keyId = null).copy(port = 22),
        )

        val first = AbysshBackupImportPlanner.planImport(payload, listOf(clashingKey), clashingHosts)
        val firstKey = first.keyActions.filterIsInstance<KeyImportAction.Insert>().single().key
        assertEquals("work-2", firstKey.name)
        assertEquals(listOf("server-2", "plain-2"), first.hostActions.map { it.host.name })

        // What the first import saved, with the ids the database gave it.
        val savedKey = firstKey.copy(id = 11L)
        val savedHosts = first.hostActions.mapIndexed { index, action ->
            action.host.copy(id = 30L + index, keyId = action.host.keyId ?: action.keyActionIndex?.let { savedKey.id })
        }
        val second = AbysshBackupImportPlanner.planImport(
            payload,
            existingKeys = listOf(clashingKey, savedKey),
            existingHosts = clashingHosts + savedHosts,
        )

        assertEquals(0, second.keyInsertCount)
        assertEquals(11L, second.keyActions.filterIsInstance<KeyImportAction.Reuse>().single().localId)
        assertTrue(second.hostActions.isEmpty())
        assertEquals(2, second.skippedHostCount)
    }

    @Test
    fun importPlanKeepsHostsOnTheirOwnCopyOfARepeatedKey() {
        // An earlier import saved one key twice, each copy with its own host.
        val keys = listOf(sampleKey(id = 1L, name = "main"), sampleKey(id = 2L, name = "main-2"))
        val hosts = listOf(
            sampleHost(id = 3L, name = "server", keyId = 1L),
            sampleHost(id = 4L, name = "server-2", keyId = 2L),
        )
        val payload = BackupPayload(
            keys = keys.map(BackupSshKey::fromEntity),
            hosts = hosts.map(BackupHostProfile::fromEntity),
        )

        val plan = AbysshBackupImportPlanner.planImport(payload, existingKeys = keys, existingHosts = hosts)

        assertEquals(listOf(1L, 2L), plan.keyActions.map { (it as KeyImportAction.Reuse).localId })
        assertTrue(plan.hostActions.isEmpty())
        assertEquals(2, plan.skippedHostCount)
    }

    @Test
    fun importingTwiceKeepsEachHostOnItsCopyOfARepeatedKey() {
        // The backup holds one key under two names, and an unrelated key here has the first.
        val payload = BackupPayload(
            keys = listOf(sampleKey(id = 1L, name = "work"), sampleKey(id = 2L, name = "work-2"))
                .map(BackupSshKey::fromEntity),
            hosts = listOf(sampleHost(id = 3L, name = "a", keyId = 1L), sampleHost(id = 4L, name = "b", keyId = 2L))
                .map(BackupHostProfile::fromEntity),
        )
        val unrelated = sampleKey(id = 10L, name = "work", privateKeyPem = "OTHER")

        val first = AbysshBackupImportPlanner.planImport(payload, listOf(unrelated), emptyList())
        val inserted = first.keyActions.map { (it as KeyImportAction.Insert).key }
        assertEquals(listOf("work-2", "work-2-2"), inserted.map { it.name })

        // What the first import saved, with the ids the database gave it.
        val savedKeys = inserted.mapIndexed { index, key -> key.copy(id = 11L + index) }
        val savedHosts = first.hostActions.mapIndexed { index, action ->
            action.host.copy(id = 30L + index, keyId = savedKeys[checkNotNull(action.keyActionIndex)].id)
        }
        val second = AbysshBackupImportPlanner.planImport(payload, listOf(unrelated) + savedKeys, savedHosts)

        assertEquals(listOf(11L, 12L), second.keyActions.map { (it as KeyImportAction.Reuse).localId })
        assertTrue(second.hostActions.isEmpty())
        assertEquals(2, second.skippedHostCount)
    }

    @Test
    fun importingTwiceKeepsOverlappingKeyAndHostNames() {
        // server-3 also reads as a copy of server, and work-2 as a copy of work.
        val payload = BackupPayload(
            keys = listOf(sampleKey(id = 1L, name = "work"), sampleKey(id = 2L, name = "work-2"))
                .map(BackupSshKey::fromEntity),
            hosts = listOf(
                sampleHost(id = 3L, name = "server", keyId = 1L),
                sampleHost(id = 4L, name = "server-3", keyId = 2L),
            ).map(BackupHostProfile::fromEntity),
        )
        val unrelatedKey = sampleKey(id = 10L, name = "work", privateKeyPem = "OTHER")
        val unrelatedHost = sampleHost(id = 20L, name = "server", keyId = 10L)

        val first = AbysshBackupImportPlanner.planImport(payload, listOf(unrelatedKey), listOf(unrelatedHost))
        assertEquals(listOf("server-2", "server-3"), first.hostActions.map { it.host.name })
        val (savedKeys, savedHosts) = afterImport(first, listOf(unrelatedKey), listOf(unrelatedHost))

        // In either order the saved copies are listed in.
        listOf(savedKeys, listOf(unrelatedKey) + savedKeys.drop(1).reversed()).forEach { keys ->
            val second = AbysshBackupImportPlanner.planImport(payload, keys, savedHosts)
            assertEquals(listOf(11L, 12L), second.keyActions.map { (it as KeyImportAction.Reuse).localId })
            assertTrue(second.hostActions.isEmpty())
            assertEquals(2, second.skippedHostCount)
        }
    }

    @Test
    fun aSavedHostStandsForOneBackupHost() {
        // Two backup hosts alike but for their names; only server-3 is still saved.
        val payload = BackupPayload(
            keys = emptyList(),
            hosts = listOf(
                sampleHost(id = 3L, name = "server", keyId = null),
                sampleHost(id = 4L, name = "server-3", keyId = null),
            )
                .map(BackupHostProfile::fromEntity),
        )

        val plan = AbysshBackupImportPlanner.planImport(
            payload,
            existingKeys = emptyList(),
            existingHosts = listOf(sampleHost(id = 30L, name = "server-3", keyId = null)),
        )

        assertEquals(listOf("server"), plan.hostActions.map { it.host.name })
        assertEquals(1, plan.skippedHostCount)
    }

    @Test
    fun moreBackupCopiesOfAKeyThanSavedOnesImportOnce() {
        // The backup holds one key three times, and two copies of it are saved already.
        val payload = BackupPayload(
            keys = List(3) { index -> sampleKey(id = 1L + index, name = "work") }.map(BackupSshKey::fromEntity),
            hosts = listOf(
                sampleHost(id = 10L, name = "server-3", keyId = null).copy(port = 22),
                sampleHost(id = 11L, name = "server-2", keyId = 3L).copy(port = 22),
                sampleHost(id = 12L, name = "server", keyId = 1L),
            ).map(BackupHostProfile::fromEntity),
        )
        val keys = listOf(sampleKey(id = 100L, name = "a"), sampleKey(id = 101L, name = "work"))
        val hosts = listOf(sampleHost(id = 200L, name = "server", keyId = null))

        val first = AbysshBackupImportPlanner.planImport(payload, keys, hosts)
        assertEquals(0, first.keyInsertCount)
        val (savedKeys, savedHosts) = afterImport(first, keys, hosts)
        val second = AbysshBackupImportPlanner.planImport(payload, savedKeys, savedHosts)

        assertTrue(second.hostActions.isEmpty())
        assertEquals(3, second.skippedHostCount)
    }

    @Test
    fun importingAnyBackupTwiceAddsNothingTheSecondTime() {
        val random = Random(151)
        val keyNames = listOf("work", "work-2", "a")
        val hostNames = listOf("server", "server-2", "server-3", "db")
        repeat(5000) { round ->
            val backupKeys = List(1 + random.nextInt(4)) { index ->
                sampleKey(
                    id = 1L + index,
                    name = keyNames.random(random),
                    privateKeyPem = listOf("A", "B").random(random),
                )
            }
            val backupHosts = List(1 + random.nextInt(6)) { index ->
                sampleHost(
                    id = 10L + index,
                    name = hostNames.random(random),
                    keyId = (backupKeys.map { it.id } + null).random(random),
                ).copy(port = listOf(22, 2222).random(random))
            }
            val keys = List(random.nextInt(4)) { index ->
                sampleKey(
                    id = 100L + index,
                    name = keyNames.random(random),
                    privateKeyPem = listOf("A", "B", "C").random(random),
                )
            }
            val hosts = List(random.nextInt(4)) { index ->
                sampleHost(
                    id = 200L + index,
                    name = hostNames.random(random),
                    keyId = (keys.map { it.id } + null).random(random),
                ).copy(port = listOf(22, 2222).random(random))
            }
            val payload =
                BackupPayload(backupKeys.map(BackupSshKey::fromEntity), backupHosts.map(BackupHostProfile::fromEntity))

            val first = AbysshBackupImportPlanner.planImport(payload, keys, hosts)
            val (savedKeys, savedHosts) = afterImport(first, keys, hosts)
            val second = AbysshBackupImportPlanner.planImport(payload, savedKeys, savedHosts)

            assertEquals("round $round", 0, second.keyInsertCount)
            assertEquals("round $round", emptyList<String>(), second.hostActions.map { it.host.name })
        }
    }

    /** The keys and hosts saved after applying [plan] to [keys] and [hosts], with new ids after theirs. */
    private fun afterImport(
        plan: BackupImportPlan,
        keys: List<SshKey>,
        hosts: List<HostProfile>,
    ): Pair<List<SshKey>, List<HostProfile>> {
        var nextKeyId = (keys.maxOfOrNull { it.id } ?: 0L) + 1
        val insertedIds = mutableMapOf<Int, Long>()
        val addedKeys = plan.keyActions.mapIndexedNotNull { index, action ->
            (action as? KeyImportAction.Insert)?.key?.copy(id = nextKeyId++)?.also { insertedIds[index] = it.id }
        }
        var nextHostId = (hosts.maxOfOrNull { it.id } ?: 0L) + 1
        val addedHosts = plan.hostActions.map { action ->
            action.host.copy(
                id = nextHostId++,
                keyId = action.keyActionIndex?.let(insertedIds::getValue) ?: action.host.keyId,
            )
        }
        return (keys + addedKeys) to (hosts + addedHosts)
    }

    @Test
    fun importPlanDoesNotTakeAnotherNamedHostForACopy() {
        val payload = BackupPayload(
            keys = emptyList(),
            hosts = listOf(BackupHostProfile.fromEntity(sampleHost(name = "server", keyId = null))),
        )

        val plan = AbysshBackupImportPlanner.planImport(
            payload,
            existingKeys = emptyList(),
            existingHosts = listOf(
                sampleHost(id = 8L, name = "server-x", keyId = null),
                sampleHost(id = 9L, name = "server-02", keyId = null),
            ),
        )

        assertEquals("server", plan.hostActions.single().host.name)
    }

    @Test
    fun backupEntriesLeaveSecretsOutOfToString() {
        val text = samplePayload().toString()
        assertFalse(text.contains("PRIVATE KEY"))
        assertFalse(text.contains("saved-password"))
        assertFalse(text.contains("key-passphrase"))
        assertFalse(sampleHost().toString().contains("saved-password"))
        assertFalse(sampleKey().toString().contains("PRIVATE KEY"))
    }

    @Test
    fun passphraseIsNormalizedToNfc() {
        val decomposed = "cafe\u0301".toCharArray()
        assertEquals("caf\u00e9", String(AbysshBackupCodec.nfc(decomposed)))
    }

    @Test
    fun containerVersionReadsTheHeader() {
        assertEquals(2, AbysshBackupCodec.containerVersion(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 2, 9)))
        assertEquals(-1, AbysshBackupCodec.containerVersion(byteArrayOf(0, 0, 0)))
    }

    @Test
    fun importPlanRejectsMissingKeyReferences() {
        val payload = BackupPayload(
            keys = emptyList(),
            hosts = listOf(BackupHostProfile.fromEntity(sampleHost(id = 2L, keyId = 1L))),
        )

        assertThrows(BackupFormatException::class.java) {
            AbysshBackupImportPlanner.planImport(
                payload = payload,
                existingKeys = emptyList(),
                existingHosts = emptyList(),
            )
        }
    }

    @Test
    fun payloadDecodeRejectsUnknownEnums() {
        val payload = samplePayload().copy(
            hosts = listOf(BackupHostProfile.fromEntity(sampleHost(authMethod = AuthMethod.Key))),
        )
        val encoded = AbysshBackupCodec.encodePayload(payload)
        replaceLastAscii(encoded, "Key", "Bog")

        assertThrows(BackupFormatException::class.java) {
            AbysshBackupCodec.decodePayload(encoded)
        }
    }

    @Test
    fun payloadDecodeReadsMoshHostsFromOlderBackupsAsSsh() {
        val encoded = replaceStringField(AbysshBackupCodec.encodePayload(samplePayload()), "SSH", "Mosh")

        val decoded = AbysshBackupCodec.decodePayload(encoded)

        assertEquals(Transport.SSH, decoded.hosts.single().transport)
        assertEquals("server", decoded.hosts.single().name)
    }

    @Test
    fun payloadV2PreservesMultiplexerWithStableLowercaseId() {
        val encoded = AbysshBackupCodec.encodePayload(samplePayload())
        val encodedText = String(encoded, Charsets.ISO_8859_1)
        val decoded = AbysshBackupCodec.decodePayload(encoded)

        assertTrue(encodedText.contains("tmux"))
        assertFalse(encodedText.contains("Tmux"))
        assertEquals(MultiplexerType.Tmux, decoded.hosts.single().multiplexer)
    }

    @Test
    fun payloadV2ReadsLegacyEnumMultiplexerName() {
        val encoded = AbysshBackupCodec.encodePayload(samplePayload())
        replaceLastAscii(encoded, "tmux", "Tmux")

        val decoded = AbysshBackupCodec.decodePayload(encoded)

        assertEquals(MultiplexerType.Tmux, decoded.hosts.single().multiplexer)
    }

    @Test
    fun payloadV3PreservesTmuxControlMode() {
        val payload = samplePayload(tmuxControlMode = true)

        val decoded = AbysshBackupCodec.decodePayload(AbysshBackupCodec.encodePayload(payload))

        assertEquals(payload, decoded)
        assertTrue(decoded.hosts.single().tmuxControlMode)
    }

    @Test
    fun payloadV4PreservesChooseSessionOnConnect() {
        val payload = samplePayload(chooseSessionOnConnect = true)

        val decoded = AbysshBackupCodec.decodePayload(AbysshBackupCodec.encodePayload(payload))

        assertEquals(payload, decoded)
        assertTrue(decoded.hosts.single().chooseSessionOnConnect)
    }

    @Test
    fun payloadV5PreservesKeepaliveInterval() {
        val payload = samplePayload(keepaliveIntervalSeconds = 0)

        val decoded = AbysshBackupCodec.decodePayload(AbysshBackupCodec.encodePayload(payload))

        assertEquals(payload, decoded)
        assertEquals(0, decoded.hosts.single().keepaliveIntervalSeconds)
    }

    @Test
    fun payloadV4DefaultsKeepaliveInterval() {
        val v5 = AbysshBackupCodec.encodePayload(
            samplePayload(chooseSessionOnConnect = true, keepaliveIntervalSeconds = 0),
        )
        writeIntAt(v5, offset = Int.SIZE_BYTES, value = 4)
        val v4 = v5.copyOf(v5.size - V7_FIELDS_SIZE - V6_FIELDS_SIZE - V5_FIELDS_SIZE)

        val decoded = AbysshBackupCodec.decodePayload(v4)

        assertTrue(decoded.hosts.single().chooseSessionOnConnect)
        assertEquals(DEFAULT_KEEPALIVE_INTERVAL_SECONDS, decoded.hosts.single().keepaliveIntervalSeconds)
    }

    @Test
    fun payloadDecodeRejectsNegativeKeepaliveInterval() {
        val bytes = AbysshBackupCodec.encodePayload(samplePayload())
        writeIntAt(bytes, offset = bytes.size - V7_FIELDS_SIZE - V6_FIELDS_SIZE - Int.SIZE_BYTES, value = -1)

        assertThrows(BackupFormatException::class.java) {
            AbysshBackupCodec.decodePayload(bytes)
        }
    }

    @Test
    fun payloadV3DefaultsChooseSessionOnConnectToOff() {
        val v5 = AbysshBackupCodec.encodePayload(samplePayload(tmuxControlMode = true, chooseSessionOnConnect = true))
        writeIntAt(v5, offset = Int.SIZE_BYTES, value = 3)
        val v3 = v5.copyOf(v5.size - V7_FIELDS_SIZE - V6_FIELDS_SIZE - V5_FIELDS_SIZE - ENCODED_BOOLEAN_SIZE)

        val decoded = AbysshBackupCodec.decodePayload(v3)

        assertTrue(decoded.hosts.single().tmuxControlMode)
        assertFalse(decoded.hosts.single().chooseSessionOnConnect)
    }

    @Test
    fun payloadV2DefaultsTmuxControlModeToOff() {
        val v5 = AbysshBackupCodec.encodePayload(samplePayload(tmuxControlMode = true))
        writeIntAt(v5, offset = Int.SIZE_BYTES, value = 2)
        val v2 = v5.copyOf(v5.size - V7_FIELDS_SIZE - V6_FIELDS_SIZE - V5_FIELDS_SIZE - 2 * ENCODED_BOOLEAN_SIZE)

        val decoded = AbysshBackupCodec.decodePayload(v2)

        assertEquals(MultiplexerType.Tmux, decoded.hosts.single().multiplexer)
        assertFalse(decoded.hosts.single().tmuxControlMode)
    }

    @Test
    fun payloadV1DefaultsMultiplexerToNull() {
        val v5 = AbysshBackupCodec.encodePayload(samplePayload())
        writeIntAt(v5, offset = Int.SIZE_BYTES, value = 1)
        val v1 = v5.copyOf(
            v5.size - V7_FIELDS_SIZE - V6_FIELDS_SIZE - V5_FIELDS_SIZE - 2 * ENCODED_BOOLEAN_SIZE -
                encodedNullableStringSize(MultiplexerType.Tmux.id),
        )

        val decoded = AbysshBackupCodec.decodePayload(v1)

        assertNull(decoded.hosts.single().multiplexer)
        assertEquals("echo hello", decoded.hosts.single().postConnectCommand)
    }

    @Test
    fun payloadV6PreservesGroupAndFavorite() {
        val host = sampleHost(keyId = null).copy(groupName = "Work", favorite = true)
        val payload = BackupPayload(keys = emptyList(), hosts = listOf(BackupHostProfile.fromEntity(host)))

        val decoded = AbysshBackupCodec.decodePayload(AbysshBackupCodec.encodePayload(payload)).hosts.single()

        assertEquals("Work", decoded.groupName)
        assertTrue(decoded.favorite)
    }

    @Test
    fun payloadV5DefaultsGroupAndFavorite() {
        val decoded = AbysshBackupCodec.decodePayload(
            asVersion(5, samplePayload(keepaliveIntervalSeconds = 0)),
        ).hosts.single()

        assertEquals("", decoded.groupName)
        assertFalse(decoded.favorite)
        assertEquals(0, decoded.keepaliveIntervalSeconds)
    }

    @Test
    fun backupsLeaveOutWhenAHostLastConnected() {
        val host = BackupHostProfile.fromEntity(sampleHost().copy(lastConnectedAtEpochMs = 123L))

        assertEquals(0L, host.toEntity().lastConnectedAtEpochMs)
    }

    @Test
    fun importPlanSkipsASavedHostWhoseOrganizationDiffers() {
        val localKey = sampleKey(id = 77L)
        val saved = sampleHost(
            id = 9L,
            keyId = 77L,
        ).copy(groupName = "Work", favorite = true, lastConnectedAtEpochMs = 123L)
        val payload = BackupPayload(
            keys = listOf(BackupSshKey.fromEntity(localKey.copy(id = 1L))),
            hosts = listOf(BackupHostProfile.fromEntity(sampleHost(keyId = 1L))),
        )

        val plan = AbysshBackupImportPlanner.planImport(
            payload,
            existingKeys = listOf(localKey),
            existingHosts = listOf(saved),
        )

        assertEquals(1, plan.skippedHostCount)
        assertTrue(plan.hostActions.isEmpty())
    }

    @Test
    fun importPlanAcceptsHostsThatStillNeedSetup() {
        val host = sampleHost(keyId = null).copy(username = "")
        val payload = BackupPayload(keys = emptyList(), hosts = listOf(BackupHostProfile.fromEntity(host)))

        val plan = AbysshBackupImportPlanner.planImport(
            payload,
            existingKeys = emptyList(),
            existingHosts = emptyList(),
        )

        assertEquals(1, plan.hostActions.size)
    }

    @Test
    fun payloadDecodeRejectsMalformedBytes() {
        assertThrows(BackupFormatException::class.java) {
            AbysshBackupCodec.decodePayload(byteArrayOf(1, 2, 3))
        }
    }

    /**
     * [payload], whose one host has the default group and favourite, encoded as the older
     * [version]: without those fields, which come last.
     */
    private fun asVersion(version: Int, payload: BackupPayload): ByteArray {
        val encoded = AbysshBackupCodec.encodePayload(payload)
        writeIntAt(encoded, offset = Int.SIZE_BYTES, value = version)
        return encoded.copyOf(encoded.size - V7_FIELDS_SIZE - V6_FIELDS_SIZE)
    }

    private fun encodedNullableStringSize(value: String): Int =
        1 + Int.SIZE_BYTES + value.toByteArray(Charsets.UTF_8).size

    /** [bytes] with the one length-prefixed string field holding [oldValue] holding [newValue]. */
    private fun replaceStringField(bytes: ByteArray, oldValue: String, newValue: String): ByteArray {
        fun field(value: String): ByteArray {
            val text = value.toByteArray(Charsets.UTF_8)
            return ByteArray(Int.SIZE_BYTES).also { writeIntAt(it, offset = 0, value = text.size) } + text
        }
        val old = field(oldValue)
        val matches = (0..bytes.size - old.size).filter { index -> old.indices.all { bytes[index + it] == old[it] } }
        val index = matches.single()
        return bytes.copyOfRange(0, index) + field(newValue) + bytes.copyOfRange(index + old.size, bytes.size)
    }

    private fun replaceLastAscii(bytes: ByteArray, oldValue: String, newValue: String) {
        val oldBytes = oldValue.toByteArray(Charsets.UTF_8)
        val newBytes = newValue.toByteArray(Charsets.UTF_8)
        require(oldBytes.size == newBytes.size)
        var matchIndex = -1
        for (index in 0..bytes.size - oldBytes.size) {
            if (oldBytes.indices.all { offset -> bytes[index + offset] == oldBytes[offset] }) {
                matchIndex = index
            }
        }
        require(matchIndex >= 0)
        newBytes.copyInto(bytes, destinationOffset = matchIndex)
    }
}
