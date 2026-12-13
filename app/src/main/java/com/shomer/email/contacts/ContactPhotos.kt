package com.shomer.email.contacts

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.provider.ContactsContract
import android.util.LruCache
import androidx.core.content.ContextCompat
import java.util.Locale

/** Sender avatar thumbnails come ONLY from local contacts. */
object ContactPhotos {
    private const val EDGE = 128
    private const val CACHE_BYTES = 512 * 1024
    private const val CACHE_ENTRIES = 128
    private const val PHOTO_TTL_MS = 5 * 60_000L
    private data class Entry(val photo: Bitmap?, val checkedAt: Long)

    private val guard = Any()
    private val cache = object : LruCache<String, Entry>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Entry): Int =
            maxOf(CACHE_BYTES / CACHE_ENTRIES, value.photo?.allocationByteCount ?: 0)
    }

    private fun allowed(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** Call on a background dispatcher. Empty results expire; revoked grants clear cached photos. */
    fun lookup(context: Context, email: String): Bitmap? {
        val key = email.trim().lowercase(Locale.ROOT)
        if (key.isBlank() || key.length > 512) return null
        if (!allowed(context)) {
            synchronized(guard) { cache.evictAll() }
            return null
        }
        val now = SystemClock.elapsedRealtime()
        synchronized(guard) {
            cache.get(key)?.takeIf { now - it.checkedAt < PHOTO_TTL_MS }?.let { return it.photo }
        }
        val photo = runCatching { thumbnail(context, key) }.getOrNull()
        synchronized(guard) {
            if (!allowed(context)) {
                cache.evictAll()
                return null
            }
            cache.put(key, Entry(photo, now))
        }
        return photo
    }

    private fun thumbnail(context: Context, key: String): Bitmap? {
        val resolver = context.contentResolver
        val uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Email.CONTENT_LOOKUP_URI, Uri.encode(key))
        val id = resolver.query(uri, arrayOf(ContactsContract.CommonDataKinds.Email.CONTACT_ID), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getLong(0) else null } ?: return null
        val contact = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, id)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ContactsContract.Contacts.openContactPhotoInputStream(resolver, contact)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
            Unit
        } ?: return null
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w !in 1..16_384 || h !in 1..16_384) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(w, h)
            inScaled = false
        }
        return ContactsContract.Contacts.openContactPhotoInputStream(resolver, contact)?.use {
            BitmapFactory.decodeStream(it, null, opts)
                ?.takeIf { bitmap -> bitmap.width <= EDGE && bitmap.height <= EDGE }
        }
    }

    internal fun sampleSize(width: Int, height: Int): Int {
        val longest = maxOf(width, height).coerceAtLeast(1)
        var sample = 1
        while ((longest.toLong() + sample - 1) / sample > EDGE) sample *= 2
        return sample
    }
}
