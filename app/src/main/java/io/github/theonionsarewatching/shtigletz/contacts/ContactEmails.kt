package io.github.theonionsarewatching.shtigletz.contacts

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

/** Name + email pairs from the phone's own contacts (local only, no network). */
object ContactEmails {
    data class Entry(val name: String, val email: String) {
        val label: String get() = if (name.isBlank() || name == email) email else "$name <$email>"
    }

    fun hasPermission(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    /** Call off the main thread. Empty if no permission. */
    fun all(ctx: Context): List<Entry> {
        if (!hasPermission(ctx)) return emptyList()
        val out = ArrayList<Entry>()
        val seen = HashSet<String>()
        runCatching {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY,
                    ContactsContract.CommonDataKinds.Email.ADDRESS
                ),
                null, null,
                ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY + " COLLATE NOCASE ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val email = c.getString(1)?.trim().orEmpty()
                    if (email.isEmpty() || !seen.add(email.lowercase())) continue
                    out.add(Entry(c.getString(0)?.trim().orEmpty(), email))
                }
            }
        }
        return out
    }
}
