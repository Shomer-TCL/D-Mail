package com.shomer.email.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.shomer.email.FlavorConfig
import com.shomer.email.R
import com.shomer.email.Settings
import com.shomer.email.contacts.ContactEmails
import com.shomer.email.db.MailDb
import com.shomer.email.mail.PendingMail
import com.shomer.email.mail.PendingTextBudget
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.AttachmentMetadata
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.ComposerResumePolicy
import com.shomer.email.mail.ComposerDraftSave
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.SenderIdentity
import com.shomer.email.mail.MailPartLimits
import com.shomer.email.mail.SmtpService
import com.shomer.email.mail.SmtpRoute
import com.shomer.email.security.AccountStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.mail.internet.InternetAddress

class ComposeActivity : SoftKeyActivity() {

    companion object {
        const val EXTRA_ACCOUNT_ID = "accountId"
        const val EXTRA_TO = "to"
        const val EXTRA_CC = "cc"
        const val EXTRA_SUBJECT = "subject"
        const val EXTRA_BODY = "body"
        const val EXTRA_IN_REPLY_TO = "inReplyTo"
        internal const val EXTRA_FOCUS_REPLY_BODY = "focusReplyBody"
        internal const val EXTRA_RESPONSE_ORIGIN = "responseOrigin"
        const val EXTRA_REFERENCES = "references"
        /** true = don't add the signature (reopened draft / outbox mail already has it). */
        const val EXTRA_NO_SIGNATURE = "noSignature"
        /** Reopen a saved draft (MailDb "drafts" row id). */
        const val EXTRA_DRAFT_ID = "draftId"
        internal const val EXTRA_DRAFT_REVISION = "draftRevision"
        internal const val EXTRA_SHARE_TEXT_TRUNCATED = "shareTextTruncated"
        internal const val EXTRA_SHARE_FILES_SKIPPED = "shareFilesSkipped"
        internal const val EXTRA_RECOVERY_ID = "composerRecoveryId"
        private const val MAX_TOTAL_BYTES = ComposerDraftSave.MAX_BYTES
    }

    private data class Attached(val name: String, val mime: String, val file: File, val size: Long)

    private lateinit var account: MailAccount
    private val attached = ArrayList<Attached>()
    private lateinit var attachedLabel: TextView
    private lateinit var toField: EditText
    private lateinit var ccField: EditText
    private lateinit var subjectField: EditText
    private lateinit var bodyField: EditText
    private lateinit var quoteField: EditText
    private var hasReplyQuote = false
    private var editingQuote = false
    private var quotePage = 0
    private var quoteText = ""
    private var quoteUtf8Bytes = 0
    private var quotePlan: ReplyQuote.Preview? = null
    private var quotePreviewJob: Job? = null
    private var quoteRevision = 0L
    private var changingQuoteEditor = false
    private var headerExpanded = true
    private var restoreFocusGeneration = 0L
    // Framework can clear window focus when pausing or recreating. Retain the
    // most recent actual focused editor control rather than resetting to default.
    private var lastEditorFocusId = View.NO_ID
    private var quoteEditDirty = false
    private var initialized = false
    internal val composerReady get() = initialized

