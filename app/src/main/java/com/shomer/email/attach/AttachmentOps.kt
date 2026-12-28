package com.shomer.email.attach

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import com.shomer.email.FlavorConfig
import com.shomer.email.mail.BodyExtractor
import com.shomer.email.mail.AttachmentMetadata
import com.shomer.email.mail.MailAccount
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Attachment plumbing for Plus/Pro. Every entry point requires
 * FlavorConfig.ATTACHMENTS; Kosher builds cannot reach any of it.
 * Files are handed off to other apps — D-Mail never renders them.
 */
object AttachmentOps {

    fun metasToJson(metas: List<BodyExtractor.AttachmentMeta>): String? {
        if (metas.isEmpty()) return null
        val arr = JSONArray()
        for (m in metas) arr.put(
            JSONObject().put("i", m.index).put("n", m.name).put("m", m.mime).put("s", m.sizeBytes)
        )
        return arr.toString()
    }

    fun metasFromJson(json: String?): List<BodyExtractor.AttachmentMeta> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                BodyExtractor.AttachmentMeta(
                    index = o.getInt("i"),
                    name = o.optString("n", "attachment"),
                    mime = o.optString("m", "application/octet-stream"),
                    sizeBytes = o.optInt("s", -1)
                )
            }
        }.getOrDefault(emptyList())
    }

    fun sanitize(name: String): String = AttachmentMetadata.name(name)

    fun clearAccountCache(context: Context, account: String) = AttachmentCache.clearAccount(context.cacheDir, account)

    fun cacheFile(
        context: Context, account: MailAccount, folder: String, validity: Long, uid: Long,
        part: BodyExtractor.AttachmentMeta
    ): File {
        val key = AttachmentCache.accountKey(account.id)
        val identity = AttachmentCache.identity(account.id, folder, validity, uid, part.index)
        val endpoint = listOf(account.imapHost, account.imapPort.toString(), account.imapSsl.toString(), account.imapUsername)
        val version = AttachmentCache.descriptorKey(endpoint, part.name, part.mime, part.sizeBytes)
        return File(context.cacheDir, "attachments/v3/$key/$identity-$version/${sanitize(part.name)}")
    }

    fun sizeLabel(bytes: Int): String = when {
        bytes < 0 -> ""
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    }

    /** Hand the file to another app to view. */
    fun open(context: Context, file: File, mime: String): Boolean {
        require(FlavorConfig.ATTACHMENTS)
        return runCatching {
            check(file.isFile && file.canRead())
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, AttachmentMetadata.type(mime))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            AttachmentCache.withPinned(file) {
                AttachmentCache.protectOpened(file)
                context.startActivity(Intent.createChooser(intent, file.name))
                true
            } == true
        }.getOrDefault(false)
    }

    /** Copy to the device Downloads collection. Returns a human-readable location, or null. */
    internal fun saveToDownloads(context: Context, file: File, name: String, mime: String,
                                 commitWhileOwned: (() -> Boolean) -> Boolean,
                                 onProgress: (Long) -> Unit = {}, checkActive: () -> Unit = {}): String? {
        require(FlavorConfig.ATTACHMENTS)
        val clean = sanitize(name)
        return try {
            checkActive()
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, clean)
                    put(MediaStore.Downloads.MIME_TYPE, AttachmentMetadata.type(mime))
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv
                ) ?: return null
                var complete = false
                try {
                    val out = context.contentResolver.openOutputStream(uri) ?: return null
                    val disk = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                        ?.let { File(it, ".space-check") }
                    out.use { target -> file.inputStream().use { input ->
                        FileTransfer.copy(input, target, checkActive = checkActive,
                            checkSpace = disk?.let(FileTransfer::diskGuard) ?: {}, onProgress = onProgress)
                    } }
                    checkActive()
                    val ready = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    if (!commitWhileOwned { context.contentResolver.update(uri, ready, null, null) == 1 }) return null
                    complete = true
                    val publishedName = runCatching {
                        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { row -> if (row.moveToFirst()) row.getString(0)?.takeIf(String::isNotBlank) else null }
                    }.getOrNull()
                    publishedName?.let { "Downloads/$it" } ?: "Downloads"
                } finally {
                    if (!complete) runCatching { context.contentResolver.delete(uri, null, null) }
                }
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null
                if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return null
                val temp = File.createTempFile(".save-", ".tmp", dir)
                try {
                    temp.outputStream().use { target -> file.inputStream().use { input ->
                        FileTransfer.copy(input, target, checkActive = checkActive,
                            checkSpace = FileTransfer.diskGuard(temp), onProgress = onProgress)
                    } }
                    checkActive()
                    val dest = reserveDownloadName(dir, clean) ?: return null
                    if (!commitWhileOwned { temp.renameTo(dest) }) {
                        dest.delete()
                        return null
                    }
                    dest.absolutePath
                } finally {
                    temp.delete()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FileTransfer.NoSpace) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    internal fun reserveDownloadName(dir: File, clean: String): File? {
        val suffixAt = clean.lastIndexOf('.').takeIf { it > 0 } ?: clean.length
        val base = clean.substring(0, suffixAt)
        val extension = clean.substring(suffixAt)
        for (i in 0..999) {
            val candidate = File(dir, if (i == 0) clean else "$base ($i)$extension")
            if (candidate.createNewFile()) return candidate
        }
        return null
    }
}
