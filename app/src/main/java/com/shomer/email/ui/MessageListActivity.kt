package com.shomer.email.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.activity.result.contract.ActivityResultContracts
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
import com.shomer.email.mail.InboxOpenHandoff
import com.shomer.email.mail.MailSyncEngine
import com.shomer.email.security.AccountDirectory
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.notify.Notifier
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailboxMutationCompletion
import com.shomer.email.mail.MailboxMarkRead
import com.shomer.email.mail.OlderMailboxPage
import com.shomer.email.mail.OutboxState
import com.shomer.email.mail.PendingMail
import com.shomer.email.mail.SmtpRoute
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.ConnectionFailure
import com.shomer.email.security.AccountStore
import com.shomer.email.util.T9
import com.shomer.email.util.Threads
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Message list for one account + one folder. Renders the offline cache
 *  instantly, then syncs from the server when reachable. */
class MessageListActivity : SoftKeyActivity() {

    companion object {
        const val EXTRA_ACCOUNT_ID = "accountId"
        const val EXTRA_FOLDER = "folder"
        internal const val EXTRA_INBOX_OPEN_HANDOFF = "inboxOpenHandoff"
        internal const val EXTRA_OPENED_FROM_ACCOUNTS = "openedFromAccounts"
        internal const val DISPLAY_WINDOW = 180
        private const val MAX_FILTER = 50
        private const val MAX_SEARCH_QUERY = 250
        private const val REFRESH_STALE_MS = 15 * 60_000L

        internal fun shouldAutoRefresh(minutes: Int, last: Long, now: Long, justRefreshed: Boolean = false): Boolean =
            !justRefreshed && (minutes > 0 || (minutes == -1 && (last <= 0 || now - last > REFRESH_STALE_MS)))
    }

    private lateinit var account: MailAccount
    private lateinit var syncEntry: AccountDirectory.Entry
    internal var syncEngineOverride: MailSyncEngine? = null
    private val engine get() = syncEngineOverride ?: MailSyncEngine.get(applicationContext)
    internal var entryLoadFailure: String? = null
        private set
    private var entryJob: Job? = null
    private var manualRefreshVisit: Long? = null
    private var forcedRefreshVisit: Long? = null
    private var folder: String = "INBOX"
    private lateinit var db: MailDb
    private lateinit var adapter: MessageAdapter
    private lateinit var list: RecyclerView
    private val inboxFocusChanges = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { before, after ->
        if (before !== after) cancelOkActivation()
    }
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
    private var searchReturn: MailboxSearchReturn? = null
    private var searchCompletion: SearchCompletion? = null

    private sealed interface SearchCompletion {
        data object Restored : SearchCompletion
        data class Success(val result: MailboxSearchResult) : SearchCompletion
        data class Failed(val reason: Int) : SearchCompletion
    }
    private var loading = false
    private var pendingLoadOlder = false
    private var olderFeedback: OlderMailboxPage.Feedback = OlderMailboxPage.Feedback.Idle
    private var shownOlderText: String? = null
    private var cachedOffset = 0
    private var cachedHasMore = false
    private var prefetchJob: Job? = null

