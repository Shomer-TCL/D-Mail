package com.shomer.email.ui

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import com.shomer.email.FlavorConfig
import com.shomer.email.mail.MailPartLimits

/** External share intents cannot choose an account, load a draft, or set recipients. */
class ComposeShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (FlavorConfig.ATTACHMENTS) {
            runCatching {
                sanitise(this, intent) { uri ->
                    checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                }?.let(::startActivity)
            }
        }
        finish()
    }

    companion object {
        @Suppress("DEPRECATION")
        internal fun sanitise(context: Context, source: Intent, allowed: (Uri) -> Boolean): Intent? {
            if (source.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return null
            val text = source.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.take(100_000)
            val streams = mutableListOf<Uri>()
            val limit = MailPartLimits.MAX_FILES_PER_PICK
            var overflow = 0
            if (source.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) {
                source.clipData?.let { clip ->
                    val inspect = minOf(clip.itemCount, limit)
                    overflow = clip.itemCount - inspect
                    repeat(inspect) { clip.getItemAt(it).uri?.let(streams::add) }
                }
                if (source.action == Intent.ACTION_SEND) {
                    (source.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let(streams::add)
                } else source.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { extras ->
                    // Android can represent the same selection in both ClipData and EXTRA_STREAM.
                    overflow = maxOf(overflow, extras.size - limit)
                    streams.addAll(extras.take(limit))
                }
            }
            val allowedUris = streams.distinct().filter {
                it.scheme == "content" && it.authority != "${context.packageName}.fileprovider" && allowed(it)
            }
            val uris = allowedUris.take(limit)
            val skipped = maxOf(overflow, allowedUris.size - uris.size)
            if (text.isNullOrBlank() && uris.isEmpty()) return null
            return Intent(context, ComposeActivity::class.java)
                .setAction(Intent.ACTION_SEND)
                .putExtra(Intent.EXTRA_TEXT, text)
                .putExtra(ComposeActivity.EXTRA_SHARE_FILES_SKIPPED, skipped)
                .apply {
                    if (uris.isNotEmpty()) {
                        clipData = ClipData.newRawUri("Attachments", uris.first()).apply {
                            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                        }
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
        }
    }
}
