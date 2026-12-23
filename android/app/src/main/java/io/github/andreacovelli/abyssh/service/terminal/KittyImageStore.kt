package io.github.andreacovelli.abyssh.service.terminal

import android.util.AtomicFile
import io.github.andreacovelli.abyssh.data.secure.SecretBox
import io.github.andreacovelli.abyssh.service.terminal.PlainTmuxImages.State
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException

// Only immutable bytes cross threads. When full, producers wait instead of accumulating
// an unbounded copy of a busy terminal's graphics stream or dropping a delete.
private object ImageWrites {
    private val worker = Executors.newSingleThreadExecutor { job ->
        Thread(job, "kitty-images").apply { isDaemon = true }
    }
    private val slots = Semaphore(256)
    private val bytes = Semaphore(32 * 1024 * 1024)

    fun enqueue(size: Int = 0, write: () -> Unit) {
        slots.acquireUninterruptibly()
        bytes.acquireUninterruptibly(size)
        worker.execute {
            try {
                write()
            } finally {
                bytes.release(size)
                slots.release()
            }
        }
    }

    // A caller which needs the disk result waits its turn behind earlier updates.
    fun <T> await(action: () -> T): T = worker.submit<T> { action() }.get()
}

/** Encrypted image records shared by the terminal threads. No grid, scrollback or SSH output. */
internal class KittyImageStore(
    private val directory: File,
    private val terminalLimit: Long = 32L * 1024 * 1024,
    private val globalLimit: Long = 128L * 1024 * 1024,
    private val entryLimit: Int = 256,
    private val now: () -> Long = System::currentTimeMillis,
    private val secrets: () -> SecretBox,
) {
    // A tab can outlive a host or session deleted from another screen.
    private val removed = mutableSetOf<String>()

    fun forget(prefix: String) = ImageWrites.await { remove(prefix) }

    private fun remove(prefix: String) {
        removed += prefix
        files(prefix).forEach { it.delete() }
    }

    /** The database may have committed a host deletion just before process death. */
    fun cachedHosts(): Set<Long> = files().mapNotNull { it.name.substringBefore('-').toLongOrNull() }
        .filter { it > 0L }.toSet()

    /** Only a complete inventory of this SSH host and tmux socket proves an absence. */
    fun retainSessions(socket: String, live: Set<String>) = ImageWrites.enqueue {
        files(socket).map { socket + it.name.removePrefix(socket).substringBefore('-') + "-" }
            .toSet().minus(live).forEach(::remove)
    }

    // An unverified delete must not leave old pixels waiting for a later verified attach.
    // Invalidation, unlike a confirmed end, allows subsequent verified transmissions.
    fun invalidate(authority: String, terminal: String) = ImageWrites.enqueue {
        files(authority).filter { terminal in it.name }.forEach { it.delete() }
    }

    fun flush() {
        ImageWrites.await { Unit }
    }

    /** Import on the terminal thread, after preceding writes. Never pass a live handle to the worker. */
    fun restore(prefix: String, load: (Long, ByteArray) -> Boolean) {
        val records = ImageWrites.await {
            if (removed.any(prefix::startsWith)) return@await emptyList()
            if (!reserve(null, 0)) return@await emptyList()
            val files = files(prefix).sortedBy { it.order }
            if (files.isEmpty()) return@await emptyList()
            val box = runCatching { secrets() }.getOrNull() ?: return@await emptyList()
            files.mapNotNull { read(it, prefix, box) }
        }
        // One terminal's sealed records are bounded by terminalLimit. Decoding images
        // belongs on the terminal thread and must not hold up the disk worker.
        // A record that fails to import is dropped; the rest still restore.
        for ((key, bytes) in records) {
            val _ = load(key, bytes)
        }
    }

    private fun read(file: File, prefix: String, box: SecretBox): Pair<Long, ByteArray>? {
        val key = file.name.removePrefix(prefix).substringBefore('.').toLongOrNull()
        if (key == null || file.order == null || file.length() <= 28) {
            file.delete()
            return null
        }
        val sealed = runCatching { file.readBytes() }.getOrNull() ?: return null
        val decoded = runCatching { box.openBytes(sealed, file.aad()) }
        if (decoded.exceptionOrNull() is AEADBadTagException) file.delete()
        val data = decoded.getOrNull() ?: return null
        file.setLastModified(now())
        return key to data
    }

    /** A terminal can stay open long after the last image command. */
    fun touch(prefix: String) = ImageWrites.enqueue {
        val time = now()
        files(prefix).forEach { it.setLastModified(time) }
    }

    fun update(
        prefix: String,
        deleted: Set<Long>,
        changed: Set<Long>,
        retransmitted: Set<Long> = changed,
        export: (Long) -> ByteArray?,
    ) {
        if (deleted.isNotEmpty()) ImageWrites.enqueue { delete(prefix, deleted) }
        for (key in changed) {
            val data = export(key)?.takeIf { it.size <= terminalLimit && it.size <= 32 * 1024 * 1024 }
            val fresh = key in retransmitted
            ImageWrites.enqueue(data?.size ?: 0) { replace(prefix, key, fresh, data) }
        }
    }

    private fun delete(prefix: String, keys: Set<Long>) {
        files(prefix).filter { it.name.removePrefix(prefix).substringBefore('.').toLongOrNull() in keys }
            .forEach { it.delete() }
    }

    // Creation order is authenticated separately from last use. Changing a placement
    // must not make an older image the newest transmission for its Kitty number.
    private fun replace(prefix: String, key: Long, fresh: Boolean, data: ByteArray?) {
        if (removed.any(prefix::startsWith)) return
        val records = files(prefix)
        val old = records.firstOrNull { it.name.startsWith("$prefix$key.") }
        val order = old?.order?.takeUnless { fresh } ?: ((records.maxOfOrNull { it.order ?: 0L } ?: 0L) + 1)
        if (old != null && !old.delete()) return
        if (data == null) return
        val file = File(directory, "$prefix$key.$order")
        runCatching {
            val sealed = secrets().sealBytes(data, file.aad())
            val size = sealed.size.toLong()
            if (size > minOf(terminalLimit, globalLimit)) {
                reserve(null, 0)
                return
            }
            if (!reserve(file.terminal, size)) return
            directory.mkdirs()
            val atomic = AtomicFile(file)
            val stream = atomic.startWrite()
            try {
                stream.write(sealed)
                atomic.finishWrite(stream)
            } catch (e: IOException) {
                atomic.failWrite(stream)
                throw e
            }
            file.setLastModified(now())
        }.onFailure { AtomicFile(file).delete() }
    }

    private fun File.aad(): ByteArray = "abyssh:kitty:v1:$name".toByteArray()
    private val File.order: Long? get() = name.substringAfterLast('.', "").toLongOrNull()
    private val File.terminal: String get() = name.substringBefore("-plain-").let {
        if (it == name) name.substringBeforeLast('-') else "$it-plain"
    }

    private fun files(prefix: String = "") = directory.listFiles { file -> file.name.startsWith(prefix) }.orEmpty()

    fun trim() {
        ImageWrites.await { reserve(null, 0) }
    }

    /** Reserve both budgets before the first byte of a new AtomicFile is written. */
    private fun reserve(target: String?, incoming: Long): Boolean {
        val cutoff = now() - TimeUnit.DAYS.toMillis(7)
        var total = incoming
        val counts = mutableMapOf<String, Int>()
        val sizes = mutableMapOf<String, Long>()
        if (target != null) {
            counts[target] = 1
            sizes[target] = incoming
        }
        files().filter { it.name.endsWith(".new") }.forEach {
            AtomicFile(File(directory, it.name.removeSuffix(".new"))).delete()
            if (it.exists()) return false
        }
        val byAge = files().map { it to it.lastModified() }
            .sortedWith(compareByDescending<Pair<File, Long>> { it.second }.thenByDescending { it.first.order })
        for ((file, modified) in byAge) {
            val terminal = file.terminal
            val count = counts[terminal] ?: 0
            val used = sizes[terminal] ?: 0L
            val size = file.length()
            if (modified <= cutoff || size <= 0L ||
                count >= entryLimit || used + size > terminalLimit || total + size > globalLimit
            ) {
                if (!file.delete()) return false
            } else {
                total += size
                counts[terminal] = count + 1
                sizes[terminal] = used + size
            }
        }
        return true
    }
}

