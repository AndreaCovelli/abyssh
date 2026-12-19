package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.ssh.NativeSftp
import io.github.andreacovelli.abyssh.service.ssh.NativeSshService
import io.github.andreacovelli.abyssh.service.ssh.RemoteFileInfo
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * SFTP over a session's SSH connection. Each call runs on the session thread, which is
 * also where the connection is replaced, so a call made through [boundTo] reaches the
 * account it checked.
 */
class SftpSession private constructor(
    private val ssh: NativeSshService,
    private val dispatcher: CoroutineDispatcher,
    // Tabs on one tmux control session share this lock and their connection.
    override val transferLock: Mutex,
    private val boundAccount: String?,
) : RemoteTransferFiles {
    internal constructor(ssh: NativeSshService, dispatcher: CoroutineDispatcher) :
        this(ssh, dispatcher, Mutex(), boundAccount = null)

    override fun boundTo(account: String): SftpSession = SftpSession(ssh, dispatcher, transferLock, account)

    /** The user and host key the connection reaches, or null when it isn't connected. */
    suspend fun account(): String? = withContext(dispatcher) { ssh.account }

    private suspend fun <T> sftp(call: NativeSftp.() -> T): T = withContext(dispatcher) {
        boundAccount?.let { checkAccount(it, ssh.account) }
        ssh.sftp.call()
    }

    suspend fun listDirectory(path: String): List<String> = sftp { listDirectory(path) }

    suspend fun realpath(path: String): String = sftp { realpath(path) }

    /** Creates [path], which must not exist yet, with permission bits [mode], and opens it for writing. */
    override suspend fun openWrite(path: String, mode: Int) = sftp { openWrite(path, mode) }

    /** Opens the existing file [path] for writing from [offset]. */
    override suspend fun openWriteAt(path: String, offset: Long) = sftp { openWriteAt(path, offset) }

    /** The mode of [path], 0 when the server doesn't say, or null when nothing is there. */
    suspend fun stat(path: String): Int? = sftp { stat(path) }

    /** Moves [from] onto [to], replacing any file there. */
    override suspend fun rename(from: String, to: String) = sftp { rename(from, to) }

    override suspend fun move(from: String, to: String) = sftp { move(from, to) }

    suspend fun makeDirectory(path: String) = sftp { makeDirectory(path) }

    override suspend fun writeChunk(data: ByteArray): Int = sftp { writeChunk(data) }

    override suspend fun closeWrite() = sftp { closeWrite() }

    override suspend fun setMode(path: String, mode: Int) = sftp { setMode(path, mode) }

    /** The size and modification time of [path], following links, or null when nothing is there. */
    override suspend fun fileInfo(path: String): RemoteFileInfo? = sftp { fileInfo(path) }

    /** Opens [path] for [readChunk], from [offset]. */
    override suspend fun openRead(path: String, offset: Long) = sftp { openRead(path, offset) }

    /** The next bytes of the file [openRead] opened, up to [maxBytes]; empty at its end. */
    override suspend fun readChunk(maxBytes: Int): ByteArray = sftp { readChunk(maxBytes) }

    override suspend fun closeRead() = sftp { closeRead() }

    override suspend fun delete(path: String, isDirectory: Boolean) = sftp {
        if (isDirectory) deleteDirectory(path) else deleteFile(path)
    }
}