    /** Rows before any T9 filter (the folder's cache). */
    private data class IndexedRow(val mail: MailDb.CachedMessage, val index: T9.Index)
    private data class ListSnapshot(
        val validity: Long, val rows: List<IndexedRow>, val conversations: List<List<IndexedRow>>,
        val hasMore: Boolean = false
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
    private fun currentTarget() = FolderTarget(folder, renderedValidity)
    private fun service(target: FolderTarget) = ImapService(account, target.folder, target.validity)

    private class MailboxChangeNeedsRefresh : Exception()

    private fun actionError(error: Throwable? = null) {
        if (error is com.shomer.email.mail.LegacyMove.Interrupted) {
            LegacyMoveNotice.show(this, error.state)
            return
        }
        val message = when (error) {
            is ImapService.MailboxChanged -> R.string.mailbox_changed_refresh
            is MailboxChangeNeedsRefresh -> R.string.mailbox_mutation_refresh_before_retry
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
        pendingExport.restore()
        val notified = intent.data?.authority == "notification"
        // Consume a legacy token, if any, without allowing it to suppress the new
        // coordinator's exact checkpoint decision.
        InboxOpenHandoff.process.takeForEntry(intent.getStringExtra(EXTRA_INBOX_OPEN_HANDOFF),
            newEntry = savedInstanceState == null, notification = notified)
        intent.removeExtra(EXTRA_INBOX_OPEN_HANDOFF)
        val explicitAccount = intent.getStringExtra(EXTRA_ACCOUNT_ID)
        val hasExplicit = intent.hasExtra(EXTRA_ACCOUNT_ID)
        folder = savedInstanceState?.getString(EXTRA_FOLDER) ?: intent.getStringExtra(EXTRA_FOLDER) ?: "INBOX"

        // Paint the static screen immediately; no credential or database lock on UI.
        setContentView(R.layout.activity_message_list)
        updateTouchBar()
        findViewById<RecyclerView>(R.id.messageList).isFocusable = false
        findViewById<TextView>(R.id.listStatus).apply {
            text = getString(R.string.list_loading)
            visibility = View.VISIBLE
        }
        for (id in listOf(R.id.composeButton, R.id.refreshButton, R.id.foldersButton, R.id.moreButton, R.id.loadOlderButton))
            findViewById<View>(id).isEnabled = false
        entryJob = lifecycleScope.launch {
            val loaded = runCatching {
                repeat(3) {
                    val record = if (hasExplicit && explicitAccount == null) null else engine.prepareEntry(explicitAccount)
                    if (record == null) return@runCatching null
                    val (cache, validity) = withContext(Dispatchers.IO) {
                        MailDb.get(applicationContext) to engine.cachedMailboxValidity(record, folder)
                    }
                    if (engine.isCurrent(record)) return@runCatching Triple(record, cache, validity)
                }
                throw ImapService.MailboxChanged()
            }.getOrElse {
                if (it is kotlinx.coroutines.CancellationException) throw it
                entryLoadFailure = it.javaClass.simpleName
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MessageListActivity, R.string.account_store_unavailable, Toast.LENGTH_LONG).show()
                    finish()
                }
                return@launch
            }
            if (isFinishing || isDestroyed) return@launch
            if (loaded == null) {
                entryLoadFailure = "MissingAccount"
                if (hasExplicit) {
                    Toast.makeText(this@MessageListActivity, R.string.inbox_account_removed, Toast.LENGTH_LONG).show()
                    explicitAccount?.let { id -> launch(Dispatchers.IO) { runCatching { Notifier.cancelAccount(applicationContext, id) } } }
                } else startActivity(Intent(this@MessageListActivity, SetupActivity::class.java))
                finish()
                return@launch
            }
            if (!engine.isCurrent(loaded.first)) {
                entryLoadFailure = "StaleAccount"
                Toast.makeText(this@MessageListActivity, R.string.account_store_unavailable, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            syncEntry = loaded.first
            account = loaded.first.account
            db = loaded.second
            bindInbox(savedInstanceState, notified, loaded.third)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) resumeBound()
        }
    }

    private fun bindInbox(savedInstanceState: Bundle?, notified: Boolean, cachedValidity: Long) {
        // Opening an old shade card acknowledges only the arrivals shown on it.
        Notifier.acknowledgeAsync(this, intent, "open")
        savedInstanceState?.takeIf { it.getString("savedAccount") == account.id }?.takeIf { it.getLong("savedValidity") == cachedValidity &&
            it.getLong("savedValidity") > 0L }?.let { saved ->
            renderedValidity = saved.getLong("savedValidity")
            cachedOffset = saved.getInt("cachedOffset").coerceIn(0, 5000)
            searchQuery = saved.getString("searchQuery")?.take(MAX_SEARCH_QUERY)
            if (searchQuery != null) searchReturn = MailboxSearchReturn(
                saved.getLong("searchReturnValidity"), saved.getInt("searchReturnOffset").coerceIn(0, 5000),
                saved.getLong("searchReturnUid"), saved.getString("searchReturnDigits").orEmpty().take(MAX_FILTER)
            ).takeIf { it.matches(renderedValidity) }
            t9.append(saved.getString("keypadDigits").orEmpty().take(MAX_FILTER))
            openThread = saved.getLongArray("conversation")?.take(DISPLAY_WINDOW)?.toSet()?.takeIf { it.isNotEmpty() }
            selected = saved.getLongArray("selection")?.take(DISPLAY_WINDOW)?.toMutableSet()
            selectionTarget = selected?.let { FolderTarget(folder, renderedValidity) }
            val focused = saved.getLong("focusUid")
            if (focused > 0L) pendingReaderFocus = MessageAdapter.MessageKey(account.id, folder, renderedValidity, focused)
            val original = saved.getLong("originalGroupUid")
            if (original > 0L) conversationReturn = MessageAdapter.MessageKey(account.id, folder, renderedValidity, original)
        }
        for (id in listOf(R.id.composeButton, R.id.refreshButton, R.id.foldersButton, R.id.moreButton, R.id.loadOlderButton))
            findViewById<View>(id).isEnabled = true
        com.shomer.email.input.SoftKeys.maybeOfferSetup(this)
        titleView = findViewById(R.id.listTitle)
        status = findViewById(R.id.listStatus)
        loadOlder = findViewById(R.id.loadOlderButton)
        list = findViewById(R.id.messageList)
        list.isFocusable = true
        list.viewTreeObserver.addOnGlobalFocusChangeListener(inboxFocusChanges)
        list.layoutManager = LinearLayoutManager(this)
        adapter = MessageAdapter(
            lifecycleScope,
            onOpen = { position -> openMessage(position) },
            onLongPress = { position -> showActions(position) }
        )
        list.adapter = adapter
        lifecycleScope.launch {
            db.metadataCacheChanges.collect { (accountId, mailbox) ->
                if (account.id == accountId && folder == mailbox && engine.isCurrent(syncEntry) &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) renderCache(focusFirst = false)
            }
        }
        lifecycleScope.launch {
            db.responseChanges.collect { (accountId, mailbox) ->
                if (account.id == accountId && folder == mailbox &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) renderCache(focusFirst = false)
            }
        }
        updateTitle()
        lifecycleScope.launch {
            engine.accounts.collect {
                if (engine.isCurrent(syncEntry) && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                    updateTitle()
            }
        }

        findViewById<Button>(R.id.composeButton).setOnClickListener { compose() }
        findViewById<Button>(R.id.refreshButton).setOnClickListener { refreshFromMenu() }
        findViewById<Button>(R.id.foldersButton).setOnClickListener { pickFolder() }
        findViewById<Button>(R.id.moreButton).setOnClickListener { moreMenu() }
        loadOlder.setOnClickListener { loadOlderPage() }

        // Soft keys (when enabled): most-used actions for this screen.
        normalSoftKeys()

        if (searchQuery != null) searchCompletion = SearchCompletion.Restored
        renderCache(focusFirst = true)
        if (searchQuery == null) {
            // Restore a proved cached paging boundary; never substitute a stale
            // partial metadata receipt for a full head or suppress a notification.
            val owner = syncEntry
            val source = folder
            val visit = folderVisit
            lifecycleScope.launch {
                val old = runCatching { engine.cachedHead(owner, source, Settings.pageSize(applicationContext)) }.getOrNull()
                if (visit != folderVisit || !engine.isCurrent(owner) || searchQuery != null) return@launch
                if (!loading && !windowLoaded && old != null) {
                    beforeUid = old.nextBeforeUid
                    windowLoaded = true
                    windowValidity = old.uidValidity
                    updateLoadOlderVisibility()
                }
                if (savedInstanceState == null && notified) refresh(silent = true)
                // Selecting an account is explicit user interest in that inbox.
                // Reuse the exact account-list metadata/count sync, including
                // an in-flight task; never start an independent entry refresh.
                else if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_OPENED_FROM_ACCOUNTS, false))
                    refresh(silent = true)
                else autoOpen()
            }
        }
        if (selected != null) selectionSoftKeys()
        lifecycleScope.launch {
            var completed = MailboxMarkRead.states.value.values.filterNot { it.running }.map { it.token }.toSet()
            MailboxMarkRead.states.collect { states ->
                val next = states.values.filterNot { it.running }.map { it.token }.toSet()
                val current = states[MailboxMarkRead.Key(account.id, folder)]
                val changed = current != null && !current.running && current.token !in completed
                completed = next
                if (changed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing)
                    renderCache(focusFirst = false)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateTouchBar()
        if (!::account.isInitialized || isFinishing) return
        if (engine.isCurrent(syncEntry)) {
            resumeBound()
            return
        }
        val old = syncEntry
        entryJob?.cancel()
        entryJob = lifecycleScope.launch {
            val updated = runCatching { engine.prepareEntry(old.account.id) }.getOrElse {
                Toast.makeText(this@MessageListActivity, R.string.account_store_unavailable, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            if (isFinishing || isDestroyed) return@launch
            if (updated == null) {
                Toast.makeText(this@MessageListActivity, R.string.inbox_account_removed, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            if (!engine.isCurrent(updated)) return@launch
            if (updated.revision != old.revision || updated.mailboxRevision != old.mailboxRevision) {
                syncEntry = updated
                account = updated.account
                ++folderVisit
                manualRefreshVisit = null
                forcedRefreshVisit = null
                ++searchRevision
                cancelOwnedRequests()
                prefetchJob?.cancel()
                loading = false
                manualRefreshVisit = null
                forcedRefreshVisit = null
                pendingLoadOlder = false
                clearOlderFeedback()
                beforeUid = null
                windowLoaded = false
                searchServerUids = emptySet()
                searchServerValidity = 0L
                selected = null
                selectionTarget = null
                openThread = null
                searchReturn = null
                renderedValidity = 0L
                cachedOffset = 0
                t9.clear()
                index = ListSnapshot(0L, emptyList(), emptyList())
                normalSoftKeys()
                updateTitle()
                show()
                if (searchQuery == null) autoOpen() else searchCompletion = SearchCompletion.Restored
            }
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) resumeBound()
        }
    }

    private fun resumeBound() {
        if (!::syncEntry.isInitialized || !engine.isCurrent(syncEntry) || isFinishing) return
        updateTitle()
        renderCache(focusFirst = false)
        inboxOnScreen()
        scheduleAutoRefresh()
        // Local database repair never runs on the reader's main thread.
        val active = syncEntry
        lifecycleScope.launch(Dispatchers.IO) {
            if (!engine.isCurrent(active)) return@launch
            if (db.pendingCount(PendingMail.OUTBOX, active.account.id) > 0)
                runCatching { PendingMail.kickOutbox(applicationContext, active.account.id) }
            if (com.shomer.email.mail.SentCopy.hasWaiting(applicationContext))
                com.shomer.email.mail.SentCopy.kick(applicationContext)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(EXTRA_FOLDER, folder)
        if (::account.isInitialized && ::list.isInitialized && renderedValidity > 0L) {
            outState.putString("savedAccount", account.id)
            outState.putLong("savedValidity", renderedValidity)
            outState.putInt("cachedOffset", cachedOffset)
            outState.putString("searchQuery", searchQuery?.take(MAX_SEARCH_QUERY))
            searchReturn?.takeIf { searchQuery != null && it.matches(renderedValidity) }?.let { anchor ->
                outState.putLong("searchReturnValidity", anchor.validity)
                outState.putInt("searchReturnOffset", anchor.offset)
                outState.putLong("searchReturnUid", anchor.uid)
                outState.putString("searchReturnDigits", anchor.digits)
            }
            outState.putString("keypadDigits", t9.take(MAX_FILTER).toString())
            openThread?.let { outState.putLongArray("conversation", it.take(DISPLAY_WINDOW).toLongArray()) }
            selected?.let { outState.putLongArray("selection", it.take(DISPLAY_WINDOW).toLongArray()) }
            outState.putLong("originalGroupUid", conversationReturn?.uid ?: 0L)
            val key = currentFocus?.let(list::findContainingViewHolder)?.bindingAdapterPosition?.let(adapter::keyAt)
            outState.putLong("focusUid", key?.uid ?: pendingReaderFocus?.uid ?: 0L)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        cancelOwnedRequests()
        prefetchJob?.cancel()
        super.onPause()
        autoRefreshHandler.removeCallbacks(autoRefreshRunnable)
    }

    /** Seeing the inbox, however it was opened, clears this account's new-mail notification. */
    private fun inboxOnScreen() {
        if (!folder.equals("INBOX", true) || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val shown = account.id
        val owner = syncEntry
        val visit = folderVisit
        Notifier.inboxShownAsync(this, shown) { uncovered ->
            if (uncovered != null) runOnUiThread {
                if (!isFinishing && !isDestroyed && visit == folderVisit && engine.isCurrent(owner) &&
                    account.id == shown && folder.equals("INBOX", true) &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) lifecycleScope.launch {
                    // A genuinely unseen announcement invalidates the exact
                    // cached proof. A refresh observing a pre-signal ticket
                    // cannot publish through this fence. Already cached mail
                    // merely clears the notification, not the server freshness.
                    val invalidated = runCatching { engine.invalidateInbox(owner, uncovered.validity, uncovered.newestUid) }
                    if (invalidated.getOrDefault(false) && visit == folderVisit && engine.isCurrent(owner))
                        refresh(silent = true, forceServer = true)
                }
            }
        }
    }

    private fun autoOpen(justRefreshed: Boolean = false) {
        // The receipt only suppresses this entry decision, not a full refresh timestamp or paging boundary.
        if (shouldAutoRefresh(Settings.autoRefreshMinutes(this),
                Settings.lastRefresh(this, account.id, folder), System.currentTimeMillis(), justRefreshed)) refresh(silent = true)
    }

    private fun scheduleAutoRefresh() {
        autoRefreshHandler.removeCallbacks(autoRefreshRunnable)
        val minutes = Settings.autoRefreshMinutes(this)
        if (minutes > 0) {
            autoRefreshHandler.postDelayed(autoRefreshRunnable, minutes * 60_000L)
        }
    }

    private fun updateTouchBar() {
        findViewById<View>(R.id.mailTouchBar)?.visibility =
            if (com.shomer.email.input.SoftKeys.resolve(this) != null) View.GONE else View.VISIBLE
    }

    private fun refreshFromMenu() {
        val q = searchQuery
        if (q != null) runSearch(q) else {
            cancelOwnedRequests()
            refresh(silent = false)
        }
    }

    private fun updateTitle() {
        val who = account.displayName.ifBlank { account.email }
        val q = searchQuery
        val th = openThread
        val sel = selected
        val count = if (folder.equals("INBOX", true) && q == null && th == null && sel == null) {
            engine.cachedAccounts()?.rows?.firstOrNull {
                it.account.id == account.id && it.scope.configurationRevision == syncEntry.revision &&
                    it.scope.mailboxRevision == syncEntry.mailboxRevision && it.summary.serverCount != null
            }?.let { MailboxUx.count(this, it, engine.isFresh(it)) }
        } else null
        titleView.text = if (sel != null) getString(R.string.select_title_fmt, sel.size)
        else if (th != null) getString(R.string.thread_title_fmt, th.size, folder)
        else if (q != null) getString(R.string.search_title_fmt, q, folder)
        else if (count != null) getString(R.string.mailbox_scope_inbox_count, getString(R.string.mailbox_inbox), count)
        else if (folder.equals("INBOX", true)) getString(R.string.mailbox_inbox) else folder
        val accountLabel = if (who == account.email) who else "$who · ${account.email}"
        val period = engine.cachedAccounts()?.period?.days?.takeIf { it > 0 && count != null }
        findViewById<TextView>(R.id.mailboxSubtitle).text = if (period == null) accountLabel
            else getString(R.string.mailbox_count_period, accountLabel, period)
    }

    // ---- Search all mail (server IMAP SEARCH + offline cache) ----

    private fun searchDialog() {
        cancelOwnedRequests()
        startActivity(StructuredSearchActivity.intent(this, account.id, folder, searchQuery.orEmpty()))
    }

    private fun runSearch(q: String) {
        cancelOwnedRequests()
        val activeAccount = account
        // Save the mailbox, not a row from a later query or a server-search refresh.
        if (searchQuery == null) {
            val currentKey = list.findFocus()?.let(list::findContainingViewHolder)
                ?.bindingAdapterPosition?.let(adapter::keyAt)
            val firstVisible = (list.layoutManager as? LinearLayoutManager)
                ?.findFirstVisibleItemPosition()?.let(adapter::keyAt)
            val key = (conversationReturn ?: currentKey ?: pendingReaderFocus ?: firstVisible)
                ?.takeIf { it.accountId == account.id && it.folder == folder && it.generation == renderedValidity }
            searchReturn = MailboxSearchReturn(renderedValidity, cachedOffset, key?.uid ?: 0L, t9.toString())
                .takeIf { it.matches(renderedValidity) }
        }
        cachedOffset = 0
        val revision = ++searchRevision
        val source = folder
        val visit = folderVisit
        searchQuery = q
        searchStatus = getString(R.string.search_server)
        searchCompletion = null
        searchServerValidity = 0L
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
                    val found = ImapService(activeAccount, source).searchPage(q)
                    cachePage(activeAccount, source, found)
                    found
                }
            }
            if (searchQuery != q || visit != folderVisit || revision != searchRevision) return@launch
            result.onSuccess { page ->
                searchServerValidity = page.uidValidity
                searchServerUids = page.envelopes.map { it.uid }.toSet()
                searchCompletion = SearchCompletion.Success(
                    MailboxSearchResult(page.uidValidity, page.searchIncomplete, page.searchTruncated))
            }.onFailure {
                searchCompletion = SearchCompletion.Failed(syncFailure(it))
            }
            // Keep the result independent of this render job. Another render can
            // replace it (e.g. after onResume) without leaving "Searching…" stuck.
            renderCache(focusFirst = false)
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
            val mailboxRevision = data.getStringExtra(ReadActivity.EXTRA_MAILBOX_REVISION)
            if (accountId == account.id && resultFolder == folder && validity > 0L && uid > 0L &&
                (mailboxRevision == null || (::syncEntry.isInitialized && mailboxRevision == syncEntry.mailboxRevision &&
                    engine.isCurrent(syncEntry)))) {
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
        val returning = conversationReturn
        conversationReturn = null
        pendingReaderFocus = returning
        renderCache(focusFirst = false)
    }

    private fun exitSearch() {
        cancelOwnedRequests()
        val anchor = searchReturn?.takeIf { it.matches(renderedValidity) }
        searchReturn = null
        cachedOffset = anchor?.offset ?: 0
        pendingReaderFocus = anchor?.takeIf { it.uid > 0L }?.let {
            MessageAdapter.MessageKey(account.id, folder, it.validity, it.uid)
        }
        t9.setLength(0)
        t9.append(anchor?.digits.orEmpty())
        ++searchRevision
        searchQuery = null
        searchStatus = null
        searchCompletion = null
        searchServerValidity = 0L
        searchServerUids = emptySet()
        index = ListSnapshot(renderedValidity, emptyList(), emptyList())
        updateTitle()
        status.visibility = View.GONE
        show()
        renderCache(focusFirst = true)
    }

    private fun renderCache(focusFirst: Boolean, after: (() -> Unit)? = null) {
        if (!::syncEntry.isInitialized || !engine.isCurrent(syncEntry)) return
        val owner = syncEntry
        val source = folder
        val visit = folderVisit
        val revision = ++renderRevision
        val nav = navigationRevision
        val query = searchQuery
        val activeAccount = account
        val offset = if (query == null) cachedOffset else 0
        val serverValidity = searchServerValidity
        val serverUids = searchServerUids
        val unreadFirst = Settings.sortUnreadFirst(this)
        val threaded = query == null && Settings.threaded(this)
        renderJob?.cancel()
        renderJob = lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                val validity = db.mailboxUidValidity(activeAccount.id, source)
                val rows = if (query == null) db.listRows(activeAccount.id, source, unreadFirst, DISPLAY_WINDOW + 1, offset)
                    else db.searchRows(activeAccount.id, source, query, serverValidity, serverUids, DISPLAY_WINDOW + 1, 0)
                val indexed = rows.take(DISPLAY_WINDOW).filter { it.uidValidity == validity }.map {
                    IndexedRow(it, T9.index(it.fromName, it.fromEmail, it.subject))
                }
                val byUid = indexed.associateBy { it.mail.uid }
                val groups = if (threaded) Threads.group(indexed.map { it.mail })
                    .map { group -> group.map { byUid.getValue(it.uid) } } else emptyList()
                ListSnapshot(validity, indexed, groups, rows.size > DISPLAY_WINDOW)
            }
            if (visit != folderVisit || revision != renderRevision || !engine.isCurrent(owner)) return@launch
            if (snapshot.validity != renderedValidity) {
                renderedValidity = snapshot.validity
                searchReturn = searchReturn?.takeIf { it.matches(snapshot.validity) }
                cachedOffset = 0
                selected = null
                selectionTarget = null
                openThread = null
                threadOf = emptyMap()
                normalSoftKeys()
                updateTitle()
                if (offset > 0) {
                    renderCache(focusFirst = true, after = after)
                    return@launch
                }
            }
            val focused = list.findFocus()?.let(list::findContainingViewHolder)
                ?.bindingAdapterPosition?.let(adapter::keyAt)
            if (offset > 0 && snapshot.rows.isEmpty()) {
                cachedOffset = (offset - DISPLAY_WINDOW).coerceAtLeast(0)
                renderCache(focusFirst = true, after = after)
                return@launch
            }
            val fallback = pendingReaderFocus
            pendingReaderFocus = null
            index = snapshot
            cachedHasMore = snapshot.hasMore
            show()
            if (query != null) renderSearchStatus(snapshot)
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

    private fun renderSearchStatus(snapshot: ListSnapshot) {
        val count = snapshot.rows.size
        searchStatus = when (val completion = searchCompletion) {
            SearchCompletion.Restored -> getString(R.string.search_restored_fmt, count)
            is SearchCompletion.Failed -> getString(R.string.search_cached_failure_fmt, getString(completion.reason), count)
            is SearchCompletion.Success -> when (completion.result.summary(snapshot.validity, snapshot.hasMore)) {
                MailboxSearchSummary.STALE -> getString(R.string.search_cached_failure_fmt,
                    getString(R.string.mailbox_changed_refresh), count)
                MailboxSearchSummary.PARTIAL -> getString(R.string.search_incomplete_fmt, count)
                MailboxSearchSummary.CAPPED -> getString(R.string.search_limited_fmt, count)
                MailboxSearchSummary.COMPLETE -> getString(R.string.search_done_fmt, count)
            }
            null -> searchStatus
        }
        if (t9.isEmpty()) searchStatus?.let(::showStatus)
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

    override fun focusedOkActivation(view: View?): OkActivation {
        if (!::list.isInitialized || view == null || list.findContainingItemView(view) == null)
            return super.focusedOkActivation(view)
        val holder = list.findContainingViewHolder(view) as? MessageAdapter.Holder
        val token = holder?.let(adapter::boundActivation)
        return OkActivation(token, allowed = token != null)
    }

    override fun onDestroy() {
        if (::list.isInitialized && list.viewTreeObserver.isAlive)
            list.viewTreeObserver.removeOnGlobalFocusChangeListener(inboxFocusChanges)
        super.onDestroy()
    }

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
                        flagged = g.any { it.flagged },
                        replied = g.any { it.replied }, forwarded = g.any { it.forwarded }
                    )
                }
            }
        }
        if (inThread != null || !Settings.threaded(this) || searchQuery != null) threadOf = emptyMap()
        val conversationKeys = threadOf.mapValues { (_, members) ->
            MessageAdapter.MessageKey.of(members.minBy { it.uid })
        }
        val sel = selected
        val marked = if (sel == null) emptySet() else rows
            .filter { row -> membersOf(row).all { it in sel } }.map { it.uid }.toSet()
        adapter.submit(
            if (sel == null) rows
            else rows.map { r ->
                val on = r.uid in marked
                r.copy(subject = getString(if (on) R.string.select_on_fmt else R.string.select_off_fmt, r.subject))
            },
            conversationKeys = conversationKeys,
            conversationMembers = threadOf.filterValues { it.size > 1 }.mapValues { (_, members) ->
                members.map(MessageAdapter.MessageKey::of)
            },
            scope = when {
                sel != null -> InboxActivationScope.SELECTION
                inThread != null -> InboxActivationScope.CONVERSATION
                searchQuery != null -> InboxActivationScope.SEARCH
                else -> InboxActivationScope.MAILBOX
            },
            markedRows = marked
        )
        updateLoadOlderVisibility()
        if (digits.isNotEmpty()) {
            showStatus(
                if (rows.isEmpty()) getString(R.string.t9_none_fmt, digits)
                else getString(R.string.t9_status_fmt, digits, rows.size)
            )
        } else renderOlderStatus()
    }

    override val okClicksOnRelease = true

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (!com.shomer.email.dpad.isOk(event.keyCode)) cancelOkActivation()
            navigationRevision++
            if (event.repeatCount == 0) cancelOwnedRequests()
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
        if (!::adapter.isInitialized) return super.onKeyDown(keyCode, event)
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 && event.repeatCount == 0) {
            if (t9.length < MAX_FILTER) t9.append('0' + (keyCode - KeyEvent.KEYCODE_0))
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
        if (t9.isEmpty() && !renderOlderStatus()) searchStatus?.let(::showStatus) ?: hideStatus()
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

    private fun inOlderMailboxView() =
        searchQuery == null && openThread == null && selected == null && t9.isEmpty()

    /** Paging owns only its own status label, never a search, T9 or folder picker label. */
    private fun renderOlderStatus(): Boolean {
        val message = when (val view = OlderMailboxPage.present(olderFeedback,
            inOlderMailboxView() && !folderLoading, adapter.itemCount > 0)) {
            OlderMailboxPage.Presentation.Hidden -> null
            OlderMailboxPage.Presentation.Loading -> getString(R.string.list_loading_older)
            is OlderMailboxPage.Presentation.Failed -> getString(
                if (view.showingSaved) R.string.list_older_cached_failure_fmt else R.string.list_older_failure_fmt,
                getString(view.reason))
        }
        if (message == null) {
            if (shownOlderText != null && status.text.toString() == shownOlderText) status.visibility = View.GONE
            shownOlderText = null
        } else {
            showStatus(message)
            shownOlderText = message
        }
        return message != null
    }

    private fun clearOlderFeedback() {
        olderFeedback = OlderMailboxPage.Feedback.Idle
        renderOlderStatus()
    }

    private class InvalidOlderBoundary : Exception()

    private fun olderFailure(error: Throwable) {
        if (error is ImapService.MailboxChanged) {
            // Keep the last verified cursor, but quarantine it until an explicit
            // Load older / Refresh has established the current mailbox window.
            windowLoaded = false
        }
        val reason = if (error is InvalidOlderBoundary) R.string.mail_sync_server else syncFailure(error)
        olderFeedback = OlderMailboxPage.Feedback.Failed(reason)
        updateLoadOlderVisibility()
        renderOlderStatus()
    }

    /** Searching is not mailbox paging. Hide the ordinary page control there. */
    private fun updateLoadOlderVisibility() {
        loadOlder.visibility = if (inOlderMailboxView() &&
            (cachedHasMore || !windowLoaded || beforeUid != null) &&
            (adapter.itemCount > 0 || beforeUid != null)) View.VISIBLE else View.GONE
    }

    private fun refresh(silent: Boolean, forceServer: Boolean = false) {
        if (!::syncEntry.isInitialized || !engine.isCurrent(syncEntry)) return
        if (loading) {
            // A physical manual tap is a new freshness request, not silently
            // swallowed by an earlier periodic/head/paging operation.
            if (!silent) manualRefreshVisit = folderVisit
            else if (forceServer) forcedRefreshVisit = folderVisit
            return
        }
        val source = folder
        val visit = folderVisit
        val owner = syncEntry
        loading = true
        if (!silent) {
            if (!pendingLoadOlder) clearOlderFeedback()
            showStatus(getString(R.string.list_loading))
        }
        lifecycleScope.launch {
            val pageSize = Settings.pageSize(this@MessageListActivity)
            val result = runCatching { engine.head(owner, source, pageSize, manual = !silent, allowCached = !forceServer || source.equals("INBOX", true)) }
            if (visit != folderVisit || !engine.isCurrent(owner)) return@launch
            loading = false
            result.onSuccess { head ->
                if (!windowLoaded || windowValidity != head.uidValidity) beforeUid = head.nextBeforeUid
                windowLoaded = true
                windowValidity = head.uidValidity
                if (head.fetchedPage != null) withContext(Dispatchers.IO) {
                    if (engine.isCurrent(owner))
                        Settings.setLastRefresh(applicationContext, owner.account.id, source)
                }
                if (visit != folderVisit || !engine.isCurrent(owner)) return@onSuccess
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) inboxOnScreen()
                renderCache(focusFirst = false) {
                    if (!loading && inOlderMailboxView() && !folderLoading && !renderOlderStatus()) {
                        if (adapter.itemCount == 0) showStatus(getString(R.string.list_empty)) else hideStatus()
                    }
                }
                head.fetchedPage?.let { startPrefetch(owner, source, it) }
                if (pendingLoadOlder) {
                    pendingLoadOlder = false
                    if (inOlderMailboxView() && !folderLoading) loadOlderPage()
                    else clearOlderFeedback()
                }
            }.onFailure {
                if (it is CancellationException) throw it
                val requestedOlder = pendingLoadOlder
                pendingLoadOlder = false
                if (requestedOlder) olderFailure(it)
                else if (inOlderMailboxView() && !folderLoading && !renderOlderStatus()) {
                    val reason = getString(syncFailure(it))
                    showStatus(if (adapter.itemCount > 0) getString(R.string.list_cached_failure_fmt, reason) else reason)
                }
            }
            runPendingManual(visit)
        }
    }

    private fun runPendingManual(visit: Long) {
        if (loading || visit != folderVisit) return
        if (manualRefreshVisit == visit) {
            manualRefreshVisit = null
            forcedRefreshVisit = null // explicit request also covers a pending signal
            refresh(silent = false)
        } else if (forcedRefreshVisit == visit) {
            forcedRefreshVisit = null
            // Re-evaluate durable dirty proof: the just-finished joined head
            // may already cover the signal. No unconditional second socket.
            refresh(silent = true)
        }
    }

    private fun cachePage(activeAccount: MailAccount, source: String, page: ImapService.Page) {
        if (AccountRemoval.withCurrentAccount(this, activeAccount) {
            db.cachePage(activeAccount.id, source, page)
        } != true) throw ImapService.MailboxChanged()
    }

    private fun checkOlderPage(request: OlderMailboxPage.Request, page: ImapService.Page, currentGeneration: Long) {
        when (request.verify(page.uidValidity, currentGeneration, page.nextBeforeUid)) {
            OlderMailboxPage.Verdict.MAILBOX_CHANGED -> throw ImapService.MailboxChanged()
            OlderMailboxPage.Verdict.INVALID_BOUNDARY -> throw InvalidOlderBoundary()
            OlderMailboxPage.Verdict.ACCEPT -> Unit
        }
    }

    private fun loadOlderPage() {
        if (!inOlderMailboxView() || folderLoading) return
        cancelOwnedRequests()
        // Never move the viewport or start a second older fetch while a single
        // D-pad activation is in flight. A head refresh can service one request.
        if (olderFeedback is OlderMailboxPage.Feedback.Loading && loading) return
        val target = currentTarget()
        if (target.validity > 0L && target.validity == renderedValidity && cachedHasMore && cachedOffset < 5000) {
            clearOlderFeedback()
            cachedOffset += DISPLAY_WINDOW
            renderCache(focusFirst = true)
            return
        }
        val visit = folderVisit
        val owner = syncEntry
        if (!engine.isCurrent(owner)) return
        if (!windowLoaded || windowValidity != target.validity) {
            pendingLoadOlder = true
            olderFeedback = OlderMailboxPage.Feedback.Loading
            renderOlderStatus()
            refresh(silent = true)
            return
        }
        val before = beforeUid ?: run { clearOlderFeedback(); return }
        if (loading) {
            pendingLoadOlder = true
            olderFeedback = OlderMailboxPage.Feedback.Loading
            renderOlderStatus()
            return
        }
        val request = OlderMailboxPage.Request(target.validity, before)
        loading = true
        olderFeedback = OlderMailboxPage.Feedback.Loading
        renderOlderStatus()
        lifecycleScope.launch {
            val pageSize = Settings.pageSize(this@MessageListActivity)
            val result = runCatching {
                val page = engine.older(owner, target.folder, target.validity, before, pageSize)
                val currentGeneration = engine.cachedMailboxValidity(owner, target.folder)
                checkOlderPage(request, page, currentGeneration)
                page
            }
            if (visit != folderVisit || !engine.isCurrent(owner) || folder != target.folder) return@launch
            loading = false
            result.onSuccess { page ->
                beforeUid = page.nextBeforeUid
                windowLoaded = true
                windowValidity = page.uidValidity
                clearOlderFeedback()
                renderCache(focusFirst = false)
            }.onFailure {
                if (it is CancellationException) throw it
                olderFailure(it)
            }
            runPendingManual(visit)
        }
    }

    /** Low priority, small body admissions share the application coordinator with
     * actual reader opens; the visitor owns only future prefetch admissions. */
    private fun startPrefetch(owner: AccountDirectory.Entry, source: String, page: ImapService.Page) {
        if (prefetchJob?.isCompleted == false) return
        val cap = Settings.prefetchBodies(this).coerceIn(0, 25)
        if (cap == 0) return
        prefetchJob = lifecycleScope.launch {
            try { engine.prefetch(owner, source, page, cap) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* prefetch is optional */ }
        }
    }

    private fun openMessage(position: Int) {
        if (!::syncEntry.isInitialized || !engine.isCurrent(syncEntry)) return
        cancelOwnedRequests()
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
        val first = (position - 32).coerceAtLeast(0)
        val last = (position + 33).coerceAtMost(adapter.itemCount)
        val shortWindow = LongArray(last - first) { adapter.getItem(first + it)!!.uid }
        reader.launch(
            Intent(this, ReadActivity::class.java)
                .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, account.id)
                .putExtra(ReadActivity.EXTRA_FOLDER, msg.folder)
                .putExtra(ReadActivity.EXTRA_UID_VALIDITY, msg.uidValidity)
                .putExtra(ReadActivity.EXTRA_MAILBOX_REVISION, syncEntry.mailboxRevision)
                .putExtra(ReadActivity.EXTRA_UIDS, shortWindow)
                .putExtra(ReadActivity.EXTRA_INDEX, position - first)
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
        cancelOwnedRequests()
        startActivity(
            Intent(this, ComposeActivity::class.java)
                .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, account.id)
        )
    }

    // ---- Drafts and Outbox ----

    private fun pendingLabel(p: MailDb.Pending): String = pendingLabel(p.subject.take(120), p.to.take(160))

    private fun pendingLabel(subject: String, recipients: String): String {
        val subj = subject.ifBlank { getString(R.string.pending_no_subject) }
        val to = recipients.ifBlank { getString(R.string.draft_no_to) }
        return "$subj\n$to"
    }

    private val pendingPageSize = 24
    private var pendingDraftRequest = 0L
    private val pendingExport = PendingMailExport(this) {
        if (::account.isInitialized) account.id else null
    }

    private fun draftsList(before: Pair<Long, Long>? = null, recoveryOffset: Int = 0) {
        val activeAccount = account
        val request = ++pendingDraftRequest
        lifecycleScope.launch {
            val (draftPage, recent) = withContext(Dispatchers.IO) {
                val drafts = if (shouldReadSavedDrafts(recoveryOffset))
                    db.pendingLabels(PendingMail.DRAFTS, activeAccount.id, pendingPageSize + 1, before)
                else emptyList()
                val recovery = if (before == null) ComposerJournal(this@MessageListActivity).entries(activeAccount.id)
                    .filterNot { db.hasFinishedComposer(it.key) }.drop(recoveryOffset).take(pendingPageSize + 1).toList()
                    else emptyList()
                drafts to recovery
            }
            repeat(8) { if (request == pendingDraftRequest && !hasWindowFocus()) delay(25) }
            if (request != pendingDraftRequest || account != activeAccount ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing || !hasWindowFocus()) return@launch
            if (draftPage.isEmpty() && recent.isEmpty()) {
                Toast.makeText(this@MessageListActivity, R.string.drafts_none, Toast.LENGTH_LONG).show()
                return@launch
            }
            val entries = ArrayList<Pair<String, () -> Unit>>()
            val recoveries = recent.take(pendingPageSize)
            for (recovery in recoveries) {
                entries += getString(R.string.draft_recovered_fmt, pendingLabel(recovery.draft)) to {
                    showRecoveredDraftActions(recovery)
                }
            }
            if (recent.size > pendingPageSize) entries += getString(R.string.pending_more_recovered) to {
                draftsList(recoveryOffset = recoveryOffset + recoveries.size)
            }
            val drafts = draftPage.take(pendingPageSize)
            for (draft in drafts) entries += pendingLabel(draft.subject, draft.to) to {
                if (draft.tooLarge) pendingExport.offer(PendingMail.DRAFTS, account.id, draft.id, draft.updatedMillis) else
                    AlertDialog.Builder(this@MessageListActivity).setTitle(pendingLabel(draft.subject, draft.to))
                        .setItems(arrayOf(getString(R.string.draft_edit), getString(R.string.draft_delete))) { _, w ->
                            if (w == 0) openDraft(draft.id, draft.updatedMillis)
                            else AlertDialog.Builder(this@MessageListActivity).setMessage(R.string.draft_delete_confirm)
                                .setPositiveButton(android.R.string.ok) { _, _ ->
                                    lifecycleScope.launch {
                                        val discarded = withContext(Dispatchers.IO) {
                                            db.pending(PendingMail.DRAFTS, draft.id)?.takeIf {
                                                it.accountId == account.id && it.updatedMillis == draft.updatedMillis
                                            }?.let { PendingMail.discardDraft(this@MessageListActivity, it) } == true
                                        }
                                        if (!discarded) draftChanged()
                                    }
                                }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
                        }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
            }
            if (draftPage.size > pendingPageSize) entries += getString(R.string.pending_more) to {
                drafts.last().let { draftsList(it.updatedMillis to it.id) }
            }
            AlertDialog.Builder(this@MessageListActivity).setTitle(R.string.drafts_title)
                .setItems(entries.map { it.first }.toTypedArray()) { _, chosen -> entries[chosen].second() }
                .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
                .window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }

    private fun draftChanged() {
        Toast.makeText(this, R.string.draft_changed_refresh, Toast.LENGTH_SHORT).show()
    }

    private fun showRecoveredDraftActions(recovery: ComposerJournal.Edit) {
        AlertDialog.Builder(this)
            .setTitle(pendingLabel(recovery.draft))
            .setItems(arrayOf(getString(R.string.draft_edit), getString(R.string.draft_discard))) { _, action ->
                if (action == 0) startActivity(Intent(this, ComposeActivity::class.java)
                    .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, account.id)
                    .putExtra(ComposeActivity.EXTRA_RECOVERY_ID, recovery.key))
                else AlertDialog.Builder(this).setMessage(R.string.draft_delete_confirm)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        lifecycleScope.launch {
                            val discarded = withContext(Dispatchers.IO) {
                                val journal = ComposerJournal(this@MessageListActivity)
                                val recorded = journal.get(recovery.key)
                                if (com.shomer.email.mail.ComposerDraftSave.active(recovery.key) == null &&
                                    recorded?.draft?.copy(updatedMillis = 0) == recovery.draft.copy(updatedMillis = 0)) {
                                    journal.remove(recovery.key)
                                    true
                                } else false
                            }
                            if (!discarded) draftChanged()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
            }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
    }

    private fun openDraft(id: Long, expectedRevision: Long? = null) {
        val request = ++pendingDraftRequest
        lifecycleScope.launch {
            val row = withContext(Dispatchers.IO) { db.pending(PendingMail.DRAFTS, id) }
            repeat(8) { if (request == pendingDraftRequest && !hasWindowFocus()) delay(25) }
            if (request != pendingDraftRequest || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                isFinishing || !hasWindowFocus()) return@launch
            if (row == null || row.accountId != account.id || expectedRevision != null &&
                row.updatedMillis != expectedRevision) { draftChanged(); return@launch }
            if (row.tooLarge) {
                pendingExport.offer(PendingMail.DRAFTS, account.id, row.id, row.updatedMillis)
                return@launch
            }
            startActivity(Intent(this@MessageListActivity, ComposeActivity::class.java)
                .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, row.accountId)
                .putExtra(ComposeActivity.EXTRA_DRAFT_ID, id)
                .putExtra(ComposeActivity.EXTRA_DRAFT_REVISION, row.updatedMillis)
                .putExtra(ComposeActivity.EXTRA_NO_SIGNATURE, true))
        }
    }

    private fun outboxState(attempts: Int, lastError: String = "", routeProblem: Int? = null): String = when {
        attempts == OutboxState.UNCERTAIN -> getString(R.string.outbox_uncertain) +
            lastError.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
        attempts == OutboxState.MANUAL_RETRY -> getString(R.string.outbox_manual_retry_waiting)
        attempts == OutboxState.ACCEPTED -> getString(R.string.outbox_accepted) +
            lastError.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
        attempts < 0 -> getString(R.string.outbox_sending)
        routeProblem != null -> getString(routeProblem)
        attempts >= OutboxState.LIMIT -> getString(R.string.outbox_stuck_fmt, lastError)
        attempts > 0 -> getString(R.string.outbox_retry_status_fmt, lastError)
        else -> getString(R.string.outbox_waiting)
    }

    private fun routeProblem(route: String, current: String?, tooLarge: Boolean): Int? = when {
        tooLarge -> R.string.pending_mail_too_large
        route.isBlank() -> R.string.outbox_error_route_legacy
        current == null -> R.string.outbox_error_account
        !SmtpRoute.matches(route, current) -> R.string.outbox_error_route_changed
        else -> null
    }

    private fun outboxList(before: Pair<Long, Long>? = null) {
        val owner = syncEntry
        val visit = folderVisit
        val request = ++pendingDraftRequest
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { db.pendingLabels(PendingMail.OUTBOX, owner.account.id, pendingPageSize + 1, before) to
                    AccountStore.get(applicationContext, owner.account.id) }
            }
            fun stillCurrent() = request == pendingDraftRequest && visit == folderVisit &&
                owner == syncEntry && engine.isCurrent(owner) && !isFinishing &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            repeat(8) { if (stillCurrent() && !hasWindowFocus()) delay(25) }
            if (!stillCurrent() || !hasWindowFocus()) return@launch
            val (page, live) = result.getOrElse {
                Toast.makeText(this@MessageListActivity, R.string.account_store_unavailable, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (page.isEmpty()) {
                Toast.makeText(this@MessageListActivity, getString(R.string.outbox_none_fmt, account.email), Toast.LENGTH_LONG).show()
                return@launch
            }
            val out = page.take(pendingPageSize)
            val current = live?.let(SmtpRoute::from)
            val sender = live?.email ?: account.email
            val entries = ArrayList<Pair<String, () -> Unit>>()
            val sendable = out.filter {
                OutboxState.unsent(it.attempts) && routeProblem(it.smtpRoute, current, it.tooLarge) == null
            }
            for (item in out) {
                entries += (pendingLabel(item.subject, item.to) + "\n" +
                    getString(R.string.outbox_from_fmt, sender) + "\n" +
                    outboxState(item.attempts, item.lastError, routeProblem(item.smtpRoute, current, item.tooLarge))) to
                    { openOutboxItem(item.id) }
            }
            if (sendable.isNotEmpty()) {
                val label = if (before == null && page.size <= pendingPageSize)
                    R.string.outbox_send_all_fmt else R.string.outbox_send_page_fmt
                entries += getString(label, sendable.size) to { sendOutboxNow(sendable) }
            }
            if (page.size > pendingPageSize) entries += getString(R.string.pending_more) to {
                out.last().let { outboxList(it.updatedMillis to it.id) }
            }
            AlertDialog.Builder(this@MessageListActivity).setTitle(getString(R.string.outbox_title_fmt, sender))
                .setItems(entries.map { it.first }.toTypedArray()) { _, chosen -> if (stillCurrent()) entries[chosen].second() }
                .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
                .window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }


    private fun openOutboxItem(id: Long) {
        val p = db.pending(PendingMail.OUTBOX, id)?.takeIf { it.accountId == account.id }
        if (p == null) { outboxChanged(); return }
        if (p.tooLarge) {
            pendingExport.offer(PendingMail.OUTBOX, account.id, p.id, p.updatedMillis)
            return
        }
        val route = runCatching { AccountStore.get(this, account.id)?.let(SmtpRoute::from) }
        // Account/route failure must not prevent reading local original text.
        val problem = if (route.isFailure) R.string.account_store_unavailable
            else routeProblem(p.smtpRoute, route.getOrNull(), p.tooLarge)
        val entries = ArrayList<Pair<String, () -> Unit>>()
        entries += getString(R.string.outbox_view) to { viewOutbox(p) }
        entries += getString(R.string.outbox_export_text) to {
            if (isCurrentOutboxAccount(p)) pendingExport.offer(PendingMail.OUTBOX, p.accountId, p.id,
                p.updatedMillis, allowNormal = true) else outboxChanged()
        }
        when {
            p.attempts == OutboxState.UNCERTAIN -> {
                if (problem == null) entries += getString(R.string.outbox_retry_anyway) to { confirmUncertainRetry(p) }
                entries += getString(R.string.outbox_remove_record) to { confirmOutboxRemove(p) }
            }
            p.attempts == OutboxState.MANUAL_RETRY -> {
                entries += getString(R.string.outbox_cancel_manual_retry) to {
                    if (!db.cancelUncertainRetry(p)) outboxChanged()
                    else Toast.makeText(this, R.string.outbox_manual_retry_canceled, Toast.LENGTH_SHORT).show()
                }
            }
            !OutboxState.unsent(p.attempts) -> Unit
            problem != null -> {
                entries += getString(R.string.outbox_edit) to { outboxEdit(p) }
                entries += getString(R.string.outbox_delete) to { confirmOutboxRemove(p) }
            }
            else -> {
                entries += getString(R.string.outbox_send_now) to {
                    sendOutboxNow(listOf(MailDb.PendingLabel(p.id, p.accountId, "", "", p.attempts,
                        p.lastError, p.smtpRoute, p.tooLarge, p.updatedMillis)))
                }
                entries += getString(R.string.outbox_edit) to { outboxEdit(p) }
                entries += getString(R.string.outbox_delete) to { confirmOutboxRemove(p) }
            }
        }
        val state = outboxState(p.attempts, p.lastError, problem)
        val status = if (p.attempts == OutboxState.UNCERTAIN && problem != null)
            "$state\n${getString(problem)}" else state
        AlertDialog.Builder(this).setTitle(pendingLabel(p) + "\n" + status)
            .setItems(entries.map { it.first }.toTypedArray()) { _, w ->
                if (isCurrentOutboxAccount(p)) entries[w].second() else outboxChanged()
            }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
    }

    private fun isCurrentOutboxAccount(p: MailDb.Pending) =
        ::account.isInitialized && ::syncEntry.isInitialized && account.id == p.accountId &&
            engine.isCurrent(syncEntry) && !isFinishing

    private fun viewOutbox(expected: MailDb.Pending) {
        val live = db.pending(PendingMail.OUTBOX, expected.id)
        if (!isCurrentOutboxAccount(expected) || live == null || live.accountId != expected.accountId ||
            live.updatedMillis != expected.updatedMillis || live.tooLarge) { outboxChanged(); return }
        val content = buildString {
            append(getString(R.string.outbox_view_to, live.to)).append('\n')
            if (live.cc.isNotBlank()) append(getString(R.string.outbox_view_cc, live.cc)).append('\n')
            append(getString(R.string.outbox_view_subject, live.subject)).append("\n\n")
            append(live.body)
            if (live.files.isNotEmpty()) {
                append("\n\n").append(getString(R.string.outbox_view_attachments))
                live.files.forEach { append('\n').append(it.name) }
            }
        }
        val body = TextView(this).apply {
            text = content
            textSize = 15f
            setPadding(12, 8, 12, 8)
        }
        val scroll = android.widget.ScrollView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            addView(body)
        }
        val viewer = AlertDialog.Builder(this).setTitle(R.string.outbox_view).setView(scroll)
            .setPositiveButton(R.string.outbox_copy_body) { _, _ ->
                if (!isCurrentOutboxAccount(expected)) { outboxChanged(); return@setPositiveButton }
                val copied = runCatching {
                    val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("D-Mail", live.body))
                }.isSuccess
                Toast.makeText(this, if (copied) R.string.outbox_body_copied else R.string.outbox_copy_failed,
                    Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
        viewer.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
        scroll.requestFocus()
    }

    private fun confirmUncertainRetry(expected: MailDb.Pending) {
        val confirm = AlertDialog.Builder(this).setTitle(R.string.outbox_retry_anyway)
            .setMessage(R.string.outbox_retry_anyway_confirm)
            .setPositiveButton(R.string.outbox_retry_anyway) { _, _ ->
                if (!isCurrentOutboxAccount(expected)) { outboxChanged(); return@setPositiveButton }
                lifecycleScope.launch {
                    val armed = withContext(Dispatchers.IO) {
                        runCatching { PendingMail.retryUncertain(this@MessageListActivity, expected) }.getOrDefault(false)
                    }
                    if (!isCurrentOutboxAccount(expected)) return@launch
                    if (!armed) { outboxChanged(); return@launch }
                    Toast.makeText(this@MessageListActivity, R.string.outbox_manual_retry_waiting,
                        Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
        // The explicitly destructive/duplicate-risk button is never the default.
        confirm.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).apply {
            isFocusableInTouchMode = true
            requestFocus()
        }
    }

    private fun outboxEdit(expected: MailDb.Pending) {
        if (!isCurrentOutboxAccount(expected)) { outboxChanged(); return }
        val draftId = runCatching { db.editOutbox(expected.id, expected) }.getOrNull()
        if (draftId == null) outboxChanged()
        else {
            PendingMail.mimeFile(this, expected.id).delete()
            openDraft(draftId)
        }
    }

    private fun confirmOutboxRemove(expected: MailDb.Pending) {
        val uncertain = expected.attempts == OutboxState.UNCERTAIN
        AlertDialog.Builder(this)
            .setMessage(if (uncertain) R.string.outbox_remove_uncertain_confirm else R.string.outbox_delete_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val p = db.pending(PendingMail.OUTBOX, expected.id)
                val allowed = if (uncertain) p?.attempts == OutboxState.UNCERTAIN
                    else p != null && OutboxState.unsent(p.attempts)
                if (!isCurrentOutboxAccount(expected) || p == null || p != expected || p.tooLarge || !allowed ||
                    !db.removeOutbox(p.id, p.attempts, p.updatedMillis, p.accountId)) outboxChanged()
                else {
                    PendingMail.mimeFile(this, p.id).delete()
                    runCatching { PendingMail.deleteFiles(this, p) }
                }
            }
            .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
    }

    private fun outboxChanged() =
        Toast.makeText(this, R.string.outbox_changed, Toast.LENGTH_SHORT).show()

    private fun sendOutboxNow(items: List<MailDb.PendingLabel>) {
        val current = runCatching { AccountStore.get(this, account.id)?.let(SmtpRoute::from) }.getOrElse {
            Toast.makeText(this, R.string.account_store_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        var scheduled = false
        items.forEach { p ->
            if (p.accountId == account.id && routeProblem(p.smtpRoute, current, p.tooLarge) == null &&
                OutboxState.unsent(p.attempts) && db.compareOutbox(p.id, p.attempts, 0)) {
                val result = runCatching { PendingMail.scheduleOutboxItem(this, p.id, now = true) }
                if (result.isSuccess) scheduled = true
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

    private data class FolderChoiceOwner(val account: MailAccount, val visit: Long, val request: Long)

    private fun sameFolderChoice(owner: FolderChoiceOwner) =
        owner.visit == folderVisit && owner.request == folderRequest && owner.account == account

    private fun ownsFolderChoices(owner: FolderChoiceOwner): Boolean = sameFolderChoice(owner) && !isFinishing &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        ::syncEntry.isInitialized && owner.account == syncEntry.account && engine.isCurrent(syncEntry)

    private fun cachedFolderChoices(raw: String?): FolderChoiceCache.Snapshot? {
        if (raw == null || raw.length > FolderChoiceCache.MAX_PREFERENCE_CHARS) return null
        return runCatching {
            // Older versions wrote bare arrays even for incomplete responses;
            // keep their exact names available, but not as a verified complete list.
            val (array, limited) = if (raw.startsWith("[")) JSONArray(raw) to true else {
                val record = JSONObject(raw)
                record.getJSONArray("names") to record.optBoolean("limited", true)
            }
            val names = List(minOf(array.length(), FolderChoiceCache.MAX_NAMES)) { index ->
                array.opt(index) as? String ?: ""
            }
            FolderChoiceCache.bound(names, limited || array.length() > FolderChoiceCache.MAX_NAMES)
                .takeIf { it.names.isNotEmpty() }
        }.getOrNull()
    }

    private fun pickFolder(forceRefresh: Boolean = false) {
        cancelOwnedRequests()
        val owner = FolderChoiceOwner(account, folderVisit, ++folderRequest)
        if (!ownsFolderChoices(owner)) return
        val prefs = getSharedPreferences("imap_folder_choices", MODE_PRIVATE)
        val cached = cachedFolderChoices(prefs.getString(owner.account.id, null))
        if (cached != null && !forceRefresh) {
            showFolderChoices(owner, cached, cachedOnly = true)
            return
        }
        folderLoading = true
        showStatus(getString(R.string.folders_loading))
        lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) {
                runCatching { ImapService(owner.account).folderListing() }
                    .onFailure { if (it is CancellationException) throw it }.getOrNull()
            }
            if (!sameFolderChoice(owner)) return@launch
            folderLoading = false
            if (status.text == getString(R.string.folders_loading)) hideStatus()
            if (!ownsFolderChoices(owner)) return@launch
            val fresh = folders?.let { FolderChoiceCache.bound(it.names, it.incomplete) }
            val result = FolderChoiceCache.refresh(cached, fresh)
            result.replacement?.let { replacement ->
                val record = JSONObject().put("names", JSONArray(replacement.names))
                    .put("limited", replacement.limited).toString()
                if (record.length <= FolderChoiceCache.MAX_PREFERENCE_CHARS) {
                    runCatching { AccountRemoval.withCurrentAccount(this@MessageListActivity, owner.account) {
                        prefs.edit().putString(owner.account.id, record).apply()
                    } }
                }
            }
            if (!hasWindowFocus() || !ownsFolderChoices(owner)) return@launch
            val choices = result.choices
            if (choices == null) Toast.makeText(this@MessageListActivity, R.string.folders_error, Toast.LENGTH_SHORT).show()
            else {
                if (result.savedOnly)
                    Toast.makeText(this@MessageListActivity, R.string.folders_cached_notice, Toast.LENGTH_SHORT).show()
                showFolderChoices(owner, choices, result.savedOnly)
            }
        }
    }

    private fun showFolderChoices(owner: FolderChoiceOwner, choices: FolderChoiceCache.Snapshot, cachedOnly: Boolean) {
        if (!ownsFolderChoices(owner)) return
        val folders = choices.names.sortedWith(compareBy<String> {
            when (it.lowercase(java.util.Locale.ROOT)) {
                "inbox" -> 0; "sent", "sent mail", "sent items" -> 1; "drafts", "draft" -> 2
                "archive", "all mail" -> 3; "trash", "deleted items" -> 4
                else -> 5
            }
        }.thenBy { it.lowercase(java.util.Locale.ROOT) })
        val selectedFolder = folders.indexOf(folder)
        val dialog = AlertDialog.Builder(this)
            .setTitle(when {
                choices.limited -> R.string.mailbox_folders_limited
                cachedOnly -> R.string.mailbox_folders_cached
                else -> R.string.folders_title
            })
            .setSingleChoiceItems(folders.toTypedArray(), selectedFolder) { d, which ->
                d.dismiss()
                if (!ownsFolderChoices(owner)) return@setSingleChoiceItems
                val chosen = folders.getOrNull(which) ?: return@setSingleChoiceItems
                if (chosen == folder) return@setSingleChoiceItems
                cancelOwnedRequests()
                prefetchJob?.cancel()
                cachedOffset = 0
                cachedHasMore = false
                folder = chosen
                pendingReaderFocus = null
                conversationReturn = null
                ++folderVisit
                manualRefreshVisit = null
                forcedRefreshVisit = null
                ++searchRevision
                pendingLoadOlder = false
                clearOlderFeedback()
                loading = false
                selected = null
                selectionTarget = null
                t9.setLength(0)
                normalSoftKeys()
                openThread = null
                searchQuery = null
                searchStatus = null
                searchReturn = null
                searchCompletion = null
                searchServerValidity = 0L
                searchServerUids = emptySet()
                windowLoaded = false
                beforeUid = null
                // Don't briefly show the previous folder’s rows during an async read.
                index = ListSnapshot(0L, emptyList(), emptyList())
                show()
                updateTitle()
                renderCache(focusFirst = true)
                autoOpen()
                inboxOnScreen()
            }
            .setNegativeButton(android.R.string.cancel, null)
        if (cachedOnly || choices.limited) dialog.setNeutralButton(R.string.folders_refresh_choices) { _, _ ->
            // Give the dialog time to return its window focus to this activity,
            // without transferring the refresh to a later account/folder visit.
            list.post { if (ownsFolderChoices(owner)) pickFolder(forceRefresh = true) }
        }
        val shown = dialog.showWithSoftKeys()
        shown.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
        shown.listView?.requestFocus()
        if (selectedFolder >= 0) shown.listView?.setSelection(selectedFolder)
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
            dialog.showWithSoftKeys()
        }
    }

    private val contactsPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!::adapter.isInitialized || isFinishing) return@registerForActivityResult
        if (granted) adapter.notifyDataSetChanged()
        else Toast.makeText(this, R.string.contacts_photos_permission_off, Toast.LENGTH_LONG).show()
    }

    private fun moreMenu() {
        cancelOwnedRequests()
        if (selected != null) { bulkActions(); return }
        val owner = syncEntry
        val visit = folderVisit
        val target = currentTarget()
        val key = list.findFocus()?.let(list::findContainingViewHolder)?.bindingAdapterPosition?.let(adapter::keyAt)
        fun focusedPosition(): Int? = key?.let { wanted ->
            (0 until adapter.itemCount).firstOrNull { adapter.keyAt(it) == wanted }
        }
        val entries = ArrayList<Pair<String, () -> Unit>>()
        entries += getString(R.string.list_refresh) to { refreshFromMenu() }
        entries += getString(R.string.list_folders) to { pickFolder() }
        entries += getString(R.string.menu_search) to { searchDialog() }
        if (selected == null && key != null) {
            entries += getString(R.string.mailbox_row_actions) to {
                focusedPosition()?.let(::showActions) ?: actionError(ImapService.MailboxChanged())
            }
            entries += getString(R.string.action_select) to {
                val msg = focusedPosition()?.let(adapter::getItem)
                if (msg != null) startSelect(msg, membersOf(msg)) else actionError(ImapService.MailboxChanged())
            }
        }
        val markProgress = MailboxMarkRead.status(account.id, folder)
        if (markProgress?.running == true) {
            entries.add(getString(R.string.mark_read_background_running, markProgress.verified) to { showMarkReadProgress() })
        } else {
            entries.add(getString(R.string.menu_mark_all_read) to { markAllRead() })
            if (markProgress != null) entries.add(getString(R.string.mark_read_background_result) to { showMarkReadProgress() })
        }
        entries.add(getString(R.string.drafts_title) to { draftsList() })
        entries.add(getString(R.string.mailbox_outbox) to { outboxList() })
        entries.add(getString(R.string.menu_accounts) to {
            startActivity(Intent(this, AccountsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        })
        entries.add(getString(R.string.menu_settings) to {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        if (inOlderMailboxView() && loadOlder.visibility == View.VISIBLE)
            entries += getString(R.string.list_load_older) to { loadOlderPage() }
        if (searchQuery != null) entries.add(getString(R.string.menu_search_exit) to { exitSearch() })
        if (cachedOffset > 0 && searchQuery == null) entries.add(getString(R.string.mailbox_newest_window) to {
            cachedOffset = 0
            renderCache(focusFirst = true)
        })
        entries.add(getString(R.string.sent_copy_menu) to { showSentCopyStatus() })
        entries.add(getString(R.string.draft_sync_menu) to { PendingMail.showDraftSyncStatus(this, account.id) })
        entries.add(
            getString(if (Settings.threaded(this)) R.string.menu_threads_off else R.string.menu_threads_on) to {
                Settings.setThreaded(this, !Settings.threaded(this))
                openThread = null
                updateTitle()
                renderCache(focusFirst = true)
            }
        )
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_CONTACTS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            entries.add(getString(R.string.contacts_photos_permission) to {
                AlertDialog.Builder(this).setTitle(R.string.contacts_photos_permission)
                    .setMessage(R.string.contacts_photos_permission_reason)
                    .setPositiveButton(android.R.string.ok) { _, _ -> contactsPermission.launch(android.Manifest.permission.READ_CONTACTS) }
                    .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
            })
        }
        var chosen: Int? = null
        val dialog = AlertDialog.Builder(this).setTitle(R.string.list_soft_menu)
            .setItems(entries.map { it.first }.toTypedArray()) { _, which -> chosen = which }
            .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
        dialog.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.listView?.apply { requestFocus(); setSelection(0) }
        dialog.setOnDismissListener {
            val action = chosen?.let(entries::getOrNull)?.second ?: return@setOnDismissListener
            val revision = navigationRevision
            lifecycleScope.launch {
                fun current() = visit == folderVisit && revision == navigationRevision && target == currentTarget() &&
                    engine.isCurrent(owner) && owner == syncEntry &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing
                repeat(8) { if (current() && !hasWindowFocus()) delay(25) }
                if (current() && hasWindowFocus()) action()
            }
        }
    }

    // ---- Long-press message actions ----

    private fun showActions(position: Int) {
        cancelOwnedRequests()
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
                .showWithSoftKeys()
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
            .showWithSoftKeys()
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
        selectionSoftKeys()
    }

    private fun selectionSoftKeys() {
        setCenterHint(getString(R.string.mailbox_toggle))
        findViewById<Button>(R.id.composeButton).apply {
            setText(R.string.select_soft_done)
            setOnClickListener { endSelect() }
        }
        findViewById<Button>(R.id.moreButton).setText(R.string.select_actions)
        setSoftKeys(getString(R.string.select_soft_done), { endSelect() },
            getString(R.string.select_actions), { bulkActions() })
    }

    /** Soft keys (when enabled): most-used actions for this screen. */
    private fun normalSoftKeys() {
        setCenterHint(getString(R.string.structured_open))
        findViewById<Button>(R.id.composeButton).apply {
            setText(R.string.list_compose)
            setOnClickListener { compose() }
        }
        findViewById<Button>(R.id.moreButton).setText(R.string.list_soft_menu)
        setSoftKeys(getString(R.string.list_soft_menu), { listSoftMenu() },
            getString(R.string.list_compose), { compose() })
    }

    private fun listSoftMenu() = moreMenu()

    private fun endSelect() {
        selectionTarget = null
        selected = null
        status.visibility = View.GONE
        normalSoftKeys()
        updateTitle()
        show()
    }

    private fun bulkActions() {
        cancelOwnedRequests()
        val sel = selected?.toList() ?: return
        val source = selectionTarget ?: return
        if (source != currentTarget()) { endSelect(); actionError(ImapService.MailboxChanged()); return }
        if (sel.isEmpty()) {
            AlertDialog.Builder(this)
                .setMessage(R.string.select_none)
                .setPositiveButton(R.string.select_done) { _, _ -> endSelect() }
                .setNegativeButton(android.R.string.cancel, null)
                .showWithSoftKeys()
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
                    0, 1 -> applyAction(source, isBulk = true, onSuccess = { accountId ->
                        sel.forEach { db.setSeen(accountId, source.folder, it, which == 0, source.validity) }
                        if (which == 0) redactNotification(accountId, source, sel)
                    }) { it.setSeenBulk(sel, which == 0) }
                    2, 3 -> applyAction(source, isBulk = true, onSuccess = { accountId ->
                        sel.forEach { db.setFlagged(accountId, source.folder, it, which == 2, source.validity) }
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
            .showWithSoftKeys()
    }

    private var mutating = false

    /** Commit local effects only for the account and UID generation that owned the request.
     * Account replacement and ordinary mailbox cache updates share this short local gate. */
    private fun withMutationOwner(source: FolderTarget, activeAccount: MailAccount, commit: () -> Unit): Boolean =
        AccountRemoval.withCurrentAccount(this, activeAccount) {
            if (!MailboxMutationCompletion.sameGeneration(source.validity,
                    db.mailboxUidValidity(activeAccount.id, source.folder))) false
            else {
                commit()
                true
            }
        } == true

    private fun applyAction(
        source: FolderTarget, isBulk: Boolean = false, done: Int? = null,
        onSuccess: (String) -> Unit, action: (ImapService) -> Boolean
    ) {
        if (source.validity <= 0L || source != currentTarget()) { actionError(ImapService.MailboxChanged()); return }
        if (mutating || MailboxMarkRead.running(account.id, source.folder)) {
            Toast.makeText(this, R.string.mailbox_change_busy, Toast.LENGTH_SHORT).show()
            return
        }
        val activeAccount = account
        val visit = folderVisit
        mutating = true
        lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        if (!withMutationOwner(source, activeAccount) {}) throw ImapService.MailboxChanged()
                        val accepted = action(ImapService(activeAccount, source.folder, source.validity))
                        MailboxMutationCompletion.finish(accepted) {
                            withMutationOwner(source, activeAccount) { onSuccess(activeAccount.id) }
                        }
                    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                }
            } finally { mutating = false }
            if (source.folder != folder || visit != folderVisit || account != activeAccount) return@launch
            when (result.getOrNull()) {
                MailboxMutationCompletion.Outcome.CONFIRMED -> {
                    if (source != currentTarget()) {
                        actionError(MailboxChangeNeedsRefresh())
                        return@launch
                    }
                    if (isBulk && source == selectionTarget) endSelect()
                    renderCache(focusFirst = false)
                    if (done != null) Toast.makeText(this@MessageListActivity, done, Toast.LENGTH_SHORT).show()
                }
                MailboxMutationCompletion.Outcome.NEEDS_REFRESH -> actionError(MailboxChangeNeedsRefresh())
                else -> actionError(result.exceptionOrNull())
            }
        }
    }

    private fun showMarkReadProgress() {
        val progress = MailboxMarkRead.status(account.id, folder) ?: return
        val message = when {
            progress.running && progress.stopRequested -> getString(R.string.mark_read_background_stopping)
            progress.running -> getString(R.string.mark_read_background_running, progress.verified)
            progress.complete -> getString(R.string.mark_read_background_done, folder, progress.verified)
            else -> getString(R.string.mark_read_background_partial, folder, progress.verified)
        }
        val builder = AlertDialog.Builder(this).setTitle(R.string.menu_mark_all_read)
            .setMessage(message).setPositiveButton(android.R.string.ok, null)
        if (progress.running && !progress.stopRequested)
            builder.setNeutralButton(R.string.mark_read_background_stop) { _, _ ->
                // Do not stop a replacement operation admitted since the dialog opened.
                MailboxMarkRead.stop(progress.key.accountId, progress.key.folder, progress.token)
            }
        builder.showWithSoftKeys()
    }

    private fun markAllRead() {
        cancelOwnedRequests()
        val source = currentTarget()
        val visit = folderVisit
        val activeAccount = account
        if (MailboxMarkRead.running(activeAccount.id, source.folder)) { showMarkReadProgress(); return }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.menu_mark_all_read)
            .setMessage(getString(R.string.mailbox_confirm_mark_all, source.folder, activeAccount.email))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.menu_mark_all_read) { _, _ ->
                if (visit != folderVisit || source != currentTarget() || activeAccount != account || source.validity <= 0) {
                    actionError(ImapService.MailboxChanged())
                    return@setPositiveButton
                }
                if (mutating || !MailboxMarkRead.start(applicationContext, activeAccount, source.folder, source.validity)) {
                    Toast.makeText(this, R.string.mailbox_change_busy, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                Toast.makeText(this, R.string.mark_read_background_started, Toast.LENGTH_LONG).show()
            }.showWithSoftKeys()
        dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).apply {
            isFocusableInTouchMode = true
            requestFocus()
        }
    }

    private fun toggleSeen(msg: MailDb.CachedMessage, seen: Boolean) =
        applyAction(target(msg), onSuccess = { accountId ->
            db.setSeen(accountId, msg.folder, msg.uid, seen, msg.uidValidity)
            if (seen) redactNotification(accountId, target(msg), listOf(msg.uid))
        }) {
            it.setSeen(msg.uid, seen)
        }

    private fun toggleFlag(msg: MailDb.CachedMessage, flagged: Boolean) =
        applyAction(target(msg), onSuccess = { accountId ->
            db.setFlagged(accountId, msg.folder, msg.uid, flagged, msg.uidValidity)
        }) {
            it.setFlagged(msg.uid, flagged)
        }

    private var composeRequest = 0L
    private var composeLoading = false
    private var composeConfirm: AlertDialog? = null

    private fun cancelOwnedRequests() {
        ++composeRequest
        ++movePickerRequest
        ++pendingDraftRequest
        val confirm = composeConfirm
        composeConfirm = null
        confirm?.dismiss()
        cancelFolderRequest()
        if (composeLoading && ::status.isInitialized && status.text == getString(R.string.list_loading)) hideStatus()
        composeLoading = false
    }

    private fun withBody(
        source: MailDb.CachedMessage, replying: Boolean,
        block: suspend (MessageComposeActions.PreparedSource, () -> Boolean) -> AlertDialog?
    ) {
        if (source.folder != folder) return
        cancelOwnedRequests()
        val request = composeRequest
        val activeAccount = account
        val visit = folderVisit
        val loadingBody = MessageComposeActions.needsFetch(source, replying)
        composeLoading = loadingBody
        if (loadingBody) showStatus(getString(R.string.list_loading))
        fun current() = request == composeRequest && visit == folderVisit && account == activeAccount &&
            target(source) == currentTarget() && !isFinishing &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) {
                runCatching { MessageComposeActions.loadPreparedSource(this@MessageListActivity, db, activeAccount, source, replying) }.getOrNull()
            }
            // A click started in a just-dismissed dialog can return before the Inbox regains focus.
            repeat(8) { if (current() && !hasWindowFocus()) delay(25) }
            if (!current() || !hasWindowFocus()) return@launch
            composeLoading = false
            if (loadingBody) hideStatus()
            if (message == null) {
                MessageComposeActions.unavailable(this@MessageListActivity)
            } else {
                composeConfirm = block(message, ::current)?.also { confirm ->
                    confirm.setOnDismissListener { if (composeConfirm === confirm) composeConfirm = null }
                }
            }
        }
    }

    private fun replyTo(source: MailDb.CachedMessage, all: Boolean = false) {
        withBody(source, replying = true) { message, valid -> MessageComposeActions.reply(this, account, message, all, valid) }
    }

    private fun forward(source: MailDb.CachedMessage) {
        withBody(source, replying = false) { message, valid -> MessageComposeActions.forward(this, account, message, valid) }
    }

    private var movePickerRequest = 0L

    private fun moveDialog(source: FolderTarget, uids: List<Long>, bulk: Boolean = false) {
        cancelOwnedRequests()
        val request = movePickerRequest
        val visit = folderVisit
        val nav = navigationRevision
        lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) { runCatching { service(source).folderListing() }.getOrNull() }
            repeat(8) {
                if (request == movePickerRequest && visit == folderVisit && !hasWindowFocus()) delay(25)
            }
            if (!isCurrentMovePicker(request, visit, nav, source)) return@launch
            val targets = folders?.names?.filter { it != source.folder }
            if (targets.isNullOrEmpty()) {
                Toast.makeText(this@MessageListActivity, R.string.folders_error, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val title = if (folders?.incomplete == true) R.string.mailbox_move_limited else R.string.action_move
            AlertDialog.Builder(this@MessageListActivity).setTitle(title)
                .setItems(targets.toTypedArray()) { _, index ->
                    if (request == movePickerRequest && visit == folderVisit && source == currentTarget())
                        moveTo(source, uids, targets[index], bulk)
                    else actionError(ImapService.MailboxChanged())
                }
                .setNegativeButton(android.R.string.cancel, null)
                .showWithSoftKeys()
        }
    }

    private fun isCurrentMovePicker(request: Long, visit: Long, nav: Long, source: FolderTarget) =
        request == movePickerRequest && visit == folderVisit && nav == navigationRevision &&
            source == currentTarget() && !isFinishing && hasWindowFocus() &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun redactNotification(accountId: String, source: FolderTarget, affected: Collection<Long>) {
        if (source.folder.equals("INBOX", true) && affected.isNotEmpty()) {
            Notifier.reconcileKnownMailboxChanges(this, accountId, source.validity, affected)
        }
    }

    private fun moveTo(source: FolderTarget, uids: List<Long>, destination: String, bulk: Boolean) =
        applyAction(source, isBulk = bulk, done = R.string.mailbox_moved,
            onSuccess = { accountId ->
                uids.forEach { db.delete(accountId, source.folder, it, source.validity) }
                redactNotification(accountId, source, uids)
            }) {
            it.moveBulk(this, uids, destination)
        }

    private fun moveToTrash(source: FolderTarget, uids: List<Long>, bulk: Boolean = false) {
        cancelOwnedRequests()
        val request = movePickerRequest
        val visit = folderVisit
        val nav = navigationRevision
        val activeAccount = account
        lifecycleScope.launch {
            val trash = withContext(Dispatchers.IO) {
                runCatching { ImapService(activeAccount, source.folder, source.validity).findTrashFolder() }.getOrNull()
            }
            repeat(8) {
                if (request == movePickerRequest && visit == folderVisit && !hasWindowFocus()) delay(25)
            }
            if (!isCurrentMovePicker(request, visit, nav, source) || account != activeAccount) return@launch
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
                applyAction(source, isBulk = bulk, done = R.string.deleted, onSuccess = { accountId ->
                    uids.forEach { db.delete(accountId, source.folder, it, source.validity) }
                    redactNotification(accountId, source, uids)
                }) { it.deletePermanentBulk(this, uids) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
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

/** A continuation of recovered drafts should not repopulate the first saved-draft page. */
internal fun shouldReadSavedDrafts(recoveryOffset: Int): Boolean = recoveryOffset == 0
