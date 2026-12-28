package com.shomer.email.ui

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.shomer.email.R
import com.shomer.email.db.MailDb
import com.shomer.email.db.SearchCacheCursor
import com.shomer.email.dpad.stepRow
import com.shomer.email.dpad.OkHold
import com.shomer.email.dpad.isOk
import com.shomer.email.mail.*
import com.shomer.email.notify.Notifier
import com.shomer.email.security.AccountStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A search is a separate visit. Its rows own their exact source rather than
 * borrowing the underlying inbox's account, folder or selected UID.
 */
class StructuredSearchActivity : SoftKeyActivity() {
    companion object {
        private const val PAGE = 100
        private const val MAX_RESULTS = 1800
        private const val LOCAL_FOLDERS_PER_ROUND = 24
        private const val ACCOUNTS_PER_ROUND = 3
        private const val EXTRA_ACCOUNT = "searchAccount"
        private const val EXTRA_FOLDER = "searchFolder"
        private const val EXTRA_TEXT = "searchText"
        internal fun intent(context: android.content.Context, accountId: String, folder: String, text: String = "") =
            Intent(context, StructuredSearchActivity::class.java)
                .putExtra(EXTRA_ACCOUNT, accountId).putExtra(EXTRA_FOLDER, folder).putExtra(EXTRA_TEXT, text)
    }

