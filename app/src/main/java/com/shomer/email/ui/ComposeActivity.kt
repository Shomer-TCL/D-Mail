package com.shomer.email.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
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
import com.shomer.email.FlavorConfig
import com.shomer.email.R
import com.shomer.email.Settings
import com.shomer.email.attach.AttachmentOps
import com.shomer.email.contacts.ContactEmails
import com.shomer.email.db.MailDb
import com.shomer.email.mail.PendingMail
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.SentCopy
import com.shomer.email.mail.SmtpService
import com.shomer.email.security.AccountStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class ComposeActivity : SoftKeyActivity() {

    companion object {
        const val EXTRA_ACCOUNT_ID = "accountId"
        const val EXTRA_TO = "to"
        const val EXTRA_CC = "cc"
        const val EXTRA_SUBJECT = "subject"
        const val EXTRA_BODY = "body"
        const val EXTRA_IN_REPLY_TO = "inReplyTo"
        const val EXTRA_REFERENCES = "references"
        /** true = don't add the signature (reopened draft / outbox mail already has it). */
        const val EXTRA_NO_SIGNATURE = "noSignature"
        /** Reopen a saved draft (MailDb "drafts" row id). */
        const val EXTRA_DRAFT_ID = "draftId"
        internal const val EXTRA_RECOVERY_ID = "composerRecoveryId"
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
    private var lastJournalState = ""
    private var closed = false
    private var journalFailureShown = false
    private lateinit var recoveryId: String
    private lateinit var journal: ComposerJournal
    private val autosave = Handler(Looper.getMainLooper())
    private val saveRecovery = Runnable { writeRecovery() }
    private var importJob: Job? = null
    private val fields get() = listOf(toField, ccField, subjectField, bodyField)

    /** System document picker — no storage permissions, dpad-friendly. */
    private val picker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> importUris(uris.orEmpty()) }

    /** GET_CONTENT chooser — lets the user pick a file manager app instead. */
    private val appPicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data ?: return@registerForActivityResult
        val clip = data.clipData
        importUris(if (clip == null) listOfNotNull(data.data)
            else (0 until minOf(clip.itemCount, 32)).mapNotNull { clip.getItemAt(it).uri })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        journal = ComposerJournal(this)
        val requested = savedInstanceState?.getString(EXTRA_RECOVERY_ID) ?: intent.getStringExtra(EXTRA_RECOVERY_ID)
        val recovered = requested?.let(journal::get)
        if (intent.hasExtra(EXTRA_RECOVERY_ID) && recovered == null) {
            Toast.makeText(this, R.string.draft_unavailable, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        recoveryId = recovered?.key ?: ComposerJournal.newKey()
        val draftId = recovered?.draft?.id ?: intent.getLongExtra(EXTRA_DRAFT_ID, 0L)
        val saved = draftId.takeIf { it > 0L }?.let { MailDb.get(this).pending(PendingMail.DRAFTS, it) }
        if (draftId > 0L && saved == null) {
            Toast.makeText(this, R.string.draft_unavailable, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val explicit = intent.getStringExtra(EXTRA_ACCOUNT_ID)
        val expected = saved?.accountId ?: recovered?.draft?.accountId ?: explicit
        val loaded = if (expected != null) AccountStore.get(this, expected) else AccountStore.list(this).firstOrNull()
        if (loaded == null || (explicit != null && explicit != loaded.id) ||
            (recovered != null && recovered.draft.accountId != loaded.id)) {
            Toast.makeText(this, R.string.compose_account_unavailable, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        account = loaded
        draft = saved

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

        val d = recovered?.draft ?: saved
        to.setText(d?.to ?: intent.getStringExtra(EXTRA_TO) ?: "")
        cc.setText(d?.cc ?: intent.getStringExtra(EXTRA_CC) ?: "")
        subject.setText(d?.subject ?: intent.getStringExtra(EXTRA_SUBJECT) ?: "")
        val given = intent.getStringExtra(EXTRA_BODY) ?: ""
        val sig = Settings.signature(this, account.id)
        if (d != null) {
            body.setText(d.body)
            inReplyTo = d.inReplyTo
            references = d.refs
            if (FlavorConfig.ATTACHMENTS) for (f in d.files) {
                val file = File(f.path)
                attached.add(Attached(f.name, f.mime, file, file.length()))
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
        } else {
            attach.visibility = View.GONE
        }
        refreshAttachedLabel()
        startState = recovered?.baseline ?: formState()
        lastJournalState = formState()
        fields.forEach { field ->
            field.isSaveEnabled = false
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = scheduleRecovery()
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        if (recovered == null && savedInstanceState == null && FlavorConfig.ATTACHMENTS) handleShareIntent(body)
        savedInstanceState?.let(::restoreSelection)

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
            if (!canSendCurrentDraft()) return@setOnClickListener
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
                    closeComposer()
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
        autosave.removeCallbacks(saveRecovery)
        writeRecovery()
        super.onPause()
    }

    override fun onDestroy() {
        autosave.removeCallbacks(saveRecovery)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::recoveryId.isInitialized && ::bodyField.isInitialized) {
            writeRecovery()
            outState.putString(EXTRA_RECOVERY_ID, recoveryId)
            outState.putInt("focus", currentFocus?.id ?: View.NO_ID)
            fields.forEach { outState.putIntArray("selection:${it.id}", intArrayOf(it.selectionStart, it.selectionEnd)) }
        }
        super.onSaveInstanceState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        if (::bodyField.isInitialized) restoreSelection(savedInstanceState)
    }

    private fun restoreSelection(state: Bundle) {
        val id = state.getInt("focus", View.NO_ID)
        if (id != View.NO_ID) findViewById<View>(id)?.requestFocus()
        fields.forEach { view ->
            val saved = state.getIntArray("selection:${view.id}") ?: return@forEach
            if (saved.size == 2 && saved.all { it >= 0 }) {
                view.setSelection(saved[0].coerceAtMost(view.length()), saved[1].coerceAtMost(view.length()))
            }
        }
    }

    private fun scheduleRecovery() {
        if (closed) return
        autosave.removeCallbacks(saveRecovery)
        autosave.postDelayed(saveRecovery, 350)
    }

    private fun writeRecovery() {
        if (closed || !::bodyField.isInitialized) return
        val state = formState()
        if (state == lastJournalState) return
        try {
            journal.put(ComposerJournal.Edit(recoveryId, startState, snapshot()))
            lastJournalState = state
            journalFailureShown = false
        } catch (_: Exception) {
            if (!journalFailureShown) {
                journalFailureShown = true
                Toast.makeText(this, R.string.draft_recovery_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun canSendCurrentDraft(): Boolean {
        if (closed) return false
        if (importJob?.isActive == true) {
            Toast.makeText(this, R.string.compose_importing, Toast.LENGTH_SHORT).show()
            return false
        }
        if (attached.any { !it.file.isFile || !it.file.canRead() || it.file.length() != it.size }) {
            Toast.makeText(this, R.string.compose_missing_attachment, Toast.LENGTH_LONG).show()
            return false
        }
        return true
    }

    private fun closeComposer() {
        closed = true
        autosave.removeCallbacks(saveRecovery)
        importJob?.cancel()
        journal.remove(recoveryId)
        finish()
    }

    private fun attachRecording(file: File, mime: String, name: String) {
        if (closed || importJob?.isActive == true) { file.delete(); return }
        val size = file.length()
        if (attached.sumOf { it.size } + size > MAX_TOTAL_BYTES) {
            file.delete()
            Toast.makeText(this, R.string.compose_too_big, Toast.LENGTH_LONG).show()
            return
        }
        val staged = runCatching {
            val destination = journal.stage(recoveryId)
            try {
                file.inputStream().use { input -> destination.outputStream().use { ComposerJournal.copy(input, it, size) } }
                check(destination.length() == size)
                destination
            } catch (e: Exception) { destination.delete(); throw e }
        }.getOrNull()
        file.delete()
        if (staged == null) {
            Toast.makeText(this, R.string.compose_attach_failed, Toast.LENGTH_SHORT).show()
            return
        }
        attached.add(Attached(name, mime, staged, size))
        scheduleRecovery()
        refreshAttachedLabel()
        Toast.makeText(this, getString(R.string.hold_rec_attached_fmt, name), Toast.LENGTH_SHORT).show()
    }

    // ---- Drafts and Outbox ----

    private fun formState(): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        (fields.map { it.text.toString() } + attached.map { it.file.path }).forEach {
            val bytes = it.toByteArray(Charsets.UTF_8)
            digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
            digest.update(0.toByte())
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
    }

    private fun snapshot(): MailDb.Pending = MailDb.Pending(
        id = draft?.id ?: 0, accountId = account.id,
        to = toField.text.toString().trim(), cc = ccField.text.toString().trim(),
        subject = subjectField.text.toString(), body = bodyField.text.toString(),
        inReplyTo = inReplyTo, refs = references,
        files = attached.map { MailDb.PendingFile(it.file.path, it.name, it.mime) },
        serverUid = draft?.serverUid ?: -1, serverFolder = draft?.serverFolder ?: ""
    )

    /** Keep private persistent copies; a failed save never changes the original draft. */
    private fun currentPending(): MailDb.Pending {
        val p = snapshot()
        val copied = mutableListOf<File>()
        return try {
            p.copy(files = p.files.map { file ->
                val src = File(file.path)
                if (!src.isFile) file else {
                    val kept = PendingMail.keep(this, src)
                    if (kept != src) copied.add(kept)
                    file.copy(path = kept.path)
                }
            })
        } catch (e: Exception) {
            copied.forEach { it.delete() }
            throw e
        }
    }

    private fun saveDraft() {
        if (importJob?.isActive == true) return
        val db = MailDb.get(this)
        val old = draft?.let { db.pending(PendingMail.DRAFTS, it.id) }
        if (draft != null && old == null) {
            Toast.makeText(this, R.string.draft_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val p = runCatching { currentPending() }.getOrElse {
            Toast.makeText(this, R.string.draft_recovery_failed, Toast.LENGTH_LONG).show()
            return
        }
        val id = runCatching { db.savePending(PendingMail.DRAFTS, p) }.getOrDefault(-1)
        val retained = (if (id > 0) p.files else old?.files.orEmpty()).map { it.path }.toSet()
        val cleanup = if (id > 0) old else p
        if (cleanup != null) runCatching {
            PendingMail.deleteFiles(this, cleanup.copy(files = cleanup.files.filterNot { it.path in retained }))
        }
        if (id <= 0) {
            Toast.makeText(this, R.string.draft_recovery_failed, Toast.LENGTH_LONG).show()
            return
        }
        if (p.files.all { File(it.path).isFile }) runCatching { PendingMail.syncDraft(this, id) }
        Toast.makeText(this, R.string.draft_saved, Toast.LENGTH_SHORT).show()
        closeComposer()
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
        closeComposer()
    }

    @Deprecated("Back on the keypad")
    override fun onBackPressed() {
        if (!::bodyField.isInitialized) { finish(); return }
        if (importJob?.isActive == true) {
            importJob?.cancel()
            Toast.makeText(this, R.string.compose_import_cancelled, Toast.LENGTH_SHORT).show()
            return
        }
        val empty = toField.text.isBlank() && ccField.text.isBlank() && subjectField.text.isBlank() &&
            bodyField.text.isBlank() && attached.isEmpty()
        if (formState() == startState || (empty && draft == null)) {
            closeComposer()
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
                    1 -> closeComposer()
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

    private fun handleShareIntent(bodyField: EditText) {
        if (intent.action != Intent.ACTION_SEND) return
        intent.getStringExtra(Intent.EXTRA_TEXT)?.let { shared ->
            if (bodyField.text.isNullOrBlank()) bodyField.setText(shared)
        }
        val clip = intent.clipData ?: return
        importUris((0 until minOf(clip.itemCount, 32)).mapNotNull { clip.getItemAt(it).uri })
    }

    private fun importUris(uris: List<Uri>) {
        if (!FlavorConfig.ATTACHMENTS || closed || uris.isEmpty() || importJob?.isActive == true) return
        val safe = uris.distinct().filter { it.scheme == "content" }.take(32)
        importJob = lifecycleScope.launch {
            for (uri in safe) {
                val budget = MAX_TOTAL_BYTES - attached.sumOf { it.size }
                try {
                    val imported = withContext(Dispatchers.IO) {
                        val scope = coroutineContext
                        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                            ?.let(AttachmentOps::sanitize) ?: "attachment"
                        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                        val dest = journal.stage(recoveryId)
                        try {
                            val size = checkNotNull(contentResolver.openInputStream(uri)).use { input ->
                                dest.outputStream().use { output ->
                                    ComposerJournal.copy(input, output, budget) { scope.ensureActive() }
                                }
                            }
                            scope.ensureActive()
                            Attached(name, mime, dest, size)
                        } catch (e: Exception) { dest.delete(); throw e }
                    }
                    if (!closed) {
                        attached.add(imported)
                        refreshAttachedLabel()
                        // Once shown in the draft the attachment is journaled immediately.
                        writeRecovery()
                    } else imported.file.delete()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: ComposerJournal.TooLarge) {
                    Toast.makeText(this@ComposeActivity, R.string.compose_too_big, Toast.LENGTH_LONG).show()
                } catch (_: Exception) {
                    Toast.makeText(this@ComposeActivity, R.string.compose_attach_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** Pick where to pick from: the system picker, or any installed file app. */
    private fun attachSourceDialog() {
        if (!FlavorConfig.ATTACHMENTS || closed || importJob?.isActive == true) return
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
            attached.joinToString(", ") { if (it.file.isFile) it.name else getString(R.string.compose_attachment_missing_fmt, it.name) }
        )
    }

    private fun removeDialog() {
        if (attached.isEmpty() || importJob?.isActive == true) return
        val names = attached.map { "${it.name} (${AttachmentOps.sizeLabel(it.size.toInt())})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.compose_remove_title)
            .setItems(names) { _, which ->
                attached.removeAt(which)
                // A saved draft may still own these bytes, so never unlink from the editor.
                refreshAttachedLabel()
                writeRecovery()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
