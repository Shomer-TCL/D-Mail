package com.shomer.email.ui

import android.content.Context
import android.graphics.BitmapFactory
import com.shomer.email.FlavorConfig
import com.shomer.email.attach.AttachmentCache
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
            !file.isFile || file.length() !in 1L..AttachmentCache.MAX_BYTES) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true; inScaled = false }
        try { BitmapFactory.decodeFile(file.absolutePath, bounds) } catch (_: Exception) { return null }
        val actual = bounds.outMimeType?.lowercase(Locale.ROOT)?.takeIf { it.startsWith("image/") }
            ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return Info(actual, bounds.outWidth, bounds.outHeight)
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
                commitWhileOwned: (() -> Boolean) -> Boolean, checkActive: () -> Unit): Result {
        require(maySave())
        checkActive()
        val info = inspect(temp, declaredMime) ?: return Result.Refused(ImageSource.Result.Failure.UNSUPPORTED)
        checkActive()
        val location = AttachmentOps.saveToDownloads(context, temp, name(number, info.mime), info.mime,
            commitWhileOwned, checkActive)
        return if (location == null) Result.LocalFailure else Result.Saved(location)
    }
}
