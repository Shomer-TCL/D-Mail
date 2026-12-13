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
import com.shomer.email.mail.BodyExtractor
import com.shomer.email.mail.HttpFetcher
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailText
import com.shomer.email.security.AccountStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    private var lastNonHtmlMode: SafeWebView.RenderMode = SafeWebView.RenderMode.TEXT_IMG
    private var imageSources = ReaderImages.Sources()
    private val loadedImages = linkedMapOf<String, ReaderImages.Raster>()
    private val blockedImages = hashSetOf<String>()
    private var imageJob: Job? = null
    private var imageLoadRevision = 0L
    private var readerInForeground = false
    private val messageScope = ReadMessageScope()
    private var autoTextImagesAttempted = false
    private var autoHtmlImagesAttempted = false
    private var bodyFailure: ReaderBodyFailure? = null
    private var bodyAwaiting = false
    private val bodyLane = ReaderBodyLane()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loaded = AccountStore.get(this, intent.getStringExtra(EXTRA_ACCOUNT_ID))
        if (loaded == null) { finish(); return }
        account = loaded
        folder = intent.getStringExtra(EXTRA_FOLDER) ?: "INBOX"
        db = MailDb.get(this)
        mailboxUidValidity = intent.getLongExtra(EXTRA_UID_VALIDITY, db.mailboxUidValidity(account.id, folder))
        viewMode = if (FlavorConfig.IMAGES) defaultViewMode() else SafeWebView.RenderMode.TEXT
        lastNonHtmlMode =
            if (viewMode == SafeWebView.RenderMode.HTML) SafeWebView.RenderMode.TEXT_IMG else viewMode

        setContentView(R.layout.activity_read)
        web = findViewById(R.id.bodyView)
        fromText = findViewById(R.id.readFrom)
        subjectText = findViewById(R.id.readSubject)
        metaText = findViewById(R.id.readMeta)
        attachmentsLine = findViewById(R.id.readAttachments)
        imagesLine = findViewById(R.id.readImages)

        web.onLinkClicked = { url -> onTapped(url) }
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
        imagesLine.setOnClickListener { onImagesLine() }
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

    private fun sender(msg: MailDb.CachedMessage?): String =
        msg?.fromEmail?.trim()?.lowercase() ?: ""

    /** Per-sender view rule (Pro/Max), else the global default. Runs once per
     *  message open — mode changes by hand are never overridden mid-message. */
    private fun applyMessageDefaults(msg: MailDb.CachedMessage) {
        if (!FlavorConfig.IMAGES) return
        viewMode = if (sender(msg).isNotBlank() && Settings.htmlSenders(this).contains(sender(msg)))
            SafeWebView.RenderMode.HTML else defaultViewMode()
        lastNonHtmlMode =
            if (viewMode == SafeWebView.RenderMode.HTML) SafeWebView.RenderMode.TEXT_IMG else viewMode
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
        bodyLane.clear()
        bodyAwaiting = false
        if (index !in uids.indices) { finish(); return }
        bodyFailure = null
        autoTextImagesAttempted = false
        autoHtmlImagesAttempted = false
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
            applyMessageDefaults(cached)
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

    private fun startBodyFetch() {
        if (!readerInForeground || isFinishing || isDestroyed) return
        val request = bodyLane.start() ?: return
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { fetchBody(request.uid) }
                val target = bodyLane.finish(request)
                if (target != null && readerInForeground && !isFinishing &&
                    messageScope.isCurrent(target.token) && uids.getOrNull(index) == target.uid) {
                    deliverBody(target.uid, result)
                }
            } finally {
                // Do not release the lane until JavaMail's blocking call has actually exited.
                bodyLane.finish(request)
                startBodyFetch()
            }
        }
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
        db.upsertEnvelope(account.id, folder, full.envelope)
        db.saveBody(account.id, folder, uid, full.body.plain, full.body.html, full.body.blockedParts,
            AttachmentOps.metasToJson(full.body.attachments), mailboxUidValidity)
        null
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
            applyMessageDefaults(msg)
            show(msg)
            if (!msg.seen) markSeen(uid)
        }
    }

    private fun dateLine(millis: Long): String {
        if (millis <= 0) return ""
        val is24 = android.text.format.DateFormat.is24HourFormat(this)
        val pattern = if (is24) "EEE, MMM d yyyy, HH:mm" else "EEE, MMM d yyyy, h:mm a"
        return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(millis))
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

    private fun render(msg: MailDb.CachedMessage) {
        imageSources = web.showEmail(
            msg.bodyPlain, msg.bodyHtml, Settings.showLinks(this),
            mode = viewMode,
            loadedImages = loadedImages
        )
        updateImagesLine()
        autoLoadIfWanted(msg)
    }

    /** "Always load" (global or this sender) kicks in right after render. */
    private fun autoLoadIfWanted(msg: MailDb.CachedMessage) {
        val from = sender(msg)
        val auto = ReadPrivacyPolicy.mayAutoLoadImages(
            globalOptIn = Settings.imagesAuto(this) == "always",
            senderOptIn = from.isNotBlank() && Settings.imagesSenders(this).contains(from)
        )
        if (!auto || !readerInForeground || imageJob != null || imageSources.urls.none(::canLoadImage)) return
        when (viewMode) {
            SafeWebView.RenderMode.TEXT_IMG -> if (!autoTextImagesAttempted) {
                autoTextImagesAttempted = true
                loadAllImages(silent = true)
            }
            SafeWebView.RenderMode.HTML -> if (!autoHtmlImagesAttempted) {
                autoHtmlImagesAttempted = true
                loadAllImages(silent = true)
            }
            else -> {}
        }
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
        if (!hasFocus) attachmentAction.windowLost()
    }

    override fun onResume() {
        super.onResume()
        readerInForeground = true
        if (::account.isInitialized && ::db.isInitialized && !isFinishing) {
            val cached = current()
            if (bodyAwaiting) {
                // A request that completed while paused may already have cached the body.
                uids.getOrNull(index)?.let { uid ->
                    if (cached?.bodyFetched == true || cached?.bodyTooLarge == true) {
                        deliverBody(uid, Result.success(null))
                    } else {
                        bodyLane.want(ReaderBodyLane.Target(uid, messageScope.token))
                        startBodyFetch()
                    }
                }
            } else {
                cached?.takeIf { it.bodyFetched && !it.bodyTooLarge }?.let(::autoLoadIfWanted)
            }
        }
    }

    override fun onPause() {
        readerInForeground = false
        bodyLane.clear()
        cancelImages()
        attachmentAction.pause()
        super.onPause()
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
        val names = metas.map { m ->
            val size = AttachmentOps.sizeLabel(m.sizeBytes)
            if (size.isBlank()) m.name else "${m.name} ($size)"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.read_attachments_title)
            .setItems(names) { _, which ->
                if (messageScope.isCurrent(token)) attachmentActions(origin, token, metas[which])
            }
            .setNegativeButton(R.string.link_close, null)
            .show()
    }

    private fun attachmentActions(origin: MailDb.CachedMessage, token: Long, meta: BodyExtractor.AttachmentMeta) {
        AlertDialog.Builder(this).setTitle(meta.name)
            .setItems(arrayOf(getString(R.string.att_open), getString(R.string.att_save))) { _, which ->
                withAttachmentFile(origin, token, meta, save = which == 1)
            }
            .setNegativeButton(android.R.string.cancel, null).show()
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
        val action = attachmentAction.begin() ?: run { attachmentBusy(); return }
        val dest = AttachmentOps.cacheFile(
            this, origin.accountId, origin.folder, origin.uidValidity, origin.uid, meta.index, meta.name
        )
        fun resumed() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing
        fun sameMessage(): Boolean = messageScope.isCurrent(token) && current()?.let {
            it.accountId == origin.accountId && it.folder == origin.folder &&
                it.uid == origin.uid && it.uidValidity == origin.uidValidity
        } == true
        fun active() = attachmentAction.mayDeliver(action, resumed() && hasWindowFocus()) && sameMessage()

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
                if (!focused || !active()) return@launch
                if (!dest.isFile) Toast.makeText(this@ReadActivity, R.string.att_downloading, Toast.LENGTH_SHORT).show()
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        AttachmentCache.ensure(dest) { temp ->
                            ImapService(account, origin.folder, origin.uidValidity)
                                .fetchAttachmentTo(origin.uid, meta.index, temp)
                        }
                    }.getOrDefault(false)
                }

                // Completion may still populate the private cache, but cannot open or
                // publish from a message or window the user has since left.
                if (!active()) return@launch
                if (!ok) {
                    Toast.makeText(this@ReadActivity, R.string.att_download_failed, Toast.LENGTH_SHORT).show()
                } else if (save) {
                    val where = withContext(Dispatchers.IO) {
                        AttachmentOps.saveToDownloads(this@ReadActivity, dest, meta.name, meta.mime)
                    }
                    if (active()) Toast.makeText(this@ReadActivity,
                        if (where != null) getString(R.string.att_saved_fmt, where) else getString(R.string.att_save_failed),
                        Toast.LENGTH_LONG).show()
                } else if (!AttachmentOps.open(this@ReadActivity, dest, meta.mime)) {
                    Toast.makeText(this@ReadActivity, R.string.att_no_app, Toast.LENGTH_SHORT).show()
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

    private fun toggleHtml() = chooseViewMode(
        if (viewMode == SafeWebView.RenderMode.HTML) lastNonHtmlMode else SafeWebView.RenderMode.HTML
    )

    private fun chooseViewMode(mode: SafeWebView.RenderMode) {
        if (!FlavorConfig.IMAGES) return
        val message = current()?.takeIf { it.bodyFetched && !it.bodyTooLarge } ?: return
        if (viewMode != mode) cancelImages()
        viewMode = mode
        if (mode != SafeWebView.RenderMode.HTML) lastNonHtmlMode = mode
        show(message) // Keep the top mode label and rendered body in sync; never move focus.
    }

    private fun canLoadImage(src: String) = src !in loadedImages && src !in blockedImages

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
            imageSources.limited || imageSources.urls.any { it in blockedImages } ->
                getString(R.string.read_images_bounded)
            else -> getString(R.string.images_all_loaded, imageSources.urls.size)
        }
    }

    private fun onImagesLine() {
        if (!FlavorConfig.IMAGES) return
        val msg = current() ?: return
        val who = sender(msg)
        val items = ArrayList<Pair<String, () -> Unit>>()
        val token = messageScope.token
        val mode = viewMode
        fun active() = messageScope.isCurrent(token) && mode == viewMode
        val unloaded = viewMode != SafeWebView.RenderMode.TEXT && imageSources.urls.any(::canLoadImage)
        if (unloaded) items.add(getString(R.string.img_load_now) to { if (active()) loadAllImages() })
        if (who.isNotBlank()) {
            items.add(getString(R.string.img_always_sender, who) to {
                if (active()) {
                    Settings.addImagesSender(this, who)
                    loadAllImages(silent = true)
                }
            })
        }
        // "Always load from everyone" lives in Settings (Auto-load images),
        // not here. The full-HTML sender rule is a Max-only offering.
        if (FlavorConfig.WEBVIEW_IMAGES && who.isNotBlank() &&
            !Settings.htmlSenders(this).contains(who)
        ) {
            items.add(getString(R.string.img_html_sender, who) to {
                Settings.addHtmlSender(this, who)
                if (viewMode != SafeWebView.RenderMode.HTML) toggleHtml()
            })
        }
        if (items.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.img_dialog_title)
            .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                if (active()) items[which].second()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun cancelImages() {
        imageLoadRevision++
        // Keep the reference until the cancelled coroutine exits its blocking
        // I/O so a rapid mode/message change does not start overlapping jobs.
        imageJob?.cancel()
    }

    private fun loadImage(idx: Int) {
        val src = imageSources.urls.getOrNull(idx) ?: return
        if (canLoadImage(src)) loadImages(listOf(src), silent = false)
    }

    private fun loadAllImages(silent: Boolean = false) =
        loadImages(imageSources.urls.filter(::canLoadImage), silent)

    private fun loadImages(todo: List<String>, silent: Boolean) {
        if (!FlavorConfig.IMAGES || !readerInForeground || todo.isEmpty() || index !in uids.indices ||
            viewMode == SafeWebView.RenderMode.TEXT) return
        if (imageJob != null) {
            if (!silent) Toast.makeText(this, R.string.images_loading, Toast.LENGTH_SHORT).show()
            return
        }
        val uid = uids[index]
        val validity = current()?.uidValidity?.takeIf { it > 0L } ?: return
        val token = messageScope.token
        val revision = ++imageLoadRevision
        val budget = ReaderImages.Budget(loadedImages.values)
        if (!silent) Toast.makeText(this, R.string.images_loading, Toast.LENGTH_SHORT).show()
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            var delivered = false
            try {
                val result = withContext(Dispatchers.IO) {
                    val accepted = linkedMapOf<String, ReaderImages.Raster>()
                    val refused = hashSetOf<String>()
                    for (src in todo) {
                        ensureActive()
                        val raster = if (budget.full) null else {
                            val fetched = runCatching {
                                if (src.startsWith("cid:", true)) ImapService(account, folder, validity)
                                    .fetchEmbeddedByCid(uid, src.substringAfter(':'), budget.bytesLeft)
                                else HttpFetcher.getImage(src, budget.bytesLeft)
                            }.getOrNull()
                            ensureActive()
                            fetched?.let { ReaderImages.sanitize(it.first, budget.bytesLeft, budget.pixelsLeft) }
                        }
                        if (raster != null && budget.accept(raster)) accepted[src] = raster else refused.add(src)
                    }
                    accepted to refused
                }
                if (revision != imageLoadRevision || !messageScope.isCurrent(token)) return@launch
                val message = current()?.takeIf { it.uid == uid && it.uidValidity == validity } ?: return@launch
                loadedImages.putAll(result.first)
                blockedImages.addAll(result.second)
                delivered = true
                render(message)
                if (!silent && (result.second.isNotEmpty() || imageSources.limited)) {
                    Toast.makeText(this@ReadActivity, R.string.read_images_bounded, Toast.LENGTH_SHORT).show()
                }
            } finally {
                imageJob = null
                updateImagesLine()
                // If this job was cancelled because the user paged or changed
                // view, offer the new message's opt-in after the old I/O stops.
                if (!delivered && revision != imageLoadRevision && readerInForeground &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing)
                    current()?.let(::autoLoadIfWanted)
            }
        }
        imageJob = job
        updateImagesLine()
        job.start()
    }

    // ---- Taps ----

    private fun onTapped(url: String) {
        when {
            url.startsWith("dimg:", true) -> {
                url.substringAfter(":").toIntOrNull()?.let { loadImage(it) }
            }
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
                    }.show()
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
                b.show()
            }
            else -> AlertDialog.Builder(this)
                .setTitle(R.string.link_dialog_title)
                .setMessage(url)
                .setPositiveButton(R.string.link_copy) { _, _ -> copyToClipboard(url) }
                .setNegativeButton(R.string.link_close, null)
                .show()
        }
    }

    private fun copyToClipboard(value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("dmail", value))
        Toast.makeText(this, R.string.link_copied, Toast.LENGTH_SHORT).show()
    }

    // ---- Soft keys ----

    private fun updateSoftKeys() = setSoftKeys(
        getString(R.string.read_reply), { reply() },
        getString(R.string.select_actions), { readerActions() }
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
            val targetSeen = !seenChanges.displayedSeen(message.uid, message.seen)
            entries.add(getString(if (targetSeen) R.string.action_mark_read else R.string.action_mark_unread) to {
                markSeen(message.uid, targetSeen, explicit = true)
            })
            if (FlavorConfig.IMAGES && message.bodyFetched && !message.bodyTooLarge) {
                entries.add(getString(R.string.read_view_mode) to { pickViewMode() })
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
            .show()
    }

    /** Show the cached address data, not guesses from a display name or the reply composer. */
    private fun showMessageDetails(message: MailDb.CachedMessage) {
        val notCached = getString(R.string.read_details_not_cached)
        val notPresent = getString(R.string.read_details_not_present)
        fun header(value: String?): String = when {
            value == null -> notCached
            value.isBlank() -> notPresent
            else -> value
        }
        val values = listOf(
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
            .show()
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
            .show()
    }

    private val seenChanges = ReaderSeenQueue()

    private fun markSeen(uid: Long, seen: Boolean = true, explicit: Boolean = false) {
        if (mailboxUidValidity <= 0) {
            if (explicit) reportMailFailure(ImapService.MailboxChanged())
            return
        }
        val first = seenChanges.offer(uid, ReaderSeenQueue.Change(seen, explicit)) ?: return
        lifecycleScope.launch {
            var change = first
            try {
                while (true) {
                    val target = change.seen
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            ImapService(account, folder, mailboxUidValidity).setSeen(uid, target).also {
                                if (it) db.setSeen(account.id, folder, uid, target, mailboxUidValidity)
                            }
                        }
                    }
                    val next = seenChanges.complete(uid)
                    if (next == null) {
                        if (change.explicit && !result.getOrDefault(false)) {
                            reportMailFailure(result.exceptionOrNull())
                        }
                        break
                    }
                    change = next
                }
            } finally {
                seenChanges.discard(uid)
            }
        }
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

    private fun loadForCompose(replying: Boolean, action: (MailDb.CachedMessage) -> Unit) {
        val source = current() ?: return MessageComposeActions.unavailable(this)
        val token = messageScope.token
        val request = ++composeRequest
        lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) {
                runCatching { MessageComposeActions.loadSource(db, account, source, replying) }.getOrNull()
            }
            if (request != composeRequest || !messageScope.isCurrent(token) ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            if (message == null) MessageComposeActions.unavailable(this@ReadActivity) else action(message)
        }
    }

    private fun reply(all: Boolean = false) =
        loadForCompose(replying = true) { MessageComposeActions.reply(this, account, it, all) }

    private fun forward() =
        loadForCompose(replying = false) { MessageComposeActions.forward(this, account, it) }

    private fun reportMailFailure(error: Throwable? = null) {
        if (error is com.shomer.email.mail.LegacyMove.Interrupted) {
            LegacyMoveNotice.show(this, error.state)
            return
        }
        val hint = when (error) {
            is ImapService.MailboxChanged -> R.string.mailbox_changed_refresh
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
                        if (it) db.delete(account.id, message.folder, message.uid, message.uidValidity)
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