/** Tracks only the image revisions of one live terminal. Native generations start over on import. */
internal class KittyImagePersistence(private val store: KittyImageStore, private val bridge: GhosttyBridge) {
    private data class Revision(val transmission: Long, val version: Long)
    var prefix: String? = null
        private set
    private var uncertain: ImageScope? = null
    var checking = false
        private set
    private var pendingDelete = false
    private var verificationFailed = false

    // Images stored after this arrived since the owner was last verified.
    private var verifiedStamp = 0L
    private var revisions = emptyMap<Long, Revision>()
    private var touched = 0L

    /**
     * Whether to leave images out of snapshots. Every redraw of a placeholder starts a
     * check, so a verified window keeps its images meanwhile, or scrolling would make
     * them blink. After a window switch they may show under the new window until the reply.
     */
    val hidden: Boolean get() = checking && (prefix == null || verificationFailed)

    fun attach(handle: Long, target: String?, carried: Boolean, unverified: ImageScope? = null) {
        prefix = target
        uncertain = unverified
        revisions = emptyMap()
        if (target == null) return
        touched = System.currentTimeMillis()
        if (!carried) store.restore(target) { key, bytes -> bridge.nativeImportImage(handle, key, bytes) }
        revisions = index(handle, force = true).orEmpty()
    }

