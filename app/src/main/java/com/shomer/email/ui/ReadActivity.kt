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
import com.shomer.email.mail.MailSyncEngine
import com.shomer.email.security.AccountDirectory
import com.shomer.email.security.AccountStore
import com.shomer.email.notify.Notifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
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
        internal const val EXTRA_MAILBOX_REVISION = "mailboxRevision"
        const val EXTRA_UIDS = "uids"
        const val EXTRA_INDEX = "index"
        const val EXTRA_RESULT_UID = "readerResultUid"
    }

    private lateinit var account: MailAccount
    private lateinit var sync: MailSyncEngine
    private var entry: AccountDirectory.Entry? = null
    private var validityResolved = false
    private var currentRow: MailDb.CachedMessage? = null
    private var cacheJob: Job? = null
    private var actionsJob: Job? = null
    private data class CacheDelivery(val target: ReaderBodyLane.Target,
                                     val result: Result<MailSyncEngine.ReaderCacheVisit?>,
                                     val mayRetryRoute: Boolean)
    private var cacheDelivery: CacheDelivery? = null
    private var cacheAwaiting = false
    private sealed interface DeferredReaderAction {
        data object Menu : DeferredReaderAction
        data class Compose(val replying: Boolean, val all: Boolean) : DeferredReaderAction
    }
    private var deferredAction: Pair<Long, DeferredReaderAction>? = null
    private data class BodyDelivery(val entry: AccountDirectory.Entry, val validity: Long,
                                    val result: Result<MailDb.CachedMessage?>)
    private var folder: String = "INBOX"
    private var mailboxUidValidity = 0L
    private lateinit var db: MailDb
    private lateinit var web: SafeWebView
    private lateinit var fromText: TextView
    private lateinit var subjectText: TextView
    private lateinit var metaText: TextView
    private lateinit var attachmentsLine: TextView
    private val attachmentAction = ReaderAttachmentAction()
    private data class FileProgress(val request: ReaderAttachmentAction.Request, val token: Long,
                                    val image: Boolean, val label: String)
    private var fileProgress: FileProgress? = null

    /** UI-owned label, no dialog/window-focus changes. Worker updates are
     * throttled and keyed to exact request and message. */
    private fun transferProgress(request: ReaderAttachmentAction.Request, token: Long,
                                 image: Boolean, saving: Boolean): (Long) -> Unit {
        var last = -1L
        return { bytes ->
            val now = android.os.SystemClock.elapsedRealtime()
            if (last < 0L || now - last >= 250L) {
                last = now
                runOnUiThread {
                    if (messageScope.isCurrent(token) && readerInForeground && !attachmentAction.invalidated(request)) {
                        val size = android.text.format.Formatter.formatFileSize(this, bytes)
                        val label = getString(if (saving) R.string.att_saving_progress else R.string.att_downloading_progress, size)
                        fileProgress = FileProgress(request, token, image, label)
                        showFileProgress(if (image) imagesLine else attachmentsLine, image)
                    }
                }
            }
        }
    }

    private fun showFileProgress(line: TextView, image: Boolean): Boolean {
        val progress = fileProgress?.takeIf { it.image == image && messageScope.isCurrent(it.token) &&
            !attachmentAction.invalidated(it.request) } ?: return false
        line.visibility = View.VISIBLE
        line.isFocusable = true
        line.isClickable = true
        line.text = progress.label
        return true
    }

    private fun cancelFileProgress(image: Boolean): Boolean {
        val progress = fileProgress?.takeIf { it.image == image && messageScope.isCurrent(it.token) &&
            !attachmentAction.invalidated(it.request) } ?: return false
        progress.request.invalidated = true
        val line = if (image) imagesLine else attachmentsLine
        line.text = getString(R.string.att_canceling_transfer)
        return true
    }

    private fun finishFileProgress(request: ReaderAttachmentAction.Request) {
        if (fileProgress?.request === request) {
            fileProgress = null
            current()?.let { updateAttachmentsLine(it) }
            updateImagesLine()
        }
    }
    private lateinit var imagesLine: TextView
    private lateinit var dateText: TextView

    private var uids: LongArray = LongArray(0)
    private var index: Int = 0

    // ---- Pro view state (unused when FlavorConfig.IMAGES is false) ----
    private var viewMode: SafeWebView.RenderMode = SafeWebView.RenderMode.TEXT
    private var modeReturnFocusToken: Long? = null
    private var imageSources = ReaderImages.Sources()
    private val loadedImages = linkedMapOf<String, ReaderImages.Raster>()
    private val blockedImages = linkedMapOf<String, ReaderImages.Failure>()
    private val imageFailures = linkedMapOf<String, ReaderImages.Failure>()
    private val automaticAttempts = linkedSetOf<String>()
    private var imageLoadingSources: Set<String> = emptySet()
    private var imageNeedsRefresh = false
    /** Optional test injection. Production never materializes source images
     * into a ByteArray; it streams into an account-scoped temporary file. */
    internal var fetchReaderImage: ((MailAccount, String, Long, Long, String, () -> Unit) -> ImageSource.Result)? = null
    private var modeDialog: AlertDialog? = null
    private var movePicker: AlertDialog? = null
    private var movePickerJob: Job? = null
    private var moveRunning = false
    private var imageJob: Job? = null
    private var imageSaveInProgress = false
    private var imageLoadRevision = 0L
    private var readerInForeground = false
    private val messageScope = ReadMessageScope()
    private var renderJob: Job? = null
    private var loadingPlaceholderToken: Long? = null
    private var bodyRecencyToken: Long? = null
    // An in-flight body snapshot may predate the same visit's local flag
    // commit. Keep that exact effective result until a new visit starts.
    private var committedSeenInVisit: Pair<Long, Boolean>? = null
    private var localSeenRevision = 0L
    private var quoteLimit = ReaderQuotes.PAGE
    private var originalQuotes = false
    private var quoteCount = 0
    private var imageConsentDialog: AlertDialog? = null
    private var bodyFailure: ReaderBodyFailure? = null
    private var bodyAwaiting = false
    private val bodyLane = ReaderBodyLane<BodyDelivery>()
    private var unsubscribeDialog: AlertDialog? = null
    private var unsubscribeHeaderJob: Job? = null
    private var unsubscribeHeaderWanted: Pair<Long, MailDb.CachedMessage>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sync = MailSyncEngine.get(applicationContext)
        folder = intent.getStringExtra(EXTRA_FOLDER) ?: "INBOX"
        validityResolved = intent.hasExtra(EXTRA_UID_VALIDITY)
        mailboxUidValidity = intent.getLongExtra(EXTRA_UID_VALIDITY, 0L)
        viewMode = if (FlavorConfig.IMAGES) defaultViewMode() else SafeWebView.RenderMode.TEXT

        setContentView(R.layout.activity_read)
        web = findViewById(R.id.bodyView)
        fromText = findViewById(R.id.readFrom)
        subjectText = findViewById(R.id.readSubject)
        metaText = findViewById(R.id.readMeta)
        attachmentsLine = findViewById(R.id.readAttachments)
        imagesLine = findViewById(R.id.readImages)
        dateText = findViewById(R.id.readDate)

        web.onActionClicked = pageAction@{ action ->
            if (action === ReaderMarkup.Action.RetryBody) {
                if (readerInForeground && hasWindowFocus() && bodyFailure?.retryable == true && !cacheAwaiting)
                    load()
                return@pageAction
            }
            val route = entry ?: return@pageAction
            if (!sync.isCurrent(route)) {
                if (readerInForeground && cacheJob?.isActive != true) load()
                return@pageAction
            }
            if (current() != null && readerInForeground && hasWindowFocus()) when (action) {
                ReaderMarkup.Action.RetryBody -> Unit // handled before route/cache check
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

        attachmentsLine.setOnClickListener { if (!cancelFileProgress(false)) attachmentDialog() }
        imagesLine.setOnClickListener { if (!cancelFileProgress(true)) requestImages(imageSources.urls.filter(::canLoadImage)) }
        if (FlavorConfig.IMAGES) {
            metaText.setOnClickListener { pickViewMode() }
        }

        setMetaModeShortcut(false)
        updateReaderToolbar()
        // Focus the body upon entry, not when a body finishes loading. In particular,
        // this leaves a navigation button (or any newer user focus choice) alone.
        if (savedInstanceState == null) web.requestFocus()
        load()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(EXTRA_INDEX, index)
    }

    private fun defaultViewMode(): SafeWebView.RenderMode =
        SafeWebView.RenderMode.fromPreference(Settings.viewMode(this), FlavorConfig.IMAGES)

    private fun updateReaderToolbar() {
        val physicalSoftKeys = com.shomer.email.input.SoftKeys.resolve(this) != null
        findViewById<Button>(R.id.replyButton).visibility = if (physicalSoftKeys) View.GONE else View.VISIBLE
        findViewById<Button>(R.id.deleteButton).visibility = if (physicalSoftKeys) View.GONE else View.VISIBLE
        // Forward is always available in Actions; do not spend a permanent
        // fifth button's worth of tiny-screen width on a secondary operation.
        findViewById<Button>(R.id.forwardButton).visibility = View.GONE
    }

    /** UI presentation only. Never open SQLite/decrypt account credentials from
     * a key event, render callback, or modal guard. Worker mutations still
     * revalidate their exact account, mailbox generation and source. */
    private fun current(): MailDb.CachedMessage? {
        val route = entry ?: return null
        val uid = uids.getOrNull(index) ?: return null
        return currentRow?.takeIf {
            sync.isCurrent(route) && ReaderCachePolicy.matches(it, route.account.id, folder, mailboxUidValidity, uid)
        }
    }

    private fun load(mayRetryRoute: Boolean = true) {
        val requestToken = messageScope.next()
        modeReturnFocusToken = null
        cacheJob?.cancel()
        actionsJob?.cancel()
        cacheDelivery = null
        cacheAwaiting = true
        deferredAction = null
        currentRow = null
        committedSeenInVisit = null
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
        modeDialog?.dismiss()
        movePicker?.dismiss()
        movePickerJob?.cancel()
        imageSources = ReaderImages.Sources()
        loadedImages.clear()
        blockedImages.clear()
        imageFailures.clear()
        automaticAttempts.clear()
        imageLoadingSources = emptySet()
        imageNeedsRefresh = false
        showLoading(null)

        val uid = uids[index]
        val target = ReaderBodyLane.Target(uid, requestToken)
        val previous = entry
        val requestedId = previous?.account?.id ?: intent.getStringExtra(EXTRA_ACCOUNT_ID)
        val knownValidity = validityResolved
        val expectedValidity = mailboxUidValidity
        // One worker cache visit: metadata and available body are read
        // together without queuing behind a socket or reloading the roster
        // on each Previous/Next operation.
        cacheJob = lifecycleScope.launch {
            val result: Result<MailSyncEngine.ReaderCacheVisit?> = try {
                val expectedRoute = intent.getStringExtra(EXTRA_MAILBOX_REVISION) ?: previous?.mailboxRevision
                if (previous != null && expectedRoute != previous.mailboxRevision)
                    throw ImapService.MailboxChanged()
                val ready = if (intent.hasExtra(EXTRA_ACCOUNT_ID) && requestedId == null) null
                    else sync.readerCache(requestedId, folder, uid, expectedValidity.takeIf { knownValidity },
                        expectedMailboxRevision = expectedRoute)
                if (ready != null) {
                    // A changed route can reuse numeric UIDVALIDITY/UID values.
                    // Never apply an old navigation list to a replacement mailbox.
                    if ((expectedRoute != null && expectedRoute != ready.entry.mailboxRevision) ||
                        (previous != null && previous.account.id != ready.entry.account.id) ||
                        (ready.row != null && !ReaderCachePolicy.matches(ready.row, ready.entry.account.id,
                            folder, ready.validity, uid))) throw ImapService.MailboxChanged()
                }
                Result.success(ready)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
            if (!messageScope.isCurrent(requestToken) || uids.getOrNull(index) != uid || isFinishing || isDestroyed)
                return@launch
            cacheDelivery = CacheDelivery(target, result, mayRetryRoute)
            deliverCachedVisit()
        }
    }

    private fun showLoading(message: MailDb.CachedMessage?) {
        fromText.text = message?.fromName.orEmpty()
        subjectText.text = message?.subject.orEmpty()
        updateDateLine(message)
        metaText.text = getString(R.string.read_loading)
        setMetaModeShortcut(false)
        if (attachmentsLine.hasFocus() || imagesLine.hasFocus()) web.requestFocus()
        attachmentsLine.visibility = View.GONE
        imagesLine.visibility = View.GONE
        findViewById<ProgressBar>(R.id.readProgress).progress = 0
        showLoadingPlaceholder()
        updateSoftKeys()
    }

    private fun showLoadingPlaceholder() {
        val token = messageScope.token
        if (loadingPlaceholderToken == token) return
        loadingPlaceholderToken = token
        web.showPlaceholder(getString(R.string.read_loading))
    }

    private fun deliverCachedVisit(): Boolean {
        if (!readerInForeground || isFinishing || isDestroyed) return false
        val delivery = cacheDelivery ?: return false
        cacheDelivery = null
        if (!messageScope.isCurrent(delivery.target.token) || uids.getOrNull(index) != delivery.target.uid)
            return false
        cacheAwaiting = false
        val ready = delivery.result.getOrNull()
        if (delivery.result.isFailure) {
            val failure = ReaderBodyFailure.from(delivery.result.exceptionOrNull()!!)
            if (entry == null && failure == ReaderBodyFailure.ACCOUNT_STORE) {
                Toast.makeText(this, R.string.account_store_unavailable, Toast.LENGTH_LONG).show()
                finish()
            } else {
                showBodyFailure(failure, null)
                drainDeferredAction(delivery.target.token)
            }
            return true
        }
        if (ready == null) {
            if (entry == null) finish() else {
                showBodyFailure(ReaderBodyFailure.MAILBOX_CHANGED, null)
                drainDeferredAction(delivery.target.token)
            }
            return true
        }
        if (!sync.isCurrent(ready.entry)) {
            if (delivery.mayRetryRoute) load(mayRetryRoute = false)
            else showBodyFailure(ReaderBodyFailure.MAILBOX_CHANGED, null)
            return true
        }
        entry = ready.entry
        account = ready.entry.account
        db = ready.database
        mailboxUidValidity = ready.validity
        validityResolved = true
        val uid = delivery.target.uid
        if (uid > 0L && mailboxUidValidity > 0L) {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_ACCOUNT_ID, account.id)
                .putExtra(EXTRA_FOLDER, folder)
                .putExtra(EXTRA_UID_VALIDITY, mailboxUidValidity)
                .putExtra(EXTRA_MAILBOX_REVISION, ready.entry.mailboxRevision)
                .putExtra(EXTRA_RESULT_UID, uid))
        }
        currentRow = ready.row
        if (ready.row?.seen == false) markSeen(uid)
        if (ready.row?.bodyFetched == true && !ready.row.bodyTooLarge) {
            deliverBody(uid, Result.success(ready.row))
        } else {
            showLoading(ready.row)
            bodyAwaiting = true
            bodyLane.want(delivery.target)
            startBodyFetch()
        }
        drainDeferredAction(delivery.target.token)
        return true
    }

    /** A key pressed while the first worker cache read is pending is not lost.
     * Only the latest deliberate action for this same visible visit may open. */
    private fun drainDeferredAction(token: Long) {
        val wanted = deferredAction ?: return
        deferredAction = null
        if (wanted.first != token || !messageScope.isCurrent(token) || !readerInForeground ||
            !hasWindowFocus() || isFinishing || isDestroyed) return
        when (val action = wanted.second) {
            DeferredReaderAction.Menu -> readerActions()
            is DeferredReaderAction.Compose -> loadForCompose(action.replying, action.all)
        }
    }

    private fun scheduleUnsubscribeHeader(message: MailDb.CachedMessage) {
        if (message.listUnsubscribe != null || (!message.bodyFetched && !message.bodyTooLarge)) return
        unsubscribeHeaderWanted = messageScope.token to message
        startUnsubscribeHeader()
    }

    /** One running and at most the latest pending legacy header refresh, never a polling loop. */
    private fun startUnsubscribeHeader() {
        if (!readerInForeground || isFinishing || isDestroyed || unsubscribeHeaderJob != null) return
        val route = entry ?: return
        val wanted = unsubscribeHeaderWanted ?: return
        unsubscribeHeaderWanted = null
        if (!messageScope.isCurrent(wanted.first) || uids.getOrNull(index) != wanted.second.uid ||
            !sync.isCurrent(route)) return
        val database = db
        val generation = mailboxUidValidity
        val sourceFolder = folder
        unsubscribeHeaderJob = lifecycleScope.launch {
            try {
                ReaderUnsubscribe.refreshMissingHeader(applicationContext, database, route.account, wanted.second)
                // The old Reader read the DB again when opening Actions. Publish
                // the refreshed header into the same qualified UI snapshot instead.
                val latest = sync.cachedMessage(route, sourceFolder, generation, wanted.second.uid)
                if (messageScope.isCurrent(wanted.first) && entry == route && sync.isCurrent(route) &&
                    latest != null && ReaderCachePolicy.matches(latest, route.account.id, sourceFolder,
                        generation, wanted.second.uid)) currentRow = ReaderCachePolicy.preserveDisplayedBody(latest, currentRow)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* optional read-only refresh must not fail a visible body */ }
            finally {
                unsubscribeHeaderJob = null
                startUnsubscribeHeader()
            }
        }
    }

    private fun startBodyFetch() {
        if (!readerInForeground || isFinishing || isDestroyed) return
        val route = entry ?: return
        val generation = mailboxUidValidity
        val sourceFolder = folder
        val request = bodyLane.start() ?: return
        lifecycleScope.launch {
            try {
                val result: Result<MailDb.CachedMessage?> = try {
                    Result.success(sync.body(route, sourceFolder, generation, request.uid))
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { Result.failure(e) }
                bodyLane.finish(request, BodyDelivery(route, generation, result))
                deliverReadyBody()
            } finally {
                // A coordinated body waiter may complete only after bounded socket
                // work drains; keep the reader lane one-running/latest-pending.
                bodyLane.abandon(request)
                startBodyFetch()
            }
        }
    }

    private fun deliverReadyBody(): Boolean {
        if (!bodyAwaiting || !readerInForeground || isFinishing || isDestroyed) return false
        val uid = uids.getOrNull(index) ?: return false
        val target = ReaderBodyLane.Target(uid, messageScope.token)
        val delivery = bodyLane.take(target)?.result ?: return false
        val route = entry ?: return false
        if (!sync.isCurrent(route)) {
            load(mayRetryRoute = false)
            return true
        }
        if (delivery.entry != route || delivery.validity != mailboxUidValidity) {
            // A visit back to the same numeric UID may reuse a lane result only
            // when the exact account revision and generation also match.
            bodyLane.want(target)
            startBodyFetch()
            return true
        }
        deliverBody(uid, delivery.result)
        return true
    }

    private fun showBodyFailure(state: ReaderBodyFailure, message: MailDb.CachedMessage?) {
        bodyAwaiting = false
        bodyFailure = state
        if (state == ReaderBodyFailure.MAILBOX_CHANGED) currentRow = null
        val hint = getString(state.message)
        message?.let {
            fromText.text = it.fromName
            subjectText.text = it.subject
        }
        metaText.text = ""
        setMetaModeShortcut(false)
        metaText.visibility = View.GONE
        if (attachmentsLine.hasFocus() || imagesLine.hasFocus()) web.requestFocus()
        attachmentsLine.visibility = View.GONE
        imagesLine.visibility = View.GONE
        findViewById<ProgressBar>(R.id.readProgress).progress = 0
        updateDateLine(message)
        loadingPlaceholderToken = null
        web.showPlaceholder(hint, if (state.retryable) getString(R.string.read_retry_body) else null)
        updateSoftKeys()
    }

    private fun deliverBody(uid: Long, result: Result<MailDb.CachedMessage?>) {
        bodyAwaiting = false
        val route = entry ?: return
        if (!sync.isCurrent(route)) {
            load(mayRetryRoute = false)
            return
        }
        val message = result.getOrNull()?.let { row ->
            val committed = committedSeenInVisit?.takeIf { it.first == messageScope.token }?.second
            if (committed != null) row.copy(seen = committed) else row
        }
        val failure = ReaderCachePolicy.failure(result, route.account.id, folder, mailboxUidValidity, uid)
        if (message != null && ReaderCachePolicy.matches(message, route.account.id, folder, mailboxUidValidity, uid))
            currentRow = message
        if (failure != null || message == null) {
            showBodyFailure(failure ?: ReaderBodyFailure.SERVER, current())
        } else {
            bodyFailure = null
            viewMode = defaultViewMode()
            show(message)
            if (!message.seen && openedSeenToken != messageScope.token) markSeen(uid)
        }
        current()?.let(::scheduleUnsubscribeHeader)
    }

    private fun dateLine(millis: Long): String {
        if (millis <= 0) return ""
        return MessageDateLabel.reader(millis, android.text.format.DateFormat.is24HourFormat(this))
    }

    private fun updateDateLine(message: MailDb.CachedMessage?) {
        val date = message?.dateMillis?.let(::dateLine).orEmpty()
        val position = if (uids.isNotEmpty()) getString(R.string.reader_position_fmt,
            (index + 1).coerceIn(1, uids.size), uids.size) else ""
        dateText.text = listOf(date, position).filter(String::isNotBlank).joinToString(" · ")
    }

    private fun touchPresentedBody(route: AccountDirectory.Entry, message: MailDb.CachedMessage, token: Long) {
        if (bodyRecencyToken == token || !readerInForeground || !message.bodyFetched || message.bodyTooLarge ||
            !messageScope.isCurrent(token) || entry != route || !sync.isCurrent(route)) return
        bodyRecencyToken = token
        val database = db
        val roster = sync.cachedRoster() ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            // Cache recency has no server effect; use short exact roster gate,
            // not another Keystore read or network admission.
            runCatching {
                AccountRemoval.withRosterRevision(roster.storeRevision) {
                    if (sync.isCurrent(route)) database.touchReaderBody(message.accountId, message.folder,
                        message.uidValidity, message.uid, route.mailboxRevision)
                }
            }
        }
    }

    private fun show(msg: MailDb.CachedMessage, preserveScroll: Boolean = false) {
        fromText.text = msg.fromName.ifBlank { msg.fromEmail }
        subjectText.text = msg.subject
        updateDateLine(msg)
        metaText.text = when {
            FlavorConfig.IMAGES -> viewModeName()
            !FlavorConfig.ATTACHMENTS && msg.blockedParts > 0 -> getString(R.string.read_meta_blocked, "", msg.blockedParts).trim()
            else -> ""
        }
        setMetaModeShortcut(FlavorConfig.IMAGES)
        if (!FlavorConfig.IMAGES && metaText.text.isNotBlank()) metaText.visibility = View.VISIBLE
        if (!preserveScroll) findViewById<ProgressBar>(R.id.readProgress).progress = 0
        render(msg, reset = !preserveScroll, preserveScroll = preserveScroll)
        updateAttachmentsLine(msg)
        updateSoftKeys()
    }

    /** Date/status text is not a keypad stop unless it actually offers a view-mode action. */
    private fun setMetaModeShortcut(active: Boolean) {
        if (!active && metaText.hasFocus()) web.requestFocus()
        metaText.isClickable = active
        metaText.isFocusable = active
        metaText.visibility = if (active || bodyAwaiting || cacheAwaiting || bodyFailure != null) View.VISIBLE else View.GONE
    }

    private fun render(msg: MailDb.CachedMessage, reset: Boolean = true, preserveScroll: Boolean = false) {
        val mode = if (ReadPrivacyPolicy.mayRenderImages(viewMode != SafeWebView.RenderMode.TEXT)) viewMode
            else SafeWebView.RenderMode.TEXT
        val token = messageScope.token
        val route = entry ?: return
        val showLinks = Settings.showLinks(this)
        val contacts = Settings.tapContacts(this)
        val raster = loadedImages.toMap()
        val shown = quoteLimit
        val original = originalQuotes
        val moreLabel = getString(R.string.read_load_more_quotes)
        val uncompactedLabel = getString(R.string.reader_quote_uncompacted)
        val partialLabel = getString(R.string.read_source_partial)
        val alternateLabel = getString(R.string.read_complete_text_fallback)
        val structureLabel = getString(R.string.read_structure_partial)
        val imagePresentation = ReaderMarkup.ImagePresentation(
            getString(R.string.reader_embedded_image), getString(R.string.reader_external_image),
            getString(R.string.reader_image_loading), getString(R.string.reader_image_retry),
            getString(R.string.reader_image_unavailable), imageLoadingSources.toSet(), imageFailures.toMap(),
            automaticEnabled = FlavorConfig.IMAGES, automaticAttempted = automaticAttempts.toSet())
        renderJob?.cancel()
        if (reset) {
            imageSources = ReaderImages.Sources()
            updateImagesLine()
            showLoadingPlaceholder()
        }
        renderJob = lifecycleScope.launch {
            val prepared = withContext(Dispatchers.Default) {
                ReaderMarkup.prepare(msg.bodyPlain, msg.bodyHtml, mode, showLinks, contacts, raster,
                    shown, original, moreLabel, imagePresentation, uncompactedLabel,
                    plainPartial = msg.bodyPlainPartial, htmlPartial = msg.bodyHtmlPartial,
                    attachmentsPartial = msg.attachmentMetadataPartial, partialLabel = partialLabel,
                    alternateLabel = alternateLabel, structureLabel = structureLabel) { ensureActive() }
            }
            if (!messageScope.isCurrent(token) || isFinishing || isDestroyed || entry != route) return@launch
            if (!sync.isCurrent(route)) {
                if (readerInForeground && cacheJob?.isActive != true) load(mayRetryRoute = false)
                return@launch
            }
            imageSources = prepared.sources
            if (!original) quoteCount = prepared.quoteCount
            web.showEmail(prepared, getString(R.string.read_render_limited), preserveScroll)
            loadingPlaceholderToken = null
            touchPresentedBody(route, msg, token)
            updateImagesLine()
            maybeLoadAutomaticImages()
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
        if (showFileProgress(attachmentsLine, false)) return
        val metas = AttachmentOps.metasFromJson(msg.attachmentsJson)
        if (!FlavorConfig.ATTACHMENTS || metas.isEmpty()) {
            if (attachmentsLine.hasFocus()) web.requestFocus()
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
        if (hasFocus && ::web.isInitialized) {
            // Some WebView/Window combinations restore the opener's focus
            // when a modal finally detaches, after chooseViewMode returned.
            val requested = modeReturnFocusToken
            modeReturnFocusToken = null
            if (requested != null && messageScope.isCurrent(requested) &&
                readerInForeground && !isFinishing && web.isShown) web.requestFocus()
            maybeLoadAutomaticImages()
        }
        if (!hasFocus) {
            attachmentAction.windowLost()
            if (composeReaderOwned && composeJob?.isCompleted == false) cancelCompose()
        }
    }

    override fun onResume() {
        super.onResume()
        readerInForeground = true
        if (::web.isInitialized) updateReaderToolbar()
        if (isFinishing || isDestroyed) return
        if (deliverCachedVisit()) return
        val route = entry
        if (route != null && !sync.isCurrent(route) && cacheJob?.isActive != true) {
            load()
            return
        }
        startUnsubscribeHeader()
        if (imageNeedsRefresh) {
            imageNeedsRefresh = false
            current()?.takeIf { it.bodyFetched && !it.bodyTooLarge }?.let {
                render(it, reset = false, preserveScroll = true)
            }
        } else maybeLoadAutomaticImages()
        if (bodyAwaiting && !deliverReadyBody()) {
            uids.getOrNull(index)?.let { uid ->
                bodyLane.want(ReaderBodyLane.Target(uid, messageScope.token))
                startBodyFetch()
            }
        }
    }

    override fun onPause() {
        readerInForeground = false
        modeReturnFocusToken = null
        deferredAction = null
        actionsJob?.cancel()
        modeDialog?.dismiss()
        movePicker?.dismiss()
        movePickerJob?.cancel()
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
        val route = entry ?: return
        if (!messageScope.isCurrent(token) || !sync.isCurrent(route)) return
        lifecycleScope.launch {
            val owns = withContext(Dispatchers.IO) {
                runCatching { withAttachmentOwner(route.account, origin, meta) { true } }.getOrNull() == true
            }
            fun valid() = readerInForeground && !isFinishing && !isDestroyed &&
                messageScope.isCurrent(token) && entry == route && sync.isCurrent(route)
            val foreground = withTimeoutOrNull(750L) {
                while (valid() && !hasWindowFocus()) delay(25L)
                valid() && hasWindowFocus()
            } == true
            if (!foreground) return@launch
            if (!owns) { attachmentChanged(); return@launch }
            AlertDialog.Builder(this@ReadActivity).setTitle(AttachmentOps.sanitize(meta.name))
                .setItems(arrayOf(getString(R.string.att_open), getString(R.string.att_save))) { _, which ->
                    withAttachmentFile(origin, token, meta, save = which == 1)
                }
                .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
        }
    }

    private fun withAttachmentFile(
        origin: MailDb.CachedMessage, token: Long, meta: BodyExtractor.AttachmentMeta, save: Boolean
    ) {
        if (!messageScope.isCurrent(token)) return
        if (origin.uidValidity <= 0) {
            Toast.makeText(this, R.string.att_download_failed, Toast.LENGTH_SHORT).show()
            return
        }
        // BODYSTRUCTURE size is often transfer-encoded; only actual decoded
        // bytes and available storage govern this explicit file action.
        val route = entry ?: return
        if (!sync.isCurrent(route)) return
        val owner = route.account
        fun ownsPart() = runCatching { withAttachmentOwner(owner, origin, meta) { true } }.getOrNull() == true
        val action = attachmentAction.begin() ?: run { attachmentBusy(); return }
        val dest = AttachmentOps.cacheFile(this, owner, origin.folder, origin.uidValidity, origin.uid, meta)
        fun resumed() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing
        fun sameMessage(): Boolean = messageScope.isCurrent(token) && current()?.let {
            it.accountId == origin.accountId && it.folder == origin.folder &&
                it.uid == origin.uid && it.uidValidity == origin.uidValidity
        } == true
        fun mayPresent() = attachmentAction.mayDeliver(action, resumed() && hasWindowFocus()) &&
            entry == route && sync.isCurrent(route) && sameMessage()
        suspend fun canDeliver(): Boolean {
            if (!mayPresent()) return false
            val owns = withContext(Dispatchers.IO) { ownsPart() }
            if (!mayPresent()) return false
            if (!owns) { attachmentChanged(); return false }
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
                val downloadingProgress = transferProgress(action, token, image = false, saving = false)
                val savingProgress = transferProgress(action, token, image = false, saving = true)
                if (!dest.isFile) downloadingProgress(0L) else if (save) savingProgress(0L)
                if (!dest.isFile) Toast.makeText(this@ReadActivity, R.string.att_downloading, Toast.LENGTH_SHORT).show()
                val result = withContext(Dispatchers.IO) {
                    fun checkActive() {
                        coroutineContext.ensureActive()
                        if (action.invalidated) throw kotlinx.coroutines.CancellationException()
                    }
                    fun saveFile(file: java.io.File): String? =
                        AttachmentOps.saveToDownloads(this@ReadActivity, file, meta.name, meta.mime,
                            commitWhileOwned = { publish ->
                                withAttachmentOwner(owner, origin, meta) {
                                    if (action.invalidated) false else publish()
                                } == true
                            }, onProgress = savingProgress, checkActive = ::checkActive)
                    try {
                        val lease = withAttachmentOwner(owner, origin, meta) {
                            AttachmentCache.lease(cacheDir, owner.id)
                        } ?: return@withContext R.string.mailbox_changed_refresh to null
                        checkActive()
                        if (!ownsPart()) return@withContext R.string.mailbox_changed_refresh to null
                        if (save) {
                            // Explicit save does not require admission to the
                            // shared 64 MiB cache or a second attempt to view.
                            if (dest.isFile) {
                                val saved = AttachmentCache.withPinned(dest) { saveFile(dest) }
                                (if (saved != null) 0 else R.string.att_save_failed) to saved
                            } else AttachmentCache.withTemporary(lease) { temp ->
                                if (!ImapService(owner, origin.folder, origin.uidValidity)
                                        .fetchAttachmentTo(origin.uid, meta, temp, ::checkActive, downloadingProgress))
                                    return@withTemporary R.string.att_part_unavailable to null
                                checkActive()
                                val location = saveFile(temp)
                                (if (location != null) 0 else R.string.att_save_failed) to location
                            } ?: (R.string.att_transfer_busy to null)
                        } else {
                            val ok = AttachmentCache.ensureScoped(lease, dest, maxBytes = Long.MAX_VALUE) { temp ->
                                checkActive()
                                ownsPart() && ImapService(owner, origin.folder, origin.uidValidity)
                                    .fetchAttachmentTo(origin.uid, meta, temp, ::checkActive, downloadingProgress)
                            }
                            (if (ok) 0 else R.string.att_part_unavailable) to null
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: com.shomer.email.attach.FileTransfer.NoSpace) {
                        R.string.att_storage_full to null
                    } catch (_: Exception) {
                        R.string.att_download_failed to null
                    }
                }
                // No chooser or Downloads commit from a message since left.
                if (!canDeliver()) return@launch
                if (result.first != 0) {
                    Toast.makeText(this@ReadActivity, result.first, Toast.LENGTH_LONG).show()
                } else if (save) {
                    Toast.makeText(this@ReadActivity, getString(R.string.att_saved_fmt, result.second.orEmpty()),
                        Toast.LENGTH_LONG).show()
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
                finishFileProgress(action)
            }
        }
    }

    // ---- Images (Pro) ----

    private fun viewModeLabel(mode: SafeWebView.RenderMode): Int = when (mode) {
        SafeWebView.RenderMode.TEXT -> R.string.reader_mode_text
        SafeWebView.RenderMode.TEXT_IMG -> R.string.reader_mode_manual
        SafeWebView.RenderMode.HTML -> R.string.reader_mode_embedded
        SafeWebView.RenderMode.AUTO -> R.string.reader_mode_auto
    }

    private fun viewModeName(): String = getString(viewModeLabel(viewMode))

    private fun chooseViewMode(mode: SafeWebView.RenderMode) {
        if (!FlavorConfig.IMAGES) return
        val message = current()?.takeIf { it.bodyFetched && !it.bodyTooLarge } ?: return
        if (viewMode == mode) {
            returnToReadingAfterModeChoice()
            return
        }
        cancelImages()
        imageLoadingSources = emptySet()
        imageNeedsRefresh = false
        // Old-mode pending loads may finish but cannot publish; newly selected
        // mode may only act on references admitted by its own completed render.
        imageSources = ReaderImages.Sources()
        viewMode = mode
        show(message, preserveScroll = true)
        // Selecting a reading mode is an explicit return to reading.
        // Don't strand keypad focus on the mode row after its dialog closes.
        returnToReadingAfterModeChoice()
    }

    private fun returnToReadingAfterModeChoice() {
        if (!hasWindowFocus()) modeReturnFocusToken = messageScope.token
        else modeReturnFocusToken = null
        web.requestFocus()
    }

    private fun canLoadImage(src: String) = src !in loadedImages && src !in blockedImages

    private fun maybeLoadAutomaticImages() {
        if (!FlavorConfig.IMAGES || !readerInForeground || !hasWindowFocus() ||
            imageJob != null || imageSaveInProgress || imageConsentDialog != null ||
            current()?.let { it.bodyFetched && !it.bodyTooLarge } != true) return
        val requests = ReaderImages.automaticSources(viewMode, FlavorConfig.IMAGES, imageSources.urls,
            automaticAttempts, loadedImages.keys, imageFailures.keys)
        if (requests.isNotEmpty()) loadImages(requests, automatic = true)
    }

    private fun imageFailureMessage(reasons: Collection<ReaderImages.Failure>): Int = when {
        ReaderImages.Failure.NO_SPACE in reasons -> R.string.att_storage_full
        ReaderImages.Failure.BUSY in reasons -> R.string.att_transfer_busy
        ReaderImages.Failure.RETRYABLE in reasons -> R.string.read_image_retry
        ReaderImages.Failure.BUDGET in reasons -> R.string.read_image_budget
        reasons.isNotEmpty() && reasons.all { it == ReaderImages.Failure.TOO_LARGE } -> R.string.read_image_too_large
        reasons.isNotEmpty() && reasons.all { it == ReaderImages.Failure.UNSUPPORTED } -> R.string.read_image_unsupported
        else -> R.string.read_images_bounded
    }

    private fun updateImagesLine() {
        if (showFileProgress(imagesLine, true)) return
        if (!FlavorConfig.IMAGES || !viewMode.images ||
            (imageSources.urls.isEmpty() && !imageSources.limited)) {
            if (imagesLine.hasFocus()) web.requestFocus()
            imagesLine.visibility = View.GONE
            return
        }
        val remaining = imageSources.urls.count(::canLoadImage)
        val pendingAutomatic = ReaderImages.automaticSources(viewMode, FlavorConfig.IMAGES, imageSources.urls,
            automaticAttempts, loadedImages.keys, imageFailures.keys).isNotEmpty()
        val loading = imageJob != null && imageLoadingSources.isNotEmpty() || pendingAutomatic
        val actionable = remaining > 0 && !loading
        // Loaded inline images do not leave a persistent empty or dead focus stop.
        if (!loading && !actionable && !imageSources.limited && imageSources.urls.none { it in imageFailures }) {
            if (imagesLine.hasFocus()) web.requestFocus()
            imagesLine.visibility = View.GONE
            return
        }
        if (!actionable && imagesLine.hasFocus()) web.requestFocus()
        imagesLine.visibility = View.VISIBLE
        imagesLine.isFocusable = actionable
        imagesLine.isClickable = actionable
        imagesLine.text = when {
            loading -> getString(R.string.images_loading)
            actionable -> resources.getQuantityString(R.plurals.images_load_all_fmt, remaining, remaining)
            imageSources.limited -> getString(R.string.read_images_bounded)
            else -> getString(imageFailureMessage(imageSources.urls.mapNotNull { imageFailures[it] }))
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
        if (viewMode.autoRemote || requests.all(ReaderImages::embedded)) {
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
        if (imageLoadingSources.isNotEmpty()) {
            imageLoadingSources = emptySet()
            imageNeedsRefresh = true
        }
        imageConsentDialog?.dismiss()
        if (imageSaveInProgress) attachmentAction.pause()
        // Hold the lane until bounded blocking I/O stops; it cannot render after cancellation.
        imageJob?.cancel()
    }

    private fun loadImages(todo: List<String>, automatic: Boolean = false) {
        if (!FlavorConfig.IMAGES || !readerInForeground || imageJob != null || imageSaveInProgress) return
        val origin = current() ?: return
        val route = entry ?: return
        val uid = origin.uid
        val validity = origin.uidValidity.takeIf { it > 0L } ?: return
        val owner = route.account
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
        // Explicit pages may rotate old display rasters within the same
        // bounded cache; automatic loading never evicts or loops.
        val explicitTap = !automatic
        if (automatic) automaticAttempts.addAll(requests)
        imageLoadingSources = requests.toSet()
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = withContext(Dispatchers.IO) {
                    var working = existing
                    val failures = linkedMapOf<String, ReaderImages.Failure>()
                    for (src in requests) {
                        ensureActive()
                        val admitted = ReaderImages.admit(working, src, activeSources.size, explicitTap) { limits ->
                            fun refused(reason: ImageSource.Result.Failure) = ReaderImages.Decode.Refused(when (reason) {
                                ImageSource.Result.Failure.TOO_LARGE -> ReaderImages.Failure.TOO_LARGE
                                ImageSource.Result.Failure.UNSUPPORTED -> ReaderImages.Failure.UNSUPPORTED
                                ImageSource.Result.Failure.RETRYABLE -> ReaderImages.Failure.RETRYABLE
                                ImageSource.Result.Failure.NO_SPACE -> ReaderImages.Failure.NO_SPACE
                                ImageSource.Result.Failure.BUSY -> ReaderImages.Failure.BUSY
                            })
                            try {
                                val fixture = fetchReaderImage
                                if (fixture != null) when (val fetched =
                                    fixture(owner, sourceFolder, validity, uid, src) { ensureActive() }) {
                                    is ImageSource.Result.Data -> ReaderImages.decode(fetched.bytes,
                                        limits.bytes, limits.pixels) { ensureActive() }
                                    is ImageSource.Result.Failure -> refused(fetched)
                                } else {
                                    val lease = AccountRemoval.withCurrentAccount(this@ReadActivity, owner) {
                                        AttachmentCache.lease(cacheDir, owner.id)
                                    } ?: return@admit ReaderImages.Decode.Refused(ReaderImages.Failure.RETRYABLE)
                                    AttachmentCache.withTemporary(lease) { temp ->
                                        ensureActive()
                                        val result = if (ReaderImages.embedded(src))
                                            ImapService(owner, sourceFolder, validity)
                                                .cidTo(uid, src.substringAfter(':'), temp, preview = true) { ensureActive() }
                                        else HttpFetcher.imageTo(src, temp, preview = true) { ensureActive() }
                                        ensureActive()
                                        when (result) {
                                            is ImageSource.Original.Ready -> ReaderImages.decode(temp,
                                                limits.bytes, limits.pixels) { ensureActive() }
                                            is ImageSource.Original.Refused -> refused(result.reason)
                                        }
                                    } ?: ReaderImages.Decode.Refused(ReaderImages.Failure.BUSY)
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                            catch (_: com.shomer.email.attach.FileTransfer.NoSpace) {
                                ReaderImages.Decode.Refused(ReaderImages.Failure.NO_SPACE)
                            } catch (_: Exception) {
                                ReaderImages.Decode.Refused(ReaderImages.Failure.RETRYABLE)
                            }
                        }
                        working = admitted.images
                        admitted.failure?.let { failures[src] = it }
                    }
                    working to failures
                }
                if (!readerInForeground || revision != imageLoadRevision || !messageScope.isCurrent(token) ||
                    entry != route || !sync.isCurrent(route) || folder != sourceFolder) return@launch
                val message = try { sync.cachedMessage(route, sourceFolder, validity, uid) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null } ?: return@launch
                if (!readerInForeground || revision != imageLoadRevision || !messageScope.isCurrent(token) ||
                    entry != route || !sync.isCurrent(route) || folder != sourceFolder ||
                    !ReaderCachePolicy.matches(message, owner.id, sourceFolder, validity, uid) ||
                    !message.bodyFetched || message.bodyTooLarge) return@launch
                currentRow = message
                loadedImages.clear()
                loadedImages.putAll(result.first)
                // Permanent failures are neutral text, transient/budget
                // failures retain an explicit Retry action. Auto never loops.
                requests.forEach { src -> if (src in result.first) { imageFailures.remove(src); blockedImages.remove(src) } }
                for ((src, reason) in result.second) {
                    imageFailures[src] = reason
                    if (reason == ReaderImages.Failure.TOO_LARGE || reason == ReaderImages.Failure.UNSUPPORTED)
                        blockedImages[src] = reason
                }
                imageLoadingSources = emptySet()
                render(message, reset = false, preserveScroll = true)
            } finally {
                imageJob = null
                if (revision == imageLoadRevision) imageLoadingSources = emptySet()
                updateImagesLine()
                // If the prior cancelled lane has drained after a mode/visit
                // change, wait for the current render to admit its own refs.
                if (revision != imageLoadRevision && renderJob?.isActive != true) maybeLoadAutomaticImages()
            }
        }
        imageJob = job
        updateImagesLine()
        render(origin, reset = false, preserveScroll = true)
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
        val route = entry ?: return
        if (!sync.isCurrent(route)) return
        val owner = route.account
        fun ownsSource() = runCatching { withOriginalImageOwner(owner, origin, src) { true } }.getOrNull() == true
        val action = attachmentAction.begin() ?: run { attachmentBusy(); return }
        imageSaveInProgress = true
        fun resumed() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing
        fun mayPresent() = attachmentAction.mayDeliver(action, resumed() && hasWindowFocus()) &&
            entry == route && sync.isCurrent(route) && messageScope.isCurrent(token) &&
            current()?.let { ReaderOriginalImage.sameMessage(origin, it) } == true

        lifecycleScope.launch {
            try {
                val focused = withTimeoutOrNull(750L) {
                    while (resumed() && messageScope.isCurrent(token) && !attachmentAction.invalidated(action)) {
                        if (attachmentAction.claimForeground(action, hasWindowFocus())) return@withTimeoutOrNull true
                        delay(25L)
                    }
                    false
                } == true
                if (!focused || !mayPresent() || !withContext(Dispatchers.IO) { ownsSource() } ||
                    !mayPresent()) return@launch
                val downloadingProgress = transferProgress(action, token, image = true, saving = false)
                val savingProgress = transferProgress(action, token, image = true, saving = true)
                downloadingProgress(0L)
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
                                    .originalCidTo(origin.uid, src.substringAfter(':'), temp, ::checkActive, downloadingProgress)
                            else HttpFetcher.originalTo(src, temp, ::checkActive, downloadingProgress)
                            checkActive()
                            when (fetched) {
                                is ImageSource.Original.Refused -> ReaderOriginalImage.Result.Refused(fetched.reason)
                                is ImageSource.Original.Ready ->
                                    ReaderOriginalImage.publish(this@ReadActivity, temp, fetched.declaredMime, number,
                                        commitWhileOwned = { publish ->
                                            withOriginalImageOwner(owner, origin, src) {
                                                if (action.invalidated) false else publish()
                                            } == true
                                        }, checkActive = ::checkActive, onProgress = savingProgress)
                            }
                        } ?: ReaderOriginalImage.Result.Refused(ImageSource.Result.Failure.BUSY)
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: com.shomer.email.attach.FileTransfer.NoSpace) {
                        ReaderOriginalImage.Result.Refused(ImageSource.Result.Failure.NO_SPACE)
                    } catch (_: Exception) { ReaderOriginalImage.Result.LocalFailure }
                }
                if (!mayPresent() || !withContext(Dispatchers.IO) { ownsSource() } || !mayPresent()) return@launch
                when (result) {
                    is ReaderOriginalImage.Result.Saved ->
                        Toast.makeText(this@ReadActivity, getString(R.string.att_saved_fmt, result.location), Toast.LENGTH_LONG).show()
                    is ReaderOriginalImage.Result.Refused -> {
                        val message = when (result.reason) {
                            ImageSource.Result.Failure.TOO_LARGE -> R.string.read_image_original_too_large
                            ImageSource.Result.Failure.UNSUPPORTED -> R.string.read_image_unsupported
                            ImageSource.Result.Failure.RETRYABLE -> R.string.read_image_retry
                            ImageSource.Result.Failure.NO_SPACE -> R.string.att_storage_full
                            ImageSource.Result.Failure.BUSY -> R.string.att_transfer_busy
                        }
                        Toast.makeText(this@ReadActivity, message, Toast.LENGTH_LONG).show()
                    }
                    ReaderOriginalImage.Result.LocalFailure ->
                        Toast.makeText(this@ReadActivity, R.string.att_save_failed, Toast.LENGTH_LONG).show()
                }
            } finally {
                imageSaveInProgress = false
                attachmentAction.finish(action)
                finishFileProgress(action)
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
        if (choices.isEmpty() || !readerInForeground || !hasWindowFocus() || current() == null) return
        val route = entry ?: return
        val token = messageScope.token
        var links = 0
        var images = 0
        val labels = choices.map { choice ->
            when (val action = choice.action) {
                is ReaderMarkup.Action.Link -> getString(R.string.read_key_link_fmt, ++links,
                    (choice.label ?: action.url).take(120))
                is ReaderMarkup.Action.Image -> "${++images}. ${choice.label ?: getString(R.string.reader_external_image)}"
                is ReaderMarkup.Action.MoreQuotes -> getString(R.string.read_load_more_quotes)
                ReaderMarkup.Action.RetryBody -> getString(R.string.read_retry_body)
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
                        messageScope.isCurrent(token) && entry == route && sync.isCurrent(route) &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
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
        if (cacheAwaiting) {
            deferredAction = messageScope.token to DeferredReaderAction.Menu
            return
        }
        val uid = uids.getOrNull(index) ?: return
        val route = entry
        // Retry-body can be offered before account/cache preparation succeeds.
        if (route == null || currentRow == null && bodyFailure != null) {
            showReaderActions()
            return
        }
        if (!sync.isCurrent(route)) { load(); return }
        if (actionsJob?.isActive == true) return
        val token = messageScope.token
        val generation = mailboxUidValidity
        val sourceFolder = folder
        val seenRevision = localSeenRevision
        actionsJob = lifecycleScope.launch {
            try {
                // Seen writes and legacy header refreshes can change while the
                // currently displayed body stays immutable. Refresh menu metadata
                // on the worker so the mark-read/unread label remains truthful.
                val latest = sync.cachedMessage(route, sourceFolder, generation, uid)
                if (!readerInForeground || !hasWindowFocus() || isFinishing || isDestroyed ||
                    !messageScope.isCurrent(token) || entry != route || !sync.isCurrent(route) ||
                    uids.getOrNull(index) != uid) return@launch
                currentRow = latest?.takeIf {
                    ReaderCachePolicy.matches(it, route.account.id, sourceFolder, generation, uid)
                }?.let {
                    val preserved = ReaderCachePolicy.preserveDisplayedBody(it, currentRow)
                    // The local commit may have completed between the query
                    // and this main-thread publication.
                    val committed = if (seenRevision != localSeenRevision)
                        committedSeenInVisit?.takeIf { value -> value.first == token }?.second else null
                    if (committed != null) preserved.copy(seen = committed) else preserved
                }
                showReaderActions()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (messageScope.isCurrent(token) && readerInForeground && hasWindowFocus()) {
                    if (e is ImapService.MailboxChanged) load(mayRetryRoute = false)
                    else Toast.makeText(this@ReadActivity, ReaderBodyFailure.from(e).message,
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showReaderActions() {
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
                    else if (message.bodyPlainPartial || message.bodyHtmlPartial || message.attachmentMetadataPartial)
                        R.string.read_show_available_text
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
            entries.add(getString(R.string.action_move) to { moveCurrentPicker() })
            entries.add(getString(R.string.action_trash) to { deleteCurrent() })
        }
        if (entries.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.select_actions)
            .setItems(entries.map { it.first }.toTypedArray()) { _, which ->
                if (messageScope.isCurrent(token) && uids.getOrNull(index) == uid) {
                    if (entry?.let(sync::isCurrent) == false) load()
                    else entries[which].second()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
    }

    private fun offerUnsubscribe(source: MailDb.CachedMessage, token: Long) {
        if (unsubscribeDialog != null) return
        val route = entry ?: return
        fun valid() = readerInForeground && !isFinishing && !isDestroyed && messageScope.isCurrent(token) &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            entry == route && sync.isCurrent(route) &&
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
        if (!FlavorConfig.IMAGES || modeDialog != null || current()?.let { it.bodyFetched && !it.bodyTooLarge } != true) return
        val token = messageScope.token
        val route = entry ?: return
        val modes = SafeWebView.RenderMode.entries
        val labels = modes.map { getString(viewModeLabel(it)) }.toTypedArray()
        fun owns() = readerInForeground && messageScope.isCurrent(token) && entry == route && sync.isCurrent(route) &&
            !isFinishing && !isDestroyed
        val picker = AlertDialog.Builder(this)
            .setTitle(R.string.read_view_mode)
            .setSingleChoiceItems(labels, modes.indexOf(viewMode)) { dialog, choice ->
                dialog.dismiss()
                if (!owns()) return@setSingleChoiceItems
                val selected = modes[choice]
                if (selected != SafeWebView.RenderMode.AUTO || viewMode == selected) chooseViewMode(selected)
                else {
                    val warning = AlertDialog.Builder(this)
                        .setTitle(R.string.reader_mode_auto)
                        .setMessage(R.string.reader_mode_auto_warning)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.reader_mode_auto_enable) { _, _ ->
                            if (owns()) chooseViewMode(selected)
                        }
                        .showWithSoftKeys()
                    modeDialog = warning
                    warning.setOnDismissListener { if (modeDialog === warning) modeDialog = null }
                    focusCancel(warning)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
        modeDialog = picker
        picker.setOnDismissListener { if (modeDialog === picker) modeDialog = null }
    }

    private var openedSeenToken: Long? = null
    private fun seenTarget(uid: Long) = ReaderSeenWrites.Target(checkNotNull(entry), folder, mailboxUidValidity, uid)

    private fun stillOwnsSeenAction(target: ReaderSeenWrites.Target, token: Long): Boolean =
        !isFinishing && !isDestroyed && messageScope.isCurrent(token) && uids.getOrNull(index) == target.uid &&
            entry?.let(sync::isCurrent) == true && account == target.account &&
            folder == target.folder && mailboxUidValidity == target.generation

    private fun markSeen(uid: Long, seen: Boolean = true, explicit: Boolean = false) {
        if (entry?.let(sync::isCurrent) != true || mailboxUidValidity <= 0 ||
            uid !in 1L..com.shomer.email.mail.UidPaging.MAX_UID) {
            if (explicit) reportMailFailure(ImapService.MailboxChanged())
            return
        }
        val target = seenTarget(uid)
        val token = messageScope.token
        openedSeenToken = token
        val owner = WeakReference(this)
        ReaderSeenWrites.offer(applicationContext, target, ReaderSeenQueue.Change(
            seen, explicit,
            allowImplicit = { true },
            onFailure = { error ->
                owner.get()?.takeIf { it.readerInForeground && it.stillOwnsSeenAction(target, token) }
                    ?.reportMailFailure(error)
            },
            onCommitted = { effectiveSeen ->
                owner.get()?.takeIf { it.stillOwnsSeenAction(target, token) }?.let { visible ->
                    visible.localSeenRevision++
                    visible.committedSeenInVisit = token to effectiveSeen
                    visible.currentRow = visible.current()?.copy(seen = effectiveSeen)
                    if (visible.readerInForeground) visible.updateSoftKeys()
                }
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
    private var composeReaderOwned = false

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN && composeJob?.isCompleted == false &&
            event.keyCode in setOf(android.view.KeyEvent.KEYCODE_BACK, android.view.KeyEvent.KEYCODE_DPAD_UP,
                android.view.KeyEvent.KEYCODE_DPAD_DOWN, android.view.KeyEvent.KEYCODE_DPAD_LEFT,
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT)) cancelCompose()
        // The focused reader body owns vertical reading and complete OK presses.
        // Route before Window/WebView dispatch: Chromium can otherwise consume or
        // reroute the release independently of the native Down event.
        if (::web.isInitialized) {
            if (web.handleReaderKey(event)) return true
            if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN &&
                event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                !event.isCanceled && readerInForeground && hasWindowFocus() && web.isShown) {
                val focused = currentFocus
                val fromLastControlRow = focused?.id in setOf(R.id.replyButton, R.id.deleteButton,
                    R.id.forwardButton, R.id.prevButton, R.id.nextButton)
                // The body is the only lower focus stop below the toolbar.
                // Repair absent/hidden native focus or explicitly cross that
                // boundary without asking Chromium to navigate text anchors.
                if (fromLastControlRow || focused == null || !focused.isShown || !focused.isFocusable) {
                    if (web.requestFocus() && web.handleReaderKey(event)) return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun cancelCompose() {
        composeRequest++
        composeJob?.cancel()
        composeReaderOwned = false
    }

    private suspend fun prepareReaderCompose(route: AccountDirectory.Entry, source: MailDb.CachedMessage,
                                             replying: Boolean, headersOnly: Boolean): MessageComposeActions.PreparedSource? {
        // Reader body retrieval is always the coordinated visible request. The
        // separate legacy helper is used solely for missing reply envelope fields.
        var latest = sync.cachedMessage(route, source.folder, source.uidValidity, source.uid)?.let {
            ReaderCachePolicy.preserveDisplayedBody(it, source)
        } ?: return null
        var headerFallback = headersOnly || latest.bodyTooLarge
        if (!latest.bodyFetched && !headerFallback) {
            try {
                latest = sync.body(route, source.folder, source.uidValidity, source.uid) ?: return null
            } catch (e: CancellationException) { throw e }
            catch (e: AccountStore.Unavailable) { throw e }
            catch (e: ImapService.MailboxChanged) { throw e }
            catch (e: Exception) {
                if (!replying) throw e
                headerFallback = true
            }
        }
        if (!ReaderCachePolicy.matches(latest, route.account.id, source.folder, source.uidValidity, source.uid))
            throw ImapService.MailboxChanged()
        if (!sync.isCurrent(route)) throw ImapService.MailboxChanged()
        if (replying && (headerFallback || latest.bodyTooLarge || !latest.bodyFetched || !latest.hasReplyHeaders)) {
            val headers = withContext(Dispatchers.IO) {
                MessageComposeActions.loadPreparedSource(this@ReadActivity, db, route.account, latest,
                    replying = true, preferHeaders = true)
            } ?: return null
            if (!ReaderCachePolicy.matches(headers.message, route.account.id, source.folder,
                    source.uidValidity, source.uid) || !sync.isCurrent(route)) throw ImapService.MailboxChanged()
            // The coordinated body snapshot may have been evicted while the
            // separate header fetch was running. A verified exact body that is
            // already in this reader must not silently disappear from the quote.
            if (latest.bodyFetched && !latest.bodyTooLarge && !headers.message.bodyFetched) {
                val merged = headers.message.copy(bodyPlain = latest.bodyPlain, bodyHtml = latest.bodyHtml,
                    blockedParts = latest.blockedParts, bodyFetched = true, attachmentsJson = latest.attachmentsJson,
                    bodyTooLarge = false, bodyPlainPartial = latest.bodyPlainPartial,
                    bodyHtmlPartial = latest.bodyHtmlPartial, attachmentMetadataPartial = latest.attachmentMetadataPartial)
                return withContext(Dispatchers.Default) { ReaderCachePolicy.prepareCompose(merged) }
            }
            return headers
        }
        if (!latest.bodyFetched || latest.bodyTooLarge) return null
        // Same bounded HTML-to-plain quote conversion as MessageComposeActions.
        // Do not re-read an evictable body or start another full IMAP fetch.
        return withContext(Dispatchers.Default) { ReaderCachePolicy.prepareCompose(latest) }
    }

    private fun loadForCompose(replying: Boolean, all: Boolean = false) {
        if (cacheAwaiting) {
            deferredAction = messageScope.token to DeferredReaderAction.Compose(replying, all)
            return
        }
        if (composeJob?.isCompleted == false) return
        val source = current() ?: return MessageComposeActions.unavailable(this)
        val route = entry ?: return MessageComposeActions.unavailable(this)
        val token = messageScope.token
        val request = ++composeRequest
        fun valid() = request == composeRequest && readerInForeground && !isFinishing &&
            entry == route && sync.isCurrent(route) && messageScope.isCurrent(token) &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && current()?.let {
                it.uid == source.uid && it.uidValidity == source.uidValidity && it.folder == source.folder
            } == true
        val headersOnly = replying && bodyFailure == ReaderBodyFailure.TOO_LARGE
        if (MessageComposeActions.needsFetch(source, replying) || headersOnly)
            Toast.makeText(this, R.string.read_prepare_compose, Toast.LENGTH_SHORT).show()
        composeReaderOwned = hasWindowFocus()
        composeJob = lifecycleScope.launch {
            val result = try { Result.success(prepareReaderCompose(route, source, replying, headersOnly)) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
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
            if (!ReaderCachePolicy.matches(message.message, route.account.id, source.folder, source.uidValidity, source.uid))
                return@launch
            currentRow = message.message
            composeReaderOwned = false // a successful continuation may itself take the window
            fun ownsEditorLaunch() = valid() && hasWindowFocus()
            if (replying) MessageComposeActions.reply(this@ReadActivity, route.account, message, all, ::ownsEditorLaunch)
            else MessageComposeActions.forward(this@ReadActivity, route.account, message, ::ownsEditorLaunch)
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

    /** A folder picker belongs to the original reader visit; no late result
     * can move another message or a replaced mailbox. */
    private fun moveCurrentPicker() {
        val message = current() ?: return
        val route = entry ?: return
        if (moveRunning || movePickerJob?.isActive == true || movePicker != null) return
        val token = messageScope.token
        fun owns() = readerInForeground && messageScope.isCurrent(token) && entry == route &&
            sync.isCurrent(route) && current()?.uid == message.uid && !isFinishing && !isDestroyed
        movePickerJob = lifecycleScope.launch {
            val listing = withContext(Dispatchers.IO) { runCatching { ImapService(route.account).folderListing() }.getOrNull() }
            val returned = withTimeoutOrNull(750L) {
                while (owns() && !hasWindowFocus()) delay(25L)
                owns() && hasWindowFocus()
            } == true
            if (!returned) return@launch
            val targets = listing?.names?.filterNot { it == message.folder || it.equals("INBOX", true) && message.folder.equals("INBOX", true) }.orEmpty()
            if (targets.isEmpty()) {
                Toast.makeText(this@ReadActivity, R.string.folders_error, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val picker = AlertDialog.Builder(this@ReadActivity)
                .setTitle(if (listing?.incomplete == true) R.string.mailbox_move_limited else R.string.action_move)
                .setItems(targets.toTypedArray()) { _, which ->
                    if (owns()) moveExact(message, route, token, targets[which])
                }
                .setNegativeButton(android.R.string.cancel, null)
                .showWithSoftKeys()
            movePicker = picker
            picker.setOnDismissListener { if (movePicker === picker) movePicker = null }
        }
    }

    /** Move to Trash only. Failure to find Trash is not permission to delete. */
    private fun deleteCurrent() {
        val message = current() ?: return
        val route = entry ?: return
        if (moveRunning || movePickerJob?.isActive == true) return
        val token = messageScope.token
        movePickerJob = lifecycleScope.launch {
            val trash = withContext(Dispatchers.IO) {
                runCatching { ImapService(route.account).findTrashFolder() }.getOrNull()
            }
            if (!messageScope.isCurrent(token) || entry != route || !sync.isCurrent(route) || !readerInForeground) return@launch
            if (trash == null || trash == message.folder) {
                Toast.makeText(this@ReadActivity, if (trash == null) R.string.mailbox_no_trash
                    else R.string.mailbox_already_trash, Toast.LENGTH_LONG).show()
                return@launch
            }
            moveExact(message, route, token, trash)
        }
    }

    private fun moveExact(message: MailDb.CachedMessage, route: AccountDirectory.Entry,
                          marker: Long, destination: String) {
        if (moveRunning || !readerInForeground || !messageScope.isCurrent(marker) || entry != route ||
            !sync.isCurrent(route) || current()?.uid != message.uid || destination == message.folder) return
        moveRunning = true
        val owner = route.account
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        if (sync.cachedMessage(route, message.folder, message.uidValidity, message.uid) == null ||
                            !sync.isCurrent(route)) throw ImapService.MailboxChanged()
                        ImapService(owner, message.folder, message.uidValidity).moveTo(this@ReadActivity, message.uid, destination).also {
                            if (it) AccountRemoval.withCurrentAccount(this@ReadActivity, owner) {
                                db.delete(owner.id, message.folder, message.uid, message.uidValidity)
                                if (message.folder.equals("INBOX", true))
                                    Notifier.reconcileKnownMailboxChanges(this@ReadActivity, owner.id,
                                        message.uidValidity, listOf(message.uid))
                            }
                        }
                    }
                }
                if (!messageScope.isCurrent(marker) || entry != route || !sync.isCurrent(route)) return@launch
                if (result.getOrDefault(false)) {
                    Toast.makeText(this@ReadActivity, getString(R.string.moved_fmt, destination), Toast.LENGTH_SHORT).show()
                    finish()
                } else reportMailFailure(result.exceptionOrNull())
            } finally { moveRunning = false }
        }
    }
}
