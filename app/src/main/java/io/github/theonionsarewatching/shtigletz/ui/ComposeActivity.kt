package io.github.theonionsarewatching.shtigletz.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import io.github.theonionsarewatching.shtigletz.FlavorConfig
import io.github.theonionsarewatching.shtigletz.R
import io.github.theonionsarewatching.shtigletz.Settings
import io.github.theonionsarewatching.shtigletz.attach.AttachmentOps
import io.github.theonionsarewatching.shtigletz.contacts.ContactEmails
import io.github.theonionsarewatching.shtigletz.db.MailDb
import io.github.theonionsarewatching.shtigletz.mail.PendingMail
import io.github.theonionsarewatching.shtigletz.mail.MailAccount
import io.github.theonionsarewatching.shtigletz.mail.SentCopy
import io.github.theonionsarewatching.shtigletz.mail.SmtpService
import io.github.theonionsarewatching.shtigletz.security.AccountStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class ComposeActivity : SoftKeyActivity() {

    companion object {
        const val EXTRA_ACCOUNT_ID = "accountId"
        const val EXTRA_TO = "to"
        const val EXTRA_SUBJECT = "subject"
        const val EXTRA_BODY = "body"
        const val EXTRA_IN_REPLY_TO = "inReplyTo"
        const val EXTRA_REFERENCES = "references"
        /** true = don't add the signature (reopened draft / outbox mail already has it). */
        const val EXTRA_NO_SIGNATURE = "noSignature"
        /** Reopen a saved draft (MailDb "drafts" row id). */
        const val EXTRA_DRAFT_ID = "draftId"
        private const val MAX_TOTAL_BYTES = 20L * 1024 * 1024
    }

    private data class Attached(val name: String, val mime: String, val file: File, val size: Long)

    private lateinit var account: MailAccount
    private val attached = ArrayList<Attached>()
    private lateinit var attachedLabel: TextView
    private lateinit var toField: EditText
    private lateinit var ccField: EditText
    private lateinit var subjectField: EditText
    private lateinit var bodyField: EditText
    /** The draft being edited, if any. */
    private var draft: MailDb.Pending? = null
    private var inReplyTo = ""
    private var references = ""
    /** Hold OK in the message body = voice note (attachment flavors only). */
    private val holdToRecord = HoldToRecord(
        this,
        { if (FlavorConfig.ATTACHMENTS && ::bodyField.isInitialized) bodyField else null }
    ) { path, mime, name -> attachRecording(File(path), mime, name) }

    /** What the form held when it opened; Back asks to save only if it changed. */
    private var startState = ""

    /** System document picker — no storage permissions, dpad-friendly. */
    private val picker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> uris?.forEach { importUri(it) }; refreshAttachedLabel() }

    /** GET_CONTENT chooser — lets the user pick a file manager app instead. */
    private val appPicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data ?: return@registerForActivityResult
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { importUri(it) }
        } else {
            data.data?.let { importUri(it) }
        }
        refreshAttachedLabel()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loaded = AccountStore.get(this, intent.getStringExtra(EXTRA_ACCOUNT_ID))
            ?: AccountStore.list(this).firstOrNull()
        if (loaded == null) { finish(); return }
        account = loaded

        setContentView(R.layout.activity_compose)
        findViewById<TextView>(R.id.composeTitle).text =
            getString(R.string.compose_title_fmt, account.email)
        val to = findViewById<EditText>(R.id.composeTo)
        val cc = findViewById<EditText>(R.id.composeCc)
        val subject = findViewById<EditText>(R.id.composeSubject)
        val body = findViewById<EditText>(R.id.composeBody)
        val send = findViewById<Button>(R.id.sendButton)
        val attach = findViewById<Button>(R.id.attachButton)
        attachedLabel = findViewById(R.id.attachedLabel)
        toField = to; ccField = cc; subjectField = subject; bodyField = body
        inReplyTo = intent.getStringExtra(EXTRA_IN_REPLY_TO) ?: ""
        references = intent.getStringExtra(EXTRA_REFERENCES) ?: ""

        val draftId = intent.getLongExtra(EXTRA_DRAFT_ID, 0L)
        val d = if (draftId > 0) MailDb.get(this).pending(PendingMail.DRAFTS, draftId) else null
        draft = d
        to.setText(d?.to ?: intent.getStringExtra(EXTRA_TO) ?: "")
        subject.setText(d?.subject ?: intent.getStringExtra(EXTRA_SUBJECT) ?: "")
        val given = intent.getStringExtra(EXTRA_BODY) ?: ""
        val sig = Settings.signature(this, account.id)
        if (d != null) {
            cc.setText(d.cc)
            body.setText(d.body)
            inReplyTo = d.inReplyTo
            references = d.refs
            for (f in d.files) {
                val file = File(f.path)
                if (file.exists()) attached.add(Attached(f.name, f.mime, file, file.length()))
            }
        } else if (sig.isNotBlank() && !intent.getBooleanExtra(EXTRA_NO_SIGNATURE, false)) {
            // Signature sits above any quoted text; the cursor stays at the top.
            val rest = if (given.isEmpty()) "" else "\n\n" + given.trimStart('\n')
            body.setText("\n\n-- \n$sig$rest")
            body.setSelection(0)
        } else {
            body.setText(given)
        }

        if (FlavorConfig.ATTACHMENTS) {
            attach.visibility = View.VISIBLE
            attach.setOnClickListener { attachSourceDialog() }
            attachedLabel.setOnClickListener { removeDialog() }
            handleShareIntent(body)
        } else {
            attach.visibility = View.GONE
        }
        refreshAttachedLabel()
        startState = formState()

        findViewById<Button>(R.id.contactsToButton).setOnClickListener {
            pickContact(to, getString(R.string.contacts_add_to))
        }
        findViewById<Button>(R.id.contactsCcButton).setOnClickListener {
            pickContact(cc, getString(R.string.contacts_add_cc))
        }

        // Soft keys (when enabled): Send / Attach.
        if (FlavorConfig.ATTACHMENTS) {
            setSoftKeys(
                getString(R.string.compose_send), { send.performClick() },
                getString(R.string.compose_attach), { attachSourceDialog() }
            )
        } else {
            setSoftKeys(getString(R.string.compose_send), { send.performClick() })
        }

        send.setOnClickListener {
            val toValue = to.text.toString().trim()
            if (toValue.isBlank()) {
                Toast.makeText(this, R.string.compose_missing_to, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!PendingMail.isOnline(this)) {
                queueInOutbox(getString(R.string.outbox_queued_offline))
                return@setOnClickListener
            }
            send.isEnabled = false
            lifecycleScope.launch {
                val error: String? = withContext(Dispatchers.IO) {
                    try {
                        val sent = SmtpService(account).send(
                            to = toValue,
                            cc = cc.text.toString(),
                            subject = subject.text.toString(),
                            body = body.text.toString(),
                            attachments = attached.map {
                                SmtpService.Attachment(it.file, it.name, it.mime)
                            },
                            inReplyTo = inReplyTo,
                            references = references
                        )
                        SentCopy.queue(this@ComposeActivity, account, sent)
                        null
                    } catch (e: Exception) {
                        (e.message ?: e.javaClass.simpleName).take(200)
                    }
                }
                if (error == null) {
                    draft?.let { PendingMail.discardDraft(this@ComposeActivity, it) }
                    Toast.makeText(this@ComposeActivity, R.string.compose_sent, Toast.LENGTH_SHORT).show()
                    finish()
                } else {
                    send.isEnabled = true
                    AlertDialog.Builder(this@ComposeActivity)
                        .setMessage(getString(R.string.outbox_send_failed_fmt, error))
                        .setPositiveButton(R.string.outbox_put) { _, _ ->
                            queueInOutbox(getString(R.string.outbox_queued))
                        }
                        .setNegativeButton(R.string.compose_keep_editing, null)
                        .show()
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (FlavorConfig.ATTACHMENTS && holdToRecord.dispatch(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        holdToRecord.cancel()
        super.onPause()
    }

    private fun attachRecording(file: File, mime: String, name: String) {
        val size = file.length()
        if (attached.sumOf { it.size } + size > MAX_TOTAL_BYTES) {
            file.delete()
            Toast.makeText(this, R.string.compose_too_big, Toast.LENGTH_LONG).show()
            return
        }
        attached.add(Attached(name, mime, file, size))
        refreshAttachedLabel()
        Toast.makeText(this, getString(R.string.hold_rec_attached_fmt, name), Toast.LENGTH_SHORT).show()
    }

    // ---- Drafts and Outbox ----

    private fun formState(): String = listOf(
        toField.text, ccField.text, subjectField.text, bodyField.text,
        attached.joinToString("|") { it.file.path }
    ).joinToString("\u0000")

    /** The form as a pending mail; attachments copied where they will last. */
    private fun currentPending(): MailDb.Pending {
        val files = attached.map {
            val kept = PendingMail.keep(this, it.file)
            MailDb.PendingFile(kept.path, it.name, it.mime)
        }
        return MailDb.Pending(
            id = draft?.id ?: 0,
            accountId = account.id,
            to = toField.text.toString().trim(),
            cc = ccField.text.toString().trim(),
            subject = subjectField.text.toString(),
            body = bodyField.text.toString(),
            inReplyTo = inReplyTo,
            refs = references,
            files = files,
            serverUid = draft?.serverUid ?: -1,
            serverFolder = draft?.serverFolder ?: ""
        )
    }

    private fun saveDraft() {
        val p = runCatching { currentPending() }.getOrElse {
            Toast.makeText(this, R.string.compose_attach_failed, Toast.LENGTH_SHORT).show(); return
        }
        val db = MailDb.get(this)
        // Files the old version had and this one dropped.
        draft?.files?.filter { old -> p.files.none { it.path == old.path } }?.forEach { File(it.path).delete() }
        val id = db.savePending(PendingMail.DRAFTS, p)
        PendingMail.syncDraft(this, id)
        Toast.makeText(this, R.string.draft_saved, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun queueInOutbox(message: String) {
        val p = runCatching { currentPending() }.getOrElse {
            Toast.makeText(this, R.string.compose_attach_failed, Toast.LENGTH_SHORT).show(); return
        }
        val db = MailDb.get(this)
        db.savePending(PendingMail.OUTBOX, p.copy(id = 0, serverUid = -1, serverFolder = "", attempts = 0, lastError = ""))
        draft?.let { d ->
            // The outbox row now owns the files; drop only the draft row and its server copy.
            draft?.files?.filter { old -> p.files.none { it.path == old.path } }?.forEach { File(it.path).delete() }
            db.deletePending(PendingMail.DRAFTS, d.id)
            PendingMail.deleteServerDraft(this, d.accountId, d.serverFolder, d.serverUid)
        }
        PendingMail.kickOutbox(this)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    @Deprecated("Back on the keypad")
    override fun onBackPressed() {
        val empty = toField.text.isBlank() && ccField.text.isBlank() && subjectField.text.isBlank() &&
            bodyField.text.isBlank() && attached.isEmpty()
        if (formState() == startState || (empty && draft == null)) {
            @Suppress("DEPRECATION") super.onBackPressed()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.draft_ask_title)
            .setItems(
                arrayOf(
                    getString(R.string.draft_save),
                    getString(if (draft != null) R.string.draft_discard_changes else R.string.draft_discard),
                    getString(R.string.compose_keep_editing)
                )
            ) { _, which ->
                when (which) {
                    0 -> saveDraft()
                    1 -> finish()
                }
            }
            .show()
    }

    /** Phone contacts -> T9 picker -> append "Name <addr>" to the field. */
    private fun pickContact(field: EditText, title: String) {
        if (!ContactEmails.hasPermission(this)) {
            requestPermissions(arrayOf(android.Manifest.permission.READ_CONTACTS), 73)
            Toast.makeText(this, R.string.contacts_need_permission, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) { ContactEmails.all(this@ComposeActivity) }
            if (all.isEmpty()) {
                Toast.makeText(this@ComposeActivity, R.string.contacts_none, Toast.LENGTH_LONG).show()
                return@launch
            }
            ContactPickerDialog.show(this@ComposeActivity, title, all) { e ->
                val addr = if (e.name.isBlank() || e.name == e.email) e.email
                else "\"" + e.name.replace("\"", "") + "\" <" + e.email + ">"
                val cur = field.text.toString().trim().trimEnd(',')
                val next = if (cur.isEmpty()) "$addr, " else "$cur, $addr, "
                field.setText(next)
                field.setSelection(next.length)
                field.requestFocus()
            }
        }
    }

    /** Arriving via "Share" from a file manager (Plus/Pro only — the intent
     *  filter exists only in those flavors' manifests). */
    private fun handleShareIntent(bodyField: EditText) {
        when (intent.action) {
            Intent.ACTION_SEND -> {
                intent.getStringExtra(Intent.EXTRA_TEXT)?.let {
                    if (bodyField.text.isNullOrBlank()) bodyField.setText(it)
                }
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)?.let { importUri(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                    ?.forEach { importUri(it) }
            }
        }
        refreshAttachedLabel()
    }

    /** Copy the picked/shared file into our cache immediately so URI
     *  permissions can't expire before send. */
    private fun importUri(uri: Uri) {
        if (!FlavorConfig.ATTACHMENTS) return
        runCatching {
            var name = "file"
            var size = -1L
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = c.getString(ni) ?: name
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
            val mime = contentResolver.getType(uri) ?: "application/octet-stream"
            val dest = File(cacheDir, "compose/${System.currentTimeMillis()}_${AttachmentOps.sanitize(name)}")
            dest.parentFile?.mkdirs()
            contentResolver.openInputStream(uri).use { input ->
                dest.outputStream().use { output -> input!!.copyTo(output) }
            }
            val actualSize = if (size >= 0) size else dest.length()
            val total = attached.sumOf { it.size } + actualSize
            if (total > MAX_TOTAL_BYTES) {
                dest.delete()
                Toast.makeText(this, R.string.compose_too_big, Toast.LENGTH_LONG).show()
            } else {
                attached.add(Attached(name, mime, dest, actualSize))
            }
        }.onFailure {
            Toast.makeText(this, R.string.compose_attach_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /** Pick where to pick from: the system picker, or any installed file app. */
    private fun attachSourceDialog() {
        if (!FlavorConfig.ATTACHMENTS) return
        AlertDialog.Builder(this)
            .setTitle(R.string.attach_source_title)
            .setItems(
                arrayOf(
                    getString(R.string.attach_source_system),
                    getString(R.string.attach_source_apps)
                )
            ) { _, which ->
                when (which) {
                    0 -> picker.launch(arrayOf("*/*"))
                    1 -> {
                        val get = Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "*/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                        runCatching {
                            appPicker.launch(
                                Intent.createChooser(get, getString(R.string.attach_source_apps))
                            )
                        }.onFailure {
                            Toast.makeText(this, R.string.compose_attach_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refreshAttachedLabel() {
        if (!FlavorConfig.ATTACHMENTS || attached.isEmpty()) {
            attachedLabel.visibility = View.GONE
            return
        }
        attachedLabel.visibility = View.VISIBLE
        attachedLabel.text = getString(
            R.string.compose_attached_fmt,
            attached.size,
            attached.joinToString(", ") { it.name }
        )
    }

    private fun removeDialog() {
        if (attached.isEmpty()) return
        val names = attached.map { "${it.name} (${AttachmentOps.sizeLabel(it.size.toInt())})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.compose_remove_title)
            .setItems(names) { _, which ->
                attached[which].file.delete()
                attached.removeAt(which)
                refreshAttachedLabel()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