    fun identify(handle: Long, state: State) {
        when (state) {
            is State.Shell -> {
                detach()
                bridge.nativeClearImages(handle)
                uncertain = state.uncertainty
            }

            is State.Checking -> {
                // A check that follows a failed one still covers everything since the last reply.
                if (!checking) verifiedStamp = bridge.nativeImageStamp(handle)
                checking = true
                uncertain = state.uncertainty
            }

            State.Uncertain -> {
                verificationFailed = true
                invalidatePending()
            }

            is State.Verified -> confirm(handle, state)
        }
    }

    private fun confirm(handle: Long, owner: State.Verified) {
        checking = false
        verificationFailed = false
        when {
            owner.mixed -> {
                // Several windows showed during one check, so nothing tells whose
                // images arrived. Never give one window's pixels to another.
                detach()
                bridge.nativeClearImages(handle)
                attach(handle, owner.prefix, carried = false)
            }

            prefix == null -> {
                if (pendingDelete) store.invalidate(owner.prefix, "-plain-")
                adopt(handle, owner.prefix)
            }

            prefix != owner.prefix -> {
                // Nothing reports a switch to a window without images, so the first
                // image sent there starts the check that finds the new window.
                detach()
                bridge.nativeClearOlderImages(handle, verifiedStamp)
                adopt(handle, owner.prefix)
            }

            else -> saveChanges(handle)
        }
        pendingDelete = false
        uncertain = null
    }

    // Live transmissions win over older records: native import rejects a duplicate ID
    // on the same screen.
    private fun adopt(handle: Long, owner: String) {
        prefix = owner
        saveChanges(handle)
        attach(handle, owner, carried = false)
    }

    private fun invalidatePending() {
        if (pendingDelete) uncertain?.let { store.invalidate(it.authority, it.terminal) }
        pendingDelete = false
    }

    fun detach() {
        invalidatePending()
        checking = false
        verificationFailed = false
        if (revisions.isNotEmpty()) prefix?.let(store::touch)
        prefix = null
        uncertain = null
        revisions = emptyMap()
    }

    fun saveChanges(handle: Long, invalidated: Boolean = false) {
        if (checking) {
            // Leave both the live storage and the last verified revision index
            // intact. A same-owner reply commits the complete delta once.
            pendingDelete = pendingDelete || invalidated
            if (verificationFailed) invalidatePending()
            return
        }
        if (invalidated) uncertain?.let { store.invalidate(it.authority, it.terminal) }
        val target = prefix ?: return
        if (revisions.isNotEmpty() && System.currentTimeMillis() - touched >= TimeUnit.DAYS.toMillis(1)) {
            store.touch(target)
            touched = System.currentTimeMillis()
        }
        val current = index(handle, force = false) ?: return
        val changed = current.filter { (key, version) -> revisions[key] != version }.keys
        val deleted = revisions.keys - current.keys
        if (changed.isNotEmpty() || deleted.isNotEmpty()) {
            val fresh = changed.filterTo(mutableSetOf()) { revisions[it]?.transmission != current[it]?.transmission }
            store.update(target, deleted, changed, fresh) { bridge.nativeExportImage(handle, it) }
        }
        revisions = current
    }

    private fun index(handle: Long, force: Boolean): Map<Long, Revision>? {
        val bytes = bridge.nativeImageIndex(handle, force) ?: return null
        val records = ByteBuffer.wrap(bytes)
        return buildMap {
            while (records.hasRemaining()) put(records.long, Revision(records.long, records.long))
        }
    }
}
