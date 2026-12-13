package com.shomer.email.ui

import android.Manifest
import android.app.Activity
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
import androidx.activity.result.contract.ActivityResultContracts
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
import com.shomer.email.mail.ConnectionFailure
import com.shomer.email.security.AccountStore
import com.shomer.email.util.T9
import com.shomer.email.util.Threads
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.json.JSONArray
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

    /** Exclusive UID boundary for older pages. Null with a loaded window means exhausted. */
    private var beforeUid: Long? = null
    private var windowLoaded = false
    private var windowValidity = 0L
    private var folderVisit = 0L
    private var renderedValidity = 0L
    private var searchRevision = 0L
    private var searchServerValidity = 0L
    private var searchStatus: String? = null
    private var loading = false
    private var pendingLoadOlder = false

    /** Rows before any T9 filter (the folder's cache). */
    private data class IndexedRow(val mail: MailDb.CachedMessage, val index: T9.Index)
    private data class ListSnapshot(
        val validity: Long, val rows: List<IndexedRow>, val conversations: List<List<IndexedRow>>
    )
    private var index = ListSnapshot(0L, emptyList(), emptyList())
    private var renderRevision = 0L
    private var renderJob: Job? = null
    private var initialFocusPending = true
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
    private var selectionTarget: FolderTarget? = null

    private data class FolderTarget(val folder: String, val validity: Long)

    private fun target(row: MailDb.CachedMessage) = FolderTarget(row.folder, row.uidValidity)
    private fun currentTarget() = FolderTarget(folder, db.mailboxUidValidity(account.id, folder))
    private fun service(target: FolderTarget) = ImapService(account, target.folder, target.validity)

    private fun actionError(error: Throwable? = null) {
        if (error is com.shomer.email.mail.LegacyMove.Interrupted) {
            LegacyMoveNotice.show(this, error.state)
            return
        }
        val message = when (error) {
            is ImapService.MailboxChanged -> R.string.mailbox_changed_refresh
            is ImapService.SafeDeleteUnavailable -> R.string.mailbox_targeted_delete_unavailable
            else -> R.string.mailbox_flag_failed
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private val autoRefreshHandler = Handler(Looper.getMainLooper())
    private val autoRefreshRunnable = object : Runnable {
        override fun run() {
            refresh(silent = true)
            scheduleAutoRefresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val explicitAccount = intent.getStringExtra(EXTRA_ACCOUNT_ID)
        val loaded = if (intent.hasExtra(EXTRA_ACCOUNT_ID)) AccountStore.get(this, explicitAccount)
            else AccountStore.list(this).firstOrNull()
        if (loaded == null) {
            if (intent.hasExtra(EXTRA_ACCOUNT_ID)) {
                Toast.makeText(this, R.string.inbox_account_removed, Toast.LENGTH_LONG).show()
                explicitAccount?.let { com.shomer.email.notify.Notifier.cancelAccount(this, it) }
            } else startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        account = loaded
        // Opening an old shade card acknowledges only the arrivals shown on it.
        com.shomer.email.notify.Notifier.acknowledgeAsync(this, intent, "open")
        folder = savedInstanceState?.getString(EXTRA_FOLDER) ?: intent.getStringExtra(EXTRA_FOLDER) ?: "INBOX"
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
        if (!::account.isInitialized || isFinishing) return
        if (AccountStore.get(this, account.id) == null) {
            Toast.makeText(this, R.string.inbox_account_removed, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        renderCache(focusFirst = false)
        scheduleAutoRefresh()
        // Repair lost scheduling for this account only; existing background jobs keep running.
        if (db.pendingCount(PendingMail.OUTBOX, account.id) > 0) {
            runCatching { PendingMail.kickOutbox(this, account.id) }
        }
        if (com.shomer.email.mail.SentCopy.hasWaiting(this)) com.shomer.email.mail.SentCopy.kick(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(EXTRA_FOLDER, folder)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        movePickerRequest++
        cancelFolderRequest()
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
        val revision = ++searchRevision
        val source = folder
        val visit = folderVisit
        searchQuery = q
        searchStatus = getString(R.string.search_server)
        searchServerUids = emptySet()
        openThread = null
        conversationReturn = null
        selected = null
        selectionTarget = null
        normalSoftKeys()
        t9.setLength(0)
        index = ListSnapshot(renderedValidity, emptyList(), emptyList())
        updateTitle()
        show()
        renderCache(focusFirst = true)   // show local matches before server results
        searchStatus?.let(::showStatus)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val found = ImapService(account, source).searchPage(q)
                    cachePage(source, found)
                    found
                }
            }
            if (searchQuery != q || visit != folderVisit || revision != searchRevision) return@launch
            result.onSuccess { page ->
                if (page.uidValidity != db.mailboxUidValidity(account.id, source)) return@onSuccess
                searchServerValidity = page.uidValidity
                searchServerUids = page.envelopes.map { it.uid }.toSet()
                renderCache(focusFirst = false) {
                    if (searchRevision == revision) {
                        searchStatus = getString(if (page.searchTruncated) R.string.search_limited_fmt
                            else R.string.search_done_fmt, adapter.itemCount)
                        if (t9.isEmpty()) searchStatus?.let(::showStatus)
                    }
                }
            }.onFailure {
                renderCache(focusFirst = false) {
                    if (searchRevision == revision) {
                        searchStatus = getString(R.string.search_cached_failure_fmt,
                            getString(syncFailure(it)), adapter.itemCount)
                        if (t9.isEmpty()) searchStatus?.let(::showStatus)
                    }
                }
            }
        }
    }

    private var navigationRevision = 0L
    private var pendingReaderFocus: MessageAdapter.MessageKey? = null
    private val reader = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && ::account.isInitialized) {
            val accountId = data.getStringExtra(ReadActivity.EXTRA_ACCOUNT_ID)
            val resultFolder = data.getStringExtra(ReadActivity.EXTRA_FOLDER)
            val validity = data.getLongExtra(ReadActivity.EXTRA_UID_VALIDITY, 0L)
            val uid = data.getLongExtra(ReadActivity.EXTRA_RESULT_UID, 0L)
            if (accountId == account.id && resultFolder == folder && validity > 0L && uid > 0L) {
                pendingReaderFocus = MessageAdapter.MessageKey(account.id, folder, validity, uid)
            }
        }
        if (::adapter.isInitialized) renderCache(focusFirst = false)
    }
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
        ++searchRevision
        searchQuery = null
        searchStatus = null
        searchServerUids = emptySet()
        index = ListSnapshot(renderedValidity, emptyList(), emptyList())
        updateTitle()
        status.visibility = View.GONE
        show()
        renderCache(focusFirst = true)
    }

    private fun renderCache(focusFirst: Boolean, after: (() -> Unit)? = null) {
        val source = folder
        val visit = folderVisit
        val revision = ++renderRevision
        val nav = navigationRevision
        val query = searchQuery
        val serverValidity = searchServerValidity
        val serverUids = searchServerUids
        val unreadFirst = Settings.sortUnreadFirst(this)
        val threaded = query == null && Settings.threaded(this)
        renderJob?.cancel()
        renderJob = lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                val validity = db.mailboxUidValidity(account.id, source)
                val rows = if (query == null) db.listRows(account.id, source, unreadFirst)
                    else db.searchRows(account.id, source, query, serverValidity, serverUids)
                val indexed = rows.filter { it.uidValidity == validity }.map {
                    IndexedRow(it, T9.index(it.fromName, it.fromEmail, it.subject))
                }
                val byUid = indexed.associateBy { it.mail.uid }
                val groups = if (threaded) Threads.group(indexed.map { it.mail })
                    .map { group -> group.map { byUid.getValue(it.uid) } } else emptyList()
                ListSnapshot(validity, indexed, groups)
            }
            if (visit != folderVisit || revision != renderRevision) return@launch
            if (snapshot.validity != renderedValidity) {
                renderedValidity = snapshot.validity
                selected = null
                selectionTarget = null
                openThread = null
                threadOf = emptyMap()
                normalSoftKeys()
                updateTitle()
            }
            val fallback = pendingReaderFocus
            pendingReaderFocus = null
            val focused = list.findFocus()?.let(list::findContainingViewHolder)
                ?.bindingAdapterPosition?.let(adapter::keyAt)
            index = snapshot
            show()
            updateLoadOlderVisibility()
            if (nav == navigationRevision) {
                val returned = fallback?.takeIf { it.generation == snapshot.validity }?.let { key ->
                    if (adapter.positionFor(key) >= 0) key else threadOf.values.firstOrNull {
                        group -> group.any { it.uid == key.uid }
                    }?.minByOrNull { it.uid }?.let(MessageAdapter.MessageKey::of)
                }
                when {
                    returned != null -> requestRowFocus(returned, visitedWindow = true)
                    (focusFirst || initialFocusPending) && adapter.itemCount > 0 -> focusFirstRow()
                    focused != null && adapter.positionFor(focused) >= 0 -> requestRowFocus(focused)
                }
            }
            if (adapter.itemCount > 0) initialFocusPending = false
            after?.invoke()
        }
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
            cancelFolderRequest()
        }
    }

    /** Push the current rows (T9-filtered when digits are typed) to the list. */
    private fun show() {
        val digits = t9.toString()
        fun matches(row: IndexedRow) = digits.isEmpty() || row.index.matches(digits)
        val inThread = openThread
        val rows = when {
            inThread != null -> index.rows.filter { it.mail.uid in inThread && matches(it) }.map { it.mail }
            !Settings.threaded(this) || searchQuery != null -> index.rows.filter(::matches).map { it.mail }
            else -> {
                val groups = index.conversations.filter { it.any(::matches) }.map { group -> group.map { it.mail } }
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
        updateLoadOlderVisibility()
        if (digits.isNotEmpty()) {
            showStatus(
                if (rows.isEmpty()) getString(R.string.t9_none_fmt, digits)
                else getString(R.string.t9_status_fmt, digits, rows.size)
            )
        }
    }

    override val okClicksOnRelease = true

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            navigationRevision++
            cancelFolderRequest()
        }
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
        if (t9.isEmpty()) searchStatus?.let(::showStatus) ?: hideStatus()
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

    /** Searching is not mailbox paging. Hide the ordinary page control there. */
    private fun updateLoadOlderVisibility() {
        loadOlder.visibility = if (searchQuery == null && openThread == null &&
            selected == null && t9.isEmpty() && (!windowLoaded || beforeUid != null) &&
            (adapter.itemCount > 0 || beforeUid != null)) View.VISIBLE else View.GONE
    }

    private fun refresh(silent: Boolean) {
        if (loading) return
        val source = folder
        val visit = folderVisit
        loading = true
        if (!silent) showStatus(getString(R.string.list_loading))
        lifecycleScope.launch {
            val pageSize = Settings.pageSize(this@MessageListActivity)
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    ImapService(account, source).fetchPage(null, pageSize).also { cachePage(source, it) }
                }
            }
            if (visit != folderVisit) return@launch
            loading = false
            result.onSuccess { page ->
                if (!windowLoaded || windowValidity != page.uidValidity) beforeUid = page.nextBeforeUid
                windowLoaded = true
                windowValidity = page.uidValidity
                Settings.setLastRefresh(this@MessageListActivity, account.id, source)
                renderCache(focusFirst = false) {
                    if (searchQuery == null && t9.isEmpty()) {
                        if (adapter.itemCount == 0) showStatus(getString(R.string.list_empty)) else hideStatus()
                    }
                }
                lifecycleScope.launch(Dispatchers.IO) { prefetchBodies(source, page) }
                if (pendingLoadOlder) {
                    pendingLoadOlder = false
                    loadOlderPage()
                }
            }.onFailure {
                pendingLoadOlder = false
                if (searchQuery == null && t9.isEmpty()) {
                    val reason = getString(syncFailure(it))
                    showStatus(if (adapter.itemCount > 0) getString(R.string.list_cached_failure_fmt, reason) else reason)
                }
            }
        }
    }

    private fun cachePage(source: String, page: ImapService.Page) {
        if (!db.cachePage(account.id, source, page)) throw ImapService.MailboxChanged()
    }

    private fun loadOlderPage() {
        if (searchQuery != null || openThread != null || t9.isNotEmpty() || selected != null) return
        val target = currentTarget()
        val visit = folderVisit
        if (!windowLoaded || windowValidity != target.validity) {
            pendingLoadOlder = true
            refresh(silent = true)
            return
        }
        val before = beforeUid ?: return
        if (loading) return
        loading = true
        showStatus(getString(R.string.list_loading))
        lifecycleScope.launch {
            val pageSize = Settings.pageSize(this@MessageListActivity)
            val result = withContext(Dispatchers.IO) {
                runCatching { service(target).fetchPage(before, pageSize).also { cachePage(target.folder, it) } }
            }
            if (visit != folderVisit) return@launch
            loading = false
            result.onSuccess { page ->
                beforeUid = page.nextBeforeUid
                windowLoaded = true
                windowValidity = page.uidValidity
                renderCache(focusFirst = false) {
                    if (searchQuery == null && t9.isEmpty()) hideStatus()
                }
            }.onFailure {
                if (it is ImapService.MailboxChanged) {
                    windowLoaded = false
                    beforeUid = null
                    refresh(silent = false)
                } else actionError(it)
            }
        }
    }

    /** Cache newest bodies with PEEK and the generation selected during listing. */
    private fun prefetchBodies(source: String, page: ImapService.Page) {
        val svc = service(FolderTarget(source, page.uidValidity))
        val limit = Settings.prefetchBodies(this)
        var done = 0
        for (e in page.envelopes) {
            if (done >= limit || db.mailboxUidValidity(account.id, source) != page.uidValidity) break
            if (db.message(account.id, source, e.uid, page.uidValidity)?.bodyFetched == true) continue
            runCatching {
                svc.fetchMessage(e.uid, markSeen = false)?.let { full ->
                    db.saveBody(account.id, source, e.uid, full.body.plain, full.body.html,
                        full.body.blockedParts, com.shomer.email.attach.AttachmentOps.metasToJson(full.body.attachments),
                        page.uidValidity)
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
            openConversation(group, rowKey)
            return
        }
        cancelFolderRequest()
        reader.launch(
            Intent(this, ReadActivity::class.java)
                .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, account.id)
                .putExtra(ReadActivity.EXTRA_FOLDER, msg.folder)
                .putExtra(ReadActivity.EXTRA_UID_VALIDITY, msg.uidValidity)
                .putExtra(ReadActivity.EXTRA_UIDS, adapter.uidList())
                .putExtra(ReadActivity.EXTRA_INDEX, position)
        )
    }

    private fun openConversation(group: List<MailDb.CachedMessage>, key: MessageAdapter.MessageKey?) {
        if (group.isEmpty() || target(group.first()) != currentTarget()) {
            actionError(ImapService.MailboxChanged())
            return
        }
        conversationReturn = key
        openThread = group.map { it.uid }.toSet()
        t9.setLength(0)
        status.visibility = View.GONE
        updateTitle()
        show()
        focusFirstRow()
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

    private fun recoverableDrafts(): List<ComposerJournal.Edit> =
        ComposerJournal(this).list(account.id).filter { !db.hasFinishedComposer(it.key) }

    private fun draftsList() {
        val drafts = db.pendingList(PendingMail.DRAFTS, account.id)
        val recent = recoverableDrafts()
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
                                .setPositiveButton(android.R.string.ok) { _, _ ->
                                    val journal = ComposerJournal(this)
                                    val recorded = journal.get(recovery.key)
                                    if (com.shomer.email.mail.ComposerDraftSave.active(recovery.key) == null &&
                                        recorded?.draft?.copy(updatedMillis = 0) == recovery.draft.copy(updatedMillis = 0)) {
                                        journal.remove(recovery.key)
                                    } else Toast.makeText(this, R.string.draft_changed_refresh, Toast.LENGTH_SHORT).show()
                                }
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
                                if (!PendingMail.discardDraft(this, d)) {
                                    Toast.makeText(this, R.string.draft_changed_refresh, Toast.LENGTH_SHORT).show()
                                }
                                // Recovered edits are independent and can still be opened as new drafts.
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
        val out = db.pendingList(PendingMail.OUTBOX, account.id)
        if (out.isEmpty()) {
            Toast.makeText(this, getString(R.string.outbox_none_fmt, account.email), Toast.LENGTH_LONG).show()
            return
        }
        val sendable = out.filter { OutboxState.unsent(it.attempts) }
        val labels = out.map {
            val sender = AccountStore.get(this, it.accountId)?.email ?: getString(R.string.outbox_error_account)
            pendingLabel(it) + "\n" + getString(R.string.outbox_from_fmt, sender) + "\n" + outboxState(it)
        }.toMutableList()
        if (sendable.isNotEmpty()) labels.add(getString(R.string.outbox_send_all_fmt, sendable.size))
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.outbox_title_fmt, account.email))
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == out.size) sendOutboxNow(sendable)
                else openOutboxItem(out[which].id)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openOutboxItem(id: Long) {
        val p = db.pending(PendingMail.OUTBOX, id)?.takeIf { it.accountId == account.id }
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
                val p = db.pending(PendingMail.OUTBOX, id)?.takeIf { it.accountId == account.id }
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
            if (p.accountId == account.id && OutboxState.unsent(p.attempts) && db.compareOutbox(p.id, p.attempts, 0)) {
                if (runCatching { PendingMail.scheduleOutboxItem(this, p.id, now = true) }.isSuccess) scheduled = true
            }
        }
        if (!scheduled) { outboxChanged(); return }
        Toast.makeText(this,
            if (PendingMail.isOnline(this)) R.string.outbox_queued else R.string.outbox_queued_offline,
            Toast.LENGTH_LONG).show()
    }

    // ---- Folder picker ----

    private var folderRequest = 0L
    private var folderLoading = false

    private fun cancelFolderRequest() {
        if (!folderLoading) return
        folderLoading = false
        ++folderRequest
        if (::status.isInitialized && status.text == getString(R.string.folders_loading)) hideStatus()
    }

    private fun pickFolder(forceRefresh: Boolean = false) {
        val request = ++folderRequest
        val visit = folderVisit
        val accountId = account.id
        val prefs = getSharedPreferences("imap_folder_choices", MODE_PRIVATE)
        val cached = prefs.getString(accountId, null)?.let { raw ->
            runCatching { JSONArray(raw).let { a -> List(a.length()) { a.getString(it) } } }.getOrNull()
        }.orEmpty()
        if (cached.isNotEmpty() && !forceRefresh) {
            showFolderChoices(cached, cachedOnly = true)
            return
        }
        folderLoading = true
        showStatus(getString(R.string.folders_loading))
        lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) {
                runCatching { ImapService(account).listFolders() }.getOrNull()?.takeIf { it.isNotEmpty() }
                    ?.also { prefs.edit().putString(accountId, JSONArray(it).toString()).apply() }
            }
            if (request != folderRequest || visit != folderVisit) return@launch
            folderLoading = false
            if (status.text == getString(R.string.folders_loading)) hideStatus()
            if (isFinishing || !hasWindowFocus() ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            if (folders != null) showFolderChoices(folders, cachedOnly = false)
            else if (cached.isNotEmpty()) {
                Toast.makeText(this@MessageListActivity, R.string.folders_cached_notice, Toast.LENGTH_SHORT).show()
                showFolderChoices(cached, cachedOnly = true)
            } else Toast.makeText(this@MessageListActivity, R.string.folders_error, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showFolderChoices(folders: List<String>, cachedOnly: Boolean) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (cachedOnly) R.string.folders_cached_title else R.string.folders_title)
            .setSingleChoiceItems(folders.toTypedArray(), folders.indexOf(folder)) { d, which ->
                d.dismiss()
                val chosen = folders[which]
                if (chosen == folder) return@setSingleChoiceItems
                ++composeRequest
                folder = chosen
                pendingReaderFocus = null
                conversationReturn = null
                ++folderVisit
                ++searchRevision
                pendingLoadOlder = false
                loading = false
                selected = null
                selectionTarget = null
                t9.setLength(0)
                normalSoftKeys()
                openThread = null
                searchQuery = null
                searchStatus = null
                searchServerUids = emptySet()
                windowLoaded = false
                beforeUid = null
                // Don't briefly show the previous folder’s rows during an async read.
                index = ListSnapshot(0L, emptyList(), emptyList())
                show()
                updateTitle()
                renderCache(focusFirst = true)
                refresh(silent = false)
            }
            .setNegativeButton(android.R.string.cancel, null)
        if (cachedOnly) dialog.setNeutralButton(R.string.folders_refresh_choices) { _, _ ->
            // Give the dialog time to return its window focus to this activity.
            list.post { pickFolder(forceRefresh = true) }
        }
        dialog.show()
    }

    // ---- More menu ----

    private fun showSentCopyStatus() {
        val ctx = applicationContext
        val accountId = account.id
        lifecycleScope.launch {
            val counts = withContext(Dispatchers.IO) { com.shomer.email.mail.SentCopy.status(ctx, accountId) }
            if (isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            val detail = listOfNotNull(
                getString(R.string.sent_copy_pending_fmt, counts.pending).takeIf { counts.pending > 0 },
                getString(R.string.sent_copy_failed_fmt, counts.failed).takeIf { counts.failed > 0 },
                getString(R.string.sent_copy_folder_missing).takeIf { counts.missingFolder > 0 }
            ).joinToString("\n").ifBlank { getString(R.string.sent_copy_none) }
            val dialog = AlertDialog.Builder(this@MessageListActivity)
                .setTitle(R.string.sent_copy_menu).setMessage(detail)
                .setNegativeButton(android.R.string.cancel, null)
            if (counts.failed > 0) dialog.setPositiveButton(R.string.sent_copy_retry) { _, _ ->
                lifecycleScope.launch {
                    val scheduled = withContext(Dispatchers.IO) {
                        runCatching { com.shomer.email.mail.SentCopy.retryFailed(ctx, accountId) }.isSuccess
                    }
                    Toast.makeText(this@MessageListActivity,
                        if (scheduled) R.string.sent_copy_retry_queued else R.string.action_failed,
                        Toast.LENGTH_SHORT).show()
                }
            }
            if (counts.failed + counts.pending > 0) {
                dialog.setNeutralButton(R.string.sent_manage_copies) { _, _ ->
                    SentCopyRecovery.show(this@MessageListActivity, accountId)
                }
            }
            dialog.show()
        }
    }

    private fun moreMenu() {
        val entries = ArrayList<Pair<String, () -> Unit>>()
        entries.add(getString(R.string.menu_search) to { searchDialog() })
        if (searchQuery != null) entries.add(getString(R.string.menu_search_exit) to { exitSearch() })
        val localDrafts = db.pendingList(PendingMail.DRAFTS, account.id)
        val nDrafts = localDrafts.size + recoverableDrafts().size
        val nOut = db.pendingCount(PendingMail.OUTBOX, account.id)
        entries.add(getString(R.string.menu_drafts_fmt, nDrafts) to { draftsList() })
        entries.add(getString(R.string.menu_outbox_fmt, nOut) to { outboxList() })
        entries.add(getString(R.string.sent_copy_menu) to { showSentCopyStatus() })
        entries.add(getString(R.string.draft_sync_menu) to { PendingMail.showDraftSyncStatus(this, account.id) })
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
        val conversation = threadOf[msg.uid]?.takeIf { it.size > 1 }
        if (conversation != null) {
            val key = adapter.keyAt(position)
            val source = target(msg)
            AlertDialog.Builder(this)
                .setTitle(msg.subject)
                .setItems(arrayOf(getString(R.string.conversation_open_message_actions),
                    getString(R.string.conversation_select_all_fmt, conversation.size))) { _, choice ->
                    if (source != currentTarget()) { actionError(ImapService.MailboxChanged()); return@setItems }
                    if (choice == 0) openConversation(conversation, key)
                    else startSelect(msg, conversation.map { it.uid })
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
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
                    0 -> toggleSeen(msg, !msg.seen)
                    1 -> toggleFlag(msg, !msg.flagged)
                    2 -> replyTo(msg)
                    3 -> replyTo(msg, all = true)
                    4 -> forward(msg)
                    5 -> moveDialog(target(msg), listOf(msg.uid))
                    6 -> moveToTrash(target(msg), listOf(msg.uid))
                    7 -> confirmDeletePermanent(target(msg), listOf(msg.uid))
                    8 -> startSelect(msg)
                }
            }
            .show()
    }

    // ---- Multi-select and bulk actions ----

    /** The UIDs a shown row stands for (a whole conversation in conversation view). */
    private fun membersOf(row: MailDb.CachedMessage): List<Long> =
        threadOf[row.uid]?.map { it.uid } ?: listOf(row.uid)

    private fun startSelect(first: MailDb.CachedMessage, members: List<Long> = listOf(first.uid)) {
        if (target(first) != currentTarget()) { actionError(ImapService.MailboxChanged()); return }
        selectionTarget = target(first)
        selected = members.toMutableSet()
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
        selectionTarget = null
        selected = null
        status.visibility = View.GONE
        normalSoftKeys()
        updateTitle()
        show()
    }

    private fun bulkActions() {
        val sel = selected?.toList() ?: return
        val source = selectionTarget ?: return
        if (source != currentTarget()) { endSelect(); actionError(ImapService.MailboxChanged()); return }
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
                    0, 1 -> applyAction(source, isBulk = true, onSuccess = {
                        sel.forEach { db.setSeen(account.id, source.folder, it, which == 0, source.validity) }
                    }) { it.setSeenBulk(sel, which == 0) }
                    2, 3 -> applyAction(source, isBulk = true, onSuccess = {
                        sel.forEach { db.setFlagged(account.id, source.folder, it, which == 2, source.validity) }
                    }) { it.setFlaggedBulk(sel, which == 2) }
                    4 -> moveDialog(source, sel, true)
                    5 -> moveToTrash(source, sel, true)
                    6 -> confirmDeletePermanent(source, sel, true)
                    7 -> {
                        if (selectionTarget != source || currentTarget() != source) return@setItems
                        selected = (0 until adapter.itemCount).mapNotNull { adapter.getItem(it) }
                            .flatMap { membersOf(it) }.toMutableSet()
                        updateTitle(); show()
                    }
                    8 -> endSelect()
                }
            }
            .show()
    }

    private var mutating = false

    private fun applyAction(
        source: FolderTarget, isBulk: Boolean = false, done: Int? = null,
        onSuccess: () -> Unit, action: (ImapService) -> Boolean
    ) {
        if (source.validity <= 0L || source != currentTarget()) { actionError(ImapService.MailboxChanged()); return }
        if (mutating) {
            Toast.makeText(this, R.string.mailbox_change_busy, Toast.LENGTH_SHORT).show()
            return
        }
        mutating = true
        lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        action(service(source)).also { if (it) onSuccess() }
                    }
                }
            } finally { mutating = false }
            if (source.folder != folder) return@launch
            if (result.getOrDefault(false)) {
                if (isBulk && source == selectionTarget) endSelect()
                renderCache(focusFirst = false)
                if (done != null) Toast.makeText(this@MessageListActivity, done, Toast.LENGTH_SHORT).show()
            } else actionError(result.exceptionOrNull())
        }
    }

    private fun markAllRead() {
        val source = currentTarget()
        val visit = folderVisit
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.menu_mark_all_read)
            .setMessage(getString(R.string.mailbox_confirm_mark_all, source.folder, account.email))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.menu_mark_all_read) { _, _ ->
                if (visit != folderVisit || source != currentTarget()) {
                    actionError(ImapService.MailboxChanged())
                    return@setPositiveButton
                }
                applyAction(source, done = R.string.mark_all_read_done,
                    onSuccess = { db.setSeenAll(account.id, source.folder, true, source.validity) }) { it.markAllSeen() }
            }.show()
        dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).apply {
            isFocusableInTouchMode = true
            requestFocus()
        }
    }

    private fun toggleSeen(msg: MailDb.CachedMessage, seen: Boolean) =
        applyAction(target(msg), onSuccess = { db.setSeen(account.id, msg.folder, msg.uid, seen, msg.uidValidity) }) {
            it.setSeen(msg.uid, seen)
        }

    private fun toggleFlag(msg: MailDb.CachedMessage, flagged: Boolean) =
        applyAction(target(msg), onSuccess = { db.setFlagged(account.id, msg.folder, msg.uid, flagged, msg.uidValidity) }) {
            it.setFlagged(msg.uid, flagged)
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

    private var movePickerRequest = 0L

    private fun moveDialog(source: FolderTarget, uids: List<Long>, bulk: Boolean = false) {
        val request = ++movePickerRequest
        val visit = folderVisit
        val nav = navigationRevision
        lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) { runCatching { service(source).listFolders() }.getOrNull() }
            if (!isCurrentMovePicker(request, visit, nav, source)) return@launch
            val targets = folders?.filter { it != source.folder }
            if (targets.isNullOrEmpty()) {
                Toast.makeText(this@MessageListActivity, R.string.folders_error, Toast.LENGTH_SHORT).show()
                return@launch
            }
            AlertDialog.Builder(this@MessageListActivity).setTitle(R.string.action_move)
                .setItems(targets.toTypedArray()) { _, index ->
                    if (request == movePickerRequest && visit == folderVisit && source == currentTarget())
                        moveTo(source, uids, targets[index], bulk)
                    else actionError(ImapService.MailboxChanged())
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun isCurrentMovePicker(request: Long, visit: Long, nav: Long, source: FolderTarget) =
        request == movePickerRequest && visit == folderVisit && nav == navigationRevision &&
            source == currentTarget() && !isFinishing && hasWindowFocus() &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun moveTo(source: FolderTarget, uids: List<Long>, destination: String, bulk: Boolean) =
        applyAction(source, isBulk = bulk, done = R.string.mailbox_moved,
            onSuccess = { uids.forEach { db.delete(account.id, source.folder, it, source.validity) } }) {
            it.moveBulk(this, uids, destination)
        }

    private fun moveToTrash(source: FolderTarget, uids: List<Long>, bulk: Boolean = false) {
        lifecycleScope.launch {
            val trash = withContext(Dispatchers.IO) { runCatching { service(source).findTrashFolder() }.getOrNull() }
            if (source != currentTarget()) return@launch
            when {
                trash == null -> Toast.makeText(this@MessageListActivity, R.string.mailbox_no_trash, Toast.LENGTH_LONG).show()
                trash == source.folder -> Toast.makeText(this@MessageListActivity, R.string.mailbox_already_trash, Toast.LENGTH_LONG).show()
                else -> moveTo(source, uids, trash, bulk)
            }
        }
    }

    private fun confirmDeletePermanent(source: FolderTarget, uids: List<Long>, bulk: Boolean = false) {
        AlertDialog.Builder(this)
            .setMessage(if (bulk) getString(R.string.select_confirm_delete_fmt, uids.size) else getString(R.string.confirm_delete_perm))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                applyAction(source, isBulk = bulk, done = R.string.deleted, onSuccess = {
                    uids.forEach { db.delete(account.id, source.folder, it, source.validity) }
                }) { it.deletePermanentBulk(this, uids) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun syncFailure(error: Throwable): Int =
        if (error is ImapService.MailboxChanged) R.string.mailbox_changed_refresh
        else when (ConnectionFailure.from(error)) {
            ConnectionFailure.SIGN_IN -> R.string.mail_sync_sign_in
            ConnectionFailure.SECURITY -> R.string.mail_sync_security
            ConnectionFailure.NETWORK -> R.string.mail_sync_network
            ConnectionFailure.INBOX -> R.string.mail_sync_folder
            ConnectionFailure.SERVER -> R.string.mail_sync_server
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
