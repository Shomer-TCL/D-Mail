package com.shomer.email.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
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
    }

    override val okClicksOnRelease = true
    override fun focusedRowIdentity(view: View?): Long? =
        if (!::list.isInitialized) null else view?.let(list::findContainingViewHolder)?.let { holder ->
            (holder as? ResultsAdapter.Holder)?.bound?.takeIf { adapter.rowAt(holder.bindingAdapterPosition)?.origin == it }
                ?.let { holder.itemId }
        }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) ++navigation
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
        title = findViewById(R.id.structuredTitle)
        status = findViewById(R.id.structuredStatus)
        edit = findViewById(R.id.structuredEdit)
        loadMore = findViewById(R.id.structuredMore)
        list = findViewById(R.id.structuredResults)
        list.layoutManager = LinearLayoutManager(this)
        list.viewTreeObserver.addOnGlobalFocusChangeListener { _, _ -> cancelOkActivation() }
        adapter = ResultsAdapter()
        list.adapter = adapter
        edit.setOnClickListener { editSearch() }
        findViewById<Button>(R.id.structuredClear).setOnClickListener { clear() }
        loadMore.setOnClickListener { nextPage() }
        setSoftKeys(getString(R.string.select_actions), { focusedRow()?.let(::actions) ?: editSearch() },
            getString(R.string.structured_edit), { editSearch() })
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
            .showWithSoftKeys()
    }

    private fun editSearch() {
        if (mutating) return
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
    private fun pickFolder(account: MailAccount, chosen: (String) -> Unit) {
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
                .setTitle(if (pair.second) R.string.structured_cached_folders else R.string.folders_title)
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
        if (mutating) return
        cancelSearch()
        if (!restoring) requestedFocus = null
        val selectedAccounts = accounts().filter { chosen.type == SearchScope.ALL_ACCOUNTS || it.id == chosen.accountId }
        if (selectedAccounts.isEmpty()) { toast(R.string.account_store_unavailable); return }
        scope = chosen
        visibleLimit = PAGE
        val s = Session(criteria, chosen, selectedAccounts)
        current = s
        adapter.submit(emptyList())
        title.text = scopeLabel(chosen)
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
        if (mutating) return
        cancelSearch()
        pickerJob?.cancel()
        ++pickerRevision
        requestedFocus = null
        scope = baseScope
        adapter.submit(emptyList())
        title.setText(R.string.structured_search)
        status.setText(R.string.structured_choose)
        loadMore.visibility = View.GONE
        showQuick()
    }

    private fun nextPage() {
        val s = current ?: return
        if (running || mutating) return
        if (s.rows.size > visibleLimit) {
            visibleLimit = (visibleLimit + PAGE).coerceAtMost(MAX_RESULTS)
            render(s)
        } else if (!s.capped) startRound(s)
    }

    private fun startRound(s: Session) {
        if (current !== s || running || s.capped) return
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
        s.rows.entries.removeAll { (origin, _) ->
            origin.accountId == box.accountId && origin.folder == box.folder && origin.uidValidity != validity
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
        val sorted = s.rows.values.sortedWith(compareByDescending<ResultRow> { it.message.dateMillis }
            .thenBy { it.origin.accountId }.thenBy { it.origin.folder }.thenByDescending { it.origin.uid })
        val shown = sorted.take(visibleLimit)
        val changed = adapter.submit(shown)
        val remotePending = s.remote.values.any { it.pending }
        val remotePartial = s.remote.values.any { it.partial } || s.partialFolders.isNotEmpty()
        val localPending = s.local.values.any { !it.done }
        val cachedOnly = shown.count { !it.verified }
        status.text = when {
            running -> getString(R.string.structured_searching_fmt, shown.size, cachedOnly)
            s.capped -> getString(R.string.structured_limit_fmt, shown.size)
            remotePartial -> getString(R.string.structured_partial_fmt, shown.size, cachedOnly)
            remotePending || sorted.size > shown.size -> getString(R.string.structured_more_fmt, shown.size, cachedOnly)
            cachedOnly > 0 -> getString(R.string.structured_cache_fmt, shown.size, cachedOnly)
            s.localPartial && s.remote.isEmpty() -> getString(R.string.structured_partial_fmt, shown.size, cachedOnly)
            else -> getString(R.string.structured_done_fmt, shown.size)
        }
        loadMore.visibility = if (!running && (sorted.size > shown.size || !s.capped && (remotePending || remotePartial && localPending))) View.VISIBLE else View.GONE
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
        if (shown.isEmpty() && hadListFocus) edit.requestFocus()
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
        if (exact(row) == null) { toast(R.string.mailbox_changed_refresh); reconcile(row.origin); return }
        requestedFocus = row.origin
        readerOrigin = row.origin
        reader.launch(Intent(this, ReadActivity::class.java)
            .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, row.origin.accountId)
            .putExtra(ReadActivity.EXTRA_FOLDER, row.origin.folder)
            .putExtra(ReadActivity.EXTRA_UID_VALIDITY, row.origin.uidValidity)
            .putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(row.origin.uid))
            .putExtra(ReadActivity.EXTRA_INDEX, 0))
    }

    private fun reconcile(origin: SearchOrigin) {
        val s = current ?: return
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
                1 -> mutate(actual, { svc -> svc.setSeen(actual.origin.uid, !fresh.seen) }) {
                    db.setSeen(actual.origin.accountId, actual.origin.folder, actual.origin.uid, !fresh.seen, actual.origin.uidValidity)
                    if (!fresh.seen) redact(actual)
                }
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

    private fun mutate(row: ResultRow, operation: (ImapService) -> Boolean, commit: () -> Unit) {
        if (mutating || exact(row) == null) { toast(R.string.mailbox_changed_refresh); return }
        mutating = true
        val s = current
        actionJob = lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    remoteLane.withLock {
                        runCatching {
                            if (exact(row) == null) throw ImapService.MailboxChanged()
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
        if (mutating) return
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
            else if (which == 5) MessageComposeActions.forward(this@StructuredSearchActivity, row.account, message, ::valid)
            else MessageComposeActions.reply(this@StructuredSearchActivity, row.account, message, which == 4, ::valid)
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
        if (::db.isInitialized) (readerOrigin ?: requestedFocus)?.let(::reconcile)
    }

    override fun onDestroy() {
        destroying = true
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
        private val ids = mutableMapOf<SearchOrigin, Long>()
        private var nextId = 0L
        init { setHasStableIds(true) }
        fun rowAt(position: Int) = rows.getOrNull(position)
        fun positionOf(origin: SearchOrigin) = rows.indexOfFirst { it.origin == origin }
        fun submit(next: List<ResultRow>): Boolean {
            if (rows == next) return false
            cancelOkActivation()
            rows = next
            ids.keys.retainAll(next.map { it.origin }.toSet())
            notifyDataSetChanged()
            return true
        }
        override fun getItemId(position: Int) = rowAt(position)?.origin?.let { ids.getOrPut(it) { nextId++ } } ?: RecyclerView.NO_ID
        override fun getItemCount() = rows.size
        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            var bound: SearchOrigin? = null
            val who: TextView = v.findViewById(R.id.structuredRowFrom)
            val subject: TextView = v.findViewById(R.id.structuredRowSubject)
            val origin: TextView = v.findViewById(R.id.structuredRowOrigin)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(layoutInflater.inflate(R.layout.item_structured_search, parent, false))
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
            holder.itemView.contentDescription = listOf(holder.who.text, holder.subject.text, holder.origin.text).joinToString(". ")
            fun boundRow() = rowAt(holder.bindingAdapterPosition)?.takeIf { it.origin == holder.bound }
            holder.itemView.setOnClickListener { boundRow()?.let(::open) }
            holder.itemView.setOnLongClickListener { boundRow()?.let(::actions); true }
        }
        override fun onViewRecycled(holder: Holder) { holder.bound = null; super.onViewRecycled(holder) }
    }
}
