package com.shomer.email.ui

import android.content.Context
import android.graphics.BitmapFactory
import com.shomer.email.FlavorConfig
import com.shomer.email.attach.AttachmentOps
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImageSource
import java.io.File
import java.util.Locale

/** Original save is a file action, never a second full-size render or a new image source. */
internal object ReaderOriginalImage {
    fun maySave() = FlavorConfig.IMAGES && FlavorConfig.ATTACHMENTS

    data class Info(val mime: String, val width: Int, val height: Int)
    sealed interface Result {
        data class Saved(val location: String) : Result
        data class Refused(val reason: ImageSource.Result.Failure) : Result
        data object LocalFailure : Result
    }

    /** Header/dimension inspection only. Keep exact file bytes, never decode pixels. */
    fun inspect(file: File, declaredMime: String): Info? {
        if (!maySave() || !declaredMime.startsWith("image/", ignoreCase = true) ||
            !file.isFile || file.length() <= 0L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true; inScaled = false }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, bounds) }
        val actual = bounds.outMimeType?.lowercase(Locale.ROOT)?.takeIf { it.startsWith("image/") }
        if (actual != null && bounds.outWidth > 0 && bounds.outHeight > 0)
            return Info(actual, bounds.outWidth, bounds.outHeight)
        // AVIF/HEIF may be valid originals even when this Android version
        // cannot decode them. Validate the ISO-BMFF signature; never render it.
        val type = runCatching {
            val h = ByteArray(32)
            val n = file.inputStream().use { it.read(h) }
            if (n < 16 || String(h, 4, 4, Charsets.US_ASCII) != "ftyp") null
            else when (String(h, 8, 4, Charsets.US_ASCII)) {
                "avif", "avis" -> "image/avif"
                "heic", "heix", "hevc", "hevx" -> "image/heic"
                "mif1", "msf1" -> "image/heif"
                else -> null
            }
        }.getOrNull() ?: return null
        return Info(type, 0, 0)
    }

    fun name(number: Int, mime: String): String {
        val ext = when (mime.lowercase(Locale.ROOT)) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/bmp" -> "bmp"
            "image/x-icon", "image/vnd.microsoft.icon" -> "ico"
            "image/heif", "image/heic" -> "heic"
            "image/avif" -> "avif"
            else -> "img"
        }
        return "image-${number.coerceAtLeast(1)}.$ext"
    }

    fun sameMessage(original: MailDb.CachedMessage, current: MailDb.CachedMessage): Boolean =
        original.accountId == current.accountId && original.folder == current.folder &&
            original.uidValidity > 0L && original.uidValidity == current.uidValidity && original.uid == current.uid &&
            original.bodyFetched && current.bodyFetched && !original.bodyTooLarge && !current.bodyTooLarge &&
            original.bodyPlain == current.bodyPlain && original.bodyHtml == current.bodyHtml

    fun publish(context: Context, temp: File, declaredMime: String, number: Int,
                commitWhileOwned: (() -> Boolean) -> Boolean, checkActive: () -> Unit,
                onProgress: (Long) -> Unit = {}): Result {
        require(maySave())
        checkActive()
        val info = inspect(temp, declaredMime) ?: return Result.Refused(ImageSource.Result.Failure.UNSUPPORTED)
        checkActive()
        val location = AttachmentOps.saveToDownloads(context, temp, name(number, info.mime), info.mime,
            commitWhileOwned, onProgress = onProgress, checkActive = checkActive)
        return if (location == null) Result.LocalFailure else Result.Saved(location)
    }
}