    /** The draft being edited, if any. */
    private var draft: MailDb.Pending? = null
    private var originalDraftMatches = true
    private var sourceDraftId = 0L
    private var sourceRevision: Long? = null
    private var staleSend = false
    private var inReplyTo = ""
    private var responseOrigin = ""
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
    private var ownershipJob: Job? = null
    private var lease: ComposerJournal.PendingLease? = null
    private var claimedRecovery = false
    private var sharedCursor = 0
    private var resumeCheckpoint: String? = null
    private var rejoinedRecovery = false
    private data class WaitingRecovery(val token: String, val checkpoint: String?, val required: Boolean)
    private var waitingRecovery: WaitingRecovery? = null
    private class ContactRequest(val field: EditText, val text: String)
    private var contactRequest: ContactRequest? = null
    private var contactLookupJob: Job? = null
    private data class ContactPermissionRequest(val fieldId: Int, val fieldState: String, val title: String)
    private var permissionContact: ContactPermissionRequest? = null
    private var permissionContactResult: Boolean? = null
    private val contactPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (permissionContact != null) {
            permissionContactResult = granted
            continueContactPermission()
        }
    }
    private var contactDialog: AlertDialog? = null
    internal var loadContactEmails: suspend () -> List<ContactEmails.Entry> = {
        withContext(Dispatchers.IO) { ContactEmails.all(this@ComposeActivity) }
    }
    private var sendConfirmation: AlertDialog? = null
    private var draftSaveDialog: AlertDialog? = null
    private var savingDraft = false
    private var afterMenu: (() -> Unit)? = null
    private val editorBusy get() = savingDraft || queueing
    override val rightSoftKeyOnRelease = true
    private val fields get() = listOf(toField, ccField, subjectField, bodyField) +
        if (hasReplyQuote) listOf(quoteField) else emptyList()

    /** System document picker — no storage permissions, dpad-friendly. */
    private val picker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> importUris(uris.orEmpty()) }

    internal var launchSystemAttachmentPicker: () -> Unit = { picker.launch(arrayOf("*/*")) }

    /** Image-only GET_CONTENT; all returned content still passes the existing bounded import. */
    private val galleryPicker = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        importUris(uris.orEmpty(), imageOnly = true)
    }
    internal var launchGalleryAttachmentPicker: (String) -> Unit = { galleryPicker.launch(it) }

    /** GET_CONTENT chooser — lets the user pick any installed app instead. */
    private val appPicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        val clip = data.clipData
        if (clip == null) importUris(listOfNotNull(data.data)) else importClip(clip)
    }

    internal var launchAppAttachmentPicker: (Intent) -> Unit = { appPicker.launch(it) }

    private fun putComposeRecoveryState(state: Bundle, token: String, checkpoint: String?, required: Boolean) {
        state.putString(EXTRA_RECOVERY_ID, token)
        state.putString("composeRecoveryCheckpoint", checkpoint)
        state.putBoolean("composeRecoveryRequired", required)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        journal = ComposerJournal(this)
        if (savedInstanceState?.getBoolean("composeEditorClosed") == true) {
            closed = true
            finish()
            return
        }
        setContentView(R.layout.compose_opening)
        setSoftKeys(getString(android.R.string.cancel), { cancelOpening() })
        val seedToken = intent.getStringExtra(ComposeLaunchSeed.EXTRA).takeIf {
            intent.getLongExtra(EXTRA_DRAFT_ID, 0L) == 0L
        }
        val requested = savedInstanceState?.getString(EXTRA_RECOVERY_ID) ?: intent.getStringExtra(EXTRA_RECOVERY_ID)
            ?: seedToken
        val expectedCheckpoint = savedInstanceState?.getString("composeRecoveryCheckpoint")
        val recoveryRequired = savedInstanceState?.getBoolean("composeRecoveryRequired") == true
        val freeze = requested?.let(journal::queueFreeze)
        if (requested != null && freeze != null) {
            intent.putExtra(EXTRA_RECOVERY_ID, requested)
            waitingRecovery = WaitingRecovery(requested, expectedCheckpoint, recoveryRequired)
            findViewById<TextView>(R.id.composeOpeningText).setText(R.string.compose_finishing_queue)
            lifecycleScope.launch {
                if (freeze.await()) {
                    Toast.makeText(this@ComposeActivity, R.string.outbox_queued, Toast.LENGTH_LONG).show()
                    closed = true
                    finish()
                } else if (!isFinishing) recreate()
            }
            return
        }
        if (requested != null) waitingRecovery = WaitingRecovery(requested, expectedCheckpoint, recoveryRequired)
        lifecycleScope.launch {
            var acquired: InitialEditor? = null
            var transferred = false
            try {
                // Keep ownership in the worker's result holder even if delivery to
                // Main is canceled during Activity destruction.
                withContext(Dispatchers.IO) {
                    acquired = loadInitialEditor(requested, seedToken, expectedCheckpoint, recoveryRequired, savedInstanceState != null)
                }
                val opening = checkNotNull(acquired)
                if (isFinishing || isDestroyed) return@launch
                recoveryId = opening.key
                claimedRecovery = true
                lease = opening.lease
                transferred = true
                resumeCheckpoint = opening.recovered?.resumeCheckpoint
                rejoinedRecovery = opening.recovered != null
                sharedCursor = opening.recovered?.sharedCursor ?: 0
                val recovered = opening.recovered
                val saved = opening.saved
                val draftId = opening.draftId
                account = opening.account
                draft = saved
                sourceDraftId = draftId
                sourceRevision = if (recovered != null) recovered.sourceRevision else saved?.updatedMillis
                originalDraftMatches = recovered == null || draftId == 0L || (saved != null && recovered.sourceRevision == saved.updatedMillis)
                bindEditor(savedInstanceState, requested, opening)
                waitingRecovery = null
                initialized = true
                continueContactPermission()
            } catch (e: CancellationException) { throw e }
            catch (e: OpenFailure) {
                if (!isFinishing) {
                    if (e.messageId != 0) Toast.makeText(this@ComposeActivity, e.messageId, Toast.LENGTH_LONG).show()
                    closed = true
                    finish()
                }
            } catch (_: Exception) {
                if (!isFinishing) {
                    Toast.makeText(this@ComposeActivity, R.string.draft_unavailable, Toast.LENGTH_LONG).show()
                    closed = true
                    finish()
                }
            } finally {
                if (!transferred) acquired?.let { opening ->
                    withContext(NonCancellable + Dispatchers.IO) {
                        opening.lease?.close()
                        if (opening.seed != null && isFinishing && !isChangingConfigurations) journal.retire(opening.key)
                        AccountRemoval.closeComposer(this@ComposeActivity)
                        journal.release(opening.key, this@ComposeActivity)
                    }
                }
            }
        }
    }

    private fun cancelOpening() {
        if (waitingRecovery?.required != true) intent.getStringExtra(ComposeLaunchSeed.EXTRA)?.let {
            ComposeLaunchSeed(applicationContext).retireSoon(it)
        }
        if (waitingRecovery?.required != true) intent.getStringExtra(ShareTextSeed.EXTRA)?.let {
            ShareTextSeed(applicationContext).retireSoon(it)
        }
        finish()
    }

    private class OpenFailure(val messageId: Int) : Exception()
    private data class InitialEditor(
        val key: String, val account: MailAccount, val draftId: Long, val saved: MailDb.Pending?,
        val recovered: ComposerJournal.Edit?, val seed: MailDb.Pending?, val lease: ComposerJournal.PendingLease?,
        val signature: String, val attachmentSizes: List<Long>, val split: ReplyQuote.Split, val initialFingerprint: String,
        val quoteUtf8Bytes: Int, val sharedText: String? = null, val sharedTextTruncated: Boolean = false
    )

    /** No network or UI access. A successful return owns the composer claim and file pins. */
    private fun loadInitialEditor(requested: String?, seedToken: String?, expectedCheckpoint: String?,
                                  recoveryRequired: Boolean, recreating: Boolean): InitialEditor {
        val ctx = applicationContext
        val db = MailDb.get(ctx)
        val existingSave = requested?.let(ComposerDraftSave::active)
        if (requested != null && existingSave == null && db.hasFinishedComposer(requested)) {
            journal.retire(requested)
            seedToken?.let { ComposeLaunchSeed(ctx).retire(it) }
            throw OpenFailure(0)
        }
        val recovered = existingSave?.edit ?: requested?.let(journal::get)
        if (requested != null && existingSave == null && db.hasFinishedComposer(requested)) throw OpenFailure(0)
        if (ComposerResumePolicy.decide(intent.hasExtra(EXTRA_RECOVERY_ID), recoveryRequired, expectedCheckpoint,
                recovered != null, recovered?.resumeCheckpoint) == ComposerResumePolicy.Decision.UNAVAILABLE)
            throw OpenFailure(if (recoveryRequired || expectedCheckpoint != null) R.string.compose_latest_edit_unavailable
                else R.string.draft_unavailable)
        val explicit = intent.getStringExtra(EXTRA_ACCOUNT_ID)
        val seed = if (seedToken != null && recovered == null)
            ComposeLaunchSeed(ctx).load(seedToken, explicit) ?: throw OpenFailure(R.string.compose_source_unavailable)
            else null
        val key = recovered?.key ?: seedToken ?: ComposerJournal.newKey()
        var claimed = journal.claim(key, this)
        if (!claimed && recreating) repeat(30) {
            if (!claimed) { Thread.sleep(50L); claimed = journal.claim(key, this) }
        }
        if (!claimed) throw OpenFailure(R.string.compose_recovery_already_open)
        var pinned: ComposerJournal.PendingLease? = null
        var opened = false
        try {
            val id = recovered?.draft?.id ?: intent.getLongExtra(EXTRA_DRAFT_ID, 0L)
            val expectedRevision = if (id > 0 && intent.hasExtra(EXTRA_DRAFT_REVISION))
                intent.getLongExtra(EXTRA_DRAFT_REVISION, Long.MIN_VALUE) else null
            val saved = ComposerJournal.withPendingFiles {
                val row = id.takeIf { it > 0 }?.let { db.pending(PendingMail.DRAFTS, it) }
                if (!reviewedDraftAdmission(expectedRevision, row?.updatedMillis, recovered != null))
                    throw OpenFailure(R.string.draft_changed_refresh)
                val files = (recovered?.draft ?: row)?.files.orEmpty()
                if (FlavorConfig.ATTACHMENTS && files.isNotEmpty() && existingSave == null) pinned = journal.pinPending(files)
                row
            }
            if (saved?.tooLarge == true && recovered == null) throw OpenFailure(R.string.compose_saved_too_large)
            if (id > 0 && saved == null && recovered == null) throw OpenFailure(R.string.draft_unavailable)
            val expected = saved?.accountId ?: recovered?.draft?.accountId ?: explicit
            val loaded = try { if (expected != null) AccountStore.get(ctx, expected) else AccountStore.list(ctx).firstOrNull() }
            catch (_: AccountStore.Unavailable) { throw OpenFailure(R.string.account_store_unavailable) }
            if (loaded == null || (explicit != null && explicit != loaded.id) ||
                (recovered != null && recovered.draft.accountId != loaded.id)) throw OpenFailure(R.string.compose_account_unavailable)
            if (!AccountRemoval.openComposer(ctx, loaded.id, this)) throw OpenFailure(R.string.compose_account_unavailable)
            opened = true
            if (seed != null) {
                // Revalidate the exact durable account revision and mailbox epoch
                // while admission owns the account fence. No stale source can
                // turn into a new composer during password/account changes.
                val accepted = AccountRemoval.withCurrentAccount(ctx, loaded) {
                    val rechecked = ComposeLaunchSeed(ctx).load(checkNotNull(seedToken), explicit)
                    if (rechecked != seed) false else {
                        val p = seed.pending
                        val baseline = editorFingerprint(listOf(p.to, p.cc, p.subject, p.body) +
                            (if (p.replyQuoteOffset >= 0) listOf(p.replyQuoteOffset.toString()) else emptyList()))
                        journal.put(ComposerJournal.Edit(key, baseline, p))
                        ComposeLaunchSeed(ctx).retire(seedToken)
                        true
                    }
                } ?: false
                if (!accepted) throw OpenFailure(R.string.compose_source_unavailable)
            }
            val d = recovered?.draft ?: saved ?: seed?.pending
            val signature = Settings.signature(ctx, loaded.id)
            val split = if (d != null) ReplyQuote.restore(d.body, d.replyQuoteOffset) else ReplyQuote.seed(
                intent.getStringExtra(EXTRA_BODY).orEmpty(), signature, !intent.getBooleanExtra(EXTRA_NO_SIGNATURE, false),
                intent.getBooleanExtra(EXTRA_FOCUS_REPLY_BODY, false))
            val files = if (FlavorConfig.ATTACHMENTS) d?.files.orEmpty() else emptyList()
            val sizes = files.map { File(it.path).length() }
            val baseline = editorFingerprint(listOf(d?.to ?: intent.getStringExtra(EXTRA_TO).orEmpty(),
                d?.cc ?: intent.getStringExtra(EXTRA_CC).orEmpty(), d?.subject ?: intent.getStringExtra(EXTRA_SUBJECT).orEmpty(),
                split.full) + (if (split.quote != null) listOf(split.offset.toString()) else emptyList()) + files.map { it.path })
            val shared = if (FlavorConfig.ATTACHMENTS && intent.action == Intent.ACTION_SEND && d == null) {
                val token = intent.getStringExtra(ShareTextSeed.EXTRA)
                if (token != null) ShareTextSeed(ctx).load(token, loaded)
                    ?: throw OpenFailure(R.string.compose_share_unavailable)
                else intent.getStringExtra(Intent.EXTRA_TEXT)
            } else null
            val fittedShare = shared?.let {
                ShareTextSeed.fit(it, PendingTextBudget.MAX_BODY_BYTES - split.full.toByteArray(Charsets.UTF_8).size)
            }
            return InitialEditor(key, loaded, id, saved, recovered, seed?.pending, pinned, signature, sizes, split, baseline,
                split.quote.orEmpty().toByteArray(Charsets.UTF_8).size, fittedShare?.first,
                fittedShare?.second == true || intent.getBooleanExtra(EXTRA_SHARE_TEXT_TRUNCATED, false))
        } catch (e: Exception) {
            pinned?.close()
            if (opened) AccountRemoval.closeComposer(this)
            journal.release(key, this)
            throw e
        }
    }

    private fun bindEditor(savedInstanceState: Bundle?, requested: String?, opening: InitialEditor) {
        val recovered = opening.recovered
        val saved = opening.saved
        val draftId = opening.draftId
        val existingSave = requested?.let(ComposerDraftSave::active)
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
        quoteField = findViewById(R.id.replyQuoteEditor)
        if (FlavorConfig.ATTACHMENTS) {
            body.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) holdToRecord.cancel() }
        }
        inReplyTo = intent.getStringExtra(EXTRA_IN_REPLY_TO) ?: ""
        references = intent.getStringExtra(EXTRA_REFERENCES) ?: ""

        val d = recovered?.draft ?: saved ?: opening.seed
        responseOrigin = d?.responseOrigin ?: intent.getStringExtra(EXTRA_RESPONSE_ORIGIN).orEmpty()
        if (com.shomer.email.mail.ResponseOrigin.decode(responseOrigin)?.matches(account) != true) responseOrigin = ""
        to.setText(d?.to ?: intent.getStringExtra(EXTRA_TO) ?: "")
        cc.setText(d?.cc ?: intent.getStringExtra(EXTRA_CC) ?: "")
        subject.setText(d?.subject ?: intent.getStringExtra(EXTRA_SUBJECT) ?: "")
        val sig = opening.signature
        val split = opening.split
        body.setText(split.editable)
        if (d != null) {
            inReplyTo = d.inReplyTo
            references = d.refs
            if (FlavorConfig.ATTACHMENTS) for ((index, f) in d.files.withIndex()) {
                val file = File(f.path)
                attached.add(Attached(f.name, f.mime, file, opening.attachmentSizes.getOrElse(index) { 0L }))
            }
        } else if (sig.isNotBlank() && !intent.getBooleanExtra(EXTRA_NO_SIGNATURE, false)) {
            body.setSelection(0)
        }
        hasReplyQuote = split.quote != null
        quoteField.isSaveEnabled = false
        if (hasReplyQuote) {
            quoteText = split.quote.orEmpty()
            quoteUtf8Bytes = opening.quoteUtf8Bytes
            quotePage = savedInstanceState?.getInt("replyQuotePage", 0)?.coerceIn(0, ReplyQuote.MAX_PAGE_END) ?: 0
            editingQuote = recovered?.quoteEdit != null
            if (editingQuote) quoteField.setText(recovered?.quoteEdit)
            findViewById<View>(R.id.replyQuotePanel).visibility = View.VISIBLE
            // A short reply editor keeps the read-only previous message reachable on 240x320.
            body.minLines = 3
            findViewById<Button>(R.id.replyQuoteMore).setOnClickListener {
                val plan = quotePlan
                if (!editorBusy && !editingQuote && plan != null) {
                    quotePage = ReplyQuote.nextPage(quotePage, plan.older.size)
                    updateReplyQuote()
                }
            }
            findViewById<Button>(R.id.replyQuotePrevious).setOnClickListener {
                val plan = quotePlan
                if (!editorBusy && !editingQuote && quotePage > 0 && plan != null) {
                    quotePage = ReplyQuote.previousPage(quotePage, plan.older.size)
                    updateReplyQuote()
                }
            }
            findViewById<Button>(R.id.replyQuoteEdit).setOnClickListener {
                if (closed || editorBusy) return@setOnClickListener
                if (editingQuote) finishQuoteEdit(commit = true) else beginQuoteEdit()
            }
            findViewById<Button>(R.id.replyQuoteCancel).setOnClickListener { finishQuoteEdit(commit = false) }
            prepareQuotePreview()
        }

        if (FlavorConfig.ATTACHMENTS) {
            attach.visibility = View.VISIBLE
            attach.setOnClickListener { attachSourceDialog() }
            attachedLabel.setOnClickListener { removeDialog() }
        } else {
            attach.visibility = View.GONE
        }
        val summary = findViewById<TextView>(R.id.replyRecipientSummary)
        val isForward = com.shomer.email.mail.ResponseOrigin.decode(responseOrigin)?.forwarded == true
        val compact = (!isForward && hasReplyQuote) || (draftId == 0L && intent.getBooleanExtra(EXTRA_FOCUS_REPLY_BODY, false))
        headerExpanded = !compact || savedInstanceState?.getBoolean("composeHeaderExpanded") == true
        fun updateHeaderVisibility() {
            summary.visibility = if (compact) View.VISIBLE else View.GONE
            summary.text = getString(R.string.compose_recipient_summary_fmt,
                to.text.toString().ifBlank { getString(R.string.hint_to) },
                subject.text.toString(), cc.text.toString().takeIf { it.isNotBlank() }?.let {
                    "\n" + getString(R.string.hint_cc) + ": " + it
                }.orEmpty())
            listOf<View>(to, cc, subject, findViewById(R.id.composeContactButtons)).forEach {
                it.visibility = if (headerExpanded) View.VISIBLE else View.GONE
            }
        }
        summary.setOnClickListener {
            headerExpanded = !headerExpanded
            updateHeaderVisibility()
            if (headerExpanded) to.requestFocus() else body.requestFocus()
        }
        // A restored editor focus must remain accessible even if earlier layout differed.
        if (savedInstanceState?.getInt("focus") in setOf(R.id.composeTo, R.id.composeCc, R.id.composeSubject)) headerExpanded = true
        updateHeaderVisibility()
        refreshAttachedLabel()
        val initialState = opening.initialFingerprint
        startState = recovered?.baseline ?: initialState
        lastJournalState = initialState
        fields.forEach { field ->
            field.isSaveEnabled = false
            field.filters = field.filters + textBudgetFilter(
                if (field === bodyField || field === quoteField) PendingTextBudget.MAX_BODY_BYTES else PendingTextBudget.MAX_HEADER_BYTES,
                if (hasReplyQuote && field === bodyField) ({ if (editingQuote) quoteField.text.toString() else quoteText }) else if (field === quoteField) ({ bodyField.text.toString() }) else null)
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (!changingQuoteEditor) scheduleRecovery()
                    if (field === to || field === cc || field === subject) updateHeaderVisibility()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        if (FlavorConfig.ATTACHMENTS && intent.action == Intent.ACTION_SEND) {
            if (recovered == null) {
                opening.sharedText?.takeIf { it.isNotEmpty() }?.let { shared ->
                    body.setText(shared + body.text.toString())
                    body.setSelection(0)
                }
                if (opening.sharedTextTruncated) {
                    Toast.makeText(this, R.string.compose_share_text_truncated, Toast.LENGTH_LONG).show()
                }
            }
            // Later rotations resume from the next uncommitted intent item. Completed
            // shares (including failed/omitted items) are not added a second time.
            handleShareIntent()
        } else if (existingSave == null) {
            acquireEditorAttachments()
        }
        savedInstanceState?.let { state ->
            val fieldId = state.getInt("contactPermissionField", View.NO_ID)
            val digest = state.getString("contactPermissionState")
            val title = state.getString("contactPermissionTitle")
            if (fieldId in setOf(R.id.composeTo, R.id.composeCc) && digest != null && title != null) {
                permissionContact = ContactPermissionRequest(fieldId, digest, title)
                if (state.containsKey("contactPermissionResult"))
                    permissionContactResult = state.getBoolean("contactPermissionResult")
            }
        }

        // Only a newly launched Reply / Reply all starts in the body. A reopened
        // draft or recreated editor keeps its existing focus/selection policy.
        if (savedInstanceState == null && (requested == null || opening.seed != null) && draftId == 0L && (d == null || opening.seed != null) &&
            intent.getBooleanExtra(EXTRA_FOCUS_REPLY_BODY, false)) {
            body.requestFocus()
            body.setSelection(0) // Before the signature and any quoted original.
        }

        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { old, new ->
            if (new != null && new.id != View.NO_ID && new.isShown) lastEditorFocusId = new.id
            if (old !== new) cancelContactLookup()
        }
        currentFocus?.takeIf { it.id != View.NO_ID && it.isShown }?.let { lastEditorFocusId = it.id }
        findViewById<Button>(R.id.contactsToButton).setOnClickListener {
            pickContact(to, getString(R.string.contacts_add_to))
        }
        findViewById<Button>(R.id.contactsCcButton).setOnClickListener {
            pickContact(cc, getString(R.string.contacts_add_cc))
        }

        // Soft keys (when enabled): Attach / Send. An edition without attachments has Options / Send.
        if (FlavorConfig.ATTACHMENTS) {
            setSoftKeys(
                getString(R.string.compose_options), { composeOptions(to, cc) },
                getString(R.string.compose_send), { send.performClick() }
            )
        } else {
            setSoftKeys(
                getString(R.string.compose_options), { composeOptions(to, cc) },
                getString(R.string.compose_send), { send.performClick() }
            )
        }

        send.setOnClickListener { confirmSend() }
        if (importJob?.isActive == true) showImportStatus(true)
        existingSave?.let(::observeDraftSave)
        // Rejoining in-process can see an enqueued checkpoint before it reaches
        // disk. Retry that local write from the new editor, not the old Activity.
        if (existingSave == null && resumeCheckpoint != null) writeRecovery(strict = true, force = true)
        // Keep the private incoming text until the recovered editor is durable.
        intent.getStringExtra(ShareTextSeed.EXTRA)?.let { token ->
            writeRecovery(strict = true, force = true)?.let { durable ->
                lifecycleScope.launch {
                    if (durable.await()) ShareTextSeed(applicationContext).retireSoon(token)
                }
            }
        }
        // Restore after all visibility, soft-key bar and editor setup is final.
        savedInstanceState?.let(::restoreSelection)
    }

    private fun beginQuoteEdit() {
        if (closed || editorBusy || editingQuote) return
        changingQuoteEditor = true
        quoteEditDirty = true
        editingQuote = true
        quoteField.setText(quoteText)
        changingQuoteEditor = false
        updateReplyQuote()
        quoteField.requestFocus()
        quoteField.setSelection(0)
        scheduleRecovery()
    }

    private fun finishQuoteEdit(commit: Boolean) {
        if (!editingQuote || editorBusy) return
        if (commit) {
            val edited = quoteField.text.toString()
            if ((bodyField.text.toString() + edited).toByteArray(Charsets.UTF_8).size > PendingTextBudget.MAX_BODY_BYTES) {
                reportTextLimit()
                return
            }
            quoteText = edited
            quoteUtf8Bytes = edited.toByteArray(Charsets.UTF_8).size
        }
        changingQuoteEditor = true
        editingQuote = false
        quoteEditDirty = true
        quoteField.text.clear()
        changingQuoteEditor = false
        if (commit) { quotePage = 0; prepareQuotePreview() } else updateReplyQuote()
        findViewById<Button>(R.id.replyQuoteEdit).requestFocus()
        scheduleRecovery()
    }

    private fun prepareQuotePreview() {
        val revision = ++quoteRevision
        quotePreviewJob?.cancel()
        quotePlan = null
        updateReplyQuote()
        val raw = quoteText
        quotePreviewJob = lifecycleScope.launch {
            val plan = withContext(Dispatchers.Default) { val worker = coroutineContext; ReplyQuote.preview(raw) { worker.ensureActive() } }
            if (revision == quoteRevision && !closed && !isFinishing) {
                quotePlan = plan
                quotePage = ReplyQuote.normalizePage(quotePage, plan.older.size)
                updateReplyQuote()
            }
        }
    }

    private fun updateReplyQuote() {
        if (!hasReplyQuote) return
        val title = findViewById<TextView>(R.id.replyQuoteTitle)
        val preview = findViewById<TextView>(R.id.replyQuotePreview)
        val more = findViewById<Button>(R.id.replyQuoteMore)
        val edit = findViewById<Button>(R.id.replyQuoteEdit)
        val previous = findViewById<Button>(R.id.replyQuotePrevious)
        val cancel = findViewById<Button>(R.id.replyQuoteCancel)
        quoteField.visibility = if (editingQuote) View.VISIBLE else View.GONE
        findViewById<View>(R.id.sendButton).isEnabled = !editingQuote && !editorBusy
        preview.visibility = if (editingQuote) View.GONE else View.VISIBLE
        cancel.visibility = if (editingQuote) View.VISIBLE else View.GONE
        edit.setText(if (editingQuote) R.string.reply_quote_done else R.string.reply_quote_edit)
        if (editingQuote) {
            title.setText(R.string.reply_quote_editor_hint)
            more.visibility = View.GONE
            previous.visibility = View.GONE
            return
        }
        val plan = quotePlan
        if (plan == null) {
            title.setText(if (com.shomer.email.mail.ResponseOrigin.decode(responseOrigin)?.forwarded == true)
                R.string.compose_forwarded_text else R.string.reply_quote_previous)
            preview.setText(R.string.compose_quote_preparing)
            more.visibility = View.GONE
            previous.visibility = View.GONE
            return
        }
        title.setText(if (com.shomer.email.mail.ResponseOrigin.decode(responseOrigin)?.forwarded == true)
            R.string.compose_forwarded_text else if (plan.ambiguous) R.string.reply_quote_ambiguous else R.string.reply_quote_previous)
        fun snippet(text: String): String {
            val (clipped, truncated) = ReplyQuote.clipPreview(text)
            return if (truncated) clipped + "\n" + getString(R.string.reply_quote_preview_shortened) else clipped
        }
        // Keep a fixed-size page, not an ever-growing view.
        preview.text = buildString {
            append(snippet(plan.immediate))
            val page = ReplyQuote.pageRange(quotePage, plan.older.size)
            page.forEach { index ->
                val part = plan.older[index]
                append("\n\n").append(if (part.uncompacted) getString(R.string.reader_quote_uncompacted)
                    else getString(R.string.reply_quote_older_fmt, index + 1)).append("\n")
                part.header?.let { append(snippet(it)).append("\n") }
                append(snippet(part.body))
            }
        }
        val moreFocused = more.hasFocus()
        val previousFocused = previous.hasFocus()
        previous.visibility = if (quotePage > 0) View.VISIBLE else View.GONE
        more.visibility = if (quotePage < ReplyQuote.pageLimit(plan.older.size)) View.VISIBLE else View.GONE
        if (more.visibility == View.GONE && moreFocused) edit.requestFocus()
        if (previous.visibility == View.GONE && previousFocused) more.requestFocus()
    }

    private fun confirmSend() {
        if (sendConfirmation != null || queueing || !canSendCurrentDraft()) return
        val message = snapshot()
        if (message.to.isBlank()) {
            Toast.makeText(this, R.string.compose_missing_to, Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            SmtpService.validateRecipients(message.to, message.cc)
        }.getOrElse {
            Toast.makeText(this, R.string.outbox_invalid_recipient, Toast.LENGTH_LONG).show()
            return
        }
        // Snapshot the fields before opening the dialog. A late edit or attachment
        // callback must not send a different draft than the one just confirmed.
        runCatching { SenderIdentity.address(account).toUnicodeString() }.getOrElse {
            Toast.makeText(this, R.string.setup_invalid_email, Toast.LENGTH_LONG).show()
            return
        }
        val reviewed = formState()
        val dialog = AlertDialog.Builder(this)
            .setMessage(R.string.send_review_title)
            .setPositiveButton(R.string.send_review_back, null)
            .setNegativeButton(R.string.compose_send) { _, _ ->
                if (queueing || !canSendCurrentDraft()) return@setNegativeButton
                if (formState() != reviewed) {
                    Toast.makeText(this, R.string.send_review_changed, Toast.LENGTH_LONG).show()
                    return@setNegativeButton
                }
                queueInOutbox()
            }
            .create()
        dialog.setOnDismissListener { if (sendConfirmation === dialog) sendConfirmation = null }
        sendConfirmation = dialog
        holdToRecord.cancel()
        dialog.show()
        dialog.wireSendConfirmationKeys()
        // The explicit Send button is on the left and starts focused.
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).apply {
            isFocusableInTouchMode = true
            requestFocus()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) ++restoreFocusGeneration
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) cancelContactLookup()
        if (editorBusy) return true
        if (FlavorConfig.ATTACHMENTS && holdToRecord.dispatch(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) ++restoreFocusGeneration
        return super.dispatchTouchEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The picker itself takes window focus, so only cancel lookups here.
        if (!hasFocus) cancelContactLookup()
        if (!hasFocus && FlavorConfig.ATTACHMENTS) holdToRecord.cancel()
        if (hasFocus) continueContactPermission()
        if (hasFocus) {
            val action = afterMenu
            afterMenu = null
            action?.invoke()
        }
    }

    override fun onResume() {
        super.onResume()
        continueContactPermission()
    }

    override fun onPause() {
        ++restoreFocusGeneration
        currentFocus?.takeIf { it.id != View.NO_ID && it.isShown }?.let { lastEditorFocusId = it.id }
        cancelContactLookup()
        contactDialog?.dismiss()
        contactDialog = null
        sendConfirmation?.dismiss()
        sendConfirmation = null
        holdToRecord.cancel()
        autosave.removeCallbacks(saveRecovery)
        writeRecovery()
        super.onPause()
    }

    override fun onDestroy() {
        // Opening the new-mail notification closes this screen. The text is already in the recovery
        // journal (onPause); say where to find it.
        if (isFinishing && !closed && !editorBusy && claimedRecovery && ::bodyField.isInitialized &&
            formState() != startState) {
            Toast.makeText(applicationContext, R.string.compose_kept_in_drafts, Toast.LENGTH_LONG).show()
        }
        draftSaveDialog?.dismiss()
        draftSaveDialog = null
        AccountRemoval.closeComposer(this)
        if (claimedRecovery) journal.release(recoveryId, this)
        // A launched acquisition owns and releases its lease even on cancellation.
        if (ownershipJob == null) lease?.close()
        autosave.removeCallbacks(saveRecovery)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Save/queue completion can beat recreation. An empty bundle here
        // would otherwise seed another editor after the durable terminal result.
        if (closed) {
            outState.putBoolean("composeEditorClosed", true)
            super.onSaveInstanceState(outState)
            return
        }
        val waiting = waitingRecovery
        if (waiting != null) putComposeRecoveryState(outState, waiting.token, waiting.checkpoint, waiting.required)
        if (::recoveryId.isInitialized && ::bodyField.isInitialized) {
            val needsRecovery = editorBusy || rejoinedRecovery || resumeCheckpoint != null ||
                sharedCursor > 0 || hasReplyQuote || formState() != startState
            if (needsRecovery && !editorBusy) {
                resumeCheckpoint = ComposerJournal.newKey()
                writeRecovery(strict = true, force = true)
            }
            putComposeRecoveryState(outState, recoveryId, resumeCheckpoint, needsRecovery)
            outState.putInt("focus", currentFocus?.id?.takeUnless { it == View.NO_ID } ?: lastEditorFocusId)
            outState.putBoolean("replyQuoteEditing", editingQuote)
            outState.putBoolean("composeHeaderExpanded", headerExpanded)
            outState.putInt("replyQuotePage", quotePage)
            fields.forEach { outState.putIntArray("selection:${it.id}", intArrayOf(it.selectionStart, it.selectionEnd)) }
            permissionContact?.let {
                outState.putInt("contactPermissionField", it.fieldId)
                outState.putString("contactPermissionState", it.fieldState)
                outState.putString("contactPermissionTitle", it.title)
                permissionContactResult?.let { granted -> outState.putBoolean("contactPermissionResult", granted) }
            }
        }
        super.onSaveInstanceState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        if (::bodyField.isInitialized) restoreSelection(savedInstanceState)
    }

    private fun restoreSelection(state: Bundle) {
        // Selection changes on an unfocused EditText and Android's default
        // layout focus must not replace the saved explicit target.
        fields.forEach { view ->
            val saved = state.getIntArray("selection:${view.id}") ?: return@forEach
            if (saved.size == 2 && saved.all { it >= 0 }) {
                view.setSelection(saved[0].coerceAtMost(view.length()), saved[1].coerceAtMost(view.length()))
            }
        }
        val id = state.getInt("focus", View.NO_ID)
        if (id == View.NO_ID) return
        val target = findViewById<View>(id) ?: return
        if (target.visibility != View.VISIBLE || !target.isEnabled) return
        if (target.requestFocus()) lastEditorFocusId = id
        val generation = ++restoreFocusGeneration
        // Async content replacement can receive framework default focus during
        // its first traversal, after the first request. Reassert once on the
        // actual first layout, not only on the handler queue. Any intervening
        // user input, newer restore, pause or destruction invalidates both.
        fun reassert() {
            if (generation == restoreFocusGeneration && !closed && !isFinishing && !isDestroyed &&
                target.isShown && target.isEnabled && !target.hasFocus()) target.requestFocus()
        }
        val decor = window.decorView
        val observer = decor.viewTreeObserver
        observer.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (observer.isAlive) observer.removeOnGlobalLayoutListener(this)
                else if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnGlobalLayoutListener(this)
                reassert()
            }
        })
        target.post { reassert() }
    }

    private fun scheduleRecovery() {
        if (closed || savingDraft) return
        autosave.removeCallbacks(saveRecovery)
        autosave.postDelayed(saveRecovery, 350)
    }

    private fun writeRecovery(strict: Boolean = false, force: Boolean = false): CompletableDeferred<Boolean>? {
        if (closed || editorBusy || !::bodyField.isInitialized) return null
        val state = formState()
        if (!force && state == lastJournalState && !editingQuote && !quoteEditDirty) return null
        lastJournalState = state
        quoteEditDirty = false
        val saved = journal.enqueue(ComposerJournal.Edit(recoveryId, startState, snapshot(), sourceRevision,
            sharedCursor, resumeCheckpoint, quoteEdit = if (editingQuote) quoteField.text.toString() else null), strict = strict)
        lifecycleScope.launch {
            if (saved.await()) {
                journalFailureShown = false
            } else {
                if (lastJournalState == state) lastJournalState = ""
                if (!closed && !isFinishing && !journalFailureShown) {
                    journalFailureShown = true
                    Toast.makeText(this@ComposeActivity, R.string.draft_recovery_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
        return saved
    }

    private fun acquireEditorAttachments() {
        val pinned = lease ?: return
        if (attached.none { it.file.isFile && !journal.owns(recoveryId, it.file) }) {
            pinned.close()
            lease = null
            return
        }
        ownershipJob = lifecycleScope.launch {
            val staged = mutableListOf<File>()
            val originals = attached.toList()
            try {
                val clones = withContext(Dispatchers.IO) {
                    var left = MAX_TOTAL_BYTES
                    val job = coroutineContext
                    originals.map { original ->
                        if (!original.file.isFile || journal.owns(recoveryId, original.file)) {
                            left = (left - original.size).coerceAtLeast(0)
                            original
                        } else {
                            job.ensureActive()
                            val owned = journal.copyAttachment(recoveryId, left, { original.file.inputStream() }) {
                                job.ensureActive()
                            }
                            staged.add(owned)
                            val length = owned.length()
                            check(length == original.size)
                            left -= length
                            original.copy(file = owned)
                        }
                    }
                }
                val pristine = formState() == startState
                attached.clear()
                attached.addAll(clones)
                val previousBaseline = startState
                if (pristine) startState = formState()
                if (writeRecovery(strict = true, force = true)?.await() == false) {
                    attached.clear()
                    attached.addAll(originals)
                    startState = previousBaseline
                    lastJournalState = ""
                }
                refreshAttachedLabel()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!closed && !isFinishing)
                    Toast.makeText(this@ComposeActivity, R.string.compose_attachment_copy_failed, Toast.LENGTH_LONG).show()
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    staged.forEach { journal.finishStage(recoveryId, it) }
                    pinned.close()
                }
                lease = null
                ownershipJob = null
            }
        }
    }

    private fun reportTextLimit() {
        Toast.makeText(this, R.string.compose_text_limit, Toast.LENGTH_LONG).show()
    }

    private fun textBudgetFilter(max: Int, other: (() -> String)? = null) = InputFilter { source, start, end, dest, from, to ->
        val otherText = other?.invoke().orEmpty()
        val expected = dest.length - (to - from) + end - start + otherText.length
        val fits = if (expected > max) false else if (expected <= max / 3) true else {
            val proposed = buildString(expected - otherText.length) {
                append(dest, 0, from)
                append(source, start, end)
                append(dest, to, dest.length)
            }
            // Exact combined length when a Unicode pair spans the boundary.
            if ((proposed.lastOrNull()?.isHighSurrogate() == true && otherText.firstOrNull()?.isLowSurrogate() == true) ||
                (otherText.lastOrNull()?.isHighSurrogate() == true && proposed.firstOrNull()?.isLowSurrogate() == true))
                (if (dest === quoteField.text) otherText + proposed else proposed + otherText).toByteArray(Charsets.UTF_8).size <= max
            else proposed.toByteArray(Charsets.UTF_8).size + (if (otherText === quoteText) quoteUtf8Bytes else otherText.toByteArray(Charsets.UTF_8).size) <= max
        }
        // A legacy oversized editor can always remove text without silently dropping it.
        if (fits || end == start) null else {
            reportTextLimit()
            dest.subSequence(from, to)
        }
    }

    private fun canSendCurrentDraft(): Boolean {
        if (closed || editorBusy || editingQuote) return false
        if (attached.size > MailPartLimits.MAX_DRAFT_ATTACHMENTS) {
            Toast.makeText(this, getString(R.string.compose_remove_excess_attachments_fmt,
                MailPartLimits.MAX_DRAFT_ATTACHMENTS), Toast.LENGTH_LONG).show()
            return false
        }
        if (importJob?.isActive == true || ownershipJob?.isActive == true) {
            Toast.makeText(this, R.string.compose_importing, Toast.LENGTH_SHORT).show()
            return false
        }
        if (!PendingTextBudget.accepts(snapshot())) {
            reportTextLimit()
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
        holdToRecord.cancel()
        autosave.removeCallbacks(saveRecovery)
        importJob?.cancel()
        ownershipJob?.cancel()
        journal.retire(recoveryId)
        finish()
    }

    private fun attachRecording(file: File, mime: String, name: String) {
        if (closed || editorBusy || importJob?.isActive == true || ownershipJob?.isActive == true) {
            lifecycleScope.launch(Dispatchers.IO) { file.delete() }
            return
        }
        if (!MailPartLimits.canAddAttachment(attached.size)) {
            lifecycleScope.launch(Dispatchers.IO) { file.delete() }
            reportSkippedAttachments(1)
            return
        }
        val budget = MAX_TOTAL_BYTES - attached.sumOf { it.size }
        importJob = lifecycleScope.launch {
            showImportStatus(true)
            var staged: File? = null
            try {
                val item = withContext(Dispatchers.IO) {
                    val size = file.length()
                    val owner = coroutineContext
                    val dest = journal.copyAttachment(recoveryId, budget, { file.inputStream() }) { owner.ensureActive() }
                    staged = dest
                    check(dest.length() == size)
                    Attached(AttachmentMetadata.name(name), AttachmentMetadata.type(mime), dest, size)
                }
                if (keepAttachment(item)) Toast.makeText(this@ComposeActivity,
                    getString(R.string.hold_rec_attached_fmt, item.name), Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                throw e
            } catch (_: ComposerJournal.TooLarge) {
                Toast.makeText(this@ComposeActivity, R.string.compose_too_big, Toast.LENGTH_LONG).show()
            } catch (_: ComposerJournal.StorageFull) {
                Toast.makeText(this@ComposeActivity, R.string.compose_attachment_storage_full, Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
                Toast.makeText(this@ComposeActivity, R.string.compose_attach_failed, Toast.LENGTH_SHORT).show()
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    staged?.let { journal.finishStage(recoveryId, it) }
                    file.delete()
                }
                showImportStatus(false)
            }
        }
    }

    /** Do not show the part or advance an incoming share until its reference is durable. */
    private suspend fun keepAttachment(item: Attached, cursorAfter: Int = sharedCursor): Boolean {
        if (closed || isFinishing) return false
        val prior = sharedCursor
        attached.add(item)
        sharedCursor = cursorAfter
        val committed = withContext(NonCancellable) {
            writeRecovery(strict = true, force = true)?.await() == true
        }
        if (!committed) {
            attached.remove(item)
            sharedCursor = prior
            lastJournalState = ""
            return false
        }
        refreshAttachedLabel()
        return true
    }

    // ---- Drafts and Outbox ----

    private fun combinedBody() = bodyField.text.toString() + if (hasReplyQuote) quoteText else ""

    private fun formState(): String =
        editorFingerprint(listOf(toField.text.toString(), ccField.text.toString(), subjectField.text.toString(),
            combinedBody()) + (if (hasReplyQuote) listOf(bodyField.length().toString()) else emptyList()) +
            attached.map { it.file.path })

    private fun editorFingerprint(values: List<String>): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        values.forEach {
            val bytes = it.toByteArray(Charsets.UTF_8)
            digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
            digest.update(0.toByte())
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
    }

    private fun snapshot(): MailDb.Pending = MailDb.Pending(
        id = sourceDraftId, accountId = account.id,
        to = toField.text.toString().trim(), cc = ccField.text.toString().trim(),
        subject = subjectField.text.toString(), body = combinedBody(),
        replyQuoteOffset = if (hasReplyQuote) bodyField.length() else ReplyQuote.NO_QUOTE,
        inReplyTo = inReplyTo, refs = references,
        files = attached.map { MailDb.PendingFile(it.file.path, it.name, it.mime) },
        serverUid = draft?.serverUid ?: -1, serverFolder = draft?.serverFolder ?: "",
        serverUidValidity = draft?.serverUidValidity ?: 0, responseOrigin = responseOrigin
    )

    private fun saveDraft() {
        if (closed || editorBusy || editingQuote || importJob?.isActive == true || ownershipJob?.isActive == true) return
        holdToRecord.cancel()
        autosave.removeCallbacks(saveRecovery)
        val pending = snapshot()
        if (!PendingTextBudget.accepts(pending)) {
            reportTextLimit()
            return
        }
        resumeCheckpoint = ComposerJournal.newKey()
        val edit = ComposerJournal.Edit(recoveryId, startState, pending, sourceRevision, sharedCursor, resumeCheckpoint)
        observeDraftSave(ComposerDraftSave.start(applicationContext, edit, attached.map { it.size },
            draft.takeIf { originalDraftMatches }))
    }

    private fun observeDraftSave(operation: ComposerDraftSave.Operation) {
        val controls = listOf<View>(toField, ccField, subjectField, bodyField, quoteField, attachedLabel,
            findViewById(R.id.replyQuoteMore), findViewById(R.id.replyQuoteEdit),
            findViewById(R.id.sendButton), findViewById(R.id.attachButton),
            findViewById(R.id.contactsToButton), findViewById(R.id.contactsCcButton))
        val enabled = controls.map { it.isEnabled }
        savingDraft = true
        controls.forEach { it.isEnabled = false }
        // Visible even when Back was pressed while the bottom of a long message was in view.
        draftSaveDialog = AlertDialog.Builder(this)
            .setMessage(R.string.draft_saving_local)
            .setCancelable(false)
            .showWithSoftKeys()
        lifecycleScope.launch {
            val result = operation.result.await()
            draftSaveDialog?.dismiss()
            draftSaveDialog = null
            savingDraft = false
            when (result) {
                is ComposerDraftSave.Outcome.Saved -> {
                    Toast.makeText(this@ComposeActivity,
                        if (result.separately) R.string.draft_saved_separately else R.string.draft_saved,
                        Toast.LENGTH_LONG).show()
                    // The worker has already retired the journal off the UI thread.
                    closed = true
                    finish()
                }
                else -> {
                    controls.zip(enabled).forEach { (view, wasEnabled) -> view.isEnabled = wasEnabled }
                    Toast.makeText(this@ComposeActivity, when (result) {
                        ComposerDraftSave.Outcome.MissingAttachment -> R.string.compose_missing_attachment
                        ComposerDraftSave.Outcome.TooLarge -> R.string.compose_too_big
                        else -> R.string.draft_recovery_failed
                    }, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private var queueing = false

    private fun queueInOutbox() {
        val message = snapshot()
        val token = recoveryId
        val freeze = journal.beginQueueFreeze(token, this) ?: return
        val expected = draft.takeIf { originalDraftMatches }
        resumeCheckpoint = ComposerJournal.newKey()
        val recovery = ComposerJournal.Edit(token, startState, message, sourceRevision, sharedCursor, resumeCheckpoint)
        val controls = listOf<View>(toField, ccField, subjectField, bodyField, quoteField, attachedLabel,
            findViewById(R.id.replyQuoteMore), findViewById(R.id.replyQuoteEdit),
            findViewById(R.id.sendButton), findViewById(R.id.attachButton),
            findViewById(R.id.contactsToButton), findViewById(R.id.contactsCcButton))
        holdToRecord.cancel()
        val enabled = controls.map { it.isEnabled }
        queueing = true
        controls.forEach { it.isEnabled = false }
        val ctx = applicationContext
        lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = withContext(Dispatchers.IO + NonCancellable) {
                val copied = mutableListOf<MailDb.PendingFile>()
                var queued = false
                try {
                    ComposerJournal(ctx).awaitWrites()
                    ComposerJournal(ctx).put(recovery)
                    MailDb.get(ctx).validateDraftForSend(message, expected)
                    MailPartLimits.requireOutgoingCount(message.files.size)
                    var bytes = 0L
                    for (entry in message.files) {
                        val file = PendingMail.freezeAttachment(ctx, File(entry.path))
                        copied.add(entry.copy(path = file.path))
                        bytes += file.length()
                        check(bytes <= MAX_TOTAL_BYTES)
                    }
                    val record = PendingMail.queue(ctx,
                        message.copy(files = copied), token, expected, expectedRoute = SmtpRoute.from(account))
                    queued = true
                    record.replaced?.let { old -> runCatching {
                        PendingMail.deleteFiles(ctx, old)
                        PendingMail.deleteServerDraft(ctx, old.accountId, old.serverFolder, old.serverUid, old.serverUidValidity)
                    } }
                    null
                } catch (e: Exception) {
                    runCatching { PendingMail.deleteFiles(ctx, message.copy(files = copied)) }
                    e
                } finally {
                    journal.finishQueueFreeze(token, freeze, queued)
                }
            }
            queueing = false
            if (result == null) {
                val status = if (PendingMail.isOnline(ctx)) R.string.outbox_queued else R.string.outbox_queued_offline
                Toast.makeText(this@ComposeActivity, status, Toast.LENGTH_LONG).show()
                closeComposer()
            } else {
                controls.zip(enabled).forEach { (view, wasEnabled) -> view.isEnabled = wasEnabled }
                if (result is MailDb.StaleDraft) {
                    staleSend = true
                    originalDraftMatches = false
                    if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) || isFinishing) {
                        Toast.makeText(this@ComposeActivity, R.string.stale_send_detail, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    val conflict = AlertDialog.Builder(this@ComposeActivity)
                        .setTitle(R.string.stale_send_title)
                        .setMessage(R.string.stale_send_detail)
                        .setPositiveButton(R.string.draft_save) { _, _ -> saveDraft() }
                        .setNegativeButton(R.string.compose_keep_editing, null)
                        .showWithSoftKeys()
                    conflict.getButton(DialogInterface.BUTTON_NEGATIVE).apply {
                        isFocusableInTouchMode = true
                        requestFocus()
                    }
                } else {
                    Toast.makeText(this@ComposeActivity, R.string.outbox_queue_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    @Deprecated("Back on the keypad")
    override fun onBackPressed() {
        if (editorBusy) return
        if (!::bodyField.isInitialized) { cancelOpening(); return }
        if (editingQuote) { finishQuoteEdit(commit = false); return }
        if (ownershipJob?.isActive == true) {
            Toast.makeText(this, R.string.compose_importing, Toast.LENGTH_SHORT).show()
            return
        }
        if (importJob?.isActive == true) {
            importJob?.cancel()
            Toast.makeText(this, R.string.compose_import_cancelled, Toast.LENGTH_SHORT).show()
            return
        }
        val empty = toField.text.isBlank() && ccField.text.isBlank() && subjectField.text.isBlank() &&
            combinedBody().isBlank() && attached.isEmpty()
        if (!staleSend && (sourceDraftId == 0L || originalDraftMatches) &&
            (formState() == startState || (empty && draft == null))) {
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
                if (editorBusy) return@setItems
                when (which) {
                    0 -> saveDraft()
                    1 -> afterMenu = { confirmDiscard() }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
    }

    private fun confirmDiscard() {
        if (closed || editorBusy || isFinishing || !hasWindowFocus()) return
        AlertDialog.Builder(this).setMessage(R.string.compose_discard_confirmation)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.draft_discard) { _, _ -> if (!closed && !editorBusy) closeComposer() }
            .show().wireExplicitConfirmationKeys(focusPositive = false)
    }

    /** The left soft key where there is nothing to attach: contacts, and keeping the mail for later. */
    private fun composeOptions(to: EditText, cc: EditText) {
        if (!canUseContactPicker() || ownershipJob?.isActive == true) return
        val toTitle = getString(R.string.contacts_add_to)
        val ccTitle = getString(R.string.contacts_add_cc)
        val entries = mutableListOf<Pair<String, () -> Unit>>(
            getString(R.string.compose_recipients) to { afterMenu = {
                val summary = findViewById<View>(R.id.replyRecipientSummary)
                if (summary.isShown && !headerExpanded) summary.performClick() else to.requestFocus()
            } },
            // The contact list opens only over a focused editor, so wait for the menu to be gone.
            toTitle to { afterMenu = { val summary = findViewById<View>(R.id.replyRecipientSummary); if (summary.isShown && !headerExpanded) summary.performClick(); pickContact(to, toTitle) } },
            ccTitle to { afterMenu = { val summary = findViewById<View>(R.id.replyRecipientSummary); if (summary.isShown && !headerExpanded) summary.performClick(); pickContact(cc, ccTitle) } }
        )
        if (FlavorConfig.ATTACHMENTS) entries.add(getString(R.string.compose_attach) to { afterMenu = { attachSourceDialog() } })
        if (FlavorConfig.ATTACHMENTS && attached.isNotEmpty()) entries.add(getString(R.string.compose_remove_title) to { afterMenu = { removeDialog() } })
        if (hasReplyQuote) entries.add(getString(R.string.reply_quote_edit) to { afterMenu = { if (!editingQuote) beginQuoteEdit() } })
        if (fields.any { it.text.isNotBlank() }) entries.add(getString(R.string.draft_save) to { saveDraft() })
        afterMenu = null
        AlertDialog.Builder(this)
            .setTitle(R.string.compose_options)
            .setItems(entries.map { it.first }.toTypedArray()) { _, which -> entries[which].second() }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
    }

    private fun cancelContactLookup() {
        contactRequest = null
        contactLookupJob?.cancel()
        contactLookupJob = null
    }

    private fun canUseContactPicker() = !closed && !isFinishing && !isDestroyed &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        !editorBusy && sendConfirmation == null && draftSaveDialog == null && importJob?.isActive != true

    private fun continueContactPermission() {
        val pending = permissionContact ?: return
        val granted = permissionContactResult ?: return
        if (!hasWindowFocus() || !::bodyField.isInitialized || !canUseContactPicker()) return
        permissionContact = null
        permissionContactResult = null
        val field = findViewById<EditText>(pending.fieldId) ?: return
        if (!field.isEnabled || editorFingerprint(listOf(field.text.toString())) != pending.fieldState) return
        if (granted && ContactEmails.hasPermission(this)) {
            pickContact(field, pending.title)
        } else if (shouldShowRequestPermissionRationale(android.Manifest.permission.READ_CONTACTS)) {
            Toast.makeText(this, R.string.contacts_need_permission, Toast.LENGTH_LONG).show()
        } else {
            val dialog = AlertDialog.Builder(this)
                .setMessage(R.string.contacts_permission_settings)
                .setPositiveButton(R.string.contacts_permission_open_settings) { _, _ ->
                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null))) }
                }
                .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).apply {
                isFocusableInTouchMode = true
                requestFocus()
            }
        }
    }

    /** The exact field and unedited recipient list are bound to this request. */
    private fun pickContact(field: EditText, title: String) {
        if (!canUseContactPicker() || contactDialog != null || !hasWindowFocus()) return
        cancelContactLookup()
        if (!ContactEmails.hasPermission(this)) {
            if (permissionContact != null) return
            permissionContact = ContactPermissionRequest(field.id, editorFingerprint(listOf(field.text.toString())), title)
            permissionContactResult = null
            contactPermission.launch(android.Manifest.permission.READ_CONTACTS)
            return
        }
        val request = ContactRequest(field, field.text.toString())
        contactRequest = request
        contactLookupJob = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                val entries = loadContactEmails()
                if (contactRequest !== request || !canUseContactPicker() || !hasWindowFocus() ||
                    !request.field.isEnabled || request.field.text.toString() != request.text ||
                    !ContactEmails.hasPermission(this@ComposeActivity)) return@launch
                // Disarm the lookup BEFORE showing a separate window. Its normal
                // focus transition must not cancel the dialog we just opened.
                contactRequest = null
                contactLookupJob = null
                if (entries.isEmpty()) {
                    Toast.makeText(this@ComposeActivity, R.string.contacts_none, Toast.LENGTH_LONG).show()
                    return@launch
                }
                lateinit var dialog: AlertDialog
                dialog = ContactPickerDialog.create(this@ComposeActivity, title, entries) { entry ->
                    if (contactDialog !== dialog || !dialog.isShowing ||
                        dialog.window?.decorView?.hasWindowFocus() != true ||
                        !canUseContactPicker() || !request.field.isEnabled ||
                        !ContactEmails.hasPermission(this@ComposeActivity) ||
                        request.field.text.toString() != request.text) return@create
                    val address = runCatching {
                        InternetAddress(entry.email, true).apply {
                            require(!isGroup && address.none { it == '\r' || it == '\n' })
                            validate()
                            if (entry.name.isNotBlank() && entry.name != entry.email) {
                                setPersonal(entry.name.replace(Regex("[\r\n]"), " "), "UTF-8")
                            }
                        }.toUnicodeString()
                    }.getOrElse {
                        Toast.makeText(this@ComposeActivity, R.string.outbox_invalid_recipient,
                            Toast.LENGTH_SHORT).show()
                        return@create
                    }
                    val recipients = request.text.trim().trimEnd(',')
                    val next = if (recipients.isEmpty()) "$address, " else "$recipients, $address, "
                    request.field.setText(next)
                    request.field.setSelection(next.length)
                    request.field.requestFocus()
                }
                contactDialog = dialog
                dialog.setOnDismissListener { if (contactDialog === dialog) contactDialog = null }
                dialog.show()
            } finally {
                if (contactRequest === request) {
                    contactRequest = null
                    contactLookupJob = null
                }
            }
        }
        contactLookupJob?.start()
    }

    private fun handleShareIntent() {
        if (intent.action != Intent.ACTION_SEND) return
        val skipped = intent.getIntExtra(EXTRA_SHARE_FILES_SKIPPED, 0).coerceAtLeast(0)
        val clip = intent.clipData
        if (clip == null) reportSkippedAttachments(skipped) else {
            val inspect = minOf(clip.itemCount, MailPartLimits.MAX_FILES_PER_PICK)
            if (sharedCursor < inspect) importUris((0 until inspect).mapNotNull { clip.getItemAt(it).uri },
                skipped + clip.itemCount - inspect, shared = true)
        }
    }

    private fun importClip(clip: ClipData, skipped: Int = 0) {
        val inspect = minOf(clip.itemCount, MailPartLimits.MAX_FILES_PER_PICK)
        importUris((0 until inspect).mapNotNull { clip.getItemAt(it).uri },
            skipped + (clip.itemCount - inspect))
    }

    private fun reportSkippedAttachments(skipped: Int) {
        if (skipped <= 0 || closed || isFinishing) return
        val message = resources.getQuantityString(R.plurals.compose_files_skipped, skipped, skipped,
            MailPartLimits.MAX_FILES_PER_PICK, MailPartLimits.MAX_DRAFT_ATTACHMENTS)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun showImportStatus(show: Boolean) {
        val status = findViewById<TextView>(R.id.composeImportStatus) ?: return
        status.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            status.setText(R.string.compose_import_in_progress)
            setSoftKeys(getString(android.R.string.cancel), { importJob?.cancel() })
        } else if (!closed && !isFinishing) {
            setSoftKeys(getString(R.string.compose_options), { composeOptions(toField, ccField) },
                getString(R.string.compose_send), { findViewById<Button>(R.id.sendButton).performClick() })
        }
    }

    private fun importUris(uris: List<Uri>, alreadySkipped: Int = 0, shared: Boolean = false, imageOnly: Boolean = false) {
        if (!FlavorConfig.ATTACHMENTS || closed || editorBusy || importJob?.isActive == true ||
            ownershipJob?.isActive == true) return
        val candidates = uris.distinct().filter { it.scheme == "content" }
        val offset = if (shared) sharedCursor else 0
        val safe = candidates.take(MailPartLimits.MAX_FILES_PER_PICK).drop(offset)
        var skipped = alreadySkipped + (candidates.size - MailPartLimits.MAX_FILES_PER_PICK).coerceAtLeast(0)
        if (safe.isEmpty()) { reportSkippedAttachments(skipped); return }
        if (!shared && !MailPartLimits.canAddAttachment(attached.size)) {
            reportSkippedAttachments(skipped + safe.size)
            return
        }
        importJob = lifecycleScope.launch {
            showImportStatus(true)
            try {
            suspend fun advance(next: Int): Boolean {
                if (!shared) return true
                val prior = sharedCursor
                sharedCursor = next
                val saved = withContext(NonCancellable) { writeRecovery(strict = true, force = true)?.await() == true }
                if (!saved) {
                    sharedCursor = prior
                    lastJournalState = ""
                }
                return saved
            }

            for ((index, uri) in safe.withIndex()) {
                if (!MailPartLimits.canAddAttachment(attached.size)) {
                    skipped += safe.size - index
                    advance(offset + safe.size)
                    break
                }
                val budget = MAX_TOTAL_BYTES - attached.sumOf { it.size }
                val next = if (shared) offset + index + 1 else sharedCursor
                var staged: File? = null
                try {
                    val imported = withContext(Dispatchers.IO) {
                        val scope = coroutineContext
                        val name = AttachmentMetadata.name(contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME),
                            null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null })
                        val mime = AttachmentMetadata.type(contentResolver.getType(uri))
                        require(!imageOnly || mime.startsWith("image/", ignoreCase = true)) { "Not an image" }
                        val dest = journal.copyAttachment(recoveryId, budget,
                            { checkNotNull(contentResolver.openInputStream(uri)) }) { scope.ensureActive() }
                        staged = dest
                        Attached(name, mime, dest, dest.length())
                    }
                    if (!keepAttachment(imported, next)) break
                } catch (e: CancellationException) {
                    throw e
                } catch (_: ComposerJournal.TooLarge) {
                    Toast.makeText(this@ComposeActivity, R.string.compose_too_big, Toast.LENGTH_LONG).show()
                    if (!advance(next)) break
                } catch (_: ComposerJournal.StorageFull) {
                    Toast.makeText(this@ComposeActivity, R.string.compose_attachment_storage_full, Toast.LENGTH_LONG).show()
                    break
                } catch (_: Exception) {
                    Toast.makeText(this@ComposeActivity, R.string.compose_attach_failed, Toast.LENGTH_SHORT).show()
                    if (!advance(next)) break
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        staged?.let { journal.finishStage(recoveryId, it) }
                    }
                }
            }
            reportSkippedAttachments(skipped)
            } finally { showImportStatus(false) }
        }
    }

    /** Exact three attachment sources, all through the same draft importer. */
    private fun attachSourceDialog() {
        if (!FlavorConfig.ATTACHMENTS || closed || editorBusy || importJob?.isActive == true ||
            ownershipJob?.isActive == true) return
        if (!MailPartLimits.canAddAttachment(attached.size)) {
            Toast.makeText(this, getString(R.string.compose_attachment_limit_fmt,
                MailPartLimits.MAX_DRAFT_ATTACHMENTS), Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.attach_source_title)
            .setItems(
                arrayOf(
                    getString(R.string.attach_source_file_manager),
                    getString(R.string.attach_source_gallery),
                    getString(R.string.attach_source_choose_app)
                )
            ) { _, which ->
                if (closed || editorBusy || importJob?.isActive == true || ownershipJob?.isActive == true)
                    return@setItems
                when (which) {
                    0 -> try {
                        launchSystemAttachmentPicker()
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(this, R.string.compose_system_picker_failed, Toast.LENGTH_SHORT).show()
                    } catch (_: SecurityException) {
                        Toast.makeText(this, R.string.compose_system_picker_failed, Toast.LENGTH_SHORT).show()
                    }
                    1 -> try {
                        launchGalleryAttachmentPicker("image/*")
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(this, R.string.compose_gallery_picker_failed, Toast.LENGTH_SHORT).show()
                    } catch (_: SecurityException) {
                        Toast.makeText(this, R.string.compose_gallery_picker_failed, Toast.LENGTH_SHORT).show()
                    }
                    2 -> {
                        val get = Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "*/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                        runCatching {
                            launchAppAttachmentPicker(
                                Intent.createChooser(get, getString(R.string.attach_source_choose_app))
                            )
                        }.onFailure {
                            Toast.makeText(this, R.string.compose_attach_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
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
        if (closed || editorBusy || attached.isEmpty() || importJob?.isActive == true ||
            ownershipJob?.isActive == true) return
        val reviewed = attached.toList()
        val names = reviewed.map { "${it.name} (${com.shomer.email.attach.AttachmentOps.sizeLabel(it.size.toInt())})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.compose_remove_title)
            .setItems(names) { _, which ->
                val selected = reviewed.getOrNull(which) ?: return@setItems
                afterMenu = {
                    if (!closed && !editorBusy && attached.any { it === selected }) {
                        AlertDialog.Builder(this).setMessage(getString(R.string.compose_remove_confirm_fmt, selected.name))
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(R.string.compose_remove_attachment) { _, _ ->
                                if (!closed && !editorBusy && importJob?.isActive != true &&
                                    ownershipJob?.isActive != true && attached.removeAll { it === selected }) {
                                    refreshAttachedLabel()
                                    writeRecovery(strict = true)
                                }
                            }.show().wireExplicitConfirmationKeys(focusPositive = false)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
    }
}

/** A resumed edit uses its journal; a fresh reviewed admission must retain the selected revision. */
internal fun reviewedDraftAdmission(expected: Long?, observed: Long?, recovered: Boolean): Boolean =
    recovered || expected == null || observed == expected
