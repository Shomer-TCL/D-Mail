package com.shomer.email.mail

import android.content.Context
import android.util.AtomicFile
import com.shomer.email.db.MailDb
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Private restart recovery; never mutates the already-saved IMAP draft. */
internal class ComposerJournal(context: Context) {
    private val root = File(context.filesDir, "composer-journal")
    data class Edit(val key: String, val baseline: String, val draft: MailDb.Pending, val sourceRevision: Long? = null,
        val sharedCursor: Int = 0, val resumeCheckpoint: String? = null, val quoteEdit: String? = null)

    /** Only one live editor may claim this recovery token; rotations release ownership. */
    fun claim(key: String, owner: Any): Boolean {
        val path = dir(key).path
        if (retiring.contains(path) || freezes.containsKey(path) || editors.putIfAbsent(path, owner) != null)
            return false
        if (retiring.contains(path) || freezes.containsKey(path)) {
            editors.remove(path, owner)
            return false
        }
        return true
    }
    fun release(key: String, owner: Any) { editors.remove(dir(key).path, owner) }

    fun enqueue(edit: Edit, strict: Boolean = false): CompletableDeferred<Boolean> {
        val key = dir(edit.key).path
        latest[key] = edit
        val result = CompletableDeferred<Boolean>()
        writes.execute {
            val committed = !strict && latest[key] !== edit || runCatching { put(edit) }.isSuccess
            latest.remove(key, edit)
            result.complete(committed)
        }
        return result
    }

    /** The non-cancellable Outbox freeze exclusively owns its recovery bytes until it resolves. */
    fun queueFreeze(key: String): CompletableDeferred<Boolean>? = if (KEY.matches(key)) freezes[dir(key).path] else null

    fun beginQueueFreeze(key: String, owner: Any): CompletableDeferred<Boolean>? {
        val path = dir(key).path
        if (editors[path] !== owner || retiring.contains(path)) return null
        val result = CompletableDeferred<Boolean>()
        return if (freezes.putIfAbsent(path, result) == null) result else null
    }

    fun finishQueueFreeze(key: String, result: CompletableDeferred<Boolean>, queued: Boolean) {
        val path = dir(key).path
        if (freezes[path] !== result) return
        if (queued) scheduleRetire(key, path)
        freezes.remove(path, result)
        result.complete(queued)
    }

    fun retire(key: String) {
        val path = dir(key).path
        if (freezes.containsKey(path)) return
        scheduleRetire(key, path)
    }

    private fun scheduleRetire(key: String, path: String) {
        if (!retiring.add(path)) return
        latest.remove(path)
        writes.execute {
            try { remove(key) } finally { retiring.remove(path) }
        }
    }

    fun awaitWrites() = writes.submit {}.get()

    /** Pin only while an editor is making its own immutable recovery copies. */
    class PendingLease internal constructor(internal val paths: List<String>) : AutoCloseable {
        private var closed = false
        override fun close() = synchronized(pins) {
            if (closed) return@synchronized
            closed = true
            for (path in paths) {
                val n = (pins[path] ?: 1) - 1
                if (n == 0) {
                    pins.remove(path)
                    if (deferredDeletes.remove(path)) runCatching { File(path).delete() }
                } else pins[path] = n
            }
        }
    }

    fun pinPending(files: List<MailDb.PendingFile>): PendingLease = synchronized(pins) {
        val paths = files.mapNotNull { runCatching { File(it.path).canonicalPath }.getOrNull() }.distinct()
        for (path in paths) pins[path] = (pins[path] ?: 0) + 1
        PendingLease(paths)
    }

    private fun dir(key: String): File {
        require(KEY.matches(key))
        return File(root, key)
    }

