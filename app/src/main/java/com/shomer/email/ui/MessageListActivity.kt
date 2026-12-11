package com.shomer.email.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.shomer.email.R
import com.shomer.email.Settings
import com.shomer.email.db.MailDb
import com.shomer.email.dpad.stepRow
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.OutboxState
import com.shomer.email.mail.PendingMail
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.security.AccountStore
import com.shomer.email.util.T9
import com.shomer.email.util.Threads
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Message list for one account + one folder. Renders the offline cache
 *  instantly, then syncs from the server when reachable. */
class MessageListActivity : SoftKeyActivity() {

    companion object {
        const val EXTRA_ACCOUNT_ID = "accountId"
        const val EXTRA_FOLDER = "folder"
    }

    private lateinit var account: MailAccount
    private var folder: String = "INBOX"
    private lateinit var db: MailDb
    private lateinit var adapter: MessageAdapter
    private lateinit var list: RecyclerView
    private lateinit var status: TextView
    private lateinit var titleView: TextView
    private lateinit var loadOlder: Button

    /** Lowest sequence number fetched this session; null until a successful refresh. */
    private var windowStart: Int? = null
    private var loading = false
    private var pendingLoadOlder = false

    /** Rows before any T9 filter (the folder's cache). */
    private var baseRows: List<MailDb.CachedMessage> = emptyList()
    /** Digits typed on the keypad: filters the list by T9 (sender, address, subject). */
    private val t9 = StringBuilder()
    /** Search-all-mail mode: the query, and the UIDs the server found for it. */
    private var searchQuery: String? = null
    private var searchServerUids: Set<Long> = emptySet()
    /** Conversation view: the open conversation's UIDs (null = the list of conversations). */
    private var openThread: Set<Long>? = null
    /** UID of each shown conversation row -> all its messages. */
    private var threadOf: Map<Long, List<MailDb.CachedMessage>> = emptyMap()
    /** Multi-select: chosen UIDs (null = not selecting). */
    private var selected: MutableSet<Long>? = null

