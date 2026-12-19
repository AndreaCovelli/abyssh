package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.model.UiTextException
import io.github.andreacovelli.abyssh.service.ssh.RemoteFileInfo
import io.github.andreacovelli.abyssh.service.suspendRunCatching
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.random.Random
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

enum class TransferKind {
    Upload,
    Download,

    /** A download to the app's cache that another app then opens. */
    Open,
}

enum class TransferStatus {
    Queued,
    Running,
    Stopped,
}

/**
 * A file on its way to or from a server. A stopped transfer keeps what it needs to
 * continue: its partial file stays in place until it's resumed or discarded.
 */
data class FileTransfer(
    val id: Long,
    val tabId: String,
    val kind: TransferKind,
    val name: String,
    val remotePath: String,
    val localUri: String,
    /** 0 when the size isn't known. */
    val totalBytes: Long = 0,
    val doneBytes: Long = 0,
    val status: TransferStatus = TransferStatus.Queued,
    /** Why it stopped; null when the user stopped it. */
    val error: UiText? = null,
    /** Whether a partial file may exist. */
    val started: Boolean = false,
    /** The hidden file an upload writes before it's renamed into place. */
    val tempPath: String? = null,
    /** The mode of the file an upload replaces; null when it must not replace one. */
    val existingMode: Int? = null,
    /** The SHA-256 of the first [doneBytes] bytes an upload sent, to check the source before continuing. */
    val sentSha256: String? = null,
    /** The permission bits an upload's temporary file was created with. */
    val tempMode: Int? = null,
    /** The account it was meant for, as [RemoteTransferFiles.account] names it; null until that's known. */
    val server: String? = null,
    /** Whether its tab now reaches another account, so it can only be discarded. */
    val serverChanged: Boolean = false,
)

/** A file downloaded for another app to open, waiting for the terminal screen to hand it over. */
data class ReadyToOpen(val name: String, val localUri: String)

sealed interface TransferEvent {
    /** An upload landed in a directory on tab [tabId]. */
    data class Uploaded(val tabId: String) : TransferEvent

    /** Tab [tabId]'s queue ran out, having uploaded [count] files. */
    data class UploadsFinished(val tabId: String, val count: Int) : TransferEvent

    data class Downloaded(val name: String) : TransferEvent

    data class Failed(val name: String, val error: UiText) : TransferEvent
}

/** The SFTP calls a transfer makes. */
interface RemoteTransferFiles {
    /** Held during a transfer: a connection has one open upload and one open download at a time. */
    val transferLock: Mutex

    suspend fun openWrite(path: String, mode: Int)

    suspend fun openWriteAt(path: String, offset: Long)

    suspend fun writeChunk(data: ByteArray): Int

    suspend fun closeWrite()

    /** Sets the permission bits of [path] to [mode]. */
    suspend fun setMode(path: String, mode: Int)

    /** Moves [from] to [to], replacing a file there. */
    suspend fun rename(from: String, to: String)

    /** Moves [from] to [to], failing when [to] exists. */
    suspend fun move(from: String, to: String)

    suspend fun delete(path: String, isDirectory: Boolean)

    suspend fun fileInfo(path: String): RemoteFileInfo?

    suspend fun openRead(path: String, offset: Long)

    suspend fun readChunk(maxBytes: Int): ByteArray

    suspend fun closeRead()

    /** The user and host key this connection reached, or null when it isn't connected. */
    suspend fun account(): String?
}

/** The phone's side of a transfer, whose files are named by URI strings. */
interface LocalFiles {
    fun openSource(uri: String): InputStream?

    /** The size of the file at [uri], or 0 when it isn't known. */
    fun sourceSize(uri: String): Long

    /** Opens [uri] for writing from the start, emptying it. */
    fun openSink(uri: String): OutputStream?

    fun delete(uri: String)
}

/** Thrown from inside a copy when the user pressed Stop. */
internal class TransferStoppedException : Exception("Stopped")

private const val S_IFMT = 0xF000
private const val S_IFDIR = 0x4000
private const val PERMISSION_BITS = 0xFFF
private const val OWNER_READ_WRITE = 0x180
private const val TEMP_NAME_MAX = 200
private const val CHUNK_BYTES = 64 * 1024
private const val PROGRESS_STEP_BYTES = 256 * 1024L

internal fun isDirectoryMode(mode: Int): Boolean = mode and S_IFMT == S_IFDIR

/** The permission bits for an upload: the replaced file's, or owner-only for a new one. */
internal fun uploadMode(existingMode: Int?): Int =
    existingMode?.and(PERMISSION_BITS)?.takeIf { it != 0 } ?: OWNER_READ_WRITE

/** A hidden name beside [path] that no other upload picks. */
internal fun uploadTempPath(path: String, random: Random = Random.Default): String {
    val directory = path.substringBeforeLast('/', "")
    val name = path.substringAfterLast('/').take(TEMP_NAME_MAX)
    val suffix = random.nextLong().toULong().toString(radix = 16)
    return "$directory/.$name.$suffix.abyssh-upload"
}

