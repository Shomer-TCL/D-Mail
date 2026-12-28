package com.shomer.email.attach

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

internal object AttachmentCache {
    const val MAX_BYTES = 32L * 1024L * 1024L

    internal const val MAX_TOTAL_BYTES = 64L * 1024L * 1024L
    internal const val MAX_FILES = 64
    private val lock = Any()
    private val generations = mutableMapOf<String, Long>()
    private val preparedRoots = mutableSetOf<String>()
    private var downloading = 0
    private val pins = mutableMapOf<String, Int>()
    private val openUntil = mutableMapOf<String, Long>()
    private const val OPEN_GRACE_MS = 5 * 60 * 1000L

    internal fun <T> withPinned(file: File, operation: () -> T): T? {
        val path = file.canonicalPath
        synchronized(lock) {
            if (!file.isFile) return null
            pins[path] = (pins[path] ?: 0) + 1
        }
        try { return operation() }
        finally {
            synchronized(lock) {
                val n = (pins[path] ?: 1) - 1
                if (n <= 0) pins.remove(path) else pins[path] = n
            }
        }
    }

    internal fun protectOpened(file: File) = synchronized(lock) {
        val now = System.currentTimeMillis()
        openUntil.entries.removeAll { it.value <= now }
        openUntil[file.canonicalPath] = now + OPEN_GRACE_MS
    }

    data class Lease internal constructor(val root: File, val key: String, val generation: Long)

    fun accountKey(account: String): String = identity(account, "bucket", 1, 1, 0)

    fun lease(cacheDir: File, account: String): Lease = synchronized(lock) {
        val key = accountKey(account)
        val root = File(cacheDir, "attachments")
        if (preparedRoots.add(root.absolutePath)) {
            // Legacy cache has no per-account index; remove it rather than retaining private data.
            File(root, "v2").deleteRecursively()
            File(root, "staging").deleteRecursively()
        }
        Lease(root, key, generations[key] ?: 0L)
    }

    fun clearAccount(cacheDir: File, account: String) = synchronized(lock) {
        val key = accountKey(account)
        generations[key] = (generations[key] ?: 0L) + 1
        val root = File(cacheDir, "attachments")
        val targets = listOf(File(root, "v3/$key"), File(root, "staging/$key"), File(root, "v2"))
        val complete = targets.map { !it.exists() || it.deleteRecursively() }.all { it }
        val prefix = File(root, "v3/$key").canonicalPath + File.separator
        openUntil.keys.removeAll { it.startsWith(prefix) }
        check(complete) { "Could not remove cached attachments" }
    }

    fun ensureScoped(lease: Lease, dest: File, maxBytes: Long = MAX_BYTES,
                     write: (File) -> Boolean): Boolean {
        fun current() = (generations[lease.key] ?: 0L) == lease.generation
        val work = synchronized(lock) {
            if (!current()) return false
            val bucket = File(lease.root, "v3/${lease.key}")
            if (!dest.canonicalPath.startsWith(bucket.canonicalPath + File.separator)) return false
            if (dest.isFile) {
                dest.setLastModified(System.currentTimeMillis())
                return true
            }
            if (downloading >= 2) return false
            val stage = File(lease.root, "staging/${lease.key}")
            if (!stage.isDirectory && !stage.mkdirs()) return false
            File.createTempFile(".part-", ".tmp", stage).also { downloading++ }
        }
        return try {
            if (!write(work) || work.length() > maxBytes) return false
            synchronized(lock) {
                if (!current() || !work.isFile) return false
                FileOutputStream(work, true).use { it.fd.sync() }
                if (dest.isFile) {
                    dest.setLastModified(System.currentTimeMillis())
                    return true
                }
                // A large explicitly opened file may occupy the cache itself;
                // the transfer was governed by actual available disk space.
                if (!prune(File(lease.root, "v3"), work.length(), maxOf(MAX_TOTAL_BYTES, work.length())) &&
                    maxBytes <= MAX_BYTES) return false
                val dir = dest.parentFile ?: return false
                if (!dir.isDirectory && !dir.mkdirs()) return false
                work.renameTo(dest).also { if (it) dest.setLastModified(System.currentTimeMillis()) }
            }
        } finally {
            synchronized(lock) {
                work.delete()
                work.parentFile?.delete()
                downloading--
            }
        }
    }

    /** One account-scoped temporary transfer using the same admission and cleanup
     * gate as attachments, but never persisted in the cache or exposed as a file. */
    internal fun <T> withTemporary(lease: Lease, operation: (File) -> T): T? {
        val work = synchronized(lock) {
            if ((generations[lease.key] ?: 0L) != lease.generation || downloading >= 2) return null
            val stage = File(lease.root, "staging/${lease.key}")
            if (!stage.isDirectory && !stage.mkdirs()) return null
            File.createTempFile(".original-", ".tmp", stage).also { downloading++ }
        }
        return try {
            operation(work)
        } finally {
            synchronized(lock) {
                work.delete()
                work.parentFile?.delete()
                downloading--
            }
        }
    }

    internal fun prune(root: File, incoming: Long, limit: Long = MAX_TOTAL_BYTES, maxCount: Int = MAX_FILES): Boolean = synchronized(lock) {
        val files = root.walkBottomUp().filter { it.isFile }.sortedBy { it.lastModified() }.toList()
        var total = files.sumOf { it.length() }
        var count = files.size
        for (file in files) {
            if (incoming <= limit && total <= limit - incoming && count < maxCount) break
            val path = file.canonicalPath
            if ((pins[path] ?: 0) > 0 || (openUntil[path] ?: 0) > System.currentTimeMillis()) continue
            val size = file.length()
            if (file.delete()) {
                count--
                total -= size
                file.parentFile?.delete()
            }
        }
        incoming <= limit && total <= limit - incoming && count < maxCount
    }

    fun identity(account: String, folder: String, validity: Long, uid: Long, part: Int): String {
        require(account.isNotBlank() && folder.isNotBlank() && validity > 0 && uid > 0 && part >= 0)
        return digest(listOf(account, folder, validity.toString(), uid.toString(), part.toString()))
    }

    /** Neither message-part display metadata nor a changed IMAP endpoint may
     * reuse bytes from an older descriptor with the same numeric part index. */
    fun descriptorKey(endpoint: List<String>, name: String, mime: String, size: Int): String =
        digest(endpoint + listOf(name, mime, size.toString()))

    private fun digest(values: List<String>): String {
        val hash = MessageDigest.getInstance("SHA-256")
        values.forEach { value ->
            val bytes = value.toByteArray(Charsets.UTF_8)
            hash.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
            hash.update(':'.code.toByte())
            hash.update(bytes)
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun ensure(dest: File, write: (File) -> Boolean): Boolean {
        if (dest.isFile) return true
        val dir = dest.parentFile ?: return false
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return false
        val temp = File.createTempFile(".part-", ".tmp", dir)
        return try {
            if (!write(temp) || temp.length() > MAX_BYTES) false
            else {
                FileOutputStream(temp, true).use { it.fd.sync() }
                temp.renameTo(dest) || dest.isFile
            }
        } finally {
            temp.delete()
        }
    }

    fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long = MAX_BYTES,
                    checkActive: () -> Unit = {}) {
        FileTransfer.copy(input, output, maxBytes, checkActive)
    }
}