    fun put(edit: Edit) = synchronized(diskLock) {
        val target = AtomicFile(File(dir(edit.key), "draft.json"))
        val p = edit.draft
        val files = JSONArray().apply {
            p.files.forEach { put(JSONObject().put("path", it.path).put("name", it.name).put("mime", it.mime)) }
        }
        val raw = JSONObject().put("id", p.id).put("account", p.accountId).put("baseline", edit.baseline)
            .put("to", p.to).put("cc", p.cc).put("subject", p.subject).put("body", p.body)
            .put("inReplyTo", p.inReplyTo).put("refs", p.refs).put("files", files)
            .put("responseOrigin", p.responseOrigin)
            .put("replyQuoteOffset", p.replyQuoteOffset)
            .put("sharedCursor", edit.sharedCursor)
        edit.sourceRevision?.let { raw.put("sourceRevision", it) }
        edit.resumeCheckpoint?.let { raw.put("resumeCheckpoint", it) }
        edit.quoteEdit?.let { raw.put("quoteEdit", it) }
        val stream = target.startWrite()
        try {
            val bytes = raw.toString().toByteArray(Charsets.UTF_8)
            stream.write(bytes)
            stream.fd.sync() // AtomicFile itself only logs sync failures on some Android releases.
            target.finishWrite(stream)
            check(target.readFully().contentEquals(bytes)) { "Could not commit draft recovery" }
            runCatching { collectUnreferenced(edit.key, edit.draft.files) }
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
    }

    fun get(key: String): Edit? {
        if (!KEY.matches(key)) return null
        val path = dir(key).path
        if (retiring.contains(path)) return null
        return latest[path] ?: synchronized(diskLock) {
            if (retiring.contains(path)) null else latest[path] ?: read(key)
        }
    }

    private fun read(key: String): Edit? = runCatching {
        val f = JSONObject(AtomicFile(File(dir(key), "draft.json")).readFully().toString(Charsets.UTF_8))
        val a = f.getJSONArray("files")
        Edit(key, f.getString("baseline"), MailDb.Pending(
            id = f.getLong("id"), accountId = f.getString("account"),
            to = f.getString("to"), cc = f.getString("cc"), subject = f.getString("subject"),
            body = f.getString("body"), inReplyTo = f.getString("inReplyTo"), refs = f.getString("refs"),
            responseOrigin = f.optString("responseOrigin"),
            replyQuoteOffset = f.optInt("replyQuoteOffset", -1),
            files = (0 until a.length()).map {
                val row = a.getJSONObject(it)
                MailDb.PendingFile(row.getString("path"), row.getString("name"), row.getString("mime"))
            }), f.optLong("sourceRevision", -1L).takeIf { it > 0L },
            f.optInt("sharedCursor", 0).coerceIn(0, MailPartLimits.MAX_FILES_PER_PICK),
            f.optString("resumeCheckpoint").takeIf { KEY.matches(it) },
            if (f.has("quoteEdit")) f.getString("quoteEdit").takeIf { it.toByteArray(Charsets.UTF_8).size <= PendingTextBudget.MAX_BODY_BYTES } else null)
    }.getOrNull()

    fun entries(accountId: String): Sequence<Edit> = root.listFiles().orEmpty()
        .sortedByDescending { File(it, "draft.json").lastModified() }.asSequence()
        .mapNotNull { get(it.name) }.filter { it.draft.accountId == accountId }

    fun list(accountId: String): List<Edit> = entries(accountId).toList()

    fun stage(key: String): File {
        val target = dir(key)
        check(target.isDirectory || target.mkdirs())
        return File.createTempFile("attachment-", ".part", target)
    }

    fun owns(key: String, file: File): Boolean = runCatching {
        file.canonicalFile.parentFile == dir(key).canonicalFile && file.name.startsWith("attachment-") &&
            file.name.endsWith(".part")
    }.getOrDefault(false)

    /**
     * Keep only durable references and in-flight files. On process start, every unreferenced
     * private stage in a valid journal is reclaimable; do not touch unreadable or unknown data.
     */
    private fun collectUnreferenced(key: String, files: List<MailDb.PendingFile>) {
        val keep = files.mapTo(hashSetOf()) { File(it.path).absolutePath }
        dir(key).listFiles().orEmpty().filter { owns(key, it) && it.absolutePath !in keep &&
            it.absolutePath !in staging }.forEach { runCatching { it.delete() } }
    }

    fun copyAttachment(key: String, budget: Long, input: () -> InputStream, checkActive: () -> Unit): File {
        checkActive()
        val (target, allowed) = synchronized(diskLock) {
            val dirs = root.listFiles().orEmpty().filter { KEY.matches(it.name) }
            dirs.forEach { candidate ->
                val record = read(candidate.name)
                if (record != null) {
                    collectUnreferenced(candidate.name, record.draft.files)
                } else if (candidate.listFiles().orEmpty().none { it.name.startsWith("draft.json") } &&
                    candidate.lastModified() < System.currentTimeMillis() - ORPHAN_AGE_MS) {
                    candidate.listFiles().orEmpty().filter { owns(candidate.name, it) &&
                        it.absolutePath !in staging }.forEach { runCatching { it.delete() } }
                }
            }
            var stored = reservations.values.sum()
            var count = reservations.size
            dirs.forEach { candidate ->
                candidate.listFiles().orEmpty().filter { owns(candidate.name, it) &&
                    it.absolutePath !in reservations }.forEach {
                    stored += it.length()
                    ++count
                }
            }
            if (count >= MAX_SPOOL_FILES || stored >= MAX_SPOOL_BYTES) throw StorageFull()
            if (budget < 0) throw TooLarge()
            val allowed = minOf(budget, MAX_SPOOL_BYTES - stored)
            val file = stage(key)
            staging.add(file.absolutePath)
            reservations[file.absolutePath] = allowed
            file to allowed
        }
        try {
            // A slow content provider must not hold the disk mutex or block another composer.
            input().use { stream ->
                FileOutputStream(target).use { output ->
                    copy(stream, output, allowed, checkActive)
                    checkActive()
                    output.fd.sync()
                }
            }
            return target
        } catch (e: Throwable) {
            finishStage(key, target)
            if (e is TooLarge && allowed < budget) throw StorageFull()
            throw e
        } finally {
            synchronized(diskLock) { reservations.remove(target.absolutePath) }
        }
    }

    fun finishStage(key: String, file: File) = synchronized(diskLock) {
        staging.remove(file.absolutePath)
        val record = read(key)
        val definitelyUnreferenced = if (record != null) record.draft.files.none { it.path == file.path }
            else dir(key).listFiles().orEmpty().none { it.name.startsWith("draft.json") }
        if (owns(key, file) && definitelyUnreferenced) file.delete()
        Unit
    }

    fun remove(key: String) = synchronized(diskLock) {
        dir(key).deleteRecursively()
        Unit
    }

    /** Account removal never deletes a non-completed or another account's recovery. */
    fun clearCompletedAccount(accountId: String, finished: (String) -> Boolean) {
        list(accountId).filter { finished(it.key) }.forEach {
            val target = dir(it.key)
            check(!target.exists() || target.deleteRecursively())
        }
    }

    class TooLarge : IOException()
    class StorageFull : IOException()

    companion object {
        private val KEY = Regex("[a-f0-9-]{36}")
        private const val MAX_SPOOL_FILES = 1024
        private const val MAX_SPOOL_BYTES = 128L * 1024 * 1024
        private const val ORPHAN_AGE_MS = 24L * 60 * 60 * 1000
        private val writes = Executors.newSingleThreadExecutor { command ->
            Thread(command, "DMail-composer-journal").apply { isDaemon = true }
        }
        private val diskLock = Any()
        private val latest = ConcurrentHashMap<String, Edit>()
        private val editors = ConcurrentHashMap<String, Any>()
        private val retiring = ConcurrentHashMap.newKeySet<String>()
        private val freezes = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
        private val staging = hashSetOf<String>()
        private val reservations = hashMapOf<String, Long>()
        private val pins = hashMapOf<String, Int>()
        private val deferredDeletes = hashSetOf<String>()

        fun <T> withPendingFiles(block: () -> T): T = synchronized(pins) { block() }

        fun deletePendingFile(file: File) = synchronized(pins) {
            val path = file.canonicalPath
            if ((pins[path] ?: 0) > 0) deferredDeletes.add(path) else file.delete()
            Unit
        }
        fun newKey(): String = UUID.randomUUID().toString()

        /** Bound actual bytes, rather than trusting a provider's reported size. */
        fun copy(input: InputStream, output: OutputStream, max: Long, checkActive: () -> Unit = {}): Long {
            require(max >= 0)
            val buf = ByteArray(16 * 1024)
            var written = 0L
            while (true) {
                checkActive()
                var n = input.read(buf)
                if (n == -1) return written
                if (n == 0) {
                    val byte = input.read()
                    if (byte == -1) return written
                    buf[0] = byte.toByte()
                    n = 1
                }
                if (n > max - written) throw TooLarge()
                output.write(buf, 0, n)
                written += n
            }
        }
    }
}