    private lateinit var db: MailDb
    private lateinit var list: RecyclerView
    private lateinit var adapter: ResultsAdapter
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var loadMore: Button
    private lateinit var edit: Button
    private lateinit var clearButton: Button
    private lateinit var selectButton: Button
    private var selecting = false
    private val selected = LinkedHashSet<SearchOrigin>()
    private enum class SelectionKind { INDIVIDUAL, LOADED, SERVER_ALL, SERVER_ADJUSTED }
    private var lastControlsMode: Boolean? = null
    private var selectionKind = SelectionKind.INDIVIDUAL
    private var selectionRevision = 0L
    private val selectionHold = OkHold()
    private var selectionKeyDown = false
    private var bulkBusy = false
    private var bulkJob: Job? = null
    private var bulkStop: AtomicBoolean? = null
    internal var activeBulkDialog: AlertDialog? = null
        private set
    private lateinit var baseScope: StructuredScope
    private var scope: StructuredScope? = null
    private var current: Session? = null
    private var searchJob: Job? = null
    private var reconcileJob: Job? = null
    private var pickerJob: Job? = null
    private var actionJob: Job? = null
    private var pickerRevision = 0L
    private var actionRevision = 0L
    private var navigation = 0L
    private var visibleLimit = PAGE
    private var running = false
    private var mutating = false
    private var destroying = false
    private var requestedFocus: SearchOrigin? = null
    // Retain native dialog ownership for cancellation and the device fixture's real view checks.
    internal var activeFormDialog: AlertDialog? = null
        private set
    internal var activeChoiceDialog: AlertDialog? = null
        private set
    private val remoteLane = Mutex() // cancelled blocking IMAP calls cannot start overlapping sockets
    private var readerOrigin: SearchOrigin? = null
    private val reader = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val origin = readerOrigin
        readerOrigin = null
        if (origin != null) reconcile(origin)
    }

    private data class ResultRow(val message: MailDb.CachedMessage, val account: MailAccount, val verified: Boolean) {
        val origin get() = SearchOrigin(message.accountId, message.folder, message.uidValidity, message.uid)
    }
    private data class Mailbox(val accountId: String, val folder: String)
    private data class CacheProgress(val cursor: SearchCacheCursor? = null, val done: Boolean = false, val rounds: Int = 0)
    private data class RemoteProgress(val cursors: Map<String, StructuredSearchCursor> = emptyMap(),
        val pending: Boolean = true, val partial: Boolean = false, val rounds: Int = 0,
        val excluded: Set<String> = emptySet(), val included: Set<String>? = null)
    private class Session(val criteria: SearchCriteria, val scope: StructuredScope, val accounts: List<MailAccount>) {
        val rows = LinkedHashMap<SearchOrigin, ResultRow>()
        val local = LinkedHashMap<Mailbox, CacheProgress>()
        val remote = accounts.associate { it.id to RemoteProgress() }.toMutableMap()
        val partialFolders = mutableSetOf<Mailbox>()
        val completedFolders = mutableSetOf<Mailbox>()
        var localInitialized = false
        var localPartial = false
        var capped = false
        var firstFocusPending = true
        val startedAt = SystemClock.elapsedRealtime()
        var bulkSeedValid = true
    }

    override val okClicksOnRelease = true
    override fun focusedRowIdentity(view: View?): Long? =
        if (!::list.isInitialized) null else view?.let(list::findContainingViewHolder)?.let { holder ->
            (holder as? ResultsAdapter.Holder)?.bound?.takeIf { adapter.rowAt(holder.bindingAdapterPosition)?.origin == it }
                ?.let { holder.itemId }
        }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            ++navigation
            if (!isOk(event.keyCode)) {
                cancelOkActivation()
                selectionHold.reset()
            }
        }
        if (::list.isInitialized && selecting && isOk(event.keyCode)) {
            // A checkbox or other descendant can own native input focus; the
            // selectable object is always the exact bound RecyclerView row.
            val holder = list.findFocus()?.let(list::findContainingViewHolder) as? ResultsAdapter.Holder
            if (holder != null || selectionKeyDown) {
                val row = holder?.let { adapter.rowAt(it.bindingAdapterPosition) }
                val allowed = !bulkBusy && !mutating && holder != null && row != null &&
                    holder.bound == row.origin && holder.itemId != RecyclerView.NO_ID &&
                    !list.hasPendingAdapterUpdates() && holder.itemView.isAttachedToWindow
                if (event.action == KeyEvent.ACTION_DOWN) selectionKeyDown = true
                selectionHold.handle(event, holder?.itemView, holder?.itemId, allowed)
                if (event.action == KeyEvent.ACTION_UP) selectionKeyDown = false
                return true // an orphan/recycled release must not activate a different row or button
            }
        }
        val stamp = navigation
        if (::list.isInitialized && list.stepRow(event) { stamp == navigation }) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ACCOUNT)
        val folder = intent.getStringExtra(EXTRA_FOLDER)
        if (id.isNullOrBlank() || folder.isNullOrBlank() || getAccount(id) == null) { finish(); return }
        baseScope = StructuredScope(SearchScope.CURRENT_FOLDER, id, folder)
        scope = baseScope
        db = MailDb.get(this)
        setContentView(R.layout.activity_structured_search)
        updateTouchBar()
        title = findViewById(R.id.structuredTitle)
        status = findViewById(R.id.structuredStatus)
        edit = findViewById(R.id.structuredEdit)
        clearButton = findViewById(R.id.structuredClear)
        selectButton = findViewById(R.id.structuredSelect)
        loadMore = findViewById(R.id.structuredMore)
        list = findViewById(R.id.structuredResults)
        list.layoutManager = LinearLayoutManager(this)
        list.viewTreeObserver.addOnGlobalFocusChangeListener { before, after ->
            if (before !== after) {
                cancelOkActivation()
                val old = before?.let(list::findContainingViewHolder)
                val fresh = after?.let(list::findContainingViewHolder)
                if (old !== fresh) selectionHold.reset()
            }
        }
        adapter = ResultsAdapter()
        list.adapter = adapter
        edit.setOnClickListener { if (selecting) bulkMenu() else editSearch() }
        clearButton.setOnClickListener { if (selecting) clearSelection() else clear() }
        selectButton.setOnClickListener { toggleSelectMode() }
        loadMore.setOnClickListener { nextPage() }
        updateSelectionControls()
        val restoredScope = savedInstanceState?.let(::restoreScope)
        val restoredCriteria = savedInstanceState?.let(::restoreCriteria)
        if (restoredScope != null && restoredCriteria != null) {
            requestedFocus = savedInstanceState?.let {
                val aid = it.getString("focusAccount")
                val f = it.getString("focusFolder")
                val v = it.getLong("focusValidity")
                val u = it.getLong("focusUid")
                if (aid != null && f != null && v > 0 && u > 0) SearchOrigin(aid, f, v, u) else null
            }
            begin(restoredCriteria, restoredScope, restoring = true)
        } else {
            val query = intent.getStringExtra(EXTRA_TEXT).orEmpty().take(250)
            list.post { if (!isFinishing) showQuick(query) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        current?.let { s ->
            outState.putString("scopeType", s.scope.type.name)
            outState.putString("scopeAccount", s.scope.accountId)
            outState.putString("scopeFolder", s.scope.folder)
            outState.putBoolean("includeTrash", s.scope.includeTrashJunk)
            outState.putString("general", s.criteria.general)
            outState.putString("from", s.criteria.from)
            outState.putString("to", s.criteria.toCc)
            outState.putString("subject", s.criteria.subject)
            outState.putString("body", s.criteria.body)
            outState.putString("read", s.criteria.read.name)
            outState.putString("starred", s.criteria.starred.name)
            outState.putString("attachment", s.criteria.attachment.name)
            s.criteria.fromMillis?.let { outState.putLong("fromMillis", it) }
            s.criteria.toExclusiveMillis?.let { outState.putLong("toMillis", it) }
        }
        focusedRow()?.origin?.let {
            outState.putString("focusAccount", it.accountId)
            outState.putString("focusFolder", it.folder)
            outState.putLong("focusValidity", it.uidValidity)
            outState.putLong("focusUid", it.uid)
        }
        super.onSaveInstanceState(outState)
    }

    private fun restoreScope(b: Bundle): StructuredScope? = runCatching {
        StructuredScope(SearchScope.valueOf(b.getString("scopeType")!!), b.getString("scopeAccount")!!,
            b.getString("scopeFolder")!!, b.getBoolean("includeTrash"))
    }.getOrNull()

    private fun restoreCriteria(b: Bundle): SearchCriteria? = runCatching {
        SearchCriteria(b.getString("general").orEmpty(), b.getString("from").orEmpty(), b.getString("to").orEmpty(),
            b.getString("subject").orEmpty(), b.getString("body").orEmpty(), SearchChoice.valueOf(b.getString("read")!!),
            SearchChoice.valueOf(b.getString("starred")!!), SearchChoice.valueOf(b.getString("attachment")!!),
            b.getLong("fromMillis").takeIf { b.containsKey("fromMillis") },
            b.getLong("toMillis").takeIf { b.containsKey("toMillis") })
    }.getOrNull()

    private fun getAccount(id: String): MailAccount? = runCatching { AccountStore.get(this, id) }.getOrNull()
    private fun accounts(): List<MailAccount> = runCatching { AccountStore.list(this) }.getOrDefault(emptyList())
    private fun accountName(a: MailAccount) = a.displayName.ifBlank { a.email }
    private fun scopeLabel(s: StructuredScope): String = when (s.type) {
        SearchScope.CURRENT_FOLDER -> getString(R.string.structured_current_fmt, s.folder)
        SearchScope.SPECIFIC_FOLDER -> getString(R.string.structured_folder_fmt, getAccount(s.accountId)?.let(::accountName) ?: "?", s.folder)
        SearchScope.ACCOUNT_FOLDERS -> getString(R.string.structured_account_fmt, getAccount(s.accountId)?.let(::accountName) ?: "?")
        SearchScope.ALL_ACCOUNTS -> getString(R.string.structured_all_accounts)
    } + if (s.includeTrashJunk && s.type in setOf(SearchScope.ACCOUNT_FOLDERS, SearchScope.ALL_ACCOUNTS))
        getString(R.string.structured_including_trash) else ""

    private fun showQuick(initial: String = "") {
        val selected = scope ?: baseScope
        val items = arrayOf(getString(R.string.structured_text), getString(R.string.structured_unread),
            getString(R.string.structured_read), getString(R.string.structured_starred),
            getString(R.string.structured_has_attachment), getString(R.string.structured_advanced),
            getString(R.string.structured_scope_fmt, scopeLabel(selected)))
        activeChoiceDialog = AlertDialog.Builder(this).setTitle(R.string.structured_search)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showInboxSearchDialog(this, initial, 250) { begin(SearchCriteria(general = it), selected) }
                    1 -> begin(SearchCriteria(read = SearchChoice.NO), selected)
                    2 -> begin(SearchCriteria(read = SearchChoice.YES), selected)
                    3 -> begin(SearchCriteria(starred = SearchChoice.YES), selected)
                    4 -> begin(SearchCriteria(attachment = SearchChoice.YES), selected)
                    5 -> advanced(current?.criteria ?: SearchCriteria(general = initial))
                    6 -> pickScope(selected) { next -> scope = next; showQuick(initial) }
                }
            }.setNegativeButton(android.R.string.cancel) { _, _ -> if (current == null) finish() }
            .setOnCancelListener { if (current == null) finish() }
            .showWithSoftKeys().also { dialog ->
                dialog.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
                dialog.listView?.requestFocus()
            }
    }

    private fun editSearch() {
        if (mutating || bulkBusy || selecting) return
        val s = current
        if (s == null) showQuick() else advanced(s.criteria)
    }

    private fun advanced(criteria: SearchCriteria) {
        activeFormDialog = StructuredSearchForm.show(this, criteria, scope ?: baseScope, ::scopeLabel, ::pickScope,
            { c, s -> begin(c, s) }, { if (current == null && !isFinishing && !destroying) showQuick() })
    }

    private fun pickScope(selected: StructuredScope, chosen: (StructuredScope) -> Unit) {
        val labels = arrayOf(getString(R.string.structured_current_fmt, baseScope.folder),
            getString(R.string.structured_specific), getString(R.string.structured_account_folders),
            getString(R.string.structured_all_accounts))
        activeChoiceDialog = AlertDialog.Builder(this).setTitle(R.string.structured_scope)
            .setItems(labels) { _, i ->
                when (i) {
                    0 -> chosen(baseScope)
                    1 -> pickAccount(selected.accountId) { account -> pickFolder(account) { folder ->
                        chosen(StructuredScope(SearchScope.SPECIFIC_FOLDER, account.id, folder, true))
                    } }
                    2 -> pickAccount(selected.accountId) { account -> pickTrash(
                        StructuredScope(SearchScope.ACCOUNT_FOLDERS, account.id, "INBOX", selected.includeTrashJunk), chosen) }
                    3 -> pickTrash(StructuredScope(SearchScope.ALL_ACCOUNTS, baseScope.accountId, "INBOX", selected.includeTrashJunk), chosen)
                }
            }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
    }

    private fun pickTrash(s: StructuredScope, chosen: (StructuredScope) -> Unit) {
        activeChoiceDialog = AlertDialog.Builder(this).setTitle(R.string.structured_trash_title)
            .setSingleChoiceItems(arrayOf(getString(R.string.structured_exclude_trash), getString(R.string.structured_include_trash)),
                if (s.includeTrashJunk) 1 else 0) { dialog, i ->
                dialog.dismiss()
                chosen(s.copy(includeTrashJunk = i == 1))
            }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
    }

    private fun pickAccount(preferred: String, chosen: (MailAccount) -> Unit) {
        val all = accounts()
        if (all.isEmpty()) { toast(R.string.account_store_unavailable); return }
        if (all.size == 1) { chosen(all.first()); return }
        activeChoiceDialog = AlertDialog.Builder(this).setTitle(R.string.structured_pick_account)
            .setSingleChoiceItems(all.map { accountName(it) + "\n" + it.email }.toTypedArray(), all.indexOfFirst { it.id == preferred }) { dialog, index ->
                dialog.dismiss()
                val fresh = getAccount(all[index].id)
                if (fresh != null && fresh == all[index]) chosen(fresh) else toast(R.string.inbox_account_removed)
            }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
    }

    /** Searchable, native folder picker; if offline, use only already-known folder names. */
    private fun pickFolder(account: MailAccount, titleOverride: String? = null, chosen: (String) -> Unit) {
        pickerJob?.cancel()
        val revision = ++pickerRevision
        val progress = AlertDialog.Builder(this).setMessage(R.string.folders_loading)
            .setNegativeButton(android.R.string.cancel) { _, _ -> ++pickerRevision; pickerJob?.cancel() }
            .showWithSoftKeys()
        progress.setOnCancelListener { ++pickerRevision; pickerJob?.cancel() }
        pickerJob = lifecycleScope.launch {
            val pair = withContext(Dispatchers.IO) {
                remoteLane.withLock {
                    val cached = db.cachedSearchFolders(account.id)
                    val remote = runCatching { ImapService(account).folderListing() }.getOrNull()
                    ((remote?.names.orEmpty() + cached + "INBOX").distinct().sortedBy { it.lowercase(java.util.Locale.ROOT) }) to
                        (remote == null || remote.incomplete)
                }
            }
            if (revision != pickerRevision || isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                getAccount(account.id) != account) {
                progress.dismiss()
                return@launch
            }
            progress.dismiss()
            val column = LinearLayout(this@StructuredSearchActivity).apply { orientation = LinearLayout.VERTICAL }
            val filter = EditText(this@StructuredSearchActivity).apply {
                setSingleLine(); hint = getString(R.string.structured_folder_filter)
            }
            val choices = ListView(this@StructuredSearchActivity)
            val items = ArrayAdapter(this@StructuredSearchActivity, android.R.layout.simple_list_item_1, pair.first.toMutableList())
            choices.adapter = items
            column.addView(filter)
            val h = (180 * resources.displayMetrics.density).toInt()
            column.addView(choices, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))
            val dialog = AlertDialog.Builder(this@StructuredSearchActivity)
                .setTitle(titleOverride?.let { if (pair.second) "$it — ${getString(R.string.structured_cached_folders)}" else it }
                    ?: getString(if (pair.second) R.string.structured_cached_folders else R.string.folders_title))
                .setView(column).setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
            filter.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val query = s?.toString().orEmpty()
                    items.clear()
                    items.addAll(pair.first.filter { it.contains(query, ignoreCase = true) })
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            choices.setOnItemClickListener { _, _, i, _ ->
                val name = items.getItem(i) ?: return@setOnItemClickListener
                dialog.dismiss()
                if (revision == pickerRevision && getAccount(account.id) == account) chosen(name) else toast(R.string.inbox_account_removed)
            }
            choices.requestFocus()
        }
    }

    private fun cachedFolders(a: MailAccount, s: StructuredScope): List<String> =
        if (s.type in setOf(SearchScope.CURRENT_FOLDER, SearchScope.SPECIFIC_FOLDER)) listOf(s.folder)
        else (db.cachedSearchFolders(a.id) + "INBOX").distinct().filter {
            s.includeTrashJunk || !isTrashJunkFolderName(it)
        }

    private fun begin(criteria: SearchCriteria, chosen: StructuredScope, restoring: Boolean = false) {
        if (mutating || bulkBusy) return
        cancelSearch()
        resetSelection(false)
        if (!restoring) requestedFocus = null
        val selectedAccounts = accounts().filter { chosen.type == SearchScope.ALL_ACCOUNTS || it.id == chosen.accountId }
        if (selectedAccounts.isEmpty()) { toast(R.string.account_store_unavailable); return }
        scope = chosen
        visibleLimit = PAGE
        val s = Session(criteria, chosen, selectedAccounts)
        current = s
        adapter.submit(emptyList())
        title.text = scopeLabel(chosen)
        findViewById<TextView>(R.id.structuredSubtitle).text = listOf(criteria.general, criteria.from,
            criteria.toCc, criteria.subject, criteria.body).filter { it.isNotBlank() }.joinToString(" · ")
            .ifBlank { getString(R.string.structured_search) }
        list.scrollToPosition(0)
        startRound(s)
    }

    private fun cancelSearch() {
        searchJob?.cancel()
        reconcileJob?.cancel()
        ++actionRevision
        if (!mutating) actionJob?.cancel()
        running = false
        current = null
    }

    private fun clear() {
        if (mutating || bulkBusy) return
        cancelSearch()
        resetSelection(false)
        pickerJob?.cancel()
        ++pickerRevision
        requestedFocus = null
        scope = baseScope
        adapter.submit(emptyList())
        title.setText(R.string.structured_search)
        findViewById<TextView>(R.id.structuredSubtitle).text = ""
        status.contentDescription = null
        status.setText(R.string.structured_choose)
        loadMore.visibility = View.GONE
        showQuick()
    }

    private fun nextPage() {
        val s = current ?: return
        if (running || mutating || bulkBusy) return
        if (s.rows.size > visibleLimit) {
            visibleLimit = (visibleLimit + PAGE).coerceAtMost(MAX_RESULTS)
            render(s)
        } else if (!s.capped) startRound(s)
    }

    private fun startRound(s: Session) {
        if (current !== s || running || s.capped || bulkBusy) return
        running = true
        render(s)
        searchJob = lifecycleScope.launch {
            try {
                if (!s.localInitialized) {
                    val keys = withContext(Dispatchers.IO) {
                        s.accounts.flatMap { a -> cachedFolders(a, s.scope).map { Mailbox(a.id, it) } }
                    }
                    if (current !== s) return@launch
                    keys.distinct().forEach { s.local[it] = CacheProgress() }
                    s.localInitialized = true
                }
                val localWork = s.local.entries.filter { !it.value.done }.sortedBy { it.value.rounds }
                    .take(LOCAL_FOLDERS_PER_ROUND).map { it.key to it.value }
                for ((key, progress) in localWork) {
                    val a = s.accounts.firstOrNull { it.id == key.accountId } ?: continue
                    val found = withContext(Dispatchers.IO) {
                        runCatching {
                            if (getAccount(a.id) != a) null
                            else db.searchCached(a.id, key.folder, s.criteria, PAGE, progress.cursor)
                        }.getOrNull()
                    }
                    if (current !== s) return@launch
                    if (found == null) {
                        s.localPartial = true
                        s.local[key] = progress.copy(done = true)
                    } else {
                        s.localPartial = s.localPartial || found.incomplete
                        s.local[key] = CacheProgress(found.next, found.next == null, progress.rounds + 1)
                        val validity = db.mailboxUidValidity(a.id, key.folder)
                        if (getAccount(a.id) == a && found.rows.all { it.uidValidity == validity }) {
                            dropOldGeneration(s, key, validity)
                            found.rows.forEach { row -> put(s, ResultRow(row, a, false)) }
                        } else s.localPartial = true
                    }
                    render(s)
                    if (s.capped) break
                }
                val pending = s.remote.entries.filter { it.value.pending }.sortedBy { it.value.rounds }
                    .take(ACCOUNTS_PER_ROUND).map { it.key to it.value }
                for ((id, progress) in pending) {
                    if (current !== s || s.capped) break
                    val a = s.accounts.firstOrNull { it.id == id } ?: continue
                    val result = withContext(Dispatchers.IO) {
                        remoteLane.withLock {
                            val context = currentCoroutineContext()
                            val updatedCursors = progress.cursors.toMutableMap()
                            var partial = progress.partial
                            if (getAccount(id) != a) return@withLock RemoteProgress(updatedCursors, false, true, progress.rounds + 1)
                            val summary = ImapService(a).structuredSearch(s.criteria,
                                if (s.scope.type in setOf(SearchScope.CURRENT_FOLDER, SearchScope.SPECIFIC_FOLDER))
                                    listOf(s.scope.folder) else null,
                                s.scope.includeTrashJunk || s.scope.type in setOf(SearchScope.CURRENT_FOLDER, SearchScope.SPECIFIC_FOLDER),
                                progress.cursors, { context.isActive }) { batch ->
                                if (!context.isActive) return@structuredSearch
                                val cachePage = batch.cachePage
                                val accepted = cachePage == null || AccountRemoval.withCurrentAccount(this@StructuredSearchActivity, a) {
                                    db.cachePage(a.id, batch.folder, cachePage)
                                } == true
                                val page = batch.page
                                val rows = if (accepted && page != null)
                                    db.searchResultRows(a.id, batch.folder, page.uidValidity, page.envelopes.map { it.uid })
                                else emptyList()
                                val incomplete = batch.partial || !accepted || (page != null && rows.size != page.envelopes.size)
                                partial = partial || incomplete
                                updatedCursors[batch.folder] = batch.cursor
                                runOnUiThread {
                                    if (current !== s) return@runOnUiThread
                                    val key = Mailbox(a.id, batch.folder)
                                    val validity = db.mailboxUidValidity(a.id, batch.folder)
                                    if (getAccount(a.id) != a) {
                                        s.rows.entries.removeAll { it.key.accountId == a.id }
                                        s.partialFolders.add(key)
                                        render(s)
                                        return@runOnUiThread
                                    }
                                    dropOldGeneration(s, key, validity)
                                    if (incomplete || (cachePage != null && cachePage.uidValidity != validity))
                                        s.partialFolders.add(key)
                                    rows.filter { it.uidValidity == validity }.forEach { put(s, ResultRow(it, a, true)) }
                                    if (batch.cursor.done && key !in s.partialFolders) {
                                        s.completedFolders.add(key)
                                        s.rows.entries.removeAll { (origin, row) ->
                                            origin.accountId == a.id && origin.folder == batch.folder && !row.verified
                                        }
                                    }
                                    render(s)
                                }
                            }
                            RemoteProgress(updatedCursors, summary.pending, partial || summary.partial || summary.listingFailed, progress.rounds + 1,
                                progress.excluded + summary.excludedFolders, summary.includedFolders ?: progress.included)
                        }
                    }
                    if (current !== s) return@launch
                    s.remote[id] = result
                    val outside = s.local.keys.filter { it.accountId == id &&
                        (it.folder in result.excluded || result.included?.let { included -> it.folder !in included } == true) }
                    outside.forEach { s.local[it] = CacheProgress(done = true) }
                    s.rows.entries.removeAll { (origin, row) -> origin.accountId == id && !row.verified &&
                        (origin.folder in result.excluded || result.included?.let { origin.folder !in it } == true) }
                    render(s)
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) {
                if (current === s) {
                    s.localPartial = true
                    for ((id, p) in s.remote.toMap()) s.remote[id] = p.copy(pending = false, partial = true)
                }
            } finally {
                if (current === s) {
                    running = false
                    render(s)
                }
            }
        }
    }

    private fun dropOldGeneration(s: Session, box: Mailbox, validity: Long) {
        val removed = s.rows.entries.removeAll { (origin, _) ->
            origin.accountId == box.accountId && origin.folder == box.folder && origin.uidValidity != validity
        }
        if (removed) s.bulkSeedValid = false
        val staleSelection = selected.any { it.accountId == box.accountId && it.folder == box.folder && it.uidValidity != validity }
        if (staleSelection) {
            // A full server selection is an exact snapshot, not a mutable subset.
            // A generation change invalidates it; require explicit reselection.
            resetSelection(selecting)
            toast(R.string.search_bulk_generation_changed)
        }
        val oldCursor = s.local[box]?.cursor
        if (oldCursor != null && oldCursor.uidValidity != validity) s.local[box] = CacheProgress(done = true)
    }

    private fun put(s: Session, row: ResultRow) {
        val remote = s.remote[row.origin.accountId]
        if (!row.verified && (Mailbox(row.origin.accountId, row.origin.folder) in s.completedFolders ||
            row.origin.folder in remote?.excluded.orEmpty() || remote?.included?.let { row.origin.folder !in it } == true)) return
        val prior = s.rows[row.origin]
        if (prior?.verified == true && !row.verified) return
        if (prior == null && s.rows.size >= MAX_RESULTS) { s.capped = true; return }
        s.rows[row.origin] = row
    }

    private fun render(s: Session) {
        if (current !== s || isFinishing) return
        val oldFocus = focusedRow()?.origin ?: requestedFocus
        val hadListFocus = list.hasFocus()
        val oldPosition = (list.findFocus()?.let(list::findContainingViewHolder)?.bindingAdapterPosition ?: 0)
            .coerceAtLeast(0)
        if (selecting && selectionKind in setOf(SelectionKind.INDIVIDUAL, SelectionKind.LOADED) &&
            selected.retainAll(s.rows.keys)) ++selectionRevision
        val sorted = s.rows.values.sortedWith(compareByDescending<ResultRow> { it.message.dateMillis }
            .thenBy { it.origin.accountId }.thenBy { it.origin.folder }.thenByDescending { it.origin.uid })
        val shown = sorted.take(visibleLimit)
        val changed = adapter.submit(shown, selecting, selected)
        val remotePending = s.remote.values.any { it.pending }
        val remotePartial = s.remote.values.any { it.partial } || s.partialFolders.isNotEmpty()
        val localPending = s.local.values.any { !it.done }
        val cachedOnly = shown.count { !it.verified }
        status.text = when {
            running -> getString(R.string.mailbox_searching, shown.size)
            s.capped -> getString(R.string.mailbox_search_limit, shown.size)
            remotePartial || s.localPartial && s.remote.isEmpty() -> getString(R.string.mailbox_search_partial, shown.size, cachedOnly)
            remotePending || sorted.size > shown.size -> getString(R.string.mailbox_search_more, shown.size)
            cachedOnly > 0 -> getString(R.string.mailbox_search_cached, shown.size, cachedOnly)
            shown.isEmpty() -> getString(R.string.mailbox_search_none)
            else -> getString(R.string.mailbox_search_done, shown.size)
        }
        status.contentDescription = status.text.toString() + if (cachedOnly > 0)
            ". " + getString(R.string.mailbox_search_cached, shown.size, cachedOnly) else ""
        if (selecting) status.text = status.text.toString() + "\n" + getString(R.string.search_bulk_selected_fmt, selected.size)
        loadMore.visibility = if (!running && !bulkBusy && (sorted.size > shown.size || !s.capped && (remotePending || remotePartial && localPending))) View.VISIBLE else View.GONE
        updateSelectionControls()
        val target = oldFocus?.let { adapter.positionOf(it) }?.takeIf { it >= 0 }
            ?: oldPosition.coerceAtMost(shown.lastIndex).takeIf { it >= 0 }
        if (changed && target != null && (hadListFocus || oldFocus != null || s.firstFocusPending)) {
            s.firstFocusPending = false
            val expected = ++navigation
            val key = adapter.rowAt(target)?.origin
            list.doOnNextLayout {
                if (navigation == expected && current === s && adapter.rowAt(target)?.origin == key) {
                    list.findViewHolderForAdapterPosition(target)?.itemView?.requestFocus()
                }
            }
            list.scrollToPosition(target)
            if (oldFocus != null && key == oldFocus) requestedFocus = null
        }
        if (shown.isEmpty() && hadListFocus && edit.isShown) edit.requestFocus()
    }

    private fun updateTouchBar() {
        findViewById<View>(R.id.searchTouchBar)?.visibility =
            if (com.shomer.email.input.SoftKeys.resolve(this) != null) View.GONE else View.VISIBLE
    }

    private fun resultMenu() {
        if (bulkBusy || mutating) return
        val session = current
        val origin = focusedRow()?.origin
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        entries += getString(R.string.structured_edit) to { editSearch() }
        if (session != null) {
            entries += getString(R.string.search_bulk_select) to { toggleSelectMode() }
            if (origin != null) entries += getString(R.string.select_actions) to {
                current?.rows?.get(origin)?.let(::actions)
            }
            if (loadMore.visibility == View.VISIBLE) entries += getString(R.string.structured_load_more) to { nextPage() }
            entries += getString(R.string.structured_clear) to { clear() }
        }
        activeChoiceDialog = AlertDialog.Builder(this).setTitle(R.string.mailbox_search_menu)
            .setItems(entries.map { it.first }.toTypedArray()) { _, i ->
                if (current === session && !bulkBusy && !mutating) entries.getOrNull(i)?.second?.invoke()
            }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
    }

    private fun updateSelectionControls() {
        if (!::selectButton.isInitialized) return
        selectButton.isEnabled = current != null && !bulkBusy && !mutating
        edit.isEnabled = !bulkBusy && !mutating
        clearButton.isEnabled = !bulkBusy && !mutating
        if (lastControlsMode == selecting) return
        lastControlsMode = selecting
        edit.setText(if (selecting) R.string.select_actions else R.string.structured_edit)
        clearButton.setText(if (selecting) R.string.search_bulk_clear else R.string.structured_clear)
        selectButton.setText(if (selecting) R.string.search_bulk_done else R.string.search_bulk_select)
        setCenterHint(getString(if (selecting) R.string.mailbox_toggle else R.string.structured_open))
        if (selecting) setSoftKeys(getString(R.string.select_actions), { bulkMenu() },
            getString(R.string.search_bulk_done), { toggleSelectMode() })
        else setSoftKeys(getString(R.string.list_soft_menu), { resultMenu() },
            getString(R.string.search_bulk_select), { if (current != null) toggleSelectMode() else editSearch() })
    }

    private fun resetSelection(mode: Boolean) {
        selecting = mode
        selected.clear()
        selectionKind = SelectionKind.INDIVIDUAL
        ++selectionRevision
        cancelOkActivation()
        selectionHold.reset()
        selectionKeyDown = false
        updateSelectionControls()
    }
    private fun toggleSelectMode() {
        val s = current ?: return
        if (mutating || bulkBusy) return
        resetSelection(!selecting)
        render(s)
    }
    private fun clearSelection() {
        if (bulkBusy || mutating) return
        resetSelection(true)
        current?.let(::render)
    }
    private fun toggleRow(row: ResultRow) {
        val s = current ?: return
        if (!selecting || bulkBusy || mutating || row.origin !in s.rows) return
        if (!selected.remove(row.origin)) selected.add(row.origin)
        selectionKind = if (selectionKind in setOf(SelectionKind.SERVER_ALL, SelectionKind.SERVER_ADJUSTED))
            SelectionKind.SERVER_ADJUSTED else SelectionKind.INDIVIDUAL
        ++selectionRevision
        render(s)
    }

    private fun kindLabel(kind: SelectionKind) = getString(when (kind) {
        SelectionKind.INDIVIDUAL -> R.string.search_bulk_individual
        SelectionKind.LOADED -> R.string.search_bulk_loaded_scope
        SelectionKind.SERVER_ALL -> R.string.search_bulk_server_scope
        SelectionKind.SERVER_ADJUSTED -> R.string.search_bulk_server_adjusted
    })

    private fun bulkMenu() {
        val s = current ?: return
        if (!selecting || bulkBusy || mutating) return
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions.add(getString(R.string.search_bulk_all_loaded_fmt, s.rows.size) to {
            if (current === s && selecting) {
                selected.clear()
                selected.addAll(s.rows.keys)
                selectionKind = SelectionKind.LOADED
                ++selectionRevision
                render(s)
            }
        })
        actions.add(getString(R.string.search_bulk_all_server) to { selectAllServer(s) })
        actions.add(getString(R.string.search_bulk_clear) to { clearSelection() })
        if (selected.isNotEmpty()) {
            StructuredBulkMutation.Action.values().forEach { action ->
                actions.add(actionLabel(action) to { prepareBulk(action) })
            }
        }
        activeChoiceDialog = AlertDialog.Builder(this).setTitle(getString(R.string.search_bulk_selected_fmt, selected.size))
            .setItems(actions.map { it.first }.toTypedArray()) { _, index ->
                if (current === s && selecting && !bulkBusy && !mutating) actions[index].second()
            }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
    }

    private fun actionLabel(action: StructuredBulkMutation.Action) = getString(when (action) {
        StructuredBulkMutation.Action.MARK_READ -> R.string.action_mark_read
        StructuredBulkMutation.Action.MARK_UNREAD -> R.string.action_mark_unread
        StructuredBulkMutation.Action.STAR -> R.string.action_star
        StructuredBulkMutation.Action.UNSTAR -> R.string.action_unstar
        StructuredBulkMutation.Action.MOVE -> R.string.action_move
        StructuredBulkMutation.Action.TRASH -> R.string.action_trash
    })

    private fun progressDialog(message: String, stop: AtomicBoolean): AlertDialog {
        val dialog = AlertDialog.Builder(this).setMessage(message)
            .setNegativeButton(R.string.search_bulk_stop, null)
            .setCancelable(false).showWithSoftKeys()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            stop.set(true)
            dialog.setMessage(getString(R.string.search_bulk_stopping))
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
        }
        activeBulkDialog = dialog
        return dialog
    }

    private fun bulkNotice(message: String) {
        if (isFinishing || destroying || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        activeBulkDialog = AlertDialog.Builder(this).setMessage(message)
            .setPositiveButton(android.R.string.ok, null).showWithSoftKeys()
    }

    private fun selectAllServer(s: Session) {
        if (current !== s || !selecting || bulkBusy || mutating) return
        if (running) { toast(R.string.search_bulk_wait_search); return }
        val revision = selectionRevision
        val folderScope = if (s.scope.type in setOf(SearchScope.CURRENT_FOLDER, SearchScope.SPECIFIC_FOLDER))
            listOf(s.scope.folder) else null
        val include = s.scope.includeTrashJunk || folderScope != null
        // Only reuse exact verified origin/cursor coverage from this same fresh,
        // unchanged search. Cached rows, capped or partial pages are never seeds.
        val reusable = s.bulkSeedValid && !s.capped && s.partialFolders.isEmpty() &&
            s.remote.values.none { it.partial } && SystemClock.elapsedRealtime() - s.startedAt <= 30_000L
        val targets = s.accounts.map { account ->
            val progress = s.remote[account.id]
            val included = progress?.included
            val seed = if (reusable && progress != null && progress.rounds > 0 && included != null)
                StructuredBulkSeed(s.criteria, account, folderScope, include, progress.cursors,
                    s.rows.values.filter { it.verified && it.origin.accountId == account.id }.map { it.origin }.toSet(),
                    included, progress.excluded)
            else null
            StructuredBulkTarget(account, folderScope, include, seed)
        }
        val stop = AtomicBoolean(false)
        bulkStop = stop
        bulkBusy = true
        render(s)
        val dialog = progressDialog(getString(R.string.search_bulk_enumerating_fmt, 0), stop)
        bulkJob = lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    remoteLane.withLock {
                        val ctx = currentCoroutineContext()
                        if (s.accounts.any { getAccount(it.id) != it }) StructuredBulkResult(StructuredBulkOutcome.PARTIAL)
                        else StructuredBulkSearch.run(s.criteria, targets,
                            { ctx.isActive && !stop.get() }, onProgress = { count ->
                                runOnUiThread {
                                    if (activeBulkDialog === dialog && !stop.get() && current === s)
                                        dialog.setMessage(getString(R.string.search_bulk_enumerating_fmt, count))
                                }
                            }, fetch = StructuredBulkFetch { target, criteria, cursors, keepGoing, onBatch ->
                                if (getAccount(target.account.id) != target.account)
                                    StructuredSearchSummary(false, true, listingFailed = true)
                                else ImapService(target.account).structuredSearch(criteria, target.folders, target.includeTrashJunk,
                                    cursors, keepGoing, onBatch)
                            })
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { StructuredBulkResult(StructuredBulkOutcome.PARTIAL) }
            finally { bulkBusy = false; bulkStop = null; dialog.dismiss() }
            if (current !== s || !selecting || revision != selectionRevision || destroying) { current?.let(::render); return@launch }
            if (result.outcome == StructuredBulkOutcome.COMPLETE && !stop.get()) {
                selected.clear()
                selected.addAll(result.origins)
                selectionKind = SelectionKind.SERVER_ALL
                ++selectionRevision
                render(s)
                bulkNotice(getString(R.string.search_bulk_all_complete_fmt, selected.size, scopeLabel(s.scope)))
            } else {
                render(s)
                bulkNotice(getString(when {
                    stop.get() || result.outcome == StructuredBulkOutcome.CANCELLED -> R.string.search_bulk_all_cancelled
                    result.outcome == StructuredBulkOutcome.LIMIT -> R.string.search_bulk_all_limit
                    else -> R.string.search_bulk_all_partial
                }))
            }
        }
    }

    private data class SelectionSnapshot(val session: Session, val origins: Set<SearchOrigin>,
        val kind: SelectionKind, val revision: Long, val accounts: Map<String, MailAccount>)

    private fun selectionSnapshot(): SelectionSnapshot? {
        val s = current ?: return null
        if (!selecting || selected.isEmpty() || bulkBusy || mutating) return null
        val owners = s.accounts.filter { a -> selected.any { it.accountId == a.id } }.associateBy { it.id }
        if (selected.any { it.accountId !in owners } || owners.values.any { getAccount(it.id) != it }) {
            toast(R.string.mailbox_changed_refresh)
            return null
        }
        return SelectionSnapshot(s, selected.toSet(), selectionKind, selectionRevision, owners)
    }
    private fun valid(snapshot: SelectionSnapshot) = current === snapshot.session && selecting &&
        snapshot.revision == selectionRevision && selected == snapshot.origins &&
        snapshot.accounts.values.all { getAccount(it.id) == it } && !isFinishing && !destroying

    private fun prepareBulk(action: StructuredBulkMutation.Action) {
        val snapshot = selectionSnapshot() ?: return
        // Do not overlap a still-running search or a background Mark all read visit.
        if (running) { toast(R.string.search_bulk_wait_search); return }
        if (snapshot.origins.any { MailboxMarkRead.running(it.accountId, it.folder) }) { toast(R.string.search_bulk_busy); return }
        when (action) {
            StructuredBulkMutation.Action.MOVE -> chooseBulkDestination(snapshot, snapshot.accounts.values.toList(), 0, linkedMapOf())
            StructuredBulkMutation.Action.TRASH -> resolveBulkTrash(snapshot)
            else -> confirmBulk(snapshot, action, emptyMap())
        }
    }

    private fun chooseBulkDestination(snapshot: SelectionSnapshot, accounts: List<MailAccount>, index: Int,
                                      destinations: LinkedHashMap<String, String>) {
        if (!valid(snapshot)) { toast(R.string.mailbox_changed_refresh); return }
        if (index >= accounts.size) {
            confirmBulk(snapshot, StructuredBulkMutation.Action.MOVE, destinations.toMap())
            return
        }
        val account = accounts[index]
        // Explicit chooser for every affected account, including when folder names coincide.
        pickFolder(account, titleOverride = getString(R.string.search_bulk_destination_fmt, account.email)) { target ->
            if (!valid(snapshot)) { toast(R.string.mailbox_changed_refresh); return@pickFolder }
            destinations[account.id] = target
            chooseBulkDestination(snapshot, accounts, index + 1, destinations)
        }
    }

    private fun resolveBulkTrash(snapshot: SelectionSnapshot) {
        val stop = AtomicBoolean(false)
        bulkStop = stop
        bulkBusy = true
        render(snapshot.session)
        val dialog = progressDialog(getString(R.string.search_bulk_finding_trash), stop)
        bulkJob = lifecycleScope.launch {
            val destinations = try {
                withContext(Dispatchers.IO) { remoteLane.withLock {
                    val ctx = currentCoroutineContext()
                    val found = linkedMapOf<String, String>()
                    for (account in snapshot.accounts.values) {
                        if (!ctx.isActive || stop.get() || getAccount(account.id) != account) break
                        val folder = runCatching { ImapService(account).findTrashFolder() }.getOrNull() ?: break
                        found[account.id] = folder
                    }
                    found
                } }
            } finally { bulkBusy = false; bulkStop = null; dialog.dismiss() }
            if (current !== snapshot.session || destroying) return@launch
            render(snapshot.session)
            if (stop.get()) return@launch
            if (!valid(snapshot) || destinations.size != snapshot.accounts.size) {
                bulkNotice(getString(R.string.search_bulk_trash_unavailable))
                return@launch
            }
            confirmBulk(snapshot, StructuredBulkMutation.Action.TRASH, destinations)
        }
    }

    private fun confirmBulk(snapshot: SelectionSnapshot, action: StructuredBulkMutation.Action, destinations: Map<String, String>) {
        if (!valid(snapshot)) { toast(R.string.mailbox_changed_refresh); return }
        if (action in setOf(StructuredBulkMutation.Action.MOVE, StructuredBulkMutation.Action.TRASH) &&
            destinations.keys != snapshot.accounts.keys) { bulkNotice(getString(R.string.search_bulk_invalid_plan)); return }
        val plan = runCatching { StructuredBulkMutation.plan(snapshot.origins, snapshot.accounts, action, destinations) }.getOrNull()
        if (plan == null) { bulkNotice(getString(R.string.search_bulk_invalid_plan)); return }
        val counts = snapshot.origins.groupingBy { it.accountId }.eachCount()
        val ownerLines = snapshot.accounts.values.joinToString("\n") {
            getString(R.string.search_bulk_account_count_fmt, it.email, counts.getValue(it.id))
        }
        val rows = destinations.entries.joinToString("\n") { (id, folder) ->
            getString(R.string.search_bulk_destination_line_fmt, snapshot.accounts.getValue(id).email, folder)
        }
        val noops = snapshot.origins.count { origin -> destinations[origin.accountId]?.let { target ->
            target == origin.folder || target.equals("INBOX", true) && origin.folder.equals("INBOX", true)
        } == true }
        val message = getString(R.string.search_bulk_confirm_fmt, snapshot.origins.size, kindLabel(snapshot.kind),
            scopeLabel(snapshot.session.scope), snapshot.accounts.size) + "\n" + ownerLines +
            (if (rows.isEmpty()) "" else "\n\n" + rows) +
            (if (noops == 0) "" else "\n" + getString(R.string.search_bulk_noop_fmt, noops))
        val dialog = AlertDialog.Builder(this).setTitle(actionLabel(action)).setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (!valid(snapshot) || running || bulkBusy || mutating) { toast(R.string.mailbox_changed_refresh) }
                else executeBulk(snapshot, plan)
            }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
        activeBulkDialog = dialog
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
    }

    private fun executeBulk(snapshot: SelectionSnapshot, plan: StructuredBulkMutation.Plan) {
        val s = snapshot.session
        val stop = AtomicBoolean(false)
        bulkStop = stop
        bulkBusy = true
        s.bulkSeedValid = false
        render(s)
        val dialog = progressDialog(getString(R.string.search_bulk_applying_fmt, 0, snapshot.origins.size), stop)
        val loaded = s.rows.values.filter { it.origin in snapshot.origins }
        bulkJob = lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { remoteLane.withLock {
                    val ctx = currentCoroutineContext()
                    val result = StructuredBulkMutation.run(this@StructuredSearchActivity, plan,
                        shouldContinue = { !stop.get() && ctx.isActive }, onProgress = { progress ->
                            runOnUiThread {
                                if (current === s && activeBulkDialog === dialog && !stop.get())
                                    dialog.setMessage(getString(R.string.search_bulk_applying_fmt, progress.confirmed.size, snapshot.origins.size))
                            }
                        })
                    // Re-read only loaded rows whose precise mutations were confirmed.
                    val refreshed = loaded.filter { it.origin in result.confirmed }.associate { old ->
                        val fresh = exact(old)
                        val match = if (fresh == null) false else db.matchesCachedSearch(old.origin, s.criteria)
                        old.origin to if (fresh != null && match != false) old.copy(message = fresh) else null
                    }
                    result to refreshed
                } }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
            finally { bulkBusy = false; bulkStop = null; dialog.dismiss() }
            if (current !== s || destroying) return@launch
            // No automatic repeat after an uncertain server acknowledgement; a fresh
            // explicit selection is required. Keep previously confirmed effects visible.
            result?.second?.forEach { (key, row) -> if (row == null) s.rows.remove(key) else s.rows[key] = row }
            resetSelection(true)
            // A move or changed flag may change the server result membership/new UID.
            // Quarantine old paging cursors; Edit/re-run is the explicit fresh query.
            s.remote.entries.forEach { it.setValue(it.value.copy(pending = false, partial = true)) }
            render(s)
            val outcome = result?.first
            if (outcome == null) bulkNotice(getString(R.string.search_bulk_uncertain))
            else {
                val notConfirmed = snapshot.origins.size - outcome.confirmed.size - outcome.skipped.size
                val summary = getString(R.string.search_bulk_finished_fmt, outcome.confirmed.size, outcome.skipped.size, notConfirmed)
                bulkNotice(summary + "\n" + getString(when {
                    outcome.complete || notConfirmed == 0 && outcome.stop == null -> R.string.search_bulk_refresh_after
                    outcome.uncertain.isNotEmpty() -> R.string.search_bulk_uncertain
                    outcome.stop == StructuredBulkMutation.Stop.BUSY -> R.string.search_bulk_busy_after
                    outcome.stop == StructuredBulkMutation.Stop.CANCELLED -> R.string.search_bulk_cancelled_after
                    else -> R.string.search_bulk_partial_after
                }))
            }
        }
    }

    private fun focusedRow(): ResultRow? {
        if (!::list.isInitialized || !::adapter.isInitialized) return null
        val holder = list.findFocus()?.let(list::findContainingViewHolder) as? ResultsAdapter.Holder ?: return null
        return adapter.rowAt(holder.bindingAdapterPosition)?.takeIf { it.origin == holder.bound }
    }

    private fun exact(row: ResultRow): MailDb.CachedMessage? =
        AccountRemoval.withCurrentAccount(this, row.account) {
            if (db.mailboxUidValidity(row.origin.accountId, row.origin.folder) != row.origin.uidValidity) null
            else db.searchResultRow(row.origin)
        }

    /** Explicit reader actions can fetch content; search itself never does. */
    private fun open(row: ResultRow) {
        if (selecting || bulkBusy || mutating) return
        val session = current ?: return
        session.bulkSeedValid = false
        val revision = ++actionRevision
        val press = navigation
        actionJob?.cancel()
        val engine = MailSyncEngine.get(applicationContext)
        actionJob = lifecycleScope.launch {
            val entry = withContext(Dispatchers.IO) {
                try {
                    engine.prepareEntry(row.origin.accountId)?.takeIf {
                        it.account == row.account && exact(row) != null
                    }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { null }
            }
            if (current !== session || revision != actionRevision || navigation != press ||
                selecting || bulkBusy || mutating || isFinishing || destroying ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !hasWindowFocus()) return@launch
            if (entry == null || !engine.isCurrent(entry) || session.rows[row.origin]?.account != row.account) {
                toast(R.string.mailbox_changed_refresh)
                reconcile(row.origin)
                return@launch
            }
            requestedFocus = row.origin
            readerOrigin = row.origin
            reader.launch(Intent(this@StructuredSearchActivity, ReadActivity::class.java)
                .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, row.origin.accountId)
                .putExtra(ReadActivity.EXTRA_FOLDER, row.origin.folder)
                .putExtra(ReadActivity.EXTRA_UID_VALIDITY, row.origin.uidValidity)
                .putExtra(ReadActivity.EXTRA_MAILBOX_REVISION, entry.mailboxRevision)
                .putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(row.origin.uid))
                .putExtra(ReadActivity.EXTRA_INDEX, 0))
        }
    }

    private fun reconcile(origin: SearchOrigin) {
        val s = current ?: return
        s.bulkSeedValid = false
        reconcileJob?.cancel()
        val snapshot = listOfNotNull(s.rows[origin])
        reconcileJob = lifecycleScope.launch {
            val changes = withContext(Dispatchers.IO) {
                snapshot.map { row ->
                    val fresh = exact(row)
                    val match = if (fresh == null) false else db.matchesCachedSearch(row.origin, s.criteria)
                    row to if (match == false || fresh == null) null else row.copy(message = fresh)
                }
            }
            if (current !== s) return@launch
            for ((old, fresh) in changes) {
                // A newly verified server batch must not be overwritten by an older reconciliation.
                if (s.rows[old.origin] != old) continue
                if (fresh == null) s.rows.remove(old.origin) else s.rows[old.origin] = fresh
            }
            render(s)
        }
    }

    private fun actions(row: ResultRow) {
        if (selecting || bulkBusy) return
        val fresh = exact(row) ?: run { toast(R.string.mailbox_changed_refresh); reconcile(row.origin); return }
        val actual = row.copy(message = fresh)
        val title = row.message.subject.ifBlank { row.message.fromName }
        val labels = arrayOf(getString(R.string.structured_open),
            getString(if (fresh.seen) R.string.action_mark_unread else R.string.action_mark_read),
            getString(if (fresh.flagged) R.string.action_unstar else R.string.action_star),
            getString(R.string.action_reply), getString(R.string.action_reply_all), getString(R.string.action_forward),
            getString(R.string.action_move), getString(R.string.action_trash), getString(R.string.action_delete_perm))
        val s = current
        AlertDialog.Builder(this).setTitle(title).setItems(labels) { _, which ->
            if (current !== s || exact(actual) == null) { toast(R.string.mailbox_changed_refresh); return@setItems }
            when (which) {
                0 -> open(actual)
                1 -> queueSeen(actual, !fresh.seen)
                2 -> mutate(actual, { svc -> svc.setFlagged(actual.origin.uid, !fresh.flagged) }) {
                    db.setFlagged(actual.origin.accountId, actual.origin.folder, actual.origin.uid, !fresh.flagged, actual.origin.uidValidity)
                }
                3, 4, 5 -> compose(actual, which)
                6 -> pickFolder(actual.account) { target -> if (target != actual.origin.folder) move(actual, target) }
                7 -> trash(actual)
                8 -> {
                    val dialog = AlertDialog.Builder(this).setMessage(R.string.confirm_delete_perm)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            mutate(actual, { it.deletePermanent(this, actual.origin.uid) }) { deleteLocal(actual) }
                        }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
                }
            }
        }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
    }

    private fun service(row: ResultRow) = ImapService(row.account, row.origin.folder, row.origin.uidValidity)
    private fun redact(row: ResultRow) {
        if (row.origin.folder.equals("INBOX", true))
            Notifier.reconcileKnownMailboxChanges(this, row.origin.accountId, row.origin.uidValidity, listOf(row.origin.uid))
    }
    private fun deleteLocal(row: ResultRow) {
        db.delete(row.origin.accountId, row.origin.folder, row.origin.uid, row.origin.uidValidity)
        redact(row)
    }

    private fun queueSeen(row: ResultRow, seen: Boolean) {
        if (MailboxMarkRead.running(row.origin.accountId, row.origin.folder)) { toast(R.string.search_bulk_busy); return }
        if (mutating || bulkBusy || selecting || exact(row) == null) { toast(R.string.mailbox_changed_refresh); return }
        val session = current
        session?.bulkSeedValid = false
        mutating = true
        actionJob = lifecycleScope.launch {
            val failure = try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val owner = MailSyncEngine.get(applicationContext).prepareEntry(row.origin.accountId)
                            ?.takeIf { it.account == row.account } ?: throw ImapService.MailboxChanged()
                        ReaderSeenWrites.write(applicationContext, ReaderSeenWrites.Target(owner,
                            row.origin.folder, row.origin.uidValidity, row.origin.uid), seen, explicit = true).failure
                    }.getOrElse { it }
                }
            } finally { mutating = false }
            if (current !== session || isFinishing) return@launch
            if (failure == null) reconcile(row.origin) else actionError(failure)
        }
    }

    private fun mutate(row: ResultRow, operation: (ImapService) -> Boolean, commit: () -> Unit) {
        if (MailboxMarkRead.running(row.origin.accountId, row.origin.folder)) { toast(R.string.search_bulk_busy); return }
        if (mutating || bulkBusy || selecting || exact(row) == null) { toast(R.string.mailbox_changed_refresh); return }
        mutating = true
        val s = current
        s?.bulkSeedValid = false
        actionJob = lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    remoteLane.withLock {
                        runCatching {
                            if (MailboxMarkRead.running(row.origin.accountId, row.origin.folder)) throw IllegalStateException("Mailbox busy")
                            if (exact(row) == null) throw ImapService.MailboxChanged()
                            com.shomer.email.mail.SeenSync.serializeServerMutation {
                            val ok = operation(service(row))
                            MailboxMutationCompletion.finish(ok) {
                                AccountRemoval.withCurrentAccount(this@StructuredSearchActivity, row.account) {
                                    if (db.mailboxUidValidity(row.origin.accountId, row.origin.folder) != row.origin.uidValidity) false
                                    else { commit(); true }
                                } == true
                            }
                            }
                        }
                    }
                }
            } finally { mutating = false }
            if (current !== s || isFinishing) return@launch
            when (result.getOrNull()) {
                MailboxMutationCompletion.Outcome.CONFIRMED -> reconcile(row.origin)
                MailboxMutationCompletion.Outcome.NEEDS_REFRESH -> toast(R.string.mailbox_mutation_refresh_before_retry)
                else -> actionError(result.exceptionOrNull())
            }
        }
    }
    private fun move(row: ResultRow, destination: String) =
        mutate(row, { it.moveTo(this, row.origin.uid, destination) }) { deleteLocal(row) }

    private fun trash(row: ResultRow) {
        if (mutating || bulkBusy || selecting) return
        val revision = ++actionRevision
        val s = current
        actionJob?.cancel()
        actionJob = lifecycleScope.launch {
            val target = withContext(Dispatchers.IO) { remoteLane.withLock {
                if (exact(row) == null) null else runCatching { service(row).findTrashFolder() }.getOrNull()
            } }
            if (revision != actionRevision || current !== s || isFinishing) return@launch
            when (target) {
                null -> toast(R.string.mailbox_no_trash)
                row.origin.folder -> toast(R.string.mailbox_already_trash)
                else -> move(row, target)
            }
        }
    }

    private fun compose(row: ResultRow, which: Int) {
        if (bulkBusy || selecting) return
        val s = current
        val revision = ++actionRevision
        actionJob?.cancel()
        actionJob = lifecycleScope.launch {
            val message = withContext(Dispatchers.IO) { remoteLane.withLock {
                runCatching {
                    if (exact(row) == null) null
                    else db.message(row.origin.accountId, row.origin.folder, row.origin.uid, row.origin.uidValidity)?.let {
                        MessageComposeActions.loadPreparedSource(this@StructuredSearchActivity, db, row.account, it, replying = which != 5)
                    }
                }.getOrNull()
            } }
            fun valid() = current === s && revision == actionRevision && !isFinishing &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && exact(row) != null
            repeat(8) { if (valid() && !hasWindowFocus()) delay(25) }
            if (!valid() || !hasWindowFocus()) return@launch
            if (message == null) MessageComposeActions.unavailable(this@StructuredSearchActivity)
            else if (which == 5) MessageComposeActions.forward(this@StructuredSearchActivity, row.account, message) { valid() && hasWindowFocus() }
            else MessageComposeActions.reply(this@StructuredSearchActivity, row.account, message, which == 4) { valid() && hasWindowFocus() }
        }
    }

    private fun actionError(e: Throwable?) {
        if (e is LegacyMove.Interrupted) LegacyMoveNotice.show(this, e.state)
        else toast(when (e) {
            is ImapService.MailboxChanged -> R.string.mailbox_changed_refresh
            is ImapService.SafeDeleteUnavailable -> R.string.mailbox_targeted_delete_unavailable
            else -> R.string.mailbox_flag_failed
        })
    }
    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()

    override fun onResume() {
        super.onResume()
        if (::list.isInitialized) updateTouchBar()
        if (::db.isInitialized) (readerOrigin ?: requestedFocus)?.let(::reconcile)
    }

    override fun onPause() {
        selectionHold.reset()
        selectionKeyDown = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) selectionHold.reset()
    }

    override fun onBackPressed() {
        if (bulkBusy) { bulkStop?.set(true); return }
        if (selecting) { resetSelection(false); current?.let(::render); return }
        super.onBackPressed()
    }

    override fun onDestroy() {
        destroying = true
        bulkStop?.set(true)
        bulkJob?.cancel()
        activeBulkDialog?.dismiss()
        activeBulkDialog = null
        cancelSearch()
        ++pickerRevision
        pickerJob?.cancel()
        actionJob?.cancel()
        activeChoiceDialog?.dismiss()
        activeFormDialog?.dismiss()
        activeChoiceDialog = null
        activeFormDialog = null
        super.onDestroy()
    }

    private inner class ResultsAdapter : RecyclerView.Adapter<ResultsAdapter.Holder>() {
        private var rows = emptyList<ResultRow>()
        private var selectionMode = false
        private var checkedRows = emptySet<SearchOrigin>()
        private val selectionPayload = Any()
        private val ids = mutableMapOf<SearchOrigin, Long>()
        private var nextId = 0L
        init { setHasStableIds(true) }
        fun rowAt(position: Int) = rows.getOrNull(position)
        fun positionOf(origin: SearchOrigin) = rows.indexOfFirst { it.origin == origin }
        fun submit(next: List<ResultRow>, mode: Boolean = false, checked: Set<SearchOrigin> = emptySet()): Boolean {
            val visibleChecked = if (mode) next.mapNotNull { it.origin.takeIf(checked::contains) }.toSet() else emptySet()
            if (rows == next && selectionMode == mode) {
                if (checkedRows != visibleChecked) {
                    val toggled = (checkedRows - visibleChecked) + (visibleChecked - checkedRows)
                    checkedRows = visibleChecked
                    // Update only the checkbox/state description. A row selection
                    // must not recreate/re-focus the whole list during a key release.
                    rows.forEachIndexed { index, row ->
                        if (row.origin in toggled) notifyItemChanged(index, selectionPayload)
                    }
                }
                return false
            }
            cancelOkActivation()
            selectionHold.reset()
            rows = next
            selectionMode = mode
            checkedRows = visibleChecked
            ids.keys.retainAll(next.map { it.origin }.toSet())
            notifyDataSetChanged()
            return true
        }
        override fun getItemId(position: Int) = rowAt(position)?.origin?.let { ids.getOrPut(it) { nextId++ } } ?: RecyclerView.NO_ID
        override fun getItemCount() = rows.size
        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            var bound: SearchOrigin? = null
            val check: CheckBox = v.findViewById(R.id.structuredRowCheck)
            val who: TextView = v.findViewById(R.id.structuredRowFrom)
            val subject: TextView = v.findViewById(R.id.structuredRowSubject)
            val origin: TextView = v.findViewById(R.id.structuredRowOrigin)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(layoutInflater.inflate(R.layout.item_structured_search, parent, false))
        override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
            val row = rowAt(position)
            if (row != null && holder.bound == row.origin && payloads.isNotEmpty() &&
                payloads.all { it === selectionPayload }) bindSelection(holder, row)
            else onBindViewHolder(holder, position)
        }
        private fun bindSelection(holder: Holder, row: ResultRow) {
            holder.check.isFocusable = false
            holder.check.isFocusableInTouchMode = false
            holder.check.isClickable = false
            holder.check.visibility = if (selectionMode) View.VISIBLE else View.GONE
            holder.check.isChecked = row.origin in checkedRows
            holder.itemView.contentDescription = listOfNotNull(
                if (selectionMode) getString(if (holder.check.isChecked) R.string.search_bulk_checked else R.string.search_bulk_unchecked) else null,
                holder.who.text, holder.subject.text, holder.origin.text).joinToString(". ")
        }
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = rows[position]
            holder.bound = row.origin
            val msg = row.message
            holder.who.text = (if (msg.seen) "" else "● ") + msg.fromName.ifBlank { msg.fromEmail } + if (msg.flagged) " ★" else ""
            holder.subject.text = msg.subject + if (msg.attachmentState == AttachmentState.PRESENT)
                getString(R.string.structured_attachment_suffix) else ""
            holder.origin.text = getString(R.string.structured_origin_fmt, row.account.email, msg.folder,
                if (row.verified) "" else getString(R.string.structured_cached_suffix)) + " · " +
                MessageDateLabel.inbox(msg.dateMillis, System.currentTimeMillis(),
                    use24Hour = { android.text.format.DateFormat.is24HourFormat(this@StructuredSearchActivity) })
            bindSelection(holder, row)
            fun boundRow() = rowAt(holder.bindingAdapterPosition)?.takeIf { it.origin == holder.bound }
            holder.itemView.setOnClickListener { boundRow()?.let { if (selecting) toggleRow(it) else open(it) } }
            holder.itemView.setOnLongClickListener { boundRow()?.let { if (selecting) bulkMenu() else actions(it) }; true }
        }
        override fun onViewRecycled(holder: Holder) { holder.bound = null; super.onViewRecycled(holder) }
    }
}