/** Skips exactly [count] bytes, or returns false when the stream ends first. */
internal fun InputStream.skipFully(count: Long): Boolean {
    var left = count
    while (left > 0) {
        val skipped = try {
            skip(left)
        } catch (_: IOException) {
            // Some streams can't skip; reading gets to the same place.
            0L
        }
        if (skipped > 0) {
            left -= skipped
        } else {
            if (read() == -1) return false
            left--
        }
    }
    return true
}

private fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

/** The hex digest of what [this] has hashed so far, leaving it free to hash more. */
@OptIn(ExperimentalStdlibApi::class)
private fun MessageDigest.snapshotHex(): String = (clone() as MessageDigest).digest().toHexString()

/**
 * Copies one transfer's bytes. [update] changes the transfer's row, and [checkpoint]
 * throws [TransferStoppedException] once the user has pressed Stop.
 */
internal class TransferCopy(
    private val remote: RemoteTransferFiles,
    private val local: LocalFiles,
    private val update: ((FileTransfer) -> FileTransfer) -> Unit,
    private val checkpoint: () -> Unit,
) {
    /**
     * Writes a hidden temporary file beside the target and moves it into place once every
     * byte has arrived, so a stopped upload never leaves a partial file under the target's
     * name. It replaces a file there only when [FileTransfer.existingMode] approves that.
     */
    suspend fun upload(transfer: FileTransfer) {
        val temp = checkNotNull(transfer.tempPath)
        if (transfer.existingMode?.let(::isDirectoryMode) == true) {
            throw UiTextException(
                UiText.Resource(R.string.files_upload_target_is_directory, transfer.name),
                "Upload target is a directory",
            )
        }
        // A provider that stops reporting the size doesn't make a known size unknown.
        val size = local.sourceSize(transfer.localUri).takeIf { it > 0 } ?: transfer.totalBytes
        var tempMode = transfer.tempMode
        val sent = continueUpload(transfer, temp, size)
            ?: startUpload(transfer, temp, size).also { tempMode = uploadMode(transfer.existingMode) }
        if (size > 0 && sent != size) {
            throw UiTextException(UiText.Resource(R.string.files_upload_incomplete), "Source ended early")
        }
        val landed = remote.fileInfo(temp)?.size ?: UNKNOWN_SIZE
        if (landed != UNKNOWN_SIZE && landed != sent) {
            update { it.copy(doneBytes = 0, sentSha256 = null) }
            throw UiTextException(UiText.Resource(R.string.files_upload_incomplete), "Uploaded size mismatch")
        }
        placeUpload(transfer, temp, tempMode)
    }

    private fun openSource(transfer: FileTransfer): InputStream = local.openSource(transfer.localUri)
        ?: throw UiTextException(UiText.Resource(R.string.files_cannot_open_source), "Cannot open file")

    /**
     * Continues a partial upload from what the server holds, which may be less than was
     * sent, and returns the bytes sent in all. Returns null when the partial file is gone,
     * or when the source or the partial file no longer starts with what was sent.
     */
    private suspend fun continueUpload(transfer: FileTransfer, temp: String, size: Long): Long? {
        val expected = transfer.sentSha256
        val sent = transfer.doneBytes
        if (!transfer.started || expected == null || sent <= 0 || size != transfer.totalBytes) return null
        val from = minOf(remote.fileInfo(temp)?.size ?: return null, sent)
        openSource(transfer).use { source ->
            val digest = sha256()
            if (!source.digestPrefix(from, digest)) return null
            val atFrom = digest.clone() as MessageDigest
            if (!source.digestPrefix(sent - from, digest) || digest.snapshotHex() != expected) return null
            if (remoteDigest(temp, from) != atFrom.snapshotHex()) return null
            if (from == sent) {
                remote.openWriteAt(temp, from)
                return sendFrom(source, from, size, digest)
            }
            // The source is past what the server holds, so send from a fresh stream.
            return openSource(transfer).use { again ->
                if (!again.skipFully(from)) return null
                remote.openWriteAt(temp, from)
                sendFrom(again, from, size, atFrom)
            }
        }
    }

    /** The SHA-256 of the first [length] bytes of the server's file [path], or null when it's shorter. */
    private suspend fun remoteDigest(path: String, length: Long): String? {
        val digest = sha256()
        var left = length
        remote.openRead(path, 0)
        try {
            while (left > 0) {
                pause()
                val chunk = remote.readChunk(minOf(left, CHUNK_BYTES.toLong()).toInt())
                if (chunk.isEmpty()) return null
                digest.update(chunk)
                left -= chunk.size
            }
        } finally {
            withContext(NonCancellable) { suspendRunCatching { remote.closeRead() } }
        }
        return digest.snapshotHex()
    }

    /** Hashes the next [count] bytes; returns false when the stream ends first. */
    private suspend fun InputStream.digestPrefix(count: Long, digest: MessageDigest): Boolean {
        val buffer = ByteArray(CHUNK_BYTES)
        var left = count
        while (left > 0) {
            pause()
            val read = read(buffer, 0, minOf(left, CHUNK_BYTES.toLong()).toInt())
            if (read == -1) return false
            digest.update(buffer, 0, read)
            left -= read
        }
        return true
    }

    /** Uploads from the start, replacing any partial file, and returns the bytes sent. */
    private suspend fun startUpload(transfer: FileTransfer, temp: String, size: Long): Long =
        openSource(transfer).use { source ->
            if (transfer.started && remote.fileInfo(temp) != null) remote.delete(temp, isDirectory = false)
            val mode = uploadMode(transfer.existingMode)
            update { it.copy(started = true, doneBytes = 0, totalBytes = size, sentSha256 = null, tempMode = mode) }
            remote.openWrite(temp, mode)
            sendFrom(source, 0, size, sha256())
        }

    /** Sends [source] from [offset], up to [size] bytes in all when that's known, and returns the bytes sent. */
    private suspend fun sendFrom(source: InputStream, offset: Long, size: Long, digest: MessageDigest): Long {
        val buffer = ByteArray(CHUNK_BYTES)
        var position = offset
        return streamChunks(
            offset,
            closeRemote = remote::closeWrite,
            record = { row, done -> row.copy(doneBytes = done, sentSha256 = digest.snapshotHex()) },
        ) {
            val wanted = if (size > 0) minOf(CHUNK_BYTES.toLong(), size - position).toInt() else CHUNK_BYTES
            val read = if (wanted == 0) -1 else source.read(buffer, 0, wanted)
            if (read != -1) {
                remote.writeChunk(buffer.copyOf(read))
                digest.update(buffer, 0, read)
                position += read
            }
            read
        }
    }

    /**
     * Moves the finished upload to its name. Without approval to replace a file there, a
     * file that has appeared since it was queued stops the upload, which keeps what it
     * sent so Resume can ask about replacing.
     */
    private suspend fun placeUpload(transfer: FileTransfer, temp: String, tempMode: Int?) {
        if (transfer.existingMode != null) {
            // Replacing was approved after the temporary file was made, so it has a new file's mode.
            val mode = uploadMode(transfer.existingMode)
            if (tempMode != mode) remote.setMode(temp, mode)
            remote.rename(temp, transfer.remotePath)
            return
        }
        suspendRunCatching { remote.move(temp, transfer.remotePath) }.onFailure { error ->
            if (remote.fileInfo(transfer.remotePath) == null) throw error
            throw UiTextException(
                UiText.Resource(R.string.files_upload_target_exists, transfer.name),
                "Upload target exists",
            )
        }
    }

    /**
     * Streams the remote file to the local file from the start. A stopped download starts
     * over, because only reading the whole partial file back could show it still matches.
     */
    suspend fun download(transfer: FileTransfer) {
        val info = remote.fileInfo(transfer.remotePath)
            ?: throw UiTextException(UiText.Resource(R.string.files_remote_missing), "Remote file is gone")
        val sink = local.openSink(transfer.localUri)
            ?: throw UiTextException(UiText.Resource(R.string.files_cannot_open_destination), "Cannot open destination")
        val received = sink.use { output ->
            update { it.copy(started = true, totalBytes = info.size.coerceAtLeast(0), doneBytes = 0) }
            remote.openRead(transfer.remotePath, 0)
            receiveFrom(output, info.size)
        }
        if (info.size >= 0 && received != info.size) {
            throw UiTextException(UiText.Resource(R.string.files_download_incomplete), "Remote file ended early")
        }
    }

    /** Writes the remote file, up to [size] bytes when that's known, and returns the bytes received. */
    private suspend fun receiveFrom(output: OutputStream, size: Long): Long {
        var position = 0L
        return streamChunks(0, closeRemote = remote::closeRead) {
            val wanted = if (size >= 0) minOf(CHUNK_BYTES.toLong(), size - position).toInt() else CHUNK_BYTES
            val chunk = if (wanted == 0) ByteArray(0) else remote.readChunk(wanted)
            if (chunk.isEmpty()) {
                -1
            } else {
                output.write(chunk)
                position += chunk.size
                chunk.size
            }
        }
    }

    private suspend fun streamChunks(
        offset: Long,
        closeRemote: suspend () -> Unit,
        record: (FileTransfer, Long) -> FileTransfer = { row, done -> row.copy(doneBytes = done) },
        nextChunkBytes: suspend () -> Int,
    ): Long {
        var transferred = offset
        var reported = offset
        var closed = false
        try {
            while (true) {
                pause()
                val count = nextChunkBytes()
                if (count < 0) break
                transferred += count
                if (transferred - reported >= PROGRESS_STEP_BYTES) {
                    reported = transferred
                    update { record(it, transferred) }
                }
            }
            closeRemote()
            closed = true
        } finally {
            update { record(it, transferred) }
            if (!closed) withContext(NonCancellable) { runCatching { closeRemote() } }
        }
        return transferred
    }

    // The copy loops don't suspend for long, so Stop and closing the tab are noticed here.
    private suspend fun pause() {
        currentCoroutineContext().ensureActive()
        checkpoint()
    }

    private companion object {
        const val UNKNOWN_SIZE = -1L
    }
}
