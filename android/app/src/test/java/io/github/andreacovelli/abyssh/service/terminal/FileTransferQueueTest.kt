package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.service.ssh.RemoteFileInfo
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FileTransferQueueTest {
    private val remote = FakeRemote()
    private val local = FakeLocal()
    private val content = Random(7).nextBytes(CHUNK * 3 + 100)

    private inner class Harness(scope: TestScope) {
        val events = mutableListOf<TransferEvent>()
        val queue =
            FileTransferQueue(scope.backgroundScope, StandardTestDispatcher(scope.testScheduler), local) { remote }

        init {
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { queue.events.toList(events) }
        }

        val row get() = queue.transfers.value.single()

        fun upload(existingMode: Int? = null, path: String = TARGET, uri: String = SOURCE) {
            local.sources.putIfAbsent(uri, content)
            val name = path.substringAfterLast('/')
            queue.enqueueUpload(TAB, path, name, uri, local.sourceSize(uri), existingMode, SERVER)
        }

        fun download(kind: TransferKind = TransferKind.Download) {
            remote.files[TARGET] = content
            queue.enqueueDownload(TAB, kind, TARGET, "file.bin", SAVED, SERVER)
        }

        /** Presses Stop while chunk [chunk] of the only transfer is on its way. */
        fun stopAtChunk(chunk: Int) {
            remote.onChunk = { count -> if (count == chunk) queue.stop(row.id) }
        }
    }

    private fun test(block: suspend TestScope.(Harness) -> Unit) = runTest { block(Harness(this)) }

    @Test
    fun `an upload lands under the target's name and leaves no temporary file`() = test { h ->
        h.upload()
        runCurrent()

        assertArrayEquals(content, remote.files[TARGET])
        assertEquals(setOf(TARGET), remote.files.keys)
        assertEquals(listOf(OWNER_ONLY), remote.freshWrites.map { it.second })
        assertTrue(h.queue.transfers.value.isEmpty())
        assertEquals(listOf(TransferEvent.Uploaded(TAB), TransferEvent.UploadsFinished(TAB, 1)), h.events)
    }

    @Test
    fun `an upload that replaces a file keeps its permissions`() = test { h ->
        h.upload(existingMode = 0x81A4)
        runCurrent()

        assertEquals(listOf(0x1A4), remote.freshWrites.map { it.second })
        assertTrue(remote.modes.isEmpty())
    }

    @Test
    fun `a stopped upload has nothing under the target's name and continues where it stopped`() = test { h ->
        h.upload()
        h.stopAtChunk(2)
        runCurrent()

        val stopped = h.row
        assertEquals(TransferStatus.Stopped, stopped.status)
        assertNull(stopped.error)
        assertEquals(CHUNK * 2L, stopped.doneBytes)
        assertFalse(TARGET in remote.files)
        assertEquals(CHUNK * 2, remote.files[stopped.tempPath]?.size)

        remote.onChunk = {}
        h.queue.resume(stopped.id)
        runCurrent()

        assertEquals(listOf(CHUNK * 2L), remote.continuedWrites.map { it.second })
        assertEquals(1, remote.freshWrites.size)
        assertArrayEquals(content, remote.files[TARGET])
        assertEquals(setOf(TARGET), remote.files.keys)
    }

    @Test
    fun `a stopped upload continues from what the server really holds`() = test { h ->
        h.upload()
        h.stopAtChunk(2)
        runCurrent()
        val temp = checkNotNull(h.row.tempPath)
        remote.files[temp] = remote.files.getValue(temp).copyOf(CHUNK)

        remote.onChunk = {}
        h.queue.resume(h.row.id)
        runCurrent()

        assertEquals(listOf(CHUNK.toLong()), remote.continuedWrites.map { it.second })
        assertArrayEquals(content, remote.files[TARGET])
    }

    @Test
    fun `a continued upload sends the rest from the stream it checked`() = test { h ->
        h.upload()
        h.stopAtChunk(2)
        runCurrent()
        val temp = checkNotNull(h.row.tempPath)
        remote.files[temp] = remote.files.getValue(temp).copyOf(CHUNK)
        // The file on the phone changes, at its start and past what was sent, once it's opened.
        val edited = content.copyOf().also {
            it[10] = (it[10] + 1).toByte()
            it[CHUNK * 2 + 10] = (it[CHUNK * 2 + 10] + 1).toByte()
        }
        local.onOpenSource = { local.sources[SOURCE] = edited }

        remote.onChunk = {}
        h.queue.resume(h.row.id)
        runCurrent()

        assertEquals(listOf(CHUNK.toLong()), remote.continuedWrites.map { it.second })
        assertArrayEquals(content, remote.files[TARGET])
    }

    @Test
    fun `an upload starts over when its temporary file on the server was altered`() = test { h ->
        h.upload()
        h.stopAtChunk(2)
        runCurrent()
        val temp = checkNotNull(h.row.tempPath)
        remote.files.getValue(temp)[10] = (remote.files.getValue(temp)[10] + 1).toByte()

        remote.onChunk = {}
        h.queue.resume(h.row.id)
        runCurrent()

        assertTrue(remote.continuedWrites.isEmpty())
        assertEquals(2, remote.freshWrites.size)
        assertArrayEquals(content, remote.files[TARGET])
    }

    @Test
    fun `an upload keeps the size it knew when the phone stops reporting it`() = test { h ->
        h.upload(existingMode = 0x81A4)
        remote.files[TARGET] = byteArrayOf(1)
        h.stopAtChunk(2)
        runCurrent()
        // The source lost its last bytes, and the provider no longer says how long it is.
        local.sources[SOURCE] = content.copyOf(CHUNK * 2 + 1)
        local.reportSizes = false

        remote.onChunk = {}
        h.queue.resume(h.row.id)
        runCurrent()

        assertEquals(R.string.files_upload_incomplete, (h.row.error as UiText.Resource).id)
        assertArrayEquals(byteArrayOf(1), remote.files[TARGET])
    }

    @Test
    fun `an upload starts over when its temporary file is gone`() = test { h ->
        h.upload()
        h.stopAtChunk(2)
        runCurrent()
        remote.files.remove(h.row.tempPath)

        remote.onChunk = {}
        h.queue.resume(h.row.id)
        runCurrent()

        assertTrue(remote.continuedWrites.isEmpty())
        assertEquals(2, remote.freshWrites.size)
        assertArrayEquals(content, remote.files[TARGET])
    }

    @Test
    fun `an upload starts over when the file on the phone changed size`() = test { h ->
        h.upload()
        h.stopAtChunk(2)
        runCurrent()
        val changed = Random(8).nextBytes(CHUNK * 4)
        local.sources[SOURCE] = changed

        remote.onChunk = {}
        h.queue.resume(h.row.id)
        runCurrent()

        assertTrue(remote.continuedWrites.isEmpty())
        assertArrayEquals(changed, remote.files[TARGET])
    }

    @Test
    fun `an upload starts over when the file on the phone changed but kept its size`() = test { h ->
        h.upload()
        h.stopAtChunk(2)
        runCurrent()
        val edited = content.copyOf().also { it[10] = (it[10] + 1).toByte() }
        local.sources[SOURCE] = edited

        remote.onChunk = {}
        h.queue.resume(h.row.id)
        runCurrent()

        assertTrue(remote.continuedWrites.isEmpty())
        assertEquals(2, remote.freshWrites.size)
        assertArrayEquals(edited, remote.files[TARGET])
        assertEquals(setOf(TARGET), remote.files.keys)
    }

    @Test
    fun `an upload of unknown size starts over when its source got shorter`() = test { h ->
        local.reportSizes = false
        h.upload()
        h.stopAtChunk(2)
        runCurrent()
        val shorter = content.copyOf(10)
        local.sources[SOURCE] = shorter

        remote.onChunk = {}
        h.queue.resume(h.row.id)
        runCurrent()

        assertTrue(remote.continuedWrites.isEmpty())
        assertArrayEquals(shorter, remote.files[TARGET])
        assertEquals(setOf(TARGET), remote.files.keys)
    }

    @Test
    fun `an upload stops when its source ends before its size`() = test { h ->
        local.sources[SOURCE] = content
        local.sizeOverride = content.size + 10L
        h.queue.enqueueUpload(TAB, TARGET, "file.bin", SOURCE, content.size + 10L, null, SERVER)
        runCurrent()

        assertEquals(R.string.files_upload_incomplete, (h.row.error as UiText.Resource).id)
        assertFalse(TARGET in remote.files)
    }

    @Test
    fun `an upload sends only the size it started with when its source grows`() = test { h ->
        local.sources[SOURCE] = content
        local.sizeOverride = CHUNK + 5L
        h.queue.enqueueUpload(TAB, TARGET, "file.bin", SOURCE, CHUNK + 5L, null, SERVER)
        runCurrent()

        assertArrayEquals(content.copyOf(CHUNK + 5), remote.files[TARGET])
    }

    @Test
    fun `an upload to a new name stops when a file appeared there, and replaces it on approval`() = test { h ->
        h.upload()
        remote.onChunk = { count -> if (count == 1) remote.files[TARGET] = byteArrayOf(1) }
        runCurrent()

        val stopped = h.row
        assertEquals(TransferStatus.Stopped, stopped.status)
        assertEquals(R.string.files_upload_target_exists, (stopped.error as UiText.Resource).id)
        assertArrayEquals(byteArrayOf(1), remote.files[TARGET])
        assertEquals(content.size, remote.files[stopped.tempPath]?.size)

        remote.onChunk = {}
        h.queue.resume(stopped.id, existingMode = 0x81A4)
        runCurrent()

        assertArrayEquals(content, remote.files[TARGET])
        assertEquals(setOf(TARGET), remote.files.keys)
        // Made as a new file, it takes the mode of the file it replaces.
        assertEquals(listOf(stopped.tempPath to 0x1A4), remote.modes)
    }

    @Test
    fun `uploads to the same new name don't replace each other`() = test { h ->
        h.upload()
        h.upload(uri = "content://other")
        runCurrent()

        assertArrayEquals(content, remote.files[TARGET])
        assertEquals(R.string.files_upload_target_exists, (h.row.error as UiText.Resource).id)
    }

    @Test
    fun `an upload whose size is wrong on the server isn't renamed, and sends everything again`() = test { h ->
        h.upload()
        remote.loseWrites = true
        runCurrent()

        val stopped = h.row
        assertEquals(TransferStatus.Stopped, stopped.status)
        assertEquals(R.string.files_upload_incomplete, (stopped.error as UiText.Resource).id)
        assertEquals(0L, stopped.doneBytes)
        assertFalse(TARGET in remote.files)

        remote.loseWrites = false
        h.queue.resume(stopped.id)
        runCurrent()

        assertArrayEquals(content, remote.files[TARGET])
        assertEquals(setOf(TARGET), remote.files.keys)
    }

    @Test
    fun `an upload onto a folder fails without writing anything`() = test { h ->
        h.upload(existingMode = 0x41ED)
        runCurrent()

        assertEquals(R.string.files_upload_target_is_directory, (h.row.error as UiText.Resource).id)
        assertFalse(h.row.started)
        assertTrue(remote.files.isEmpty())
    }

    @Test
    fun `a failure stops one transfer, keeps its progress, and the next one runs`() = test { h ->
        h.upload()
        h.upload(path = "/home/me/other.bin")
        remote.onChunk = { count ->
            if (count == 2) {
                remote.onChunk = {}
                throw IOException("boom")
            }
        }
        runCurrent()

        val failed = h.queue.transfers.value.single()
        assertEquals(TARGET, failed.remotePath)
        assertEquals(TransferStatus.Stopped, failed.status)
        assertEquals(UiText.Raw("boom"), failed.error)
        assertEquals(CHUNK.toLong(), failed.doneBytes)
        assertArrayEquals(content, remote.files["/home/me/other.bin"])
        assertEquals(TransferEvent.Failed("file.bin", UiText.Raw("boom")), h.events.first())
        assertEquals(TransferEvent.UploadsFinished(TAB, 1), h.events.last())
    }

    @Test
    fun `transfers on a tab run in the order they were queued, and report their uploads together`() = test { h ->
        h.upload(path = "/home/me/a")
        h.upload(path = "/home/me/b")
        h.upload(path = "/home/me/c")
        runCurrent()

        assertEquals(listOf("a", "b", "c"), remote.moves.map { it.substringAfterLast('/') })
        assertEquals(
            listOf(TransferEvent.UploadsFinished(TAB, 3)),
            h.events.filterIsInstance<TransferEvent.UploadsFinished>(),
        )
    }

    @Test
    fun `a transfer waits for the connection, and one stopped meanwhile never starts`() = test { h ->
        assertTrue(remote.transferLock.tryLock())
        h.upload()
        runCurrent()
        assertEquals(TransferStatus.Queued, h.row.status)
        assertTrue(remote.freshWrites.isEmpty())

        h.queue.stop(h.row.id)
        remote.transferLock.unlock()
        runCurrent()

        assertEquals(TransferStatus.Stopped, h.row.status)
        assertFalse(h.row.started)
        assertTrue(remote.freshWrites.isEmpty())
    }

    @Test
    fun `a transfer stopped before it started can run later`() = test { h ->
        assertTrue(remote.transferLock.tryLock())
        h.upload()
        h.queue.stop(h.row.id)
        remote.transferLock.unlock()
        runCurrent()

        h.queue.resume(h.row.id)
        runCurrent()

        assertArrayEquals(content, remote.files[TARGET])
    }

    @Test
    fun `resuming passes on the approval to replace a file`() = test { h ->
        h.upload()
        remote.onChunk = { throw IOException("boom") }
        runCurrent()
        val id = h.row.id

        remote.onChunk = {}
        h.queue.resume(id, existingMode = 0x81A4)
        assertEquals(0x81A4, h.row.existingMode)
        assertNull(h.row.error)
    }

    @Test
    fun `a stopped upload never continues on another server, and only its own server's file is deleted`() = test { h ->
        h.upload()
        h.stopAtChunk(1)
        runCurrent()
        val temp = checkNotNull(h.row.tempPath)
        remote.account = OTHER

        remote.onChunk = {}
        h.queue.resume(h.row.id)
        runCurrent()

        assertEquals(TransferStatus.Stopped, h.row.status)
        assertTrue(h.row.serverChanged)
        assertEquals(R.string.files_transfer_server_changed, (h.row.error as UiText.Resource).id)
        assertEquals(1, remote.freshWrites.size)
        assertTrue(remote.continuedWrites.isEmpty())
        assertFalse(TARGET in remote.files)

        h.queue.resume(h.row.id)
        assertEquals(TransferStatus.Stopped, h.row.status)

        h.queue.discard(h.row.id)
        runCurrent()
        assertTrue(h.queue.transfers.value.isEmpty())
        assertTrue(temp in remote.files)
    }

    @Test
    fun `a transfer stopped for a server change stays stopped once the server is back`() = test { h ->
        h.upload()
        h.stopAtChunk(1)
        runCurrent()

        h.queue.stopForServerChange(h.row.id)
        remote.onChunk = {}
        h.queue.resume(h.row.id)
        runCurrent()

        assertEquals(TransferStatus.Stopped, h.row.status)
        assertTrue(h.row.serverChanged)
        assertTrue(remote.continuedWrites.isEmpty())
    }

    @Test
    fun `an approval to replace a file doesn't follow the tab to another server`() = test { h ->
        h.upload(existingMode = 0x81A4)
        remote.files[TARGET] = byteArrayOf(1)
        remote.account = OTHER
        runCurrent()

        assertTrue(h.row.serverChanged)
        assertTrue(remote.freshWrites.isEmpty())
        assertArrayEquals(byteArrayOf(1), remote.files[TARGET])
    }

    @Test
    fun `a stopped download never continues from another server`() = test { h ->
        h.download()
        h.stopAtChunk(1)
        runCurrent()
        remote.account = OTHER

        remote.onChunk = {}
        h.queue.resume(h.row.id)
        runCurrent()

        assertTrue(h.row.serverChanged)
        assertEquals(listOf(0L), remote.reads)
    }

    @Test
    fun `an upload stops when the tab reaches another server while the phone's file opens`() = test { h ->
        h.upload(existingMode = 0x81A4)
        remote.files[TARGET] = byteArrayOf(1)
        local.onOpenSource = { remote.account = OTHER }
        runCurrent()

        assertTrue(h.row.serverChanged)
        assertTrue(remote.freshWrites.isEmpty())
        assertArrayEquals(byteArrayOf(1), remote.files[TARGET])
    }

    @Test
    fun `a queued download doesn't follow the tab to another server`() = test { h ->
        h.download()
        remote.account = OTHER
        runCurrent()

        assertTrue(h.row.serverChanged)
        assertTrue(remote.reads.isEmpty())
        assertFalse(h.row.started)
    }

    @Test
    fun `a transfer waits out a connection whose account isn't known yet`() = test { h ->
        h.upload()
        remote.account = null
        runCurrent()

        assertEquals(R.string.error_session_not_connected, (h.row.error as UiText.Resource).id)
        assertFalse(h.row.serverChanged)
        assertTrue(remote.freshWrites.isEmpty())

        remote.account = SERVER
        h.queue.resume(h.row.id)
        runCurrent()
        assertArrayEquals(content, remote.files[TARGET])
    }

    @Test
    fun `no session stops the transfer with an explanation`() = runTest {
        val queue = FileTransferQueue(backgroundScope, StandardTestDispatcher(testScheduler), local) { null }
        local.sources[SOURCE] = content
        queue.enqueueUpload(TAB, TARGET, "file.bin", SOURCE, content.size.toLong(), null, SERVER)
        runCurrent()

        val row = queue.transfers.value.single()
        assertEquals(TransferStatus.Stopped, row.status)
        assertEquals(R.string.error_session_not_connected, (row.error as UiText.Resource).id)
    }

    @Test
    fun `discarding a stopped upload deletes its temporary file`() = test { h ->
        h.upload()
        h.stopAtChunk(1)
        runCurrent()

        h.queue.discard(h.row.id)
        runCurrent()

        assertTrue(h.queue.transfers.value.isEmpty())
        assertTrue(remote.files.isEmpty())
    }

    @Test
    fun `discarding a stopped download deletes its partial file, but only once it has written one`() = test { h ->
        h.download()
        h.stopAtChunk(1)
        runCurrent()
        h.queue.discard(h.row.id)
        runCurrent()
        assertEquals(listOf(SAVED), local.deleted)
        local.deleted.clear()

        // The user may have chosen to replace an existing file, which is untouched until it starts.
        assertTrue(remote.transferLock.tryLock())
        h.download()
        h.queue.stop(h.row.id)
        remote.transferLock.unlock()
        runCurrent()
        h.queue.discard(h.row.id)
        runCurrent()
        assertTrue(local.deleted.isEmpty())
    }

    @Test
    fun `only a stopped transfer can be discarded or resumed`() = test { h ->
        assertTrue(remote.transferLock.tryLock())
        h.upload()
        runCurrent()

        h.queue.discard(h.row.id)
        h.queue.resume(h.row.id)

        assertEquals(TransferStatus.Queued, h.row.status)
        remote.transferLock.unlock()
    }

    @Test
    fun `closing a tab ends its running transfer and deletes the temporary file`() = test { h ->
        val blocked = CompletableDeferred<Unit>()
        h.upload()
        remote.suspendOnChunk = { count -> if (count == 2) blocked.await() }
        runCurrent()
        assertEquals(TransferStatus.Running, h.row.status)
        val temp = checkNotNull(h.row.tempPath)
        assertTrue(temp in remote.files)

        h.queue.releaseTab(TAB, remote)
        runCurrent()

        assertFalse(h.queue.hasTransfers(TAB))
        assertTrue(remote.files.isEmpty())
        assertFalse(remote.writing)
    }

    @Test
    fun `closing a tab cleans up its stopped transfers and leaves other tabs alone`() = test { h ->
        h.upload()
        h.stopAtChunk(1)
        runCurrent()
        val other = "other-tab"
        local.sources["content://other"] = content
        remote.onChunk = {}
        h.queue.enqueueUpload(other, "/home/me/o", "o", "content://other", content.size.toLong(), null, SERVER)
        runCurrent()

        h.queue.releaseTab(TAB, remote)
        runCurrent()

        assertFalse(h.queue.hasTransfers(TAB))
        assertEquals(setOf("/home/me/o"), remote.files.keys)
    }

    @Test
    fun `a tab with no transfers is disposed straight away`() = test { h ->
        var disposed = false
        h.queue.releaseTabThen(TAB, remote) { disposed = true }
        assertTrue(disposed)
    }

    @Test
    fun `a tab with transfers is disposed after they've cleaned up`() = test { h ->
        h.upload()
        h.stopAtChunk(1)
        runCurrent()
        var filesWhenDisposed = -1

        h.queue.releaseTabThen(TAB, remote) { filesWhenDisposed = remote.files.size }
        runCurrent()

        assertEquals(0, filesWhenDisposed)
    }

    @Test
    fun `a tab is disposed even if the server never answers its cleanup`() = test { h ->
        h.upload()
        h.stopAtChunk(1)
        runCurrent()
        remote.onDelete = { awaitCancellation() }
        var disposed = false

        h.queue.releaseTabThen(TAB, remote) { disposed = true }
        runCurrent()
        assertFalse(disposed)
        testScheduler.advanceTimeBy(5_001)
        runCurrent()

        assertTrue(disposed)
    }

    @Test
    fun `a download reaches the chosen file and says so`() = test { h ->
        h.download()
        runCurrent()

        assertArrayEquals(content, local.saved.getValue(SAVED).toByteArray())
        assertEquals(listOf(TransferEvent.Downloaded("file.bin")), h.events)
        assertFalse(remote.reading)
    }

    @Test
    fun `a download to open is announced with its file`() = test { h ->
        h.download(TransferKind.Open)
        runCurrent()

        val open = ReadyToOpen("file.bin", SAVED)
        assertEquals(listOf(open), h.queue.readyToOpen.value)
        assertTrue(h.events.isEmpty())

        h.queue.consumeOpen(open)
        assertTrue(h.queue.readyToOpen.value.isEmpty())
    }

    @Test
    fun `a stopped download starts over and gets the remote file as it is now`() = test { h ->
        h.download()
        h.stopAtChunk(2)
        runCurrent()
        assertEquals(CHUNK * 2L, h.row.doneBytes)
        assertFalse(remote.reading)
        val edited = content.copyOf().also { it[CHUNK + 1] = (it[CHUNK + 1] + 1).toByte() }
        remote.files[TARGET] = edited

        remote.onChunk = {}
        h.queue.resume(h.row.id)
        runCurrent()

        assertEquals(listOf(0L, 0L), remote.reads)
        assertArrayEquals(edited, local.saved.getValue(SAVED).toByteArray())
        assertFalse(remote.reading)
    }

    @Test
    fun `a download that ends before the remote file's size stops`() = test { h ->
        h.download()
        remote.readLimit = CHUNK
        runCurrent()

        assertEquals(TransferStatus.Stopped, h.row.status)
        assertEquals(R.string.files_download_incomplete, (h.row.error as UiText.Resource).id)
        assertEquals(CHUNK.toLong(), h.row.doneBytes)
    }

    @Test
    fun `a download of a missing file explains itself`() = test { h ->
        h.queue.enqueueDownload(TAB, TransferKind.Download, "/gone", "gone", SAVED, SERVER)
        runCurrent()

        assertEquals(R.string.files_remote_missing, (h.row.error as UiText.Resource).id)
        assertFalse(h.row.started)
    }

    @Test
    fun `a download with no destination explains itself`() = test { h ->
        h.download()
        local.sinkAvailable = false
        runCurrent()

        assertEquals(R.string.files_cannot_open_destination, (h.row.error as UiText.Resource).id)
    }

    private class FakeLocal : LocalFiles {
        val sources = mutableMapOf<String, ByteArray>()
        val saved = mutableMapOf<String, ByteArrayOutputStream>()
        val deleted = mutableListOf<String>()
        var sinkAvailable = true
        var reportSizes = true
        var sizeOverride: Long? = null
        var onOpenSource: () -> Unit = {}

        override fun openSource(uri: String): InputStream? = sources[uri]?.inputStream().also { onOpenSource() }

        override fun sourceSize(uri: String): Long = when {
            !reportSizes -> 0
            sizeOverride != null -> checkNotNull(sizeOverride)
            else -> sources[uri]?.size?.toLong() ?: 0
        }

        override fun openSink(uri: String): OutputStream? {
            if (!sinkAvailable) return null
            return ByteArrayOutputStream().also { saved[uri] = it }
        }

        override fun delete(uri: String) {
            deleted += uri
        }
    }

    private class FakeRemote : RemoteTransferFiles {
        override val transferLock = Mutex()
        val files = mutableMapOf<String, ByteArray>()
        val freshWrites = mutableListOf<Pair<String, Int>>()
        val continuedWrites = mutableListOf<Pair<String, Long>>()
        val renames = mutableListOf<String>()
        val moves = mutableListOf<String>()
        val modes = mutableListOf<Pair<String, Int>>()
        val reads = mutableListOf<Long>()
        var account: String? = SERVER
        var onChunk: (Int) -> Unit = {}
        var suspendOnChunk: suspend (Int) -> Unit = {}
        var onDelete: suspend () -> Unit = {}
        var loseWrites = false
        var modifiedAt = 100L
        var readLimit = Int.MAX_VALUE
        var writing = false
        var reading = false
        private var writePath: String? = null
        private var readPath: String? = null
        private var readPosition = 0
        private var chunks = 0
        private var bound: String? = null

        override fun boundTo(account: String): RemoteTransferFiles = apply { bound = account }

        // Like SftpSession: a bound call first checks the account the connection reaches.
        private fun checkBound() {
            bound?.let { checkAccount(it, account) }
        }

        override suspend fun openWrite(path: String, mode: Int) {
            checkBound()
            freshWrites += path to mode
            openForWrite(path, ByteArray(0))
        }

        override suspend fun openWriteAt(path: String, offset: Long) {
            checkBound()
            continuedWrites += path to offset
            openForWrite(path, files.getValue(path).copyOf(offset.toInt()))
        }

        private fun openForWrite(path: String, start: ByteArray) {
            files[path] = start
            writePath = path
            writing = true
            chunks = 0
        }

        override suspend fun writeChunk(data: ByteArray): Int {
            checkBound()
            chunks++
            onChunk(chunks)
            if (!loseWrites) files[checkNotNull(writePath)] = files.getValue(checkNotNull(writePath)) + data
            suspendOnChunk(chunks)
            return data.size
        }

        override suspend fun closeWrite() {
            checkBound()
            writing = false
        }

        override suspend fun setMode(path: String, mode: Int) {
            checkBound()
            modes += path to mode
        }

        override suspend fun rename(from: String, to: String) {
            checkBound()
            files[to] = files.remove(from) ?: throw IOException("No such file")
            renames += to
        }

        override suspend fun move(from: String, to: String) {
            checkBound()
            if (to in files) throw IOException("File exists")
            files[to] = files.remove(from) ?: throw IOException("No such file")
            moves += to
        }

        override suspend fun delete(path: String, isDirectory: Boolean) {
            checkBound()
            onDelete()
            files.remove(path)
        }

        override suspend fun fileInfo(path: String): RemoteFileInfo? {
            checkBound()
            return files[path]?.let { RemoteFileInfo(it.size.toLong(), modifiedAt) }
        }

        override suspend fun openRead(path: String, offset: Long) {
            checkBound()
            reads += offset
            readPath = path
            readPosition = offset.toInt()
            reading = true
            chunks = 0
        }

        override suspend fun readChunk(maxBytes: Int): ByteArray {
            checkBound()
            val file = files.getValue(checkNotNull(readPath))
            val end = minOf(readPosition + maxBytes, file.size, readLimit)
            val chunk = file.copyOfRange(readPosition, end)
            readPosition = end
            if (chunk.isNotEmpty()) {
                chunks++
                onChunk(chunks)
            }
            return chunk
        }

        override suspend fun closeRead() {
            checkBound()
            reading = false
        }
    }

    private companion object {
        const val CHUNK = 64 * 1024
        const val TAB = "tab"
        const val TARGET = "/home/me/file.bin"
        const val SOURCE = "content://picked"
        const val SAVED = "content://saved"
        const val OWNER_ONLY = 0x180
        const val SERVER = "me@KEY"
        const val OTHER = "me@OTHER"
    }
}
