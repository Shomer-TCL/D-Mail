package com.shomer.email.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.shomer.email.FlavorConfig
import com.shomer.email.R
import com.shomer.email.Settings
import com.shomer.email.attach.AttachmentCache
import com.shomer.email.attach.AttachmentOps
import com.shomer.email.db.MailDb
import com.shomer.email.mail.MailtoLink
import com.shomer.email.mail.ListUnsubscribe
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.MailboxLimits
import com.shomer.email.mail.BodyExtractor
import com.shomer.email.mail.HttpFetcher
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.ImageSource
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.notify.Notifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference

class ReadActivity : SoftKeyActivity() {

    companion object {
        const val EXTRA_ACCOUNT_ID = "accountId"
        const val EXTRA_FOLDER = "folder"
        const val EXTRA_UID_VALIDITY = "uidValidity"
        const val EXTRA_UIDS = "uids"
        const val EXTRA_INDEX = "index"
        const val EXTRA_RESULT_UID = "readerResultUid"
    }

    private lateinit var account: MailAccount
    private var folder: String = "INBOX"
    private var mailboxUidValidity = 0L
    private lateinit var db: MailDb
    private lateinit var web: SafeWebView
    private lateinit var fromText: TextView
    private lateinit var subjectText: TextView
    private lateinit var metaText: TextView
    private lateinit var attachmentsLine: TextView
    private val attachmentAction = ReaderAttachmentAction()
    private lateinit var imagesLine: TextView

    private var uids: LongArray = LongArray(0)
    private var index: Int = 0

