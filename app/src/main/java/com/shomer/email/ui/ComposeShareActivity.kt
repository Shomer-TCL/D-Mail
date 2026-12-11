package com.shomer.email.ui

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import com.shomer.email.FlavorConfig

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
            if (source.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) {
                source.clipData?.let { clip ->
                    repeat(minOf(clip.itemCount, 32)) { clip.getItemAt(it).uri?.let(streams::add) }
                }
                if (source.action == Intent.ACTION_SEND) {
                    (source.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let(streams::add)
                } else source.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.take(32)?.let(streams::addAll)
            }
            val uris = streams.distinct().filter {
                it.scheme == "content" && it.authority != "${context.packageName}.fileprovider" && allowed(it)
            }.take(32)
            if (text.isNullOrBlank() && uris.isEmpty()) return null
            return Intent(context, ComposeActivity::class.java)
                .setAction(Intent.ACTION_SEND)
                .putExtra(Intent.EXTRA_TEXT, text)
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
