package com.shomer.email.mail

import android.content.Context
import android.util.AtomicFile
import com.shomer.email.db.MailDb
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Private restart recovery; never mutates the already-saved IMAP draft. */
internal class ComposerJournal(context: Context) {
    private val root = File(context.filesDir, "composer-journal")
    data class Edit(val key: String, val baseline: String, val draft: MailDb.Pending, val sourceRevision: Long? = null)
    private fun dir(key: String): File {
        require(KEY.matches(key))
        return File(root, key)
    }

    fun put(edit: Edit) {
        val target = AtomicFile(File(dir(edit.key), "draft.json"))
        val p = edit.draft
        val files = JSONArray().apply {
            p.files.forEach { put(JSONObject().put("path", it.path).put("name", it.name).put("mime", it.mime)) }
        }
        val raw = JSONObject().put("id", p.id).put("account", p.accountId).put("baseline", edit.baseline)
            .put("to", p.to).put("cc", p.cc).put("subject", p.subject).put("body", p.body)
            .put("inReplyTo", p.inReplyTo).put("refs", p.refs).put("files", files)
        edit.sourceRevision?.let { raw.put("sourceRevision", it) }
        val stream = target.startWrite()
        try {
            stream.write(raw.toString().toByteArray(Charsets.UTF_8))
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
    }

    fun get(key: String): Edit? = runCatching {
        val f = JSONObject(AtomicFile(File(dir(key), "draft.json")).readFully().toString(Charsets.UTF_8))
        val a = f.getJSONArray("files")
        Edit(key, f.getString("baseline"), MailDb.Pending(
            id = f.getLong("id"), accountId = f.getString("account"),
            to = f.getString("to"), cc = f.getString("cc"), subject = f.getString("subject"),
            body = f.getString("body"), inReplyTo = f.getString("inReplyTo"), refs = f.getString("refs"),
            files = (0 until a.length()).map {
                val row = a.getJSONObject(it)
                MailDb.PendingFile(row.getString("path"), row.getString("name"), row.getString("mime"))
            }), f.optLong("sourceRevision", -1L).takeIf { it > 0L })
    }.getOrNull()

    fun list(accountId: String): List<Edit> = root.listFiles().orEmpty()
        .sortedByDescending { File(it, "draft.json").lastModified() }
        .mapNotNull { get(it.name) }.filter { it.draft.accountId == accountId }

    fun stage(key: String): File {
        val target = dir(key)
        check(target.isDirectory || target.mkdirs())
        return File.createTempFile("attachment-", ".part", target)
    }

    fun remove(key: String) { dir(key).deleteRecursively() }

    /** Account removal never deletes a non-completed or another account's recovery. */
    fun clearCompletedAccount(accountId: String, finished: (String) -> Boolean) {
        list(accountId).filter { finished(it.key) }.forEach {
            val target = dir(it.key)
            check(!target.exists() || target.deleteRecursively())
        }
    }

    class TooLarge : IOException()

    companion object {
        private val KEY = Regex("[a-f0-9-]{36}")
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