    // ---- Pro view state (unused when FlavorConfig.IMAGES is false) ----
    private var viewMode: SafeWebView.RenderMode = SafeWebView.RenderMode.TEXT
    private var imageSources = ReaderImages.Sources()
    private val loadedImages = linkedMapOf<String, ReaderImages.Raster>()
    private val blockedImages = linkedMapOf<String, ReaderImages.Failure>()
    private var imageJob: Job? = null
    private var imageSaveInProgress = false
    private var imageLoadRevision = 0L
    private var readerInForeground = false
    private val messageScope = ReadMessageScope()
    private var renderJob: Job? = null
    private var quoteLimit = ReaderQuotes.PAGE
    private var originalQuotes = false
    private var quoteCount = 0
    private var imageConsentDialog: AlertDialog? = null
    private var bodyFailure: ReaderBodyFailure? = null
    private var bodyAwaiting = false
    private val bodyLane = ReaderBodyLane<Result<ReaderBodyFailure?>>()
    private var unsubscribeDialog: AlertDialog? = null
    private var unsubscribeHeaderJob: Job? = null
    private var unsubscribeHeaderWanted: Pair<Long, MailDb.CachedMessage>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loaded = try {
            AccountStore.get(this, intent.getStringExtra(EXTRA_ACCOUNT_ID))
        } catch (_: AccountStore.Unavailable) {
            Toast.makeText(this, R.string.account_store_unavailable, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        if (loaded == null) { finish(); return }
        account = loaded
        folder = intent.getStringExtra(EXTRA_FOLDER) ?: "INBOX"
        db = MailDb.get(this)
        mailboxUidValidity = intent.getLongExtra(EXTRA_UID_VALIDITY, db.mailboxUidValidity(account.id, folder))
        viewMode = if (FlavorConfig.IMAGES) defaultViewMode() else SafeWebView.RenderMode.TEXT

        setContentView(R.layout.activity_read)
        web = findViewById(R.id.bodyView)
        fromText = findViewById(R.id.readFrom)
        subjectText = findViewById(R.id.readSubject)
        metaText = findViewById(R.id.readMeta)
        attachmentsLine = findViewById(R.id.readAttachments)
        imagesLine = findViewById(R.id.readImages)

        web.onActionClicked = { action ->
            if (readerInForeground && hasWindowFocus()) when (action) {
                is ReaderMarkup.Action.Link -> onTapped(action.url)
                is ReaderMarkup.Action.MoreQuotes -> loadMoreQuotes(action.shown)
                is ReaderMarkup.Action.Image -> if (action.source in imageSources.urls) {
                    if (canLoadImage(action.source)) requestImages(listOf(action.source))
                    else blockedImages[action.source]?.let {
                        Toast.makeText(this, imageFailureMessage(listOf(it)), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        web.onKeyboardActions = ::showKeyboardActions
        val progress = findViewById<ProgressBar>(R.id.readProgress)
        web.onScrollPercent = { pct -> progress.progress = pct }

        uids = intent.getLongArrayExtra(EXTRA_UIDS) ?: LongArray(0)
        index = savedInstanceState?.getInt(EXTRA_INDEX) ?: intent.getIntExtra(EXTRA_INDEX, 0)

        findViewById<Button>(R.id.replyButton).setOnClickListener { reply() }
        findViewById<Button>(R.id.forwardButton).setOnClickListener { forward() }
        findViewById<Button>(R.id.deleteButton).setOnClickListener { readerActions() }
        findViewById<Button>(R.id.prevButton).setOnClickListener { move(-1) }
        findViewById<Button>(R.id.nextButton).setOnClickListener { move(+1) }

        attachmentsLine.setOnClickListener { attachmentDialog() }
        imagesLine.setOnClickListener { requestImages(imageSources.urls.filter(::canLoadImage)) }
        if (FlavorConfig.IMAGES) {
            metaText.setOnClickListener { cycleViewMode() }
        }

        setMetaModeShortcut(false)
        // Focus the body upon entry, not when a body finishes loading. In particular,
        // this leaves a navigation button (or any newer user focus choice) alone.
        if (savedInstanceState == null) web.requestFocus()
        load()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(EXTRA_INDEX, index)
    }

    private fun defaultViewMode(): SafeWebView.RenderMode = when (Settings.viewMode(this)) {
        "text" -> SafeWebView.RenderMode.TEXT
        "html" -> SafeWebView.RenderMode.HTML
        else -> SafeWebView.RenderMode.TEXT_IMG
    }

    private fun current(): MailDb.CachedMessage? =
        if (index in uids.indices) db.message(account.id, folder, uids[index], mailboxUidValidity) else null

    private fun load() {
        // Late results from the old message cannot change the current reader state.
        val requestToken = messageScope.next()
        unsubscribeDialog?.dismiss()
        unsubscribeDialog = null
        unsubscribeHeaderWanted = null
        bodyLane.clear()
        bodyAwaiting = false
        if (index !in uids.indices) { finish(); return }
        bodyFailure = null
        renderJob?.cancel()
        quoteLimit = ReaderQuotes.PAGE
        originalQuotes = false
        quoteCount = 0
        cancelCompose()
        attachmentAction.pause()
        cancelImages()
        imageSources = ReaderImages.Sources()
        loadedImages.clear()
        blockedImages.clear()

        val uid = uids[index]
        if (uid > 0L && mailboxUidValidity > 0L) {
            setResult(
                RESULT_OK,
                Intent().putExtra(EXTRA_ACCOUNT_ID, account.id)
                    .putExtra(EXTRA_FOLDER, folder)
                    .putExtra(EXTRA_UID_VALIDITY, mailboxUidValidity)
                    .putExtra(EXTRA_RESULT_UID, uid)
            )
        }
        val cached = db.message(account.id, folder, uid, mailboxUidValidity)
        if (cached != null && cached.listUnsubscribe == null && (cached.bodyFetched || cached.bodyTooLarge)) {
            unsubscribeHeaderWanted = requestToken to cached
            startUnsubscribeHeader()
        }

        if (cached?.bodyTooLarge == true) {
            val hint = getString(R.string.read_body_too_large)
            bodyFailure = ReaderBodyFailure.TOO_LARGE
            fromText.text = cached.fromName
            subjectText.text = cached.subject
            metaText.text = hint
            setMetaModeShortcut(false)
            attachmentsLine.visibility = View.GONE
            imagesLine.visibility = View.GONE
            findViewById<ProgressBar>(R.id.readProgress).progress = 0
            web.showPlaceholder(hint)
            updateSoftKeys()
            return
        }
        if (cached != null && cached.bodyFetched) {
            viewMode = defaultViewMode()
            show(cached)
            if (!cached.seen) markSeen(uid)
            return
        }

        fromText.text = cached?.fromName.orEmpty()
        subjectText.text = cached?.subject.orEmpty()
        metaText.text = getString(R.string.read_loading)
        setMetaModeShortcut(false)
        attachmentsLine.visibility = View.GONE
        imagesLine.visibility = View.GONE
        findViewById<ProgressBar>(R.id.readProgress).progress = 0
        web.showPlaceholder(getString(R.string.read_loading))
        updateSoftKeys()
        bodyAwaiting = true
        bodyLane.want(ReaderBodyLane.Target(uid, requestToken))
        startBodyFetch()
    }

    /** One running and at most the latest pending legacy header refresh, never a polling loop. */
    private fun startUnsubscribeHeader() {
        if (!readerInForeground || isFinishing || isDestroyed || unsubscribeHeaderJob != null) return
        val wanted = unsubscribeHeaderWanted ?: return
        unsubscribeHeaderWanted = null
        if (!messageScope.isCurrent(wanted.first) || uids.getOrNull(index) != wanted.second.uid) return
        unsubscribeHeaderJob = lifecycleScope.launch {
            try {
                ReaderUnsubscribe.refreshMissingHeader(applicationContext, db, account, wanted.second)
            } finally {
                unsubscribeHeaderJob = null
                startUnsubscribeHeader()
            }
        }
    }

    private fun startBodyFetch() {
        if (!readerInForeground || isFinishing || isDestroyed) return
        val request = bodyLane.start() ?: return
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { fetchBody(request.uid) }
                bodyLane.finish(request, result)
                deliverReadyBody()
            } finally {
                // Do not release the lane until JavaMail's blocking call has actually exited.
                bodyLane.abandon(request)
                startBodyFetch()
            }
        }
    }

    private fun deliverReadyBody(): Boolean {
        if (!bodyAwaiting || !readerInForeground || isFinishing || isDestroyed) return false
        val uid = uids.getOrNull(index) ?: return false
        val result = bodyLane.take(ReaderBodyLane.Target(uid, messageScope.token)) ?: return false
        deliverBody(uid, result.result)
        return true
    }

    private fun fetchBody(uid: Long): Result<ReaderBodyFailure?> = runCatching {
        if (db.mailboxUidValidity(account.id, folder) != mailboxUidValidity)
            return@runCatching ReaderBodyFailure.MAILBOX_CHANGED
        val cached = db.message(account.id, folder, uid, mailboxUidValidity)
        if (cached?.bodyTooLarge == true) return@runCatching ReaderBodyFailure.TOO_LARGE
        if (cached?.bodyFetched == true) return@runCatching null
        val full = ImapService(account, folder, mailboxUidValidity)
            .fetchMessage(uid, markSeen = false) ?: return@runCatching ReaderBodyFailure.MISSING
        if (full.envelope.uid != uid || full.envelope.uidValidity != mailboxUidValidity)
            return@runCatching ReaderBodyFailure.MAILBOX_CHANGED
        val kept = AccountRemoval.withCurrentAccount(this, account) {
            db.upsertEnvelope(account.id, folder, full.envelope)
            db.saveBody(account.id, folder, uid, full.body.plain, full.body.html, full.body.blockedParts,
                AttachmentOps.metasToJson(full.body.attachments), mailboxUidValidity)
            true
        } == true
        if (kept) null else ReaderBodyFailure.MISSING
    }

    private fun deliverBody(uid: Long, result: Result<ReaderBodyFailure?>) {
        bodyAwaiting = false
        val msg = db.message(account.id, folder, uid, mailboxUidValidity)
        val failure = when {
            db.mailboxUidValidity(account.id, folder) != mailboxUidValidity -> ReaderBodyFailure.MAILBOX_CHANGED
            result.isFailure -> ReaderBodyFailure.from(result.exceptionOrNull()!!)
            result.getOrNull() != null -> result.getOrNull()
            msg?.bodyTooLarge == true -> ReaderBodyFailure.TOO_LARGE
            msg == null || !msg.bodyFetched -> ReaderBodyFailure.SERVER
            else -> null
        }
        if (failure != null || msg == null) {
            val state = failure ?: ReaderBodyFailure.SERVER
            bodyFailure = state
            val hint = getString(state.message)
            metaText.text = hint
            msg?.let {
                fromText.text = it.fromName
                subjectText.text = it.subject
            }
            web.showPlaceholder(hint)
            updateSoftKeys()
        } else {
            viewMode = defaultViewMode()
            show(msg)
            if (!msg.seen) markSeen(uid)
        }
    }

    private fun dateLine(millis: Long): String {
        if (millis <= 0) return ""
        return MessageDateLabel.reader(millis, android.text.format.DateFormat.is24HourFormat(this))
    }

    private fun show(msg: MailDb.CachedMessage) {
        fromText.text = msg.fromName
        subjectText.text = msg.subject
        val date = dateLine(msg.dateMillis)
        metaText.text = when {
            FlavorConfig.IMAGES -> getString(R.string.read_meta_pro_fmt, date, viewModeName())
            FlavorConfig.ATTACHMENTS -> date
            msg.blockedParts > 0 -> getString(R.string.read_meta_blocked, date, msg.blockedParts)
            else -> date
        }
        setMetaModeShortcut(FlavorConfig.IMAGES)
        findViewById<ProgressBar>(R.id.readProgress).progress = 0
        render(msg)
        updateAttachmentsLine(msg)
        updateSoftKeys()
    }

    /** Date/status text is not a keypad stop unless it actually offers a view-mode action. */
    private fun setMetaModeShortcut(active: Boolean) {
        metaText.isClickable = active
        metaText.isFocusable = active
    }

    private fun render(msg: MailDb.CachedMessage, reset: Boolean = true, preserveScroll: Boolean = false) {
        val mode = if (ReadPrivacyPolicy.mayRenderImages(viewMode != SafeWebView.RenderMode.TEXT)) viewMode
            else SafeWebView.RenderMode.TEXT
        val token = messageScope.token
        val showLinks = Settings.showLinks(this)
        val contacts = Settings.tapContacts(this)
        val raster = loadedImages.toMap()
        val shown = quoteLimit
        val original = originalQuotes
        val moreLabel = getString(R.string.read_load_more_quotes)
        renderJob?.cancel()
        if (reset) {
            imageSources = ReaderImages.Sources()
            updateImagesLine()
            web.showPlaceholder(getString(R.string.read_loading))
        }
        renderJob = lifecycleScope.launch {
            val prepared = withContext(Dispatchers.Default) {
                ReaderMarkup.prepare(msg.bodyPlain, msg.bodyHtml, mode, showLinks, contacts, raster,
                    shown, original, moreLabel) { ensureActive() }
            }
            if (!messageScope.isCurrent(token) || isFinishing) return@launch
            imageSources = prepared.sources
            if (!original) quoteCount = prepared.quoteCount
            web.showEmail(prepared, getString(R.string.read_render_limited), preserveScroll)
            updateImagesLine()
        }
    }

    private fun loadMoreQuotes(shown: Int) {
        if (originalQuotes || shown != quoteLimit || shown >= quoteCount) return
        val msg = current()?.takeIf { it.bodyFetched && !it.bodyTooLarge } ?: return
        quoteLimit += ReaderQuotes.PAGE
        render(msg, reset = false, preserveScroll = true)
    }

    private fun toggleOriginalQuotes() {
        val msg = current()?.takeIf { it.bodyFetched && !it.bodyTooLarge } ?: return
        if (quoteCount == 0 && !originalQuotes) return
        originalQuotes = !originalQuotes
        render(msg, reset = false, preserveScroll = false)
    }

    // ---- Attachments (Plus/Pro) ----

    private fun attachments(): List<BodyExtractor.AttachmentMeta> =
        AttachmentOps.metasFromJson(current()?.attachmentsJson)

    private fun updateAttachmentsLine(msg: MailDb.CachedMessage) {
        val metas = AttachmentOps.metasFromJson(msg.attachmentsJson)
        if (!FlavorConfig.ATTACHMENTS || metas.isEmpty()) {
            attachmentsLine.visibility = View.GONE
            return
        }
        attachmentsLine.visibility = View.VISIBLE
        attachmentsLine.text = resources.getQuantityString(
            R.plurals.read_attachments_fmt, metas.size, metas.size
        )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            attachmentAction.windowLost()
            if (composeReaderOwned && composeDialog == null && composeJob?.isCompleted == false) cancelCompose()
        }
    }

    override fun onResume() {
        super.onResume()
        readerInForeground = true
        if (::account.isInitialized && ::db.isInitialized && !isFinishing) {
            val cached = current()
            startUnsubscribeHeader()
            if (bodyAwaiting) {
                // A request that completed while paused may already have cached the body.
                uids.getOrNull(index)?.let { uid ->
                    if (cached?.bodyFetched == true || cached?.bodyTooLarge == true) {
                        bodyLane.clear()
                        deliverBody(uid, Result.success(null))
                    } else if (!deliverReadyBody()) {
                        bodyLane.want(ReaderBodyLane.Target(uid, messageScope.token))
                        startBodyFetch()
                    }
                }
            }
        }
    }

    override fun onPause() {
        readerInForeground = false
        unsubscribeDialog?.dismiss()
        unsubscribeDialog = null
        cancelCompose()
        // Pausing is not navigation. Hold a completed body or failure for the
        // same reader, so a foreground return does not silently retry it.
        cancelImages()
        attachmentAction.pause()
        super.onPause()
    }

    override fun onDestroy() {
        if (::web.isInitialized) {
            (web.parent as? android.view.ViewGroup)?.removeView(web)
            web.destroy()
        }
        super.onDestroy()
    }

    private fun attachmentBusy() {
        Toast.makeText(this, R.string.att_action_in_progress, Toast.LENGTH_SHORT).show()
    }

    private fun attachmentDialog() {
        if (!FlavorConfig.ATTACHMENTS) return
        if (attachmentAction.busy) { attachmentBusy(); return }
        val origin = current() ?: return
        val token = messageScope.token
        val metas = AttachmentOps.metasFromJson(origin.attachmentsJson)
        if (metas.isEmpty()) return
        val names = attachmentChoiceLabels(metas) { occurrence, total, label ->
            getString(R.string.read_attachment_duplicate_fmt, occurrence, total, label)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.read_attachments_title)
            .setItems(names) { _, which ->
                if (messageScope.isCurrent(token)) attachmentActions(origin, token, metas[which])
            }
            .setNegativeButton(R.string.link_close, null)
            .showWithSoftKeys()
    }

    /** Exact account/generation/part check. The same short account gate covers
     * cache mutations and the irreversible chooser or Downloads commit. */
    private fun <T> withAttachmentOwner(owner: MailAccount, origin: MailDb.CachedMessage,
                                        meta: BodyExtractor.AttachmentMeta, commit: () -> T): T? =
        AccountRemoval.withCurrentAccount(this, owner) {
            if (origin.accountId != owner.id || origin.folder != folder || origin.uidValidity != mailboxUidValidity ||
                origin.uidValidity <= 0L || origin.uid !in 1L..com.shomer.email.mail.UidPaging.MAX_UID ||
                db.mailboxUidValidity(owner.id, origin.folder) != origin.uidValidity) return@withCurrentAccount null
            val current = db.message(owner.id, origin.folder, origin.uid, origin.uidValidity)
                ?: return@withCurrentAccount null
            val parts = AttachmentOps.metasFromJson(current.attachmentsJson)
            if (!ReaderAttachmentAction.matchesPart(meta, parts) { it.index }) null else commit()
        }

    private fun attachmentChanged() {
        Toast.makeText(this, R.string.mailbox_changed_refresh, Toast.LENGTH_SHORT).show()
    }

    private fun attachmentActions(origin: MailDb.CachedMessage, token: Long, meta: BodyExtractor.AttachmentMeta) {
        if (!messageScope.isCurrent(token)) return
        if (runCatching { withAttachmentOwner(account, origin, meta) { true } }.getOrNull() != true) {
            attachmentChanged()
            return
        }
        AlertDialog.Builder(this).setTitle(AttachmentOps.sanitize(meta.name))
            .setItems(arrayOf(getString(R.string.att_open), getString(R.string.att_save))) { _, which ->
                withAttachmentFile(origin, token, meta, save = which == 1)
            }
            .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
    }

    private fun withAttachmentFile(
        origin: MailDb.CachedMessage, token: Long, meta: BodyExtractor.AttachmentMeta, save: Boolean
    ) {
        if (!messageScope.isCurrent(token)) return
        if (origin.uidValidity <= 0 || meta.sizeBytes.toLong() > AttachmentCache.MAX_BYTES) {
            Toast.makeText(this, if (origin.uidValidity <= 0) R.string.att_download_failed else
                R.string.att_download_too_big, Toast.LENGTH_SHORT).show()
            return
        }
        val owner = account
        fun ownsPart() = runCatching { withAttachmentOwner(owner, origin, meta) { true } }.getOrNull() == true
        if (!ownsPart()) { attachmentChanged(); return }
        val action = attachmentAction.begin() ?: run { attachmentBusy(); return }
        val dest = AttachmentOps.cacheFile(this, owner, origin.folder, origin.uidValidity, origin.uid, meta)
        fun resumed() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing
        fun sameMessage(): Boolean = messageScope.isCurrent(token) && current()?.let {
            it.accountId == origin.accountId && it.folder == origin.folder &&
                it.uid == origin.uid && it.uidValidity == origin.uidValidity
        } == true
        fun mayPresent() = attachmentAction.mayDeliver(action, resumed() && hasWindowFocus()) && sameMessage()
        fun canDeliver(): Boolean {
            if (!mayPresent()) return false
            if (!ownsPart()) { attachmentChanged(); return false }
            return true
        }

        lifecycleScope.launch {
            try {
                // The action dialog can still be relinquishing focus. Only start the
                // operation once this reader actually owns its window again.
                val focused = withTimeoutOrNull(750L) {
                    while (resumed() && messageScope.isCurrent(token) && !attachmentAction.invalidated(action)) {
                        if (attachmentAction.claimForeground(action, hasWindowFocus())) return@withTimeoutOrNull true
                        delay(25L)
                    }
                    false
                } == true
                if (!focused || !canDeliver()) return@launch
                if (!dest.isFile) Toast.makeText(this@ReadActivity, R.string.att_downloading, Toast.LENGTH_SHORT).show()
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val lease = withAttachmentOwner(owner, origin, meta) {
                            AttachmentCache.lease(cacheDir, owner.id)
                        } ?: return@runCatching false
                        AttachmentCache.ensureScoped(lease, dest) { temp ->
                            if (action.invalidated || !ownsPart()) false
                            else ImapService(owner, origin.folder, origin.uidValidity)
                                .fetchAttachmentTo(origin.uid, meta, temp)
                        }
                    }.getOrDefault(false)
                }

                // Completion may still populate the private cache, but cannot open or
                // publish from a message or window the user has since left.
                if (!canDeliver()) return@launch
                if (!ok) {
                    Toast.makeText(this@ReadActivity, R.string.att_download_failed, Toast.LENGTH_SHORT).show()
                } else if (save) {
                    val where = withContext(Dispatchers.IO) {
                        AttachmentOps.saveToDownloads(this@ReadActivity, dest, meta.name, meta.mime,
                            commitWhileOwned = { publish ->
                                withAttachmentOwner(owner, origin, meta) {
                                    if (action.invalidated) false else publish()
                                } == true
                            }) {
                            ensureActive()
                            if (action.invalidated) throw kotlinx.coroutines.CancellationException()
                        }
                    }
                    if (where != null) {
                        if (mayPresent() && ownsPart())
                            Toast.makeText(this@ReadActivity, getString(R.string.att_saved_fmt, where), Toast.LENGTH_LONG).show()
                    } else if (canDeliver()) {
                        Toast.makeText(this@ReadActivity, R.string.att_save_failed, Toast.LENGTH_LONG).show()
                    }
                } else {
                    val opened = runCatching {
                        withAttachmentOwner(owner, origin, meta) { AttachmentOps.open(this@ReadActivity, dest, meta.mime) }
                    }.getOrNull()
                    when (opened) {
                        null -> if (mayPresent()) attachmentChanged()
                        false -> Toast.makeText(this@ReadActivity, R.string.att_no_app, Toast.LENGTH_SHORT).show()
                        true -> Unit
                    }
                }
            } finally {
                attachmentAction.finish(action)
            }
        }
    }

    // ---- Images (Pro) ----

    private fun viewModeName(): String = when (viewMode) {
        SafeWebView.RenderMode.TEXT -> getString(R.string.view_text)
        SafeWebView.RenderMode.TEXT_IMG -> getString(R.string.view_textimg)
        SafeWebView.RenderMode.HTML -> getString(R.string.view_html)
    }

    private fun cycleViewMode() = chooseViewMode(when (viewMode) {
        SafeWebView.RenderMode.TEXT -> SafeWebView.RenderMode.TEXT_IMG
        SafeWebView.RenderMode.TEXT_IMG -> SafeWebView.RenderMode.HTML
        SafeWebView.RenderMode.HTML -> SafeWebView.RenderMode.TEXT
    })

    private fun chooseViewMode(mode: SafeWebView.RenderMode) {
        if (!FlavorConfig.IMAGES) return
        val message = current()?.takeIf { it.bodyFetched && !it.bodyTooLarge } ?: return
        if (viewMode != mode) cancelImages()
        viewMode = mode
        show(message) // Keep the top mode label and rendered body in sync; never move focus.
    }

    private fun canLoadImage(src: String) = src !in loadedImages && src !in blockedImages

    private fun imageFailureMessage(reasons: Collection<ReaderImages.Failure>): Int = when {
        ReaderImages.Failure.RETRYABLE in reasons -> R.string.read_image_retry
        ReaderImages.Failure.BUDGET in reasons -> R.string.read_image_budget
        reasons.isNotEmpty() && reasons.all { it == ReaderImages.Failure.TOO_LARGE } -> R.string.read_image_too_large
        reasons.isNotEmpty() && reasons.all { it == ReaderImages.Failure.UNSUPPORTED } -> R.string.read_image_unsupported
        else -> R.string.read_images_bounded
    }

    private fun updateImagesLine() {
        if (!FlavorConfig.IMAGES || viewMode == SafeWebView.RenderMode.TEXT ||
            (imageSources.urls.isEmpty() && !imageSources.limited)) {
            imagesLine.visibility = View.GONE
            return
        }
        imagesLine.visibility = View.VISIBLE
        val remaining = imageSources.urls.count(::canLoadImage)
        imagesLine.text = when {
            imageJob != null -> getString(R.string.images_loading)
            remaining > 0 -> resources.getQuantityString(R.plurals.images_load_all_fmt, remaining, remaining)
            imageSources.limited -> getString(R.string.read_images_bounded)
            imageSources.urls.any { it in blockedImages } ->
                getString(imageFailureMessage(imageSources.urls.mapNotNull { blockedImages[it] }))
            else -> getString(R.string.images_all_loaded, imageSources.urls.size)
        }
    }

    private fun requestImages(todo: List<String>) {
        if (imageSaveInProgress) { attachmentBusy(); return }
        if (!FlavorConfig.IMAGES || !readerInForeground || todo.isEmpty() || index !in uids.indices ||
            viewMode == SafeWebView.RenderMode.TEXT || imageConsentDialog != null) return
        val origin = current() ?: return
        val token = messageScope.token
        val mode = viewMode
        val requests = todo.distinct().take(ReaderImages.MAX_IMAGES)
        if (requests.all { it.startsWith("cid:", true) }) {
            loadImages(requests)
            return
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.img_dialog_title)
            .setMessage(R.string.img_remote_once_explanation)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.img_load_now) { _, _ ->
                if (readerInForeground && messageScope.isCurrent(token) && viewMode == mode &&
                    current()?.uid == origin.uid && requests.all { it in imageSources.urls }) loadImages(requests)
            }
            .create()
        imageConsentDialog = dialog
        dialog.setOnDismissListener { if (imageConsentDialog === dialog) imageConsentDialog = null }
        dialog.show()
        dialog.wireSoftKeys()
        focusCancel(dialog)
    }