    private val autoRefreshHandler = Handler(Looper.getMainLooper())
    private val autoRefreshRunnable = object : Runnable {
        override fun run() {
            refresh(silent = true)
            scheduleAutoRefresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loaded = AccountStore.get(this, intent.getStringExtra(EXTRA_ACCOUNT_ID))
            ?: AccountStore.list(this).firstOrNull()
        if (loaded == null) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        account = loaded
        folder = intent.getStringExtra(EXTRA_FOLDER) ?: "INBOX"
        db = MailDb.get(this)

        setContentView(R.layout.activity_message_list)
        com.shomer.email.input.SoftKeys.maybeOfferSetup(this)
        titleView = findViewById(R.id.listTitle)
        status = findViewById(R.id.listStatus)
        loadOlder = findViewById(R.id.loadOlderButton)
        list = findViewById(R.id.messageList)
        list.layoutManager = LinearLayoutManager(this)
        adapter = MessageAdapter(
            lifecycleScope,
            onOpen = { position -> openMessage(position) },
            onLongPress = { position -> showActions(position) }
        )
        list.adapter = adapter
        updateTitle()

        findViewById<Button>(R.id.composeButton).setOnClickListener { compose() }
        findViewById<Button>(R.id.refreshButton).setOnClickListener {
            val q = searchQuery
            if (q != null) runSearch(q) else refresh(silent = false)
        }
        findViewById<Button>(R.id.foldersButton).setOnClickListener { pickFolder() }
        findViewById<Button>(R.id.moreButton).setOnClickListener { moreMenu() }
        loadOlder.setOnClickListener { loadOlderPage() }

        // Soft keys (when enabled): most-used actions for this screen.
        normalSoftKeys()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_CONTACTS), 1)
        }

        renderCache(focusFirst = true)
        // "On open" mode (-1) only auto-refreshes when the cache is stale.
        val auto = Settings.autoRefreshMinutes(this)
        val stale = System.currentTimeMillis() -
                Settings.lastRefresh(this, account.id, folder) > 15 * 60_000L
        if (auto != -1 || stale) refresh(silent = adapter.itemCount > 0)
    }

    override fun onResume() {
        super.onResume()
        renderCache(focusFirst = false)
        scheduleAutoRefresh()
        // Anything left in the Outbox goes as soon as there is a network.
        if (db.pendingCount(PendingMail.OUTBOX) > 0) runCatching { PendingMail.kickOutbox(this) }
        if (com.shomer.email.mail.SentCopy.hasWaiting(this)) com.shomer.email.mail.SentCopy.kick(this)
    }

    override fun onPause() {
        super.onPause()
        autoRefreshHandler.removeCallbacks(autoRefreshRunnable)
    }

    private fun scheduleAutoRefresh() {
        autoRefreshHandler.removeCallbacks(autoRefreshRunnable)
        val minutes = Settings.autoRefreshMinutes(this)
        if (minutes > 0) {
            autoRefreshHandler.postDelayed(autoRefreshRunnable, minutes * 60_000L)
        }
    }

    private fun updateTitle() {
        val who = account.displayName.ifBlank { account.email.substringBefore("@") }
        val q = searchQuery
        val th = openThread
        val sel = selected
        titleView.text = if (sel != null) getString(R.string.select_title_fmt, sel.size)
        else if (th != null) getString(R.string.thread_title_fmt, th.size, folder)
        else if (q != null) getString(R.string.search_title_fmt, q, folder)
        else getString(R.string.list_title_fmt, who, folder)
    }

    // ---- Search all mail (server IMAP SEARCH + offline cache) ----

    /** Server hits plus offline-cache hits, newest first, no duplicates. */
    private fun searchRows(q: String): List<MailDb.CachedMessage> {
        val local = db.search(account.id, folder, q)
        val seen = local.map { it.uid }.toHashSet()
        val server = db.messagesByUid(account.id, folder, searchServerUids.filter { it !in seen })
        return (local + server).sortedByDescending { it.dateMillis }
    }

    private fun searchDialog() {
        val field = EditText(this).apply {
            setSingleLine()
            hint = getString(R.string.search_hint)
            setText(searchQuery ?: "")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.search_title)
            .setView(field)
            .setPositiveButton(R.string.search_go) { _, _ ->
                val q = field.text.toString().trim()
                if (q.isNotEmpty()) runSearch(q)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        field.requestFocus()
    }

    private fun runSearch(q: String) {
        searchQuery = q
        searchServerUids = emptySet()
        t9.setLength(0)
        updateTitle()
        renderCache(focusFirst = true)   // offline cache hits show at once
        showStatus(getString(R.string.search_server))
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val found = ImapService(account, folder).search(q)
                    for (e in found) db.upsertEnvelope(account.id, folder, e)
                    found.map { it.uid }.toSet()
                }
            }
            if (searchQuery != q) return@launch   // left search meanwhile
            result.onSuccess { uids ->
                searchServerUids = uids
                renderCache(focusFirst = false)
                showStatus(getString(R.string.search_done_fmt, adapter.itemCount))
            }.onFailure {
                showStatus(getString(R.string.search_offline_fmt, adapter.itemCount))
            }
        }
    }

    private var navigationRevision = 0L
    private var readerReturn: MessageAdapter.MessageKey? = null
    private var conversationReturn: MessageAdapter.MessageKey? = null

    private fun closeThread() {
        openThread = null
        t9.setLength(0)
        status.visibility = View.GONE
        updateTitle()
        renderCache(focusFirst = false)
        val returning = conversationReturn
        conversationReturn = null
        requestRowFocus(returning)
    }

    private fun exitSearch() {
        searchQuery = null
        searchServerUids = emptySet()
        updateTitle()
        status.visibility = View.GONE
        renderCache(focusFirst = true)
    }

    private fun renderCache(focusFirst: Boolean) {
        val q = searchQuery
        baseRows = if (q == null) db.messages(account.id, folder, Settings.sortUnreadFirst(this))
        else searchRows(q)
        show()
        updateLoadOlderVisibility()
        if (focusFirst) focusFirstRow()
    }

    private fun focusFirstRow() = requestRowFocus(null)

    private fun requestRowFocus(key: MessageAdapter.MessageKey?, visitedWindow: Boolean = false) {
        val position = if (key == null) 0 else adapter.positionFor(key)
        if (position < 0 || position >= adapter.itemCount) return
        val expected = ++navigationRevision
        val initialFocus = currentFocus
        val initialRow = focusedRowIdentity(initialFocus)
        val wanted = adapter.getItemId(position)
        fun restore() {
            val focused = currentFocus
            if (navigationRevision != expected || !list.isAttachedToWindow ||
                (focused != null && focused !== initialFocus && focused !== list) ||
                (initialRow != null && focused === initialFocus && focusedRowIdentity(focused) != initialRow)
            ) return
            if (!hasWindowFocus() && !visitedWindow) return
            val holder = list.findViewHolderForItemId(wanted)
            holder?.takeIf { it.bindingAdapterPosition != RecyclerView.NO_POSITION }?.itemView?.requestFocus()
        }
        list.doOnNextLayout { restore() }
        list.scrollToPosition(position)
    }

    override fun focusedRowIdentity(view: View?): Long? = if (::list.isInitialized && view != null)
        list.findContainingViewHolder(view)?.itemId?.takeUnless { it == RecyclerView.NO_ID } else null

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            navigationRevision++
        } else if (::list.isInitialized) {
            val returning = readerReturn ?: return
            readerReturn = null
            requestRowFocus(returning, visitedWindow = true)
        }
    }

    /** Push the current rows (T9-filtered when digits are typed) to the list. */
    private fun show() {
        val digits = t9.toString()
        val filtered = if (digits.isEmpty()) baseRows else baseRows.filter {
            T9.matchesAny(digits, it.fromName, it.fromEmail, it.subject)
        }
        val inThread = openThread
        val rows = when {
            inThread != null -> filtered.filter { it.uid in inThread }
            !Settings.threaded(this) || searchQuery != null -> filtered
            else -> {
                val groups = Threads.group(filtered)
                threadOf = groups.associateBy { it.first().uid }
                groups.map { g ->
                    if (g.size == 1) g[0]
                    else g[0].copy(
                        subject = getString(R.string.thread_row_fmt, g.size, g[0].subject),
                        seen = g.all { it.seen },
                        flagged = g.any { it.flagged }
                    )
                }
            }
        }
        if (inThread != null || !Settings.threaded(this) || searchQuery != null) threadOf = emptyMap()
        val conversationKeys = threadOf.mapValues { (_, members) ->
            MessageAdapter.MessageKey.of(members.minBy { it.uid })
        }
        val sel = selected
        adapter.submit(
            if (sel == null) rows
            else rows.map { r ->
                val on = membersOf(r).all { it in sel }
                r.copy(subject = getString(if (on) R.string.select_on_fmt else R.string.select_off_fmt, r.subject))
            },
            conversationKeys = conversationKeys
        )
        if (digits.isNotEmpty()) {
            showStatus(
                if (rows.isEmpty()) getString(R.string.t9_none_fmt, digits)
                else getString(R.string.t9_status_fmt, digits, rows.size)
            )
        }
    }

    override val okClicksOnRelease = true

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) navigationRevision++
        val revision = navigationRevision
        // a Menu key opens More, on key up so the menu's window doesn't get the release
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled && ::list.isInitialized) moreMenu()
            return true
        }
        // up/down: exactly one message per press
        if (::list.isInitialized && list.stepRow(event) { revision == navigationRevision }) return true
        return super.dispatchKeyEvent(event)
    }

    // ---- T9: digit keys filter the list ----

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 && event.repeatCount == 0) {
            t9.append('0' + (keyCode - KeyEvent.KEYCODE_0))
            show()
            focusFirstRow()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DEL && t9.isNotEmpty()) {
            eraseT9Digit()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun eraseT9Digit() {
        t9.setLength(t9.length - 1)
        show()
        if (t9.isEmpty()) hideStatus()
        focusFirstRow()
    }

    /** Back first erases T9 digits, one per press, then leaves as usual. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (t9.isNotEmpty()) { eraseT9Digit(); return }
        if (selected != null) { endSelect(); return }
        if (openThread != null) { closeThread(); return }
        if (searchQuery != null) { exitSearch(); return }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /** Visible whenever older mail may exist — including before the first
     *  successful refresh (cache-only view), so it shows right away. */
    private fun updateLoadOlderVisibility() {
        val ws = windowStart
        loadOlder.visibility =
            if (adapter.itemCount > 0 && (ws == null || ws > 1)) View.VISIBLE else View.GONE
    }

    private fun refresh(silent: Boolean) {
        if (loading) return
        loading = true
        if (!silent) showStatus(getString(R.string.list_loading))
        lifecycleScope.launch {
            val pageSize = Settings.pageSize(this@MessageListActivity)
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val svc = ImapService(account, folder)
                    val page = svc.fetchPage(null, pageSize)
                    for (e in page.envelopes) db.upsertEnvelope(account.id, folder, e)
                    page
                }
            }
            loading = false
            result.onSuccess { page ->
                windowStart = page.windowStart
                Settings.setLastRefresh(this@MessageListActivity, account.id, folder)
                // Show the fresh envelopes NOW; body prefetch happens in the
                // background (it used to block this render for its whole run).
                renderCache(focusFirst = false)
                lifecycleScope.launch(Dispatchers.IO) {
                    runCatching { prefetchBodies(ImapService(account, folder), page.envelopes) }
                }
                if (adapter.itemCount == 0) showStatus(getString(R.string.list_empty))
                else hideStatus()
                if (pendingLoadOlder) {
                    pendingLoadOlder = false
                    loadOlderPage()
                }
            }.onFailure {
                pendingLoadOlder = false
                if (adapter.itemCount > 0) showStatus(getString(R.string.list_offline_cached))
                else showStatus(getString(R.string.list_error, it.message ?: it.javaClass.simpleName))
            }
        }
    }

    private fun loadOlderPage() {
        val before = windowStart ?: run {
            // Cache-only view (e.g. fresh app start): sync first to learn the
            // server window, then this is re-invoked automatically.
            pendingLoadOlder = true
            refresh(silent = true)
            return
        }
        if (loading || before <= 1) return
        loading = true
        showStatus(getString(R.string.list_loading))
        lifecycleScope.launch {
            val pageSize = Settings.pageSize(this@MessageListActivity)
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val page = ImapService(account, folder).fetchPage(before, pageSize)
                    for (e in page.envelopes) db.upsertEnvelope(account.id, folder, e)
                    page
                }
            }
            loading = false
            result.onSuccess { page ->
                windowStart = page.windowStart
                renderCache(focusFirst = false)
                hideStatus()
            }.onFailure {
                showStatus(getString(R.string.list_error, it.message ?: it.javaClass.simpleName))
            }
        }
    }

    /** Cache newest bodies so they read offline. Uses PEEK — does not mark seen. */
    private fun prefetchBodies(svc: ImapService, envelopes: List<ImapService.Envelope>) {
        val limit = Settings.prefetchBodies(this)
        if (limit <= 0) return
        var done = 0
        for (e in envelopes) {
            if (done >= limit) break
            val cached = db.message(account.id, folder, e.uid)
            if (cached?.bodyFetched == true) continue
            runCatching {
                svc.fetchMessage(e.uid, markSeen = false)?.let { full ->
                    db.saveBody(
                        account.id, folder, e.uid,
                        full.body.plain, full.body.html, full.body.blockedParts,
                        com.shomer.email.attach.AttachmentOps
                            .metasToJson(full.body.attachments)
                    )
                }
            }
            done++
        }
    }

    private fun openMessage(position: Int) {
        val msg = adapter.getItem(position) ?: return
        val rowKey = adapter.keyAt(position)
        val sel = selected
        if (sel != null) {
            val members = membersOf(msg)
            if (members.all { it in sel }) sel.removeAll(members) else sel.addAll(members)
            updateTitle()
            show()
            requestRowFocus(rowKey)
            return
        }
        val group = threadOf[msg.uid]
        if (openThread == null && group != null && group.size > 1) {
            conversationReturn = rowKey
            openThread = group.map { it.uid }.toSet()
            t9.setLength(0)
            status.visibility = View.GONE
            updateTitle()
            show()
            focusFirstRow()
            return
        }
        readerReturn = rowKey
        startActivity(
            Intent(this, ReadActivity::class.java)
                .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, account.id)
                .putExtra(ReadActivity.EXTRA_FOLDER, folder)
                .putExtra(ReadActivity.EXTRA_UIDS, adapter.uidList())
                .putExtra(ReadActivity.EXTRA_INDEX, position)
        )
    }

    private fun compose() {
        startActivity(
            Intent(this, ComposeActivity::class.java)
                .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, account.id)
        )
    }

    // ---- Drafts and Outbox ----

    private fun pendingLabel(p: MailDb.Pending): String {
        val subj = p.subject.ifBlank { getString(R.string.pending_no_subject) }
        val to = p.to.ifBlank { getString(R.string.draft_no_to) }
        return "$subj\n$to"
    }

    private fun recoverableDrafts(saved: List<MailDb.Pending>): List<ComposerJournal.Edit> {
        val ids = saved.map { it.id }.toSet()
        return ComposerJournal(this).list(account.id).filter { (it.draft.id == 0L || it.draft.id in ids) && !db.hasQueuedComposer(it.key) }
    }

    private fun draftsList() {
        val drafts = db.pendingList(PendingMail.DRAFTS, account.id)
        val recent = recoverableDrafts(drafts)
        if (drafts.isEmpty() && recent.isEmpty()) {
            Toast.makeText(this, R.string.drafts_none, Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.drafts_title)
            .setItems((recent.map { getString(R.string.draft_recovered_fmt, pendingLabel(it.draft)) } +
                drafts.map(::pendingLabel)).toTypedArray()) { _, which ->
                val recovery = recent.getOrNull(which)
                if (recovery != null) {
                    AlertDialog.Builder(this)
                        .setTitle(pendingLabel(recovery.draft))
                        .setItems(arrayOf(getString(R.string.draft_edit), getString(R.string.draft_discard))) { _, action ->
                            if (action == 0) startActivity(Intent(this, ComposeActivity::class.java)
                                .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, account.id)
                                .putExtra(ComposeActivity.EXTRA_RECOVERY_ID, recovery.key))
                            else AlertDialog.Builder(this).setMessage(R.string.draft_delete_confirm)
                                .setPositiveButton(android.R.string.ok) { _, _ -> ComposerJournal(this).remove(recovery.key) }
                                .setNegativeButton(android.R.string.cancel, null).show()
                        }
                        .setNegativeButton(android.R.string.cancel, null).show()
                    return@setItems
                }
                val d = drafts[which - recent.size]
                AlertDialog.Builder(this)
                    .setTitle(pendingLabel(d))
                    .setItems(arrayOf(getString(R.string.draft_edit), getString(R.string.draft_delete))) { _, w ->
                        if (w == 0) openDraft(d.id)
                        else AlertDialog.Builder(this)
                            .setMessage(R.string.draft_delete_confirm)
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                PendingMail.discardDraft(this, d)
                                recent.filter { it.draft.id == d.id }.forEach { ComposerJournal(this).remove(it.key) }
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openDraft(id: Long) {
        val d = db.pending(PendingMail.DRAFTS, id) ?: return
        startActivity(
            Intent(this, ComposeActivity::class.java)
                .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, d.accountId)
                .putExtra(ComposeActivity.EXTRA_DRAFT_ID, id)
                .putExtra(ComposeActivity.EXTRA_NO_SIGNATURE, true)
        )
    }

    private fun outboxState(p: MailDb.Pending): String = when {
        p.attempts == OutboxState.UNCERTAIN -> getString(R.string.outbox_uncertain)
        p.attempts == OutboxState.ACCEPTED -> getString(R.string.outbox_accepted)
        p.attempts < 0 -> getString(R.string.outbox_sending)
        p.attempts >= OutboxState.LIMIT -> getString(R.string.outbox_stuck_fmt, p.lastError)
        p.attempts > 0 -> getString(R.string.outbox_retry_status_fmt, p.lastError)
        else -> getString(R.string.outbox_waiting)
    }

    private fun outboxList() {
        val out = db.pendingList(PendingMail.OUTBOX, null)
        if (out.isEmpty()) {
            Toast.makeText(this, R.string.outbox_none, Toast.LENGTH_LONG).show()
            return
        }
        val sendable = out.filter { OutboxState.unsent(it.attempts) }
        val labels = out.map {
            val sender = AccountStore.get(this, it.accountId)?.email ?: getString(R.string.outbox_error_account)
            pendingLabel(it) + "\n" + getString(R.string.outbox_from_fmt, sender) + "\n" + outboxState(it)
        }.toMutableList()
        if (sendable.isNotEmpty()) labels.add(getString(R.string.outbox_send_all))
        AlertDialog.Builder(this)
            .setTitle(R.string.outbox_title)
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == out.size) sendOutboxNow(sendable)
                else openOutboxItem(out[which].id)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openOutboxItem(id: Long) {
        val p = db.pending(PendingMail.OUTBOX, id)
        if (p == null) { outboxChanged(); return }
        val dialog = AlertDialog.Builder(this).setTitle(pendingLabel(p))
        when {
            p.attempts == OutboxState.UNCERTAIN -> dialog
                .setMessage(R.string.outbox_uncertain_explanation)
                .setPositiveButton(R.string.outbox_remove_record) { _, _ -> confirmOutboxRemove(id, true) }
            !OutboxState.unsent(p.attempts) -> dialog.setMessage(outboxState(p))
            else -> dialog.setItems(
                arrayOf(getString(R.string.outbox_send_now), getString(R.string.outbox_edit), getString(R.string.outbox_delete))
            ) { _, w ->
                when (w) {
                    0 -> sendOutboxNow(listOf(p))
                    1 -> {
                        val draftId = runCatching { db.editOutbox(id) }.getOrNull()
                        if (draftId == null) outboxChanged()
                        else {
                            PendingMail.mimeFile(this, id).delete()
                            openDraft(draftId)
                        }
                    }
                    2 -> confirmOutboxRemove(id, false)
                }
            }
        }
        dialog.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun confirmOutboxRemove(id: Long, uncertain: Boolean) {
        AlertDialog.Builder(this)
            .setMessage(if (uncertain) R.string.outbox_remove_uncertain_confirm else R.string.outbox_delete_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val p = db.pending(PendingMail.OUTBOX, id)
                val allowed = if (uncertain) p?.attempts == OutboxState.UNCERTAIN
                    else p != null && OutboxState.unsent(p.attempts)
                if (p == null || !allowed || !db.removeOutbox(id, p.attempts)) outboxChanged()
                else {
                    PendingMail.mimeFile(this, id).delete()
                    runCatching { PendingMail.deleteFiles(this, p) }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun outboxChanged() =
        Toast.makeText(this, R.string.outbox_changed, Toast.LENGTH_SHORT).show()

    private fun sendOutboxNow(items: List<MailDb.Pending>) {
        var scheduled = false
        items.forEach { p ->
            if (OutboxState.unsent(p.attempts) && db.compareOutbox(p.id, p.attempts, 0)) {
                if (runCatching { PendingMail.scheduleOutboxItem(this, p.id, now = true) }.isSuccess) scheduled = true
            }
        }
        if (!scheduled) { outboxChanged(); return }
        Toast.makeText(this,
            if (PendingMail.isOnline(this)) R.string.outbox_queued else R.string.outbox_queued_offline,
            Toast.LENGTH_LONG).show()
    }

    // ---- Folder picker ----

    private fun pickFolder() {
        showStatus(getString(R.string.folders_loading))
        lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) {
                runCatching { ImapService(account).listFolders() }.getOrNull()
            }
            hideStatus()
            if (folders.isNullOrEmpty()) {
                Toast.makeText(this@MessageListActivity, R.string.folders_error, Toast.LENGTH_SHORT).show()
                return@launch
            }
            AlertDialog.Builder(this@MessageListActivity)
                .setTitle(R.string.folders_title)
                .setItems(folders.toTypedArray()) { _, which ->
                    ++composeRequest
                    folder = folders[which]
                    openThread = null
                    searchQuery = null
                    searchServerUids = emptySet()
                    windowStart = null
                    updateTitle()
                    renderCache(focusFirst = true)
                    refresh(silent = false)
                }
                .show()
        }
    }

    // ---- More menu ----

    private fun moreMenu() {
        val entries = ArrayList<Pair<String, () -> Unit>>()
        entries.add(getString(R.string.menu_search) to { searchDialog() })
        if (searchQuery != null) entries.add(getString(R.string.menu_search_exit) to { exitSearch() })
        val localDrafts = db.pendingList(PendingMail.DRAFTS, account.id)
        val nDrafts = localDrafts.size + recoverableDrafts(localDrafts).size
        val nOut = db.pendingCount(PendingMail.OUTBOX)
        entries.add(getString(R.string.menu_drafts_fmt, nDrafts) to { draftsList() })
        entries.add(getString(R.string.menu_outbox_fmt, nOut) to { outboxList() })
        entries.add(getString(R.string.menu_mark_all_read) to { markAllRead() })
        entries.add(
            getString(if (Settings.threaded(this)) R.string.menu_threads_off else R.string.menu_threads_on) to {
                Settings.setThreaded(this, !Settings.threaded(this))
                openThread = null
                updateTitle()
                renderCache(focusFirst = true)
            }
        )
        entries.add(getString(R.string.menu_accounts) to {
            startActivity(Intent(this, AccountsActivity::class.java))
        })
        entries.add(getString(R.string.menu_settings) to {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        AlertDialog.Builder(this)
            .setItems(entries.map { it.first }.toTypedArray()) { _, which -> entries[which].second() }
            .show()
    }

    // ---- Long-press message actions ----

    private fun showActions(position: Int) {
        val msg = adapter.getItem(position) ?: return
        if (selected != null) { bulkActions(); return }
        val items = arrayOf(
            if (msg.seen) getString(R.string.action_mark_unread) else getString(R.string.action_mark_read),
            if (msg.flagged) getString(R.string.action_unstar) else getString(R.string.action_star),
            getString(R.string.action_reply),
            getString(R.string.action_reply_all),
            getString(R.string.action_forward),
            getString(R.string.action_move),
            getString(R.string.action_trash),
            getString(R.string.action_delete_perm),
            getString(R.string.action_select)
        )
        AlertDialog.Builder(this)
            .setTitle(msg.subject.ifBlank { msg.fromName })
            .setItems(items) { _, which ->
                when (which) {
                    0 -> toggleSeen(msg.uid, !msg.seen)
                    1 -> toggleFlag(msg.uid, !msg.flagged)
                    2 -> replyTo(msg)
                    3 -> replyTo(msg, all = true)
                    4 -> forward(msg)
                    5 -> moveDialog(msg.uid)
                    6 -> moveToTrash(msg.uid)
                    7 -> confirmDeletePermanent(msg.uid)
                    8 -> startSelect(msg)
                }
            }
            .show()
    }

    // ---- Multi-select and bulk actions ----

    /** The UIDs a shown row stands for (a whole conversation in conversation view). */
    private fun membersOf(row: MailDb.CachedMessage): List<Long> =
        threadOf[row.uid]?.map { it.uid } ?: listOf(row.uid)

    private fun startSelect(first: MailDb.CachedMessage) {
        selected = membersOf(first).toMutableSet()
        updateTitle()
        show()
        // Shomer: no hint line; the soft-key bar names what the keys do while selecting.
        setSoftKeys(
            getString(R.string.select_soft_done), { endSelect() },
            getString(R.string.select_actions), { bulkActions() }
        )
    }

    /** Soft keys (when enabled): most-used actions for this screen. */
    private fun normalSoftKeys() = setSoftKeys(
        getString(R.string.list_compose), { compose() },
        getString(R.string.list_folders), { pickFolder() }
    )

    private fun endSelect() {
        selected = null
        status.visibility = View.GONE
        normalSoftKeys()
        updateTitle()
        show()
    }

    private fun bulkActions() {
        val sel = selected?.toList() ?: return
        if (sel.isEmpty()) {
            AlertDialog.Builder(this)
                .setMessage(R.string.select_none)
                .setPositiveButton(R.string.select_done) { _, _ -> endSelect() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        val items = arrayOf(
            getString(R.string.action_mark_read), getString(R.string.action_mark_unread),
            getString(R.string.action_star), getString(R.string.action_unstar),
            getString(R.string.action_move), getString(R.string.action_trash),
            getString(R.string.action_delete_perm), getString(R.string.select_all),
            getString(R.string.select_done)
        )
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.select_title_fmt, sel.size))
            .setItems(items) { _, which ->
                when (which) {
                    0, 1 -> bulk(sel, local = { u -> db.setSeen(account.id, folder, u, which == 0) }) {
                        it.setSeenBulk(sel, which == 0)
                    }
                    2, 3 -> bulk(sel, local = { u -> db.setFlagged(account.id, folder, u, which == 2) }) {
                        it.setFlaggedBulk(sel, which == 2)
                    }
                    4 -> bulkMoveDialog(sel)
                    5 -> lifecycleScope.launch {
                        val trash = withContext(Dispatchers.IO) {
                            runCatching { ImapService(account).findTrashFolder() }.getOrNull()
                        }
                        if (trash != null && trash != folder) bulkMove(sel, trash) else bulkDeleteConfirm(sel)
                    }
                    6 -> bulkDeleteConfirm(sel)
                    7 -> {
                        selected = (0 until adapter.itemCount).mapNotNull { adapter.getItem(it) }
                            .flatMap { membersOf(it) }.toMutableSet()
                        updateTitle(); show()
                    }
                    8 -> endSelect()
                }
            }
            .show()
    }

    /** Change the cache at once, then the server; the list says if the server failed. */
    private fun bulk(
        uids: List<Long>,
        local: (Long) -> Unit,
        removeLocal: Boolean = false,
        doneText: String? = null,
        server: (ImapService) -> Boolean
    ) {
        lifecycleScope.launch {
            if (!removeLocal) { uids.forEach(local); show(); renderCache(focusFirst = false) }
            val ok = withContext(Dispatchers.IO) {
                runCatching { server(ImapService(account, folder)) }.getOrDefault(false)
            }
            if (ok && removeLocal) uids.forEach(local)
            endSelect()
            renderCache(focusFirst = false)
            Toast.makeText(
                this@MessageListActivity,
                if (ok) doneText ?: getString(R.string.select_done_fmt, uids.size) else getString(R.string.action_failed),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun bulkMoveDialog(uids: List<Long>) {
        lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) {
                runCatching { ImapService(account).listFolders() }.getOrNull()
            }
            val targets = folders?.filter { it != folder }
            if (targets.isNullOrEmpty()) {
                Toast.makeText(this@MessageListActivity, R.string.folders_error, Toast.LENGTH_SHORT).show()
                return@launch
            }
            AlertDialog.Builder(this@MessageListActivity)
                .setTitle(R.string.action_move)
                .setItems(targets.toTypedArray()) { _, which -> bulkMove(uids, targets[which]) }
                .show()
        }
    }

    private fun bulkMove(uids: List<Long>, target: String) =
        bulk(uids, local = { db.delete(account.id, folder, it) }, removeLocal = true,
            doneText = getString(R.string.moved_fmt, target)) { it.moveBulk(uids, target) }

    private fun bulkDeleteConfirm(uids: List<Long>) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.select_confirm_delete_fmt, uids.size))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                bulk(uids, local = { db.delete(account.id, folder, it) }, removeLocal = true,
                    doneText = getString(R.string.deleted)) { it.deletePermanentBulk(uids) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun markAllRead() {
        db.setSeenAll(account.id, folder, true)
        renderCache(focusFirst = false)
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { ImapService(account, folder).markAllSeen() }.getOrDefault(false)
            }
            Toast.makeText(
                this@MessageListActivity,
                if (ok) R.string.mark_all_read_done else R.string.action_failed,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun toggleSeen(uid: Long, seen: Boolean) {
        db.setSeen(account.id, folder, uid, seen)
        renderCache(focusFirst = false)
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { ImapService(account, folder).setSeen(uid, seen) }
        }
    }

    private fun toggleFlag(uid: Long, flagged: Boolean) {
        db.setFlagged(account.id, folder, uid, flagged)
        renderCache(focusFirst = false)
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { ImapService(account, folder).setFlagged(uid, flagged) }
        }
    }

    private var composeRequest = 0L

    private fun withBody(source: MailDb.CachedMessage, replying: Boolean, block: (MailDb.CachedMessage) -> Unit) {
        if (source.folder != folder) return
        val request = ++composeRequest
        val loadingBody = MessageComposeActions.needsFetch(source, replying)
        if (loadingBody) showStatus(getString(R.string.list_loading))
        lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) {
                runCatching { MessageComposeActions.loadSource(db, account, source, replying) }.getOrNull()
            }
            if (request != composeRequest || source.folder != folder ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            if (loadingBody) hideStatus()
            if (message == null) MessageComposeActions.unavailable(this@MessageListActivity) else block(message)
        }
    }

    private fun replyTo(source: MailDb.CachedMessage, all: Boolean = false) {
        withBody(source, replying = true) { MessageComposeActions.reply(this, account, it, all) }
    }

    private fun forward(source: MailDb.CachedMessage) {
        withBody(source, replying = false) { MessageComposeActions.forward(this, account, it) }
    }

    private fun moveDialog(uid: Long) {
        lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) {
                runCatching { ImapService(account).listFolders() }.getOrNull()
            }
            val targets = folders?.filter { it != folder }
            if (targets.isNullOrEmpty()) {
                Toast.makeText(this@MessageListActivity, R.string.folders_error, Toast.LENGTH_SHORT).show()
                return@launch
            }
            AlertDialog.Builder(this@MessageListActivity)
                .setTitle(R.string.action_move)
                .setItems(targets.toTypedArray()) { _, which -> doMove(uid, targets[which]) }
                .show()
        }
    }

    private fun doMove(uid: Long, target: String) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { ImapService(account, folder).moveTo(uid, target) }.getOrDefault(false)
            }
            if (ok) {
                db.delete(account.id, folder, uid)
                renderCache(focusFirst = false)
                Toast.makeText(this@MessageListActivity, getString(R.string.moved_fmt, target), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MessageListActivity, R.string.action_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun moveToTrash(uid: Long) {
        lifecycleScope.launch {
            val trash = withContext(Dispatchers.IO) {
                runCatching { ImapService(account).findTrashFolder() }.getOrNull()
            }
            if (trash != null && trash != folder) doMove(uid, trash)
            else confirmDeletePermanent(uid)
        }
    }

    private fun confirmDeletePermanent(uid: Long) {
        AlertDialog.Builder(this)
            .setMessage(R.string.confirm_delete_perm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching { ImapService(account, folder).deletePermanent(uid) }.getOrDefault(false)
                    }
                    if (ok) {
                        db.delete(account.id, folder, uid)
                        renderCache(focusFirst = false)
                        Toast.makeText(this@MessageListActivity, R.string.deleted, Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@MessageListActivity, R.string.action_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showStatus(text: String) {
        status.visibility = View.VISIBLE
        status.text = text
    }

    private fun hideStatus() {
        // A typed T9 filter keeps its status line visible.
        if (t9.isNotEmpty()) { show(); return }
        status.visibility = View.GONE
    }
}
