package com.shomer.email.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.content.DialogInterface
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.shomer.email.R
import com.shomer.email.security.AccountStore
import com.shomer.email.FlavorConfig
import com.shomer.email.mail.MailPartLimits

/** External share intents cannot choose an account, load a draft, or set recipients. */
class ComposeShareActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!FlavorConfig.ATTACHMENTS) { finish(); return }
        val handoff = runCatching {
            sanitise(this, intent) { uri ->
                checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            }
        }.getOrNull()
        if (handoff == null) {
            android.widget.Toast.makeText(this, R.string.compose_share_unavailable, android.widget.Toast.LENGTH_LONG).show()
            finish()
            return
        }
        fun reportAccountFailure() {
            android.widget.Toast.makeText(this, R.string.account_store_unavailable,
                android.widget.Toast.LENGTH_LONG).show()
            finish()
        }
        setContentView(R.layout.compose_opening)
        lifecycleScope.launch {
            val accounts = try { withContext(Dispatchers.IO) { AccountStore.list(this@ComposeShareActivity) } }
            catch (_: AccountStore.Unavailable) { reportAccountFailure(); return@launch }
            if (isFinishing || isDestroyed) return@launch
            var opening = false
            fun open(id: String) {
                if (isFinishing || opening) return
                opening = true
                lifecycleScope.launch {
                    val selected = try { withContext(Dispatchers.IO) { AccountStore.get(this@ComposeShareActivity, id) } }
                    catch (_: AccountStore.Unavailable) { reportAccountFailure(); return@launch }
                    if (isFinishing || isDestroyed) return@launch
                    if (selected == null) {
                        android.widget.Toast.makeText(this@ComposeShareActivity, R.string.compose_account_unavailable,
                            android.widget.Toast.LENGTH_LONG).show()
                        finish()
                        return@launch
                    }
                    val rejectedFiles = handoff.getBooleanExtra(EXTRA_SHARE_REJECTED_FILES, false)
                    handoff.removeExtra(EXTRA_SHARE_REJECTED_FILES)
                    val shared = handoff.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                    var token: String? = null
                    val staged = try {
                        if (shared.length > INLINE_SHARE_CHARS) {
                            token = withContext(Dispatchers.IO) { ShareTextSeed(applicationContext).stage(selected, shared) }
                            token != null
                        } else true
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        token?.let { ShareTextSeed(applicationContext).retireSoon(it) }; throw e
                    } catch (_: Exception) { false }
                    if (token != null) {
                        handoff.removeExtra(Intent.EXTRA_TEXT)
                        handoff.putExtra(ShareTextSeed.EXTRA, token)
                    }
                    val opened = staged && !isFinishing && !isDestroyed &&
                        runCatching { startActivity(handoff.putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, id)) }.isSuccess
                    if (!opened) token?.let { ShareTextSeed(applicationContext).retireSoon(it) }
                    if (!opened || rejectedFiles) {
                        val notice = if (opened) R.string.compose_share_files_unavailable else R.string.compose_share_unavailable
                        android.widget.Toast.makeText(this@ComposeShareActivity, notice, android.widget.Toast.LENGTH_LONG).show()
                    }
                    finish()
                }
            }
            when (accounts.size) {
                0 -> {
                    android.widget.Toast.makeText(this@ComposeShareActivity, R.string.compose_account_unavailable,
                        android.widget.Toast.LENGTH_LONG).show()
                    finish()
                }
                1 -> open(accounts.single().id)
                else -> AlertDialog.Builder(this@ComposeShareActivity)
                    .setTitle(R.string.compose_share_account)
                    .setItems(accounts.map { it.email }.toTypedArray()) { _, which -> open(accounts[which].id) }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                    .setOnCancelListener { finish() }
                    .showWithSoftKeys().getButton(DialogInterface.BUTTON_NEGATIVE).apply {
                        isFocusableInTouchMode = true
                        requestFocus()
                    }
            }
        }
    }

    /** Something else is shared while the account question of an earlier share is still open: ask for the new one. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    companion object {
        private const val INLINE_SHARE_CHARS = 48_000
        internal const val EXTRA_SHARE_REJECTED_FILES = "com.shomer.email.shareRejectedFiles"
        @Suppress("DEPRECATION")
        internal fun sanitise(context: Context, source: Intent, allowed: (Uri) -> Boolean): Intent? {
            if (source.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return null
            val originalText = source.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
            val (text, truncated) = ShareTextSeed.fit(originalText, com.shomer.email.mail.PendingTextBudget.MAX_BODY_BYTES)
            val streams = mutableListOf<Uri>()
            val limit = MailPartLimits.MAX_FILES_PER_PICK
            var overflow = 0
            val granted = source.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0
            val claimsFiles = source.hasExtra(Intent.EXTRA_STREAM) || source.clipData?.let { clip ->
                (0 until minOf(clip.itemCount, limit)).any { clip.getItemAt(it).uri != null }
            } == true
            if (granted) {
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
            val distinctStreams = streams.distinct()
            val allowedUris = distinctStreams.filter {
                it.scheme == "content" && it.authority != "${context.packageName}.fileprovider" && allowed(it)
            }
            val uris = allowedUris.take(limit)
            val skipped = maxOf(overflow, allowedUris.size - uris.size)
            if (text.isNullOrBlank() && uris.isEmpty()) return null
            return Intent(context, ComposeActivity::class.java)
                .setAction(Intent.ACTION_SEND)
                .putExtra(Intent.EXTRA_TEXT, text)
                .putExtra(ComposeActivity.EXTRA_SHARE_TEXT_TRUNCATED, truncated)
                .putExtra(ComposeActivity.EXTRA_SHARE_FILES_SKIPPED, skipped)
                .putExtra(EXTRA_SHARE_REJECTED_FILES, distinctStreams.size != allowedUris.size ||
                    (claimsFiles && (!granted || distinctStreams.isEmpty())))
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