    private fun cancelImages() {
        imageLoadRevision++
        imageConsentDialog?.dismiss()
        if (imageSaveInProgress) attachmentAction.pause()
        // Hold the lane until bounded blocking I/O stops; it cannot render after cancellation.
        imageJob?.cancel()
    }

    private fun loadImages(todo: List<String>) {
        if (!FlavorConfig.IMAGES || !readerInForeground || imageJob != null || imageSaveInProgress) return
        val origin = current() ?: return
        val uid = origin.uid
        val validity = origin.uidValidity.takeIf { it > 0L } ?: return
        val owner = account
        val sourceFolder = folder
        val token = messageScope.token
        val revision = ++imageLoadRevision
        val activeSources = imageSources.urls.toSet()
        val requests = todo.distinct().filter { it in activeSources && canLoadImage(it) }
            .take(ReaderImages.MAX_IMAGES)
        if (requests.isEmpty()) return
        // Keep existing rasters (including another view mode) until a new
        // current-message raster is successfully admitted. A failed tap never evicts.
        val existing: Map<String, ReaderImages.Raster> = LinkedHashMap(loadedImages)
        val explicitTap = requests.size == 1
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = withContext(Dispatchers.IO) {
                    var working = existing
                    val failures = linkedMapOf<String, ReaderImages.Failure>()
                    for (src in requests) {
                        ensureActive()
                        val admitted = ReaderImages.admit(working, src, activeSources.size, explicitTap) { limits ->
                            val fetched = try {
                                if (src.startsWith("cid:", true)) ImapService(owner, sourceFolder, validity)
                                    .fetchEmbeddedByCid(uid, src.substringAfter(':'), ImageSource.MAX_BYTES) { ensureActive() }
                                else HttpFetcher.getImage(src, ImageSource.MAX_BYTES) { ensureActive() }
                            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                            catch (_: Exception) { ImageSource.Result.Failure.RETRYABLE }
                            ensureActive()
                            when (fetched) {
                                is ImageSource.Result.Data ->
                                    ReaderImages.decode(fetched.bytes, limits.bytes, limits.pixels) { ensureActive() }
                                is ImageSource.Result.Failure -> ReaderImages.Decode.Refused(when (fetched) {
                                    ImageSource.Result.Failure.TOO_LARGE -> ReaderImages.Failure.TOO_LARGE
                                    ImageSource.Result.Failure.UNSUPPORTED -> ReaderImages.Failure.UNSUPPORTED
                                    ImageSource.Result.Failure.RETRYABLE -> ReaderImages.Failure.RETRYABLE
                                })
                            }
                        }
                        working = admitted.images
                        admitted.failure?.let { failures[src] = it }
                    }
                    working to failures
                }
                if (!readerInForeground || revision != imageLoadRevision || !messageScope.isCurrent(token) ||
                    account != owner || folder != sourceFolder) return@launch
                val message = runCatching {
                    AccountRemoval.withCurrentAccount(this@ReadActivity, owner) {
                        current()?.takeIf { it.accountId == owner.id && it.folder == sourceFolder &&
                            it.uid == uid && it.uidValidity == validity }
                    }
                }.getOrNull() ?: return@launch
                loadedImages.clear()
                loadedImages.putAll(result.first)
                // Budget and temporary I/O failures stay tappable, with the same
                // explicit remote consent on each subsequent attempt.
                for ((src, reason) in result.second) {
                    if (reason == ReaderImages.Failure.TOO_LARGE || reason == ReaderImages.Failure.UNSUPPORTED)
                        blockedImages[src] = reason
                }
                render(message, reset = false)
                if (result.second.isNotEmpty() || imageSources.limited)
                    Toast.makeText(this@ReadActivity, imageFailureMessage(result.second.values), Toast.LENGTH_SHORT).show()
            } finally {
                imageJob = null
                updateImagesLine()
            }
        }
        imageJob = job
        updateImagesLine()
        job.start()
    }

    /** Only current, already allow-listed references appear in the Actions picker. */
    private fun saveOriginalImageDialog() {
        if (!ReaderOriginalImage.maySave() || viewMode == SafeWebView.RenderMode.TEXT) return
        if (attachmentAction.busy || imageJob != null) { attachmentBusy(); return }
        val origin = current()?.takeIf { it.bodyFetched && !it.bodyTooLarge } ?: return
        val token = messageScope.token
        val sources = imageSources.urls.filter(ReaderImages::allowedReference)
        if (sources.isEmpty() || imageConsentDialog != null) return
        val labels = sources.mapIndexed { i, src ->
            getString(R.string.read_image_original_choice, i + 1,
                getString(if (src.startsWith("cid:", true)) R.string.read_image_embedded else R.string.read_image_remote))
        }
        val picker = AlertDialog.Builder(this)
            .setTitle(R.string.read_save_original_image)
            .setItems(labels.toTypedArray()) { _, which ->
                val src = sources.getOrNull(which) ?: return@setItems
                if (!messageScope.isCurrent(token) || current()?.let { ReaderOriginalImage.sameMessage(origin, it) } != true ||
                    src !in imageSources.urls || !readerInForeground) return@setItems
                if (src.startsWith("cid:", true)) saveOriginalImage(origin, token, src, which + 1)
                else confirmOriginalRemote(origin, token, src, which + 1)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        imageConsentDialog = picker
        picker.setOnDismissListener { if (imageConsentDialog === picker) imageConsentDialog = null }
        picker.show()
        picker.wireSoftKeys()
    }

    private fun confirmOriginalRemote(origin: MailDb.CachedMessage, token: Long, src: String, number: Int) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.read_save_original_image)
            .setMessage(R.string.read_save_original_remote_consent)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.att_save) { _, _ ->
                if (readerInForeground && messageScope.isCurrent(token) &&
                    current()?.let { ReaderOriginalImage.sameMessage(origin, it) } == true &&
                    src in imageSources.urls) saveOriginalImage(origin, token, src, number)
            }.create()
        imageConsentDialog = dialog
        dialog.setOnDismissListener { if (imageConsentDialog === dialog) imageConsentDialog = null }
        dialog.show()
        dialog.wireSoftKeys()
        focusCancel(dialog)
    }

    /** Verify exact account, generation, message and unchanged cached source body
     * under the same short account gate used by attachment publication. */
    private fun <T> withOriginalImageOwner(owner: MailAccount, origin: MailDb.CachedMessage,
                                          src: String, commit: () -> T): T? =
        AccountRemoval.withCurrentAccount(this, owner) {
            if (!ReaderOriginalImage.maySave() || !ReaderImages.allowedReference(src) ||
                origin.accountId != owner.id || origin.folder != folder ||
                origin.uidValidity != mailboxUidValidity ||
                db.mailboxUidValidity(owner.id, origin.folder) != origin.uidValidity) return@withCurrentAccount null
            val latest = db.message(owner.id, origin.folder, origin.uid, origin.uidValidity)
                ?: return@withCurrentAccount null
            if (!ReaderOriginalImage.sameMessage(origin, latest)) null else commit()
        }

    private fun saveOriginalImage(origin: MailDb.CachedMessage, token: Long, src: String, number: Int) {
        if (!ReaderOriginalImage.maySave() || !readerInForeground || !messageScope.isCurrent(token) ||
            viewMode == SafeWebView.RenderMode.TEXT || src !in imageSources.urls) return
        if (imageJob != null || attachmentAction.busy) { attachmentBusy(); return }
        val owner = account
        fun ownsSource() = runCatching { withOriginalImageOwner(owner, origin, src) { true } }.getOrNull() == true
        if (!ownsSource()) { attachmentChanged(); return }
        val action = attachmentAction.begin() ?: run { attachmentBusy(); return }
        imageSaveInProgress = true
        fun resumed() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing
        fun mayPresent() = attachmentAction.mayDeliver(action, resumed() && hasWindowFocus()) &&
            messageScope.isCurrent(token) && current()?.let { ReaderOriginalImage.sameMessage(origin, it) } == true

        lifecycleScope.launch {
            try {
                val focused = withTimeoutOrNull(750L) {
                    while (resumed() && messageScope.isCurrent(token) && !attachmentAction.invalidated(action)) {
                        if (attachmentAction.claimForeground(action, hasWindowFocus())) return@withTimeoutOrNull true
                        delay(25L)
                    }
                    false
                } == true
                if (!focused || !mayPresent() || !ownsSource()) return@launch
                Toast.makeText(this@ReadActivity, R.string.att_downloading, Toast.LENGTH_SHORT).show()
                val result = withContext(Dispatchers.IO) {
                    fun checkActive() {
                        coroutineContext.ensureActive()
                        if (action.invalidated) throw kotlinx.coroutines.CancellationException()
                    }
                    try {
                        val lease = withOriginalImageOwner(owner, origin, src) {
                            AttachmentCache.lease(cacheDir, owner.id)
                        } ?: return@withContext ReaderOriginalImage.Result.LocalFailure
                        AttachmentCache.withTemporary(lease) { temp ->
                            checkActive()
                            if (!ownsSource()) return@withTemporary ReaderOriginalImage.Result.LocalFailure
                            val fetched = if (src.startsWith("cid:", true))
                                ImapService(owner, origin.folder, origin.uidValidity)
                                    .originalCidTo(origin.uid, src.substringAfter(':'), temp, ::checkActive)
                            else HttpFetcher.originalTo(src, temp, ::checkActive)
                            checkActive()
                            when (fetched) {
                                is ImageSource.Original.Refused -> ReaderOriginalImage.Result.Refused(fetched.reason)
                                is ImageSource.Original.Ready ->
                                    ReaderOriginalImage.publish(this@ReadActivity, temp, fetched.declaredMime, number,
                                        commitWhileOwned = { publish ->
                                            withOriginalImageOwner(owner, origin, src) {
                                                if (action.invalidated) false else publish()
                                            } == true
                                        }, checkActive = ::checkActive)
                            }
                        } ?: ReaderOriginalImage.Result.LocalFailure
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { ReaderOriginalImage.Result.LocalFailure }
                }
                if (!mayPresent() || !ownsSource()) return@launch
                when (result) {
                    is ReaderOriginalImage.Result.Saved ->
                        Toast.makeText(this@ReadActivity, getString(R.string.att_saved_fmt, result.location), Toast.LENGTH_LONG).show()
                    is ReaderOriginalImage.Result.Refused -> {
                        val message = when (result.reason) {
                            ImageSource.Result.Failure.TOO_LARGE -> R.string.read_image_original_too_large
                            ImageSource.Result.Failure.UNSUPPORTED -> R.string.read_image_unsupported
                            ImageSource.Result.Failure.RETRYABLE -> R.string.read_image_retry
                        }
                        Toast.makeText(this@ReadActivity, message, Toast.LENGTH_LONG).show()
                    }
                    ReaderOriginalImage.Result.LocalFailure ->
                        Toast.makeText(this@ReadActivity, R.string.att_save_failed, Toast.LENGTH_LONG).show()
                }
            } finally {
                imageSaveInProgress = false
                attachmentAction.finish(action)
            }
        }
    }

    private fun focusCancel(dialog: AlertDialog) {
        dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)?.apply {
            isFocusableInTouchMode = true
            requestFocus()
        }
    }

    // ---- Taps ----

    /** Deliberate keypad access to the generated page's exact typed actions.
     * Up/Down are reading controls; OK here opens a native list instead of spatially
     * chasing links in the WebView. The existing action handlers retain all policy. */
    private fun showKeyboardActions(choices: List<SafeWebView.PageAction>) {
        if (choices.isEmpty() || !readerInForeground || !hasWindowFocus()) return
        val token = messageScope.token
        var links = 0
        var images = 0
        val labels = choices.map { choice ->
            when (val action = choice.action) {
                is ReaderMarkup.Action.Link -> getString(R.string.read_key_link_fmt, ++links,
                    (choice.label ?: action.url).take(120))
                is ReaderMarkup.Action.Image -> getString(R.string.read_key_image_fmt, ++images)
                is ReaderMarkup.Action.MoreQuotes -> getString(R.string.read_load_more_quotes)
            }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.read_key_actions)
            .setItems(labels) { _, which ->
                // A list item's callback can precede the modal window losing focus.
                // Wait briefly for the same live reader, then revalidate the render's
                // opaque ID; a replacement message/render or pause invalidates it.
                lifecycleScope.launch {
                    fun valid() = readerInForeground && !isFinishing && !isDestroyed &&
                        messageScope.isCurrent(token) && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                    val returned = withTimeoutOrNull(750L) {
                        while (valid() && !hasWindowFocus()) delay(25L)
                        valid() && hasWindowFocus()
                    } == true
                    if (returned) web.activatePageAction(choices[which])
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
    }

    private fun onTapped(url: String) {
        when {
            url.startsWith("mailto:", true) -> {
                val link = MailtoLink.parse(url)
                if (link == null) {
                    Toast.makeText(this, R.string.mailto_invalid, Toast.LENGTH_LONG).show()
                    return
                }
                val preview = buildList {
                    add(getString(R.string.mailto_to, link.to))
                    if (link.cc.isNotEmpty()) add(getString(R.string.mailto_cc, link.cc))
                    link.subject?.let { add(getString(R.string.mailto_subject, it)) }
                    link.body?.takeIf { it.isNotEmpty() }?.let { add(it) }
                }.joinToString("\n\n")
                AlertDialog.Builder(this)
                    .setTitle(R.string.email_dialog_title)
                    .setMessage(preview)
                    .setPositiveButton(R.string.link_copy) { _, _ -> copyToClipboard(link.to) }
                    .setNegativeButton(R.string.link_close, null)
                    .setNeutralButton(R.string.dialog_compose) { _, _ ->
                        startActivity(
                            Intent(this, ComposeActivity::class.java)
                                .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, account.id)
                                .putExtra(ComposeActivity.EXTRA_TO, link.to)
                                .putExtra(ComposeActivity.EXTRA_CC, link.cc)
                                .putExtra(ComposeActivity.EXTRA_SUBJECT, link.subject)
                                .putExtra(ComposeActivity.EXTRA_BODY, link.body)
                        )
                    }.showWithSoftKeys()
            }
            url.startsWith("tel:", true) -> {
                val num = url.substringAfter(":")
                val b = AlertDialog.Builder(this)
                    .setTitle(R.string.phone_dialog_title)
                    .setMessage(num)
                    .setPositiveButton(R.string.link_copy) { _, _ -> copyToClipboard(num) }
                    .setNegativeButton(R.string.link_close, null)
                b.setNeutralButton(R.string.dialog_dial) { _, _ ->
                    runCatching {
                        startActivity(Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:$num")))
                    }
                }
                b.showWithSoftKeys()
            }
            else -> AlertDialog.Builder(this)
                .setTitle(R.string.link_dialog_title)
                .setMessage(url)
                .setPositiveButton(R.string.link_copy) { _, _ -> copyToClipboard(url) }
                .setNegativeButton(R.string.link_close, null)
                .showWithSoftKeys()
        }
    }

    private fun copyToClipboard(value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("dmail", value))
        Toast.makeText(this, R.string.link_copied, Toast.LENGTH_SHORT).show()
    }

    // ---- Soft keys ----

    private fun updateSoftKeys() = setSoftKeys(
        getString(R.string.select_actions), { readerActions() },
        getString(R.string.read_reply), { reply() }
    )

    private fun readerActions() {
        val uid = uids.getOrNull(index) ?: return
        val message = current()
        val token = messageScope.token
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        if (bodyFailure?.retryable == true) {
            entries.add(getString(R.string.read_retry_body) to {
                if (bodyFailure?.retryable == true) load()
            })
        }
        if (message != null) {
            entries.add(getString(R.string.read_details_title) to { current()?.let(::showMessageDetails) })
            entries.add(getString(R.string.action_reply_all) to { reply(all = true) })
            entries.add(getString(R.string.action_forward) to { forward() })
            if (ListUnsubscribe.parse(message.listUnsubscribe) != null) {
                entries.add(getString(R.string.action_unsubscribe) to { offerUnsubscribe(message, token) })
            }
            val targetSeen = !ReaderSeenWrites.displayedSeen(seenTarget(message.uid), message.seen)
            entries.add(getString(if (targetSeen) R.string.action_mark_read else R.string.action_mark_unread) to {
                markSeen(message.uid, targetSeen, explicit = true)
            })
            if (message.bodyFetched && !message.bodyTooLarge && (quoteCount > 0 || originalQuotes)) {
                entries.add(getString(if (originalQuotes) R.string.read_show_compact_quotes
                    else R.string.read_show_original_quotes) to { toggleOriginalQuotes() })
            }
            if (message.bodyFetched && !message.bodyTooLarge && web.currentPageActions().isNotEmpty()) {
                entries.add(getString(R.string.read_key_actions) to {
                    lifecycleScope.launch {
                        val returned = withTimeoutOrNull(750L) {
                            while (readerInForeground && messageScope.isCurrent(token) && !hasWindowFocus()) delay(25L)
                            readerInForeground && messageScope.isCurrent(token) && hasWindowFocus()
                        } == true
                        if (returned) showKeyboardActions(web.currentPageActions())
                    }
                })
            }
            if (FlavorConfig.IMAGES && message.bodyFetched && !message.bodyTooLarge) {
                entries.add(getString(R.string.read_view_mode) to { pickViewMode() })
                if (ReaderOriginalImage.maySave() && viewMode != SafeWebView.RenderMode.TEXT &&
                    imageSources.urls.any(ReaderImages::allowedReference)) {
                    entries.add(getString(R.string.read_save_original_image) to { saveOriginalImageDialog() })
                }
            }
            if (FlavorConfig.ATTACHMENTS && attachments().isNotEmpty()) {
                entries.add(getString(R.string.read_attachments_title) to { attachmentDialog() })
            }
            entries.add(getString(R.string.action_trash) to { deleteCurrent() })
        }
        if (entries.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.select_actions)
            .setItems(entries.map { it.first }.toTypedArray()) { _, which ->
                if (messageScope.isCurrent(token) && uids.getOrNull(index) == uid) entries[which].second()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
    }

    private fun offerUnsubscribe(source: MailDb.CachedMessage, token: Long) {
        if (unsubscribeDialog != null) return
        fun valid() = readerInForeground && !isFinishing && !isDestroyed && messageScope.isCurrent(token) &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            db.mailboxUidValidity(account.id, folder) == source.uidValidity &&
            current()?.let { it.accountId == source.accountId && it.folder == source.folder &&
                it.uid == source.uid && it.uidValidity == source.uidValidity &&
                it.listUnsubscribe == source.listUnsubscribe } == true
        unsubscribeDialog = ReaderUnsubscribe.offer(this, db, account, source, ::valid)
        unsubscribeDialog?.let { dialog ->
            dialog.setOnDismissListener { if (unsubscribeDialog === dialog) unsubscribeDialog = null }
        }
    }

    /** Show the cached address data, not guesses from a display name or the reply composer. */
    private fun showMessageDetails(message: MailDb.CachedMessage) {
        val notCached = getString(R.string.read_details_not_cached)
        val notPresent = getString(R.string.read_details_not_present)
        fun header(value: String?): String = when {
            value == null -> notCached
            value == MailboxLimits.HEADER_TOO_LARGE -> getString(R.string.read_details_unavailable)
            value.isBlank() -> notPresent
            else -> value
        }
        val values = listOf(
            R.string.read_details_subject to header(message.subject),
            R.string.read_details_from to message.fromEmail.ifBlank { getString(R.string.read_details_unavailable) },
            R.string.read_details_reply_to to header(message.replyToAddresses),
            R.string.read_details_to to header(message.originalToAddresses),
            R.string.read_details_cc to header(message.originalCcAddresses),
            R.string.read_details_account to account.email
        )
        val details = values.joinToString("\n\n") { (label, value) -> "${getString(label)}\n$value" }
        // AppCompat's message panel scrolls by D-pad and renders these values as plain text.
        AlertDialog.Builder(this)
            .setTitle(R.string.read_details_title)
            .setMessage(details)
            .setPositiveButton(R.string.link_close, null)
            .showWithSoftKeys()
    }

    private fun pickViewMode() {
        if (!FlavorConfig.IMAGES || current()?.let { it.bodyFetched && !it.bodyTooLarge } != true) return
        val token = messageScope.token
        val modes = listOf(SafeWebView.RenderMode.TEXT, SafeWebView.RenderMode.TEXT_IMG, SafeWebView.RenderMode.HTML)
        val labels = arrayOf(getString(R.string.view_text), getString(R.string.view_textimg), getString(R.string.view_html))
        AlertDialog.Builder(this)
            .setTitle(R.string.read_view_mode)
            .setSingleChoiceItems(labels, modes.indexOf(viewMode)) { dialog, choice ->
                dialog.dismiss()
                if (messageScope.isCurrent(token)) chooseViewMode(modes[choice])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
    }

    private fun seenTarget(uid: Long) = ReaderSeenWrites.Target(account, folder, mailboxUidValidity, uid)

    private fun stillOwnsSeenAction(target: ReaderSeenWrites.Target, token: Long): Boolean =
        !isFinishing && !isDestroyed && messageScope.isCurrent(token) && uids.getOrNull(index) == target.uid &&
            account == target.account && folder == target.folder && mailboxUidValidity == target.generation

    private fun markSeen(uid: Long, seen: Boolean = true, explicit: Boolean = false) {
        if (mailboxUidValidity <= 0 || uid !in 1L..com.shomer.email.mail.UidPaging.MAX_UID) {
            if (explicit) reportMailFailure(ImapService.MailboxChanged())
            return
        }
        val target = seenTarget(uid)
        val token = messageScope.token
        val owner = WeakReference(this)
        ReaderSeenWrites.offer(applicationContext, target, ReaderSeenQueue.Change(
            seen, explicit,
            allowImplicit = { owner.get()?.stillOwnsSeenAction(target, token) == true },
            onFailure = { error ->
                owner.get()?.takeIf { it.readerInForeground && it.stillOwnsSeenAction(target, token) }
                    ?.reportMailFailure(error)
            }
        ))
    }

    private fun move(delta: Int) {
        val newIndex = index + delta
        if (newIndex in uids.indices) {
            index = newIndex
            load()
        } else {
            Toast.makeText(this, R.string.read_no_more, Toast.LENGTH_SHORT).show()
        }
    }

    private var composeRequest = 0L
    private var composeJob: Job? = null
    private var composeDialog: AlertDialog? = null
    private var composeReaderOwned = false

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN && composeJob?.isCompleted == false &&
            event.keyCode in setOf(android.view.KeyEvent.KEYCODE_BACK, android.view.KeyEvent.KEYCODE_DPAD_UP,
                android.view.KeyEvent.KEYCODE_DPAD_DOWN, android.view.KeyEvent.KEYCODE_DPAD_LEFT,
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT)) cancelCompose()
        // The focused reader body owns vertical reading and complete OK presses.
        // Route before Window/WebView dispatch: Chromium can otherwise consume or
        // reroute the release independently of the native Down event.
        if (::web.isInitialized && web.handleReaderKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun cancelCompose() {
        composeRequest++
        composeDialog?.dismiss()
        composeJob?.cancel()
        composeReaderOwned = false
    }

    private fun loadForCompose(replying: Boolean, all: Boolean = false) {
        if (composeJob?.isCompleted == false || composeDialog != null) return
        val source = current() ?: return MessageComposeActions.unavailable(this)
        val token = messageScope.token
        val request = ++composeRequest
        fun valid() = request == composeRequest && readerInForeground && !isFinishing && messageScope.isCurrent(token) &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && current()?.let {
                it.uid == source.uid && it.uidValidity == source.uidValidity && it.folder == source.folder
            } == true
        val headersOnly = replying && bodyFailure == ReaderBodyFailure.TOO_LARGE
        if (MessageComposeActions.needsFetch(source, replying) || headersOnly)
            Toast.makeText(this, R.string.read_prepare_compose, Toast.LENGTH_SHORT).show()
        composeReaderOwned = hasWindowFocus()
        composeJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { MessageComposeActions.loadPreparedSource(this@ReadActivity, db, account, source, replying, headersOnly) }
            }
            // The Reader Actions dialog may be relinquishing the window.
            val foreground = withTimeoutOrNull(750L) {
                while (valid() && !hasWindowFocus()) delay(25L)
                valid() && hasWindowFocus()
            } == true
            if (!foreground) return@launch
            val message = result.getOrNull()
            if (message == null) {
                if (result.exceptionOrNull() is AccountStore.Unavailable)
                    Toast.makeText(this@ReadActivity, R.string.account_store_unavailable, Toast.LENGTH_LONG).show()
                else MessageComposeActions.unavailable(this@ReadActivity)
                return@launch
            }
            composeReaderOwned = false // a successful continuation may itself take the window
            composeDialog = if (replying)
                MessageComposeActions.reply(this@ReadActivity, account, message, all, ::valid)
            else MessageComposeActions.forward(this@ReadActivity, account, message, ::valid)
            composeDialog?.let { dialog ->
                dialog.setOnDismissListener { if (composeDialog === dialog) composeDialog = null }
            }
        }
    }

    private fun reply(all: Boolean = false) = loadForCompose(replying = true, all = all)

    private fun forward() = loadForCompose(replying = false)

    private fun reportMailFailure(error: Throwable? = null) {
        if (error is com.shomer.email.mail.LegacyMove.Interrupted) {
            LegacyMoveNotice.show(this, error.state)
            return
        }
        val hint = when (error) {
            is ImapService.MailboxChanged -> R.string.mailbox_changed_refresh
            is ReaderSeenWrites.RefreshRequired -> R.string.mailbox_mutation_refresh_before_retry
            is ImapService.SafeDeleteUnavailable -> R.string.mailbox_targeted_delete_unavailable
            else -> R.string.mailbox_flag_failed
        }
        Toast.makeText(this, hint, Toast.LENGTH_LONG).show()
    }

    /** Move to Trash only. Failure to find Trash is not permission to delete. */
    private fun deleteCurrent() {
        val message = current() ?: return
        val marker = messageScope.token
        lifecycleScope.launch {
            val trash = withContext(Dispatchers.IO) { runCatching { ImapService(account).findTrashFolder() }.getOrNull() }
            if (!messageScope.isCurrent(marker)) return@launch
            if (trash == null || trash == message.folder) {
                Toast.makeText(this@ReadActivity, if (trash == null) R.string.mailbox_no_trash
                    else R.string.mailbox_already_trash, Toast.LENGTH_LONG).show()
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    ImapService(account, message.folder, message.uidValidity).moveTo(this@ReadActivity, message.uid, trash).also {
                        if (it) AccountRemoval.withCurrentAccount(this@ReadActivity, account) {
                            db.delete(account.id, message.folder, message.uid, message.uidValidity)
                            if (message.folder.equals("INBOX", true))
                                Notifier.reconcileKnownMailboxChanges(this@ReadActivity, account.id,
                                    message.uidValidity, listOf(message.uid))
                        }
                    }
                }
            }
            if (!messageScope.isCurrent(marker)) return@launch
            if (result.getOrDefault(false)) {
                Toast.makeText(this@ReadActivity, getString(R.string.moved_fmt, trash), Toast.LENGTH_SHORT).show()
                finish()
            } else reportMailFailure(result.exceptionOrNull())
        }
    }
}
