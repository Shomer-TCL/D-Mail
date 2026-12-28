package com.shomer.email.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.text.HtmlCompat
import com.shomer.email.mail.BodyExtractor
import com.shomer.email.mail.SentCopy
import javax.mail.Session
import javax.mail.Message
import javax.mail.internet.MimeMessage
import javax.mail.util.SharedFileInputStream
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.shomer.email.FlavorConfig
import com.shomer.email.attach.AttachmentCache
import com.shomer.email.attach.AttachmentOps
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.ComposerJournal
import java.io.File
import com.shomer.email.R
import com.shomer.email.db.MailDb
import com.shomer.email.dpad.isOk
import com.shomer.email.mail.OutboxState
import com.shomer.email.mail.PendingMail
import com.shomer.email.mail.SmtpRoute
import com.shomer.email.security.AccountStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Local, account-scoped mailbox. Never uses the server folder picker or sends SMTP itself. */
class OutboxActivity : SoftKeyActivity() {
    companion object {
        internal const val EXTRA_ACCOUNT = "outboxAccount"
        internal const val EXTRA_REVISION = "outboxAccountRevision"
        internal const val PAGE = 24
    }

    private lateinit var accountId: String
    private lateinit var accountRevision: String
    private var sessionAccount: AccountStore.Versioned? = null
    private var storeRevision = -1L
    private val db get() = MailDb.get(applicationContext)
    private val export = PendingMailExport(this) { if (ownsAccount()) accountId else null }
    private lateinit var list: ListView
    private lateinit var scroll: ScrollView
    private lateinit var body: TextView
    private lateinit var status: TextView
    private lateinit var menu: Button
    private lateinit var previous: Button
    private lateinit var next: Button
    private val adapter = Rows()
    private var detail: MailDb.Pending? = null
    private var detailId: Long? = null
    private var preferredId: Long? = null
    private val boundaries = mutableListOf<Pair<Long, Long>?>(null)
    private var hasMore = false
    private var legacyMode = false
    private val legacyBoundaries = mutableListOf<Pair<Long, String>?>(null)
    private var legacySelected: SentCopy.LocalCopy? = null
    private var legacyBody: LegacyText? = null
    private var legacyRows = emptyList<SentCopy.LocalCopy>()
    private var legacySave: SentCopy.LocalCopy? = null
    private val legacyPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val expected = legacySave
        legacySave = null
        if (uri != null && expected != null) {
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        if (checkedAccount().first == null) return@runCatching false
                        val text = readLegacy(expected)?.takeIf { it.body != null } ?: return@runCatching false
                        val output = checkNotNull(contentResolver.openOutputStream(uri, "wt"))
                        output.bufferedWriter(Charsets.UTF_8).use { it.write(text.display) }
                        true
                    }.getOrDefault(false)
                }
                toast(if (ok) R.string.pending_export_saved else R.string.pending_export_failed)
            }
        }
    }
    private data class LegacyText(val display: String, val body: String?, val attachments: List<BodyExtractor.AttachmentMeta> = emptyList())

    private var loading: Job? = null
    private var action: Job? = null
    private var polling: Job? = null
    private var liveDialog: AlertDialog? = null
    private var failedRefresh = false
    private var initialListFocus = true
    private data class Press(val code: Int, val device: Int, val down: Long, val row: Any)
    private var press: Press? = null

    override val rightSoftKeyOnRelease = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        accountId = intent.getStringExtra(EXTRA_ACCOUNT).orEmpty()
        accountRevision = intent.getStringExtra(EXTRA_REVISION).orEmpty()
        export.restore()
        if (accountId.isBlank() || accountRevision.isBlank()) { finish(); return }
        setContentView(R.layout.activity_outbox)
        list = findViewById(R.id.outboxList)
        scroll = findViewById(R.id.outboxDetailScroll)
        body = findViewById(R.id.outboxDetail)
        status = findViewById(R.id.outboxStatus)
        menu = findViewById(R.id.outboxMenu)
        previous = findViewById(R.id.outboxPrevious)
        next = findViewById(R.id.outboxNext)
        list.adapter = adapter
        list.setOnFocusChangeListener { _, focused -> if (!focused) press = null }
        list.setOnItemClickListener { _, view, position, id ->
            if (legacyMode) legacyRows.getOrNull(position)?.takeIf { it == view.tag }?.let(::openLegacy)
            else adapter.rows.getOrNull(position)?.takeIf { it.id == id && it == view.tag }?.let(::open)
        }
        list.setOnItemLongClickListener { _, view, position, id ->
            if (legacyMode) legacyRows.getOrNull(position)?.takeIf { it == view.tag }?.let(::openLegacy)
            else adapter.rows.getOrNull(position)?.takeIf { it.id == id && it == view.tag }?.let(::open)
            true
        }
        findViewById<Button>(R.id.outboxBack).setOnClickListener { back() }
        findViewById<Button>(R.id.outboxRefresh).setOnClickListener { manualRefresh() }
        menu.setOnClickListener { showActions() }
        previous.setOnClickListener { page(false) }
        next.setOnClickListener { page(true) }
        findViewById<Button>(R.id.outboxOlderSent).setOnClickListener { enterLegacy() }
        setSoftKeys(getString(R.string.outbox_back), ::back, getString(R.string.list_soft_menu), ::showActions)
        detailId = savedInstanceState?.getLong("detail", -1)?.takeIf { it >= 0 }
        preferredId = savedInstanceState?.getLong("selected", -1)?.takeIf { it >= 0 }
        val times = savedInstanceState?.getLongArray("pageTimes")
        val ids = savedInstanceState?.getLongArray("pageIds")
        if (times != null && ids != null && times.size == ids.size && times.size <= 200) {
            times.indices.forEach { boundaries.add(times[it] to ids[it]) }
        }
        legacySave = savedInstanceState?.getBundle("legacySave")?.let(::restoreCopy)
        status.setText(R.string.list_loading)
        updateControls()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        detailId?.let { outState.putLong("detail", it) }
        selectedRow()?.id?.let { outState.putLong("selected", it) }
        val keys = boundaries.filterNotNull().takeLast(200)
        outState.putLongArray("pageTimes", keys.map { it.first }.toLongArray())
        outState.putLongArray("pageIds", keys.map { it.second }.toLongArray())
        legacySave?.let { outState.putBundle("legacySave", saveCopy(it)) }
    }

    override fun onResume() {
        super.onResume()
        if (!::list.isInitialized) return
        polling = lifecycleScope.launch {
            refresh()
            while (isActive) {
                delay(2_000)
                if (hasWindowFocus() && liveDialog?.isShowing != true && press == null) refresh()
            }
        }
    }

    override fun onPostResume() { super.onPostResume(); refresh() }

    override fun onPause() {
        press = null
        polling?.cancel()
        loading?.cancel()
        loading = null
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) press = null
    }

    private fun resumed() = !isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun ownsAccount() = ::accountId.isInitialized && sessionAccount?.account?.id == accountId &&
        sessionAccount?.configurationRevision == accountRevision && storeRevision == AccountStore.revision() &&
        !isFinishing && !isDestroyed

    /** Read stable account+route on the worker. Never fall back to the default account. */
    private fun checkedAccount(): Pair<AccountStore.Versioned?, Long> {
        repeat(3) {
            val before = AccountStore.revision()
            val entry = AccountStore.versioned(applicationContext).singleOrNull { it.account.id == accountId }
            val after = AccountStore.revision()
            if (before == after) return entry?.takeIf { it.configurationRevision == accountRevision } to after
        }
        error("Account changed")
    }

    private sealed interface Snapshot {
        data class Page(val rows: List<MailDb.PendingLabel>, val hasLegacy: Boolean) : Snapshot
        data class Detail(val row: MailDb.Pending?) : Snapshot
    }

    private fun refresh() {
        if (!::list.isInitialized || !resumed() || loading?.isActive == true || action?.isActive == true) return
        if (legacyMode) { refreshLegacy(); return }
        val wanted = detailId
        val boundary = boundaries.last()
        loading = lifecycleScope.launch {
            try {
                val (account, revision, snapshot) = withContext(Dispatchers.IO) {
                    val (entry, rev) = checkedAccount()
                    val data = if (entry == null) null else if (wanted == null)
                        Snapshot.Page(db.pendingLabels(PendingMail.OUTBOX, accountId, PAGE + 1, boundary),
                            SentCopy.localCopiesPage(this@OutboxActivity, accountId, 1, null).isNotEmpty())
                    else Snapshot.Detail(db.pending(PendingMail.OUTBOX, wanted)?.takeIf { it.accountId == accountId })
                    Triple(entry, rev, data)
                }
                if (!resumed() || wanted != detailId || boundary != boundaries.last()) return@launch
                if (revision != AccountStore.revision()) return@launch
                if (account == null) {
                    sessionAccount = null
                    toast(R.string.inbox_account_removed)
                    finish()
                    return@launch
                }
                sessionAccount = account
                storeRevision = revision
                failedRefresh = false
                findViewById<TextView>(R.id.outboxTitle).text =
                    getString(R.string.outbox_title_fmt, account.account.email)
                when (snapshot) {
                    is Snapshot.Page -> {
                        if (snapshot.rows.isEmpty() && boundaries.size > 1) {
                            boundaries.removeAt(boundaries.lastIndex)
                            loading = null
                            refresh()
                        } else renderPage(snapshot.rows, snapshot.hasLegacy)
                    }
                    is Snapshot.Detail -> {
                        val p = snapshot.row
                        if (p == null) {
                            toast(R.string.outbox_detail_changed)
                            closeDetail()
                        } else renderDetail(p)
                    }
                    null -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failedRefresh = true
                status.setText(R.string.outbox_update_failed)
                updateControls()
            }
        }
    }

    private fun renderPage(rows: List<MailDb.PendingLabel>, hasLegacy: Boolean) {
        val selected = preferredId ?: selectedRow()?.id
        val oldPosition = list.selectedItemPosition.coerceAtLeast(0)
        val page = rows.take(PAGE)
        val route = sessionAccount?.account?.let(SmtpRoute::from)
        if (adapter.rows != page || adapter.route != route) {
            press = null
            adapter.rows = page
            adapter.route = route
            adapter.notifyDataSetChanged()
            if (page.isNotEmpty()) {
                val pos = page.indexOfFirst { it.id == selected }.takeIf { it >= 0 }
                    ?: oldPosition.coerceAtMost(page.lastIndex)
                list.setSelection(pos)
            }
        }
        hasMore = rows.size > PAGE
        val wasDetail = scroll.visibility == View.VISIBLE
        detail = null
        scroll.visibility = View.GONE
        list.visibility = View.VISIBLE
        findViewById<View>(R.id.outboxPages).visibility = View.VISIBLE
        findViewById<View>(R.id.outboxOlderSent).visibility = if (hasLegacy) View.VISIBLE else View.GONE
        status.text = if (page.isEmpty()) getString(R.string.outbox_none_fmt, sessionAccount?.account?.email.orEmpty())
            else getString(R.string.outbox_page_fmt, boundaries.size)
        updateControls()
        if (initialListFocus || wasDetail || preferredId != null || currentFocus == null) {
            if (page.isNotEmpty()) list.requestFocus() else menu.requestFocus()
        }
        preferredId = null
        initialListFocus = false
    }

    private fun renderDetail(p: MailDb.Pending) {
        val first = detail == null || detail?.id != p.id
        val changed = detail != p
        detail = p
        list.visibility = View.GONE
        findViewById<View>(R.id.outboxPages).visibility = View.GONE
        findViewById<View>(R.id.outboxOlderSent).visibility = View.GONE
        scroll.visibility = View.VISIBLE
        status.text = state(p.attempts, p.lastError, problem(p.smtpRoute, p.tooLarge))
        if (changed) {
            val content = if (p.tooLarge) getString(R.string.pending_export_explanation) else buildString {
                append(state(p.attempts, p.lastError, problem(p.smtpRoute, p.tooLarge))).append("\n\n")
                append(getString(R.string.outbox_view_to, p.to)).append('\n')
                if (p.cc.isNotBlank()) append(getString(R.string.outbox_view_cc, p.cc)).append('\n')
                append(getString(R.string.outbox_view_subject, p.subject)).append("\n\n")
                append(p.body)
                if (FlavorConfig.ATTACHMENTS && p.files.isNotEmpty()) {
                    append("\n\n").append(getString(R.string.outbox_view_attachments))
                    p.files.forEach { append('\n').append(it.name) }
                }
            }
            if (body.text.toString() != content) body.text = content
        }
        updateControls()
        if (first) { scroll.scrollTo(0, 0); scroll.requestFocus() }
    }

    private fun problem(route: String, tooLarge: Boolean, current: String? = sessionAccount?.account?.let(SmtpRoute::from)): Int? = when {
        tooLarge -> R.string.pending_mail_too_large
        route.isBlank() -> R.string.outbox_error_route_legacy
        current == null -> R.string.outbox_error_account
        !SmtpRoute.matches(route, current) -> R.string.outbox_error_route_changed
        else -> null
    }

    private fun state(attempts: Int, error: String, problem: Int?): String {
        val label = when {
            attempts == OutboxState.UNCERTAIN -> getString(R.string.outbox_uncertain)
            attempts == OutboxState.ACCEPTED || attempts == OutboxState.ACCEPTED_RETRY -> getString(R.string.outbox_accepted)
            attempts == OutboxState.VERIFY_PENDING -> getString(R.string.outbox_checking_sent)
            attempts == OutboxState.VERIFIED_SENT -> getString(R.string.outbox_sent_verified)
            attempts == OutboxState.CANCELED -> getString(R.string.outbox_canceled)
            attempts == OutboxState.MANUAL_RETRY -> getString(R.string.outbox_manual_retry_waiting)
            attempts < 0 -> getString(R.string.outbox_sending)
            problem != null -> getString(problem)
            attempts >= OutboxState.LIMIT -> getString(R.string.outbox_failed_fmt, error)
            attempts > 0 -> getString(R.string.outbox_retry_status_fmt, error)
            else -> getString(R.string.outbox_waiting)
        }
        return buildString {
            append(label)
            if ((attempts < 0 || attempts == OutboxState.CANCELED) && error.isNotBlank()) append('\n').append(error)
            if ((attempts < 0 || attempts == OutboxState.CANCELED) && problem != null) append('\n').append(getString(problem))
            if (attempts == OutboxState.UNCERTAIN) append('\n').append(getString(R.string.outbox_uncertain_explanation))
        }
    }

    private fun selectedRow(): MailDb.PendingLabel? = adapter.rows.getOrNull(list.selectedItemPosition)
    private fun open(row: MailDb.PendingLabel) {
        if (!ownsAccount() || failedRefresh || action?.isActive == true || row.accountId != accountId ||
            adapter.rows.none { it == row }) return
        preferredId = row.id
        detailId = row.id
        detail = null
        loading?.cancel()
        loading = null
        refresh()
    }

    private fun closeDetail() {
        detailId = null
        detail = null
        body.text = ""
        loading?.cancel()
        loading = null
        refresh()
    }

    private fun page(forward: Boolean) {
        if (legacyMode) { legacyPage(forward); return }
        if (!ownsAccount() || failedRefresh || detailId != null || action?.isActive == true) return
        if (forward && hasMore) {
            val last = adapter.rows.lastOrNull() ?: return
            boundaries.add(last.updatedMillis to last.id)
        } else if (!forward && boundaries.size > 1) boundaries.removeAt(boundaries.lastIndex) else return
        preferredId = null
        hasMore = false
        adapter.rows = emptyList()
        adapter.notifyDataSetChanged()
        updateControls()
        loading?.cancel()
        loading = null
        refresh()
    }

    private fun manualRefresh() {
        if (action?.isActive == true) return
        if (legacyMode) {
            if (legacySelected == null) { legacyBoundaries.clear(); legacyBoundaries.add(null) }
            loading?.cancel(); loading = null; refresh(); return
        }
        if (detailId == null && boundaries.size > 1) {
            preferredId = selectedRow()?.id
            boundaries.clear()
            boundaries.add(null)
        }
        loading?.cancel()
        loading = null
        refresh()
    }

    private fun back() {
        when {
            legacyMode && legacySelected != null -> { legacySelected = null; legacyBody = null; body.text = ""; refreshNow() }
            legacyMode -> { legacyMode = false; legacyRows = emptyList(); adapter.notifyDataSetChanged(); refreshNow() }
            detailId != null -> closeDetail()
            else -> finish()
        }
    }

    override fun onBackPressed() = back()

    private fun updateControls() {
        val enabled = ownsAccount() && !failedRefresh && action?.isActive != true
        findViewById<View>(R.id.outboxOlderSent).isEnabled = enabled
        menu.isEnabled = enabled && (if (legacyMode) legacySelected == null || legacyBody != null else detailId == null || detail != null)
        list.isEnabled = enabled
        previous.isEnabled = enabled && (if (legacyMode) legacyBoundaries.size else boundaries.size) > 1
        next.isEnabled = enabled && hasMore
    }

    // Pair physical OK events with the exact label, not a changing list position.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::list.isInitialized && detailId == null && legacySelected == null && list.hasFocus() && isOk(event.keyCode)) {
            val row: Any? = if (legacyMode) legacyRows.getOrNull(list.selectedItemPosition) else selectedRow()
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                    press = row?.takeIf { !event.isCanceled && list.isEnabled }
                        ?.let { Press(event.keyCode, event.deviceId, event.downTime, it) }
                } else press = null
                KeyEvent.ACTION_UP -> {
                    val armed = press
                    press = null
                    if (!event.isCanceled && armed != null && armed.code == event.keyCode &&
                        armed.device == event.deviceId && armed.down == event.downTime && row == armed.row) when (val target = armed.row) {
                            is MailDb.PendingLabel -> open(target)
                            is SentCopy.LocalCopy -> openLegacy(target)
                        }
                }
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) press = null
        return super.dispatchKeyEvent(event)
    }

    private inner class Rows : BaseAdapter() {
        var rows = emptyList<MailDb.PendingLabel>()
        var route: String? = null
        override fun getCount() = if (legacyMode) legacyRows.size else rows.size
        override fun getItem(position: Int): Any = if (legacyMode) legacyRows[position] else rows[position]
        override fun getItemId(position: Int) = if (legacyMode) position.toLong() else rows[position].id
        override fun hasStableIds() = !legacyMode
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = (convertView as? TextView) ?: TextView(this@OutboxActivity).apply {
                textSize = 13f
                val padding = (8 * resources.displayMetrics.density).toInt()
                setPadding(padding, padding, padding, padding)
                isFocusable = false
            }
            if (legacyMode) {
                val p = legacyRows[position]
                view.tag = p
                view.text = p.subject.ifBlank { getString(R.string.pending_no_subject) } + "\n" +
                    getString(if (p.failed) R.string.outbox_filing_failed else R.string.outbox_accepted)
                return view
            }
            val p = rows[position]
            view.tag = p
            view.text = buildString {
                append(p.subject.ifBlank { getString(R.string.pending_no_subject) }).append('\n')
                append(p.to.ifBlank { getString(R.string.draft_no_to) }).append('\n')
                append(state(p.attempts, p.lastError, problem(p.smtpRoute, p.tooLarge, route)))
            }
            return view
        }
    }

    private fun enterLegacy() {
        if (!ownsAccount() || failedRefresh || action?.isActive == true || detailId != null) return
        legacyMode = true; initialListFocus = true; legacyBoundaries.clear(); legacyBoundaries.add(null)
        adapter.notifyDataSetChanged(); refreshNow()
    }

    private fun refreshNow() {
        loading?.cancel()
        loading = null
        refresh()
    }

    private fun saveCopy(copy: SentCopy.LocalCopy) = Bundle().apply {
        putString("name", copy.name); putLong("mtime", copy.lastModified)
        putLong("bytes", copy.bytes); putString("subject", copy.subject); putBoolean("failed", copy.failed)
    }

    private fun restoreCopy(bundle: Bundle): SentCopy.LocalCopy? {
        val name = bundle.getString("name") ?: return null
        return SentCopy.LocalCopy(name, bundle.getLong("mtime"), bundle.getLong("bytes"),
            bundle.getString("subject").orEmpty(), bundle.getBoolean("failed"))
    }

    private fun readLegacy(copy: SentCopy.LocalCopy): LegacyText? =
        SentCopy.withLocalCopy(this, accountId, copy) { file ->
            SharedFileInputStream(file).use { stream ->
                val message = MimeMessage(Session.getInstance(java.util.Properties()), stream)
                val extracted = try { BodyExtractor.extractLocalPending(message) }
                catch (_: BodyExtractor.LimitExceeded) {
                    return@use LegacyText(getString(R.string.outbox_legacy_text_unavailable), null)
                }
                val plain = extracted.plain ?: extracted.html?.let {
                    HtmlCompat.fromHtml(it, HtmlCompat.FROM_HTML_MODE_LEGACY).toString()
                }.orEmpty()
                val content = buildString {
                    append(getString(R.string.outbox_view_to, message.getRecipients(Message.RecipientType.TO)?.joinToString().orEmpty())).append('\n')
                    val cc = message.getRecipients(Message.RecipientType.CC)?.joinToString().orEmpty()
                    if (cc.isNotBlank()) append(getString(R.string.outbox_view_cc, cc)).append('\n')
                    append(getString(R.string.outbox_view_subject, message.subject.orEmpty())).append("\n\n")
                    append(plain)
                    if (FlavorConfig.ATTACHMENTS && extracted.attachments.isNotEmpty()) {
                        append("\n\n").append(getString(R.string.outbox_view_attachments))
                        extracted.attachments.forEach { append('\n').append(it.name) }
                    }
                }
                LegacyText(content, plain, if (FlavorConfig.ATTACHMENTS) extracted.attachments else emptyList())
            }
        }

    private fun refreshLegacy() {
        val target = legacySelected
        val boundary = legacyBoundaries.last()
        loading = lifecycleScope.launch {
            try {
                val (account, revision, result) = withContext(Dispatchers.IO) {
                    val (owner, rev) = checkedAccount()
                    val value = if (owner == null) null else if (target == null)
                        SentCopy.localCopiesPage(this@OutboxActivity, accountId, PAGE + 1, boundary)
                    else readLegacy(target)
                    Triple(owner, rev, value)
                }
                if (!resumed() || !legacyMode || target != legacySelected || boundary != legacyBoundaries.last() ||
                    revision != AccountStore.revision()) return@launch
                if (account == null) { sessionAccount = null; finish(); return@launch }
                sessionAccount = account
                storeRevision = revision
                failedRefresh = false
                findViewById<View>(R.id.outboxOlderSent).visibility = View.GONE
                if (target == null) {
                    @Suppress("UNCHECKED_CAST")
                    val rows = result as? List<SentCopy.LocalCopy> ?: emptyList()
                    if (rows.isEmpty() && legacyBoundaries.size > 1) {
                        legacyBoundaries.removeAt(legacyBoundaries.lastIndex)
                        loading = null; refresh(); return@launch
                    }
                    val selected = legacyRows.getOrNull(list.selectedItemPosition)?.name
                    val page = rows.take(PAGE)
                    if (legacyRows != page) {
                        press = null; legacyRows = page; adapter.notifyDataSetChanged()
                        if (page.isNotEmpty()) list.setSelection(page.indexOfFirst { it.name == selected }.coerceAtLeast(0))
                    }
                    hasMore = rows.size > PAGE
                    val wasDetail = scroll.visibility == View.VISIBLE
                    scroll.visibility = View.GONE; list.visibility = View.VISIBLE
                    findViewById<View>(R.id.outboxPages).visibility = View.VISIBLE
                    status.text = if (page.isEmpty()) getString(R.string.sent_copy_none)
                        else getString(R.string.outbox_page_fmt, legacyBoundaries.size)
                    if (initialListFocus || wasDetail || currentFocus == null) {
                        if (page.isNotEmpty()) list.requestFocus() else menu.requestFocus()
                    }
                    initialListFocus = false
                } else {
                    if (result !is LegacyText) {
                        // The reader lock may be held by active Sent filing.
                        // Don't display old text from a disappeared copy, and
                        // never misreport busy as a failed send.
                        toast(R.string.outbox_detail_changed)
                        legacySelected = null; legacyBody = null
                        loading = null; refresh(); return@launch
                    }
                    val first = legacyBody == null
                    legacyBody = result
                    list.visibility = View.GONE
                    findViewById<View>(R.id.outboxPages).visibility = View.GONE
                    scroll.visibility = View.VISIBLE
                    status.setText(if (target.failed) R.string.outbox_filing_failed else R.string.outbox_accepted)
                    if (body.text.toString() != result.display) body.text = result.display
                    if (first) { scroll.scrollTo(0,0); scroll.requestFocus() }
                }
                updateControls()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                failedRefresh = true; status.setText(R.string.outbox_update_failed); updateControls()
            }
        }
    }

    private fun legacyPage(forward: Boolean) {
        if (!ownsAccount() || failedRefresh || legacySelected != null || action?.isActive == true) return
        if (forward && hasMore) {
            val last = legacyRows.lastOrNull() ?: return
            legacyBoundaries.add(last.lastModified to last.name)
        } else if (!forward && legacyBoundaries.size > 1) legacyBoundaries.removeAt(legacyBoundaries.lastIndex) else return
        legacyRows = emptyList(); hasMore = false; adapter.notifyDataSetChanged(); updateControls(); refreshNow()
    }

    private fun openLegacy(row: SentCopy.LocalCopy) {
        if (!ownsAccount() || failedRefresh || row !in legacyRows) return
        legacySelected = row; legacyBody = null; refreshNow()
    }

    private fun showLegacyActions() {
        val selected = legacySelected
        if (selected == null) {
            items(listOf(getString(R.string.list_refresh)), listOf(::manualRefresh))
            return
        }
        val shown = legacyBody ?: return
        val entries = mutableListOf<Pair<Int, () -> Unit>>()
        val text = shown.body
        if (text != null) {
            entries += R.string.outbox_copy_body to {
                runAction({ checkedAccount().first != null && readLegacy(selected) == shown }) { ok ->
                    if (ok && legacySelected == selected) {
                        val copied = runCatching { getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("D-Mail", text)) }.isSuccess
                        toast(if (copied) R.string.outbox_body_copied else R.string.outbox_copy_failed)
                    } else changed()
                }
            }
            entries += R.string.outbox_export_text to {
                if (legacySave == null && legacySelected == selected) {
                    legacySave = selected
                    runCatching { legacyPicker.launch("D-Mail-recovered-message.txt") }.onFailure {
                        legacySave = null; toast(R.string.pending_export_failed)
                    }
                }
            }
        }
        if (FlavorConfig.ATTACHMENTS && shown.attachments.isNotEmpty()) entries +=
            R.string.read_attachments_title to {
                items(shown.attachments.map { AttachmentOps.sanitize(it.name) }, shown.attachments.map { meta ->
                    { confirm(R.string.outbox_attachment_save_confirm, R.string.att_save) { saveLegacyAttachment(selected, meta) } }
                })
            }
        entries += R.string.outbox_retry_filing to {
            runAction({ checkedAccount().first != null && SentCopy.retryLocalCopy(this, accountId, selected) }) { ok ->
                if (ok) toast(R.string.sent_copy_retry_queued) else changed()
            }
        }
        items(entries.map { getString(it.first) }, entries.map { it.second })
    }

    private fun saveLegacyAttachment(selected: SentCopy.LocalCopy, meta: BodyExtractor.AttachmentMeta) {
        if (!FlavorConfig.ATTACHMENTS || legacySelected != selected) { changed(); return }
        runAction({
            val owner = checkedAccount().first?.account ?: return@runAction null
            val jobContext = currentCoroutineContext()
            fun checkActive() = jobContext.ensureActive()
            val temp = File.createTempFile("outbox-file-", ".part", cacheDir)
            try {
                val ok = SentCopy.withLocalCopy(this, accountId, selected) { file ->
                    SharedFileInputStream(file).use { stream ->
                        val message = MimeMessage(Session.getInstance(java.util.Properties()), stream)
                        val part = BodyExtractor.matchesAttachment(message, meta) ?: return@use false
                        part.inputStream.use { input ->
                            temp.outputStream().use { output ->
                                com.shomer.email.attach.FileTransfer.copy(input, output,
                                    checkActive = ::checkActive,
                                    checkSpace = com.shomer.email.attach.FileTransfer.diskGuard(temp))
                            }
                        }
                        true
                    }
                } == true
                if (!ok) null else AttachmentOps.saveToDownloads(this, temp, meta.name, meta.mime,
                    commitWhileOwned = { publish ->
                        AccountRemoval.withCurrentAccount(this, owner) {
                            SentCopy.withLocalCopy(this, accountId, selected) { publish() } == true
                        } == true
                    }, checkActive = ::checkActive)
            } finally { temp.delete() }
        }) { path -> if (path != null) Toast.makeText(this, getString(R.string.att_saved_fmt, path), Toast.LENGTH_LONG).show()
            else toast(R.string.att_save_failed) }
    }

    private fun savePendingAttachment(expected: MailDb.Pending, index: Int) {
        if (!FlavorConfig.ATTACHMENTS || detail != expected) { changed(); return }
        val meta = expected.files.getOrNull(index) ?: return
        runAction({
            val owner = checkedAccount().first?.account ?: return@runAction null
            val jobContext = currentCoroutineContext()
            fun checkActive() = jobContext.ensureActive()
            val temp = File.createTempFile("outbox-file-", ".part", cacheDir)
            try {
                val ok = ComposerJournal.withPendingFiles {
                    if (!checkedRow(expected)) false else {
                        val file = File(meta.path).canonicalFile
                        if (file.parentFile != PendingMail.dir(this).canonicalFile || !file.isFile) false else {
                            file.inputStream().use { input ->
                                temp.outputStream().use { output ->
                                com.shomer.email.attach.FileTransfer.copy(input, output,
                                    checkActive = ::checkActive,
                                    checkSpace = com.shomer.email.attach.FileTransfer.diskGuard(temp))
                            }
                            }
                            true
                        }
                    }
                }
                if (!ok) null else AttachmentOps.saveToDownloads(this, temp, meta.name, meta.mime,
                    commitWhileOwned = { publish ->
                        AccountRemoval.withCurrentAccount(this, owner) {
                            if (checkedRow(expected)) publish() else false
                        } == true
                    }, checkActive = ::checkActive)
            } finally { temp.delete() }
        }) { path -> if (path != null) Toast.makeText(this, getString(R.string.att_saved_fmt, path), Toast.LENGTH_LONG).show()
            else toast(R.string.att_save_failed) }
    }

    private fun showActions() {
        if (!ownsAccount() || failedRefresh || action?.isActive == true || liveDialog?.isShowing == true) return
        if (legacyMode) { showLegacyActions(); return }
        val p = detail
        if (detailId != null && p == null) return
        val entries = mutableListOf<Pair<Int, () -> Unit>>()
        if (p == null) {
            entries += R.string.list_refresh to ::manualRefresh
            entries += R.string.outbox_older_sent_copies to ::enterLegacy
            val sendable = adapter.rows.filter {
                it.attempts in 0..OutboxState.LIMIT && problem(it.smtpRoute, it.tooLarge) == null
            }
            val labels = entries.map { getString(it.first) }.toMutableList()
            val callbacks = entries.map { it.second }.toMutableList()
            if (sendable.isNotEmpty()) {
                labels += getString(if (boundaries.size == 1 && !hasMore) R.string.outbox_send_all_fmt
                    else R.string.outbox_send_page_fmt, sendable.size)
                callbacks += { retryPage(sendable) }
            }
            items(labels, callbacks)
            return
        }
        if (!p.tooLarge) entries += R.string.outbox_copy_body to { copy(p) }
        entries += R.string.outbox_export_text to {
            if (ownsAccount() && detail == p) export.offer(PendingMail.OUTBOX, accountId, p.id, p.updatedMillis,
                allowNormal = !p.tooLarge) else changed()
        }
        if (FlavorConfig.ATTACHMENTS && p.files.isNotEmpty()) entries += R.string.read_attachments_title to {
            items(p.files.map { AttachmentOps.sanitize(it.name) }, p.files.indices.map { index ->
                { confirm(R.string.outbox_attachment_save_confirm, R.string.att_save) { savePendingAttachment(p, index) } }
            })
        }
        val canSend = problem(p.smtpRoute, p.tooLarge) == null
        when {
            p.attempts == OutboxState.UNCERTAIN -> {
                if (canSend) {
                    entries += R.string.outbox_check_sent to { exactAction(p) { PendingMail.checkUncertain(this, p) } }
                    entries += R.string.outbox_retry_anyway to {
                        confirm(R.string.outbox_retry_anyway_confirm, R.string.outbox_retry_anyway) {
                            exactAction(p) { PendingMail.retryUncertain(this, p) }
                        }
                    }
                }
                if (!p.tooLarge) entries += R.string.outbox_remove_record to { remove(p) }
            }
            p.attempts == OutboxState.ACCEPTED -> {
                entries += R.string.outbox_retry_filing to {
                    exactAction(p) { PendingMail.retryAcceptedFiling(this, p) }
                }
            }
            p.attempts == OutboxState.VERIFY_PENDING || p.attempts == OutboxState.ACCEPTED_RETRY ||
                p.attempts == OutboxState.VERIFIED_SENT -> Unit
            else -> {
                if (OutboxState.cancelable(p.attempts)) entries +=
                    (if (p.attempts == OutboxState.MANUAL_RETRY || p.attempts == OutboxState.MANUAL_CLAIM)
                        R.string.outbox_cancel_manual_retry else R.string.outbox_cancel) to {
                        exactAction(p, if (p.attempts == OutboxState.MANUAL_RETRY || p.attempts == OutboxState.MANUAL_CLAIM)
                            R.string.outbox_manual_retry_canceled else R.string.outbox_canceled_notice) {
                            PendingMail.cancel(this, p)
                        }
                    }
                if (OutboxState.unsent(p.attempts) && !p.tooLarge) {
                    if (canSend) entries += (if (p.attempts == 0) R.string.outbox_send_now else R.string.outbox_retry_unsent) to {
                        exactAction(p, R.string.outbox_queued) { PendingMail.retryUnsent(this, p) }
                    }
                    entries += R.string.outbox_edit to { edit(p) }
                    entries += R.string.outbox_delete to { remove(p) }
                }
            }
        }
        items(entries.map { getString(it.first) }, entries.map { it.second })
    }

    private fun items(labels: List<String>, callbacks: List<() -> Unit>) {
        val dialog = AlertDialog.Builder(this).setTitle(R.string.list_soft_menu)
            .setItems(labels.toTypedArray()) { _, position ->
                if (ownsAccount() && !failedRefresh) callbacks.getOrNull(position)?.invoke()
                else changed()
            }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
        liveDialog = dialog
    }

    private fun confirm(message: Int, positive: Int = android.R.string.ok, run: () -> Unit) {
        val dialog = AlertDialog.Builder(this).setMessage(message).setPositiveButton(positive) { _, _ ->
            if (ownsAccount()) run() else changed()
        }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
        liveDialog = dialog
        dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).apply {
            isFocusableInTouchMode = true
            requestFocus()
        }
    }

    private fun checkedRow(expected: MailDb.Pending): Boolean {
        val (entry, revision) = checkedAccount()
        return entry != null && revision == AccountStore.revision() && expected.accountId == accountId &&
            db.pending(PendingMail.OUTBOX, expected.id) == expected
    }

    private fun <T> runAction(work: suspend () -> T, complete: (T) -> Unit) {
        if (!ownsAccount() || action?.isActive == true || !resumed()) { changed(); return }
        loading?.cancel()
        loading = null
        action = lifecycleScope.launch {
            try {
                val value = withContext(Dispatchers.IO) { work() }
                if (resumed() && ownsAccount()) complete(value)
            } catch (e: CancellationException) {
                throw e
            } catch (_: com.shomer.email.attach.FileTransfer.NoSpace) {
                if (resumed()) toast(R.string.att_storage_full)
            } catch (_: Exception) {
                if (resumed()) toast(R.string.outbox_action_failed)
            } finally {
                action = null
                if (resumed()) refresh()
            }
        }
        updateControls()
    }

    private fun exactAction(expected: MailDb.Pending, success: Int? = null, work: () -> Boolean) {
        if (detail != expected) { changed(); return }
        runAction({ checkedRow(expected) && work() }) { ok ->
            if (!ok) changed() else success?.let(::toast)
        }
    }

    private fun copy(expected: MailDb.Pending) {
        if (detail != expected || expected.tooLarge) { changed(); return }
        runAction({ checkedRow(expected) }) { ok ->
            if (!ok || detail != expected) changed() else {
                val copied = runCatching {
                    getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("D-Mail", expected.body))
                }.isSuccess
                toast(if (copied) R.string.outbox_body_copied else R.string.outbox_copy_failed)
            }
        }
    }

    private fun retryPage(labels: List<MailDb.PendingLabel>) {
        runAction({
            val (entry, revision) = checkedAccount()
            if (entry == null || revision != AccountStore.revision()) false else {
                val current = SmtpRoute.from(entry.account)
                var any = false
                labels.forEach { label ->
                    val p = db.pending(PendingMail.OUTBOX, label.id)
                    if (p != null && p.accountId == accountId && p.updatedMillis == label.updatedMillis &&
                        p.attempts == label.attempts && p.smtpRoute == label.smtpRoute &&
                        p.attempts in 0..OutboxState.LIMIT && problem(p.smtpRoute, p.tooLarge, current) == null &&
                        PendingMail.retryUnsent(this, p)) any = true
                }
                any
            }
        }) { ok -> if (ok) toast(R.string.outbox_queued) else changed() }
    }

    private fun edit(expected: MailDb.Pending) {
        if (detail != expected || !OutboxState.unsent(expected.attempts)) { changed(); return }
        runAction({
            val (entry, revision) = checkedAccount()
            if (entry == null) null else AccountRemoval.withRosterRevision(revision) {
                if (!checkedRow(expected)) null else db.editOutbox(expected.id, expected)?.also {
                    PendingMail.mimeFile(this, expected.id).delete()
                }
            }
        }) { id ->
            if (id == null) changed() else {
                closeDetail()
                startActivity(Intent(this, ComposeActivity::class.java)
                    .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, accountId)
                    .putExtra(ComposeActivity.EXTRA_DRAFT_ID, id)
                    .putExtra(ComposeActivity.EXTRA_NO_SIGNATURE, true))
            }
        }
    }

    private fun remove(expected: MailDb.Pending) {
        val uncertain = expected.attempts == OutboxState.UNCERTAIN
        confirm(if (uncertain) R.string.outbox_remove_uncertain_confirm else R.string.outbox_delete_confirm) {
            exactAction(expected) {
                val (entry, revision) = checkedAccount()
                entry != null && AccountRemoval.withRosterRevision(revision) {
                    if (checkedRow(expected) && !expected.tooLarge &&
                        (uncertain || OutboxState.unsent(expected.attempts)) &&
                        db.removeOutbox(expected.id, expected.attempts, expected.updatedMillis, accountId)) {
                        PendingMail.mimeFile(this, expected.id).delete()
                        runCatching { PendingMail.deleteFiles(this, expected) }
                        true
                    } else false
                } == true
            }
        }
    }

    private fun changed() { toast(R.string.outbox_changed); refresh() }
    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
