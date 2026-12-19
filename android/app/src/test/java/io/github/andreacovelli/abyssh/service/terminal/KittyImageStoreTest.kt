package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.data.secure.SecretBox
import java.io.File
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KittyImageStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val box = SecretBox(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
    private var time = 1_800_000_000_000L
    private val data = "sensitive terminal image".toByteArray()
    private val plain = "1-session-plain-"
    private val pane = "1-session-pane42-"
    private val other = "2-session-plain-"

    private fun store(bytes: Long = 1024, total: Long = 4096, count: Int = 256) =
        KittyImageStore(folder.root, bytes, total, count, { time }) { box }

    private fun KittyImageStore.save(prefix: String, key: Long) {
        time += 1000
        update(prefix, emptySet(), setOf(key)) { data }
        flush()
    }

    private fun KittyImageStore.read(prefix: String): Set<Long> {
        val records = mutableMapOf<Long, ByteArray>()
        restore(prefix) { key, bytes ->
            records[key] = bytes
            true
        }
        records.values.forEach { assertArrayEquals(data, it) }
        return records.keys
    }

    @Test
    fun recordsSurviveRestartAndAreAuthenticatedForOnlyOnePaneAndImage() {
        store().save(plain, 1)
        val file = File(folder.root, plain + "1.1")
        assertFalse(file.readText().contains(data.decodeToString()))
        file.copyTo(File(folder.root, plain + "2.1"))
        file.copyTo(File(folder.root, pane + "1.1"))
        assertTrue(store().read(pane).isEmpty())
        assertEquals(setOf(1L), store().read(plain))
        file.writeBytes(file.readBytes().dropLast(1).toByteArray())
        assertTrue(store().read(plain).isEmpty())
        assertFalse(file.exists())
    }

    @Test
    fun expiredRecordsDisappearAndReattachingRenewsTheLifetime() {
        store().save(plain, 1)
        store().save(pane, 1)
        time += TimeUnit.DAYS.toMillis(6)
        assertEquals(setOf(1L), store().read(plain))
        time += TimeUnit.DAYS.toMillis(2)
        assertTrue(store().read(pane).isEmpty())
        assertEquals(setOf(1L), store().read(plain))
    }

    @Test
    fun closingALongLivedTabStartsTheInactivityPeriodAtClose() {
        val cache = store()
        cache.save(plain, 1)
        time += TimeUnit.DAYS.toMillis(6)
        cache.touch(plain)
        cache.flush()
        time += TimeUnit.DAYS.toMillis(6)
        assertEquals(setOf(1L), store().read(plain))
    }

    @Test
    fun entryAndByteLimitsEvictTheOldestRecordsAcrossRestarts() {
        val size = data.size + 28L
        val cache = store(bytes = 2 * size, total = 3 * size)
        for (i in 1L..3L) cache.save(plain, i)
        cache.save(pane, 4)
        cache.save(other, 5)
        assertEquals(setOf(3L), cache.read(plain))
        assertEquals(setOf(4L), cache.read(pane))
        assertEquals(setOf(5L), cache.read(other))
        store(count = 1).save(plain, 6)
        assertEquals(setOf(6L), store().read(plain))
        store(bytes = size - 1).save(plain, 7)
        assertTrue(store().read(plain).isEmpty())
    }

    @Test
    fun explicitDeletionAndFailedReplacementCannotResurrectAnOldImage() {
        val cache = store()
        cache.save(plain, 1)
        cache.save(plain, 2)
        cache.update(plain, setOf(1L), setOf(2L)) { null }
        assertTrue(store().read(plain).isEmpty())
    }

    @Test
    fun interruptedReplacementDoesNotRestoreThePreviousImage() {
        store().save(plain, 1)
        File(folder.root, plain + "1.1.new").writeBytes(byteArrayOf(1))
        assertTrue(store().read(plain).isEmpty())
        assertTrue(folder.root.listFiles().isNullOrEmpty())
    }

    @Test
    fun deletingASessionOrHostRejectsLateWritesFromOpenTabs() {
        val cache = store()
        cache.save(plain, 1)
        cache.save(pane, 1)
        cache.save(other, 1)
        cache.forget("1-session-")
        cache.save(pane, 2)
        assertTrue(store().read(plain).isEmpty())
        assertTrue(store().read(pane).isEmpty())
        assertEquals(setOf(1L), store().read(other))
        cache.forget("2-")
        cache.save(other, 2)
        assertTrue(store().read(other).isEmpty())
    }

    @Test
    fun keyAndImportFailuresLeaveRecordsAvailableForRetry() {
        store().save(plain, 1)
        val locked = KittyImageStore(folder.root, now = { time }) { throw ProviderException("unavailable") }
        assertTrue(locked.read(plain).isEmpty())
        store().restore(plain) { _, _ -> false }
        assertEquals(setOf(1L), store().read(plain))
    }

    @Test
    fun oneBurstHasStableTransmissionOrderDespiteTiedTimestampsAndReplacements() {
        val cache = store()
        cache.update(plain, emptySet(), linkedSetOf(50L, 3L, 11L)) { data }
        assertEquals(listOf(50L, 3L, 11L), store().read(plain).toList())
        cache.update(plain, emptySet(), setOf(50L), emptySet()) { data }
        assertEquals(listOf(50L, 3L, 11L), store().read(plain).toList())
        cache.update(plain, emptySet(), setOf(50L)) { data }
        assertEquals(listOf(3L, 11L, 50L), store().read(plain).toList())
    }

    @Test
    fun plaintextExportStaysOnTheCallerWhileWritesRunInTheBackground() {
        val caller = Thread.currentThread()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cache = KittyImageStore(folder.root, now = { time }) {
            entered.countDown()
            check(Thread.currentThread() !== caller)
            check(release.await(5, TimeUnit.SECONDS))
            box
        }
        try {
            cache.update(plain, emptySet(), setOf(1L)) {
                assertEquals(caller, Thread.currentThread())
                data
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        assertEquals(setOf(1L), store().read(plain))
    }

    @Test
    fun aBurstNeverWritesPastTheBudgetAndWindowsShareOneAllowance() {
        val size = data.size + 28L
        val beforeWrite = mutableListOf<Long>()
        val cache = KittyImageStore(folder.root, 2 * size, 3 * size, 2, { time }) {
            beforeWrite += folder.root.listFiles().orEmpty().sumOf { it.length() }
            box
        }
        val first = plain + "w1-"
        val next = plain + "w2-"
        cache.update(first, emptySet(), (1L..8L).toSet()) { data }
        cache.flush()
        assertTrue(beforeWrite.all { it <= 2 * size })
        assertEquals(setOf(7L, 8L), store().read(first))
        cache.save(next, 8)
        assertEquals(setOf(8L), store().read(first))
        assertEquals(setOf(8L), store().read(next))
    }

    @Test
    fun anUnverifiedDeleteInvalidatesOnlyCandidateTerminalsAndAllowsFreshImages() {
        val cache = store()
        cache.save(plain, 1)
        cache.save(pane, 1)
        cache.save(other, 1)
        cache.invalidate("1-", "-plain-")
        assertTrue(cache.read(plain).isEmpty())
        assertEquals(setOf(1L), cache.read(pane))
        assertEquals(setOf(1L), cache.read(other))
        cache.save(plain, 2)
        assertEquals(setOf(2L), cache.read(plain))
    }

    @Test
    fun confirmedSessionEndPurgesOnlyTheMissingSessionOnThatSocket() {
        val cache = store()
        cache.save("1-host-socket-a-plain-w1-", 1)
        cache.save("1-host-socket-b-pane3-", 1)
        cache.save("1-host-other-b-pane3-", 1)
        cache.save("0-other-plain-w1-", 1)
        cache.retainSessions("1-host-socket-", setOf("1-host-socket-a-"))
        assertTrue(cache.read("1-host-socket-b-pane3-").isEmpty())
        assertEquals(setOf(1L), cache.read("1-host-socket-a-plain-w1-"))
        assertEquals(setOf(1L), cache.read("1-host-other-b-pane3-"))
        assertEquals(setOf(1L), cache.cachedHosts())
    }
}
