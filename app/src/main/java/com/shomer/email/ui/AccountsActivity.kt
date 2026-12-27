package com.shomer.email.ui

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.shomer.email.R
import com.shomer.email.Settings
import com.shomer.email.db.MailDb
import com.shomer.email.dpad.stepRow
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.AccountInboxUnreadSnapshot
import com.shomer.email.mail.AccountListRefreshGate
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.InboxOpenHandoff
import com.shomer.email.mail.InboxOpenReceipt
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailboxMarkRead
import com.shomer.email.mail.UnreadCountPeriod
import com.shomer.email.security.AccountStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Account picker: every signed-in account with its unread count. */
class AccountsActivity : SoftKeyActivity() {

    private data class Row(val account: MailAccount, val scope: AccountListRefreshGate.Scope,
                           val countZone: java.util.TimeZone, var unread: Int, var live: Boolean)

    private val rows = ArrayList<Row>()
    private lateinit var adapter: Adapter
    private var list: RecyclerView? = null
    private val stableIds = mutableMapOf<String, Long>()
    private var nextStableId = 0L
    private var lastAccountFocus: String? = null
    private var reloadVersion = 0L
    private var navigationVersion = 0L
    private var counters: Job? = null
    private val refreshGate = AccountListRefreshGate.process

    private fun accountAt(holder: RecyclerView.ViewHolder?): Row? {
        holder ?: return null
        return rows.getOrNull(holder.bindingAdapterPosition)
            ?.takeIf { stableIds[it.account.id] == holder.itemId }
    }

    override fun focusedRowIdentity(view: View?): Long? =
        if (view == null) null else list?.findContainingViewHolder(view)?.itemId
            ?.takeUnless { it == RecyclerView.NO_ID }

    override val okClicksOnRelease = true

    // up/down: exactly one account per press
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) navigationVersion++
        val actionVersion = navigationVersion
        if (list?.stepRow(event) { actionVersion == navigationVersion } == true) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_accounts)
        lastAccountFocus = savedInstanceState?.getString("focusedAccount")
        com.shomer.email.input.SoftKeys.maybeOfferSetup(this)
        val list = findViewById<RecyclerView>(R.id.accountList)
        this.list = list
        list.layoutManager = LinearLayoutManager(this)
        adapter = Adapter()
        list.adapter = adapter

        findViewById<Button>(R.id.addAccountButton).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }
        findViewById<Button>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // Local committed changes and prior in-flight account-list completions
        // update the relevant visible row, never trigger an all-account request.
        val db = MailDb.get(this)
        lifecycleScope.launch {
            db.confirmedAccountUnreadChanges.collect { id -> refreshCachedRow(id, justCompleted = false) }
        }
        lifecycleScope.launch {
            db.inboxEnvelopeChanges.collect { id -> refreshCachedRow(id, justCompleted = false) }
        }
        lifecycleScope.launch {
            refreshGate.completions.collect { completion ->
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing) return@collect
                val row = rows.firstOrNull { it.account.id == completion.scope.account.id } ?: return@collect
                if (!scopeStillCurrent(row)) { reload(); return@collect }
                refreshCachedRow(row.account.id, justCompleted = !completion.superseded && row.scope == completion.scope)
                if (completion.superseded || row.scope != completion.scope) {
                    // A settings/account change waited for the old socket to unwind.
                    // A failed request in the SAME scope is retried on the next visit,
                    // not in a completion-driven retry loop.
                    val revision = reloadVersion
                    launch { refreshRow(row, revision) }
                }
            }
        }
        // A process-owned mark-read may progress while the account list is visible.
        // Refresh only cached displays during batches. On a terminal result reload
        // through the same per-account gate, not an unconditional network sweep.
        lifecycleScope.launch {
            var known = MailboxMarkRead.states.value
            MailboxMarkRead.states.collect { states ->
                val changed = states.values.filter { known[it.key]?.token != it.token ||
                    known[it.key]?.verified != it.verified || known[it.key]?.running != it.running }
                known = states
                for (progress in changed) {
                    if (progress.verified > 0L) refreshGate.invalidateDisplay(progress.key.accountId)
                    refreshCachedRow(progress.key.accountId, justCompleted = false)
                }
                if (changed.any { !it.running } && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing) reload()
            }
        }

        // Soft keys (when enabled).
        setSoftKeys(
            getString(R.string.settings), { startActivity(Intent(this, SettingsActivity::class.java)) },
            getString(R.string.add_account), { startActivity(Intent(this, SetupActivity::class.java)) }
        )
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("focusedAccount", lastAccountFocus)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        counters?.cancel()
        ++reloadVersion
        ++navigationVersion
        super.onPause()
    }

    private fun reload(explicitFocus: String? = null) {
        val recycler = list ?: return
        val focus = currentFocus
        val oldFocused = focus?.let(recycler::findContainingViewHolder)
        val restore = explicitFocus ?: accountAt(oldFocused)?.account?.id ?: lastAccountFocus
        val takeFocus = explicitFocus != null || focus == null || focus === recycler || oldFocused != null
        val revision = ++reloadVersion
        counters?.cancel()
        val keyboard = navigationVersion
        val accounts = runCatching { AccountStore.list(this) }.getOrElse {
            refreshGate.configure(emptyList(), SystemClock.elapsedRealtime())
            rows.clear()
            adapter.notifyDataSetChanged()
            showUnavailable()
            return
        }
        if (accounts.isEmpty()) {
            refreshGate.configure(emptyList(), SystemClock.elapsedRealtime())
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        val db = MailDb.get(this)
        rows.clear()
        val countZone = java.util.TimeZone.getDefault()
        val days = Settings.unreadCountDays(this)
        val cutoff = UnreadCountPeriod.cutoff(days, zone = countZone)
        val pageSize = Settings.pageSize(this)
        val scopes = accounts.map { AccountListRefreshGate.Scope(it, days, cutoff, countZone.id, pageSize) }
        refreshGate.configure(scopes, SystemClock.elapsedRealtime())
        for (scope in scopes) {
            val snapshot = countSnapshot(db, scope)
            val display = refreshGate.display(scope, snapshot, SystemClock.elapsedRealtime())
            // Reused successful counts and local fallback both use the cached label.
            rows.add(Row(scope.account, scope, countZone, display.unread, live = false))
        }
        adapter.notifyDataSetChanged()
        if (takeFocus) {
            val position = rows.indexOfFirst { it.account.id == restore }.takeIf { it >= 0 } ?: 0
            val chosen = adapter.getItemId(position)
            recycler.doOnNextLayout {
                if (revision == reloadVersion && keyboard == navigationVersion && !isFinishing) {
                    recycler.findViewHolderForItemId(chosen)?.itemView?.requestFocus()
                }
            }
            recycler.scrollToPosition(position)
        }
        // Each account independently admits a socket request. Fresh successful
        // accounts skip it; failures and unvisited/new accounts remain eligible.
        val snapshot = rows.toList()
        counters = lifecycleScope.launch {
            for (row in snapshot) launch { refreshRow(row, revision) }
        }
    }

    private fun countSnapshot(db: MailDb, scope: AccountListRefreshGate.Scope): AccountInboxUnreadSnapshot {
        val cached = db.accountInboxUnreadSnapshot(scope.account.id, scope.cutoff)
        // All Mail and Inbox may share flags. Include any verified process-owned
        // mark-read in this account, without assuming a particular provider layout.
        val marks = MailboxMarkRead.states.value.values.filter { it.key.accountId == scope.account.id && it.verified > 0L }
        return cached.copy(markReadToken = marks.maxOfOrNull { it.token } ?: 0L,
            markReadVerified = marks.sumOf { it.verified })
    }

    private fun scopeStillCurrent(row: Row): Boolean {
        val now = runCatching { AccountStore.get(this, row.account.id) }.getOrNull()
        val zone = java.util.TimeZone.getDefault()
        val days = Settings.unreadCountDays(this)
        return now == row.account && row.scope.days == days && row.scope.zoneId == zone.id &&
            row.scope.cutoff == UnreadCountPeriod.cutoff(days, zone = zone) &&
            row.scope.pageSize == Settings.pageSize(this)
    }

    private fun refreshCachedRow(id: String, justCompleted: Boolean) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing) return
        val position = rows.indexOfFirst { it.account.id == id }
        if (position == RecyclerView.NO_POSITION) return
        val row = rows[position]
        if (!scopeStillCurrent(row)) return
        val display = refreshGate.display(row.scope, countSnapshot(MailDb.get(this), row.scope), SystemClock.elapsedRealtime())
        val live = display.recentServerCount && (justCompleted || row.live)
        if (row.unread != display.unread || row.live != live) {
            row.unread = display.unread
            row.live = live
            adapter.notifyItemChanged(position)
        }
    }

    private suspend fun refreshRow(row: Row, revision: Long) {
        if (revision != reloadVersion || !scopeStillCurrent(row)) return
        val db = MailDb.get(this)
        val didRequest = withContext(Dispatchers.IO) {
            // Admission happens on IO so a coroutine cancelled before starting cannot
            // strand a ticket. An already-running request finishes its memo in IO,
            // even when its original Activity is no longer visible.
            val ticket = refreshGate.begin(row.scope, SystemClock.elapsedRealtime()) ?: return@withContext false
            var completed: AccountListRefreshGate.Result? = null
            try {
                if (!currentCoroutineContext().isActive) return@withContext false
                val initial = countSnapshot(db, row.scope)
                val validity = initial.validity
                val newest = if (validity > 0) db.newestUid(row.account.id, "INBOX", validity) else 0L
                val result = ImapService(row.account, "INBOX").inboxOverview(
                    validity, newest, row.scope.pageSize, row.scope.cutoff, row.countZone)
                completed = AccountRemoval.withCurrentAccount(this@AccountsActivity, row.account) {
                    // Hold the same short DB monitor for comparison + optional metadata
                    // commit; no network in the account/DB ownership locks.
                    synchronized(db) {
                        val beforeCommit = countSnapshot(db, row.scope)
                        val accepted = result.page?.let { page ->
                            runCatching {
                                db.cacheInboxEnvelopes(row.account.id, page.uidValidity,
                                    page.mailboxObservation, page.envelopes)
                            }.getOrDefault(false)
                        } ?: true
                        val receipt = if (accepted) runCatching {
                            result.head?.let { head ->
                                val cache = db.inboxMetadataCache(row.account.id)
                                val fetched = result.page?.envelopes?.map { it.uid }.orEmpty()
                                InboxOpenReceipt.create(row.account, head, accepted, cache, row.scope.pageSize, fetched,
                                    SystemClock.elapsedRealtime())
                            }
                        }.getOrNull() else null
                        val after = countSnapshot(db, row.scope)
                        val trustworthy = initial == beforeCommit &&
                            beforeCommit.markReadToken == after.markReadToken &&
                            beforeCommit.markReadVerified == after.markReadVerified &&
                            after.unread <= result.unread
                        AccountListRefreshGate.Result(result.unread, after, trustworthy, receipt)
                    }
                }
            } catch (_: Exception) {
                // A failed request has no success TTL. Keep explicit local fallback.
            } finally {
                refreshGate.finish(ticket, completed, SystemClock.elapsedRealtime())
            }
            true
        }
        // Also re-read an admitted-as-fresh row: a previous visit may have
        // completed between the initial cached render and this IO admission.
        if (revision == reloadVersion && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            refreshCachedRow(row.account.id, justCompleted = didRequest)
    }

    private fun open(account: MailAccount) {
        val live = runCatching { AccountStore.get(this, account.id) }.getOrElse {
            showUnavailable()
            return
        }
        if (live == null) {
            reload()
            return
        }
        lastAccountFocus = account.id
        val row = rows.firstOrNull { it.account == live }
        // The memo does not renew receipt age or allow a second transfer on Back.
        val receipt = row?.takeIf(::scopeStillCurrent)?.let { refreshGate.takeReceipt(it.scope, SystemClock.elapsedRealtime()) }
        val token = InboxOpenHandoff.process.offer(receipt)
        startActivity(
            Intent(this, MessageListActivity::class.java)
                .putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, account.id)
                .putExtra(MessageListActivity.EXTRA_INBOX_OPEN_HANDOFF, token)
                // Coming from an inbox's own menu, this replaces that inbox.
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
    }

    private fun longPress(account: MailAccount) {
        val actions = accountMenuActions(rows.map { it.account.id }, account.id)
        if (actions.isEmpty()) return
        lastAccountFocus = account.id
        val items = actions.map { getString(it.label) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(account.email)
            .setItems(items) { _, which ->
                when (actions[which]) {
                    AccountMenuAction.MOVE_UP -> reorder(account.id, -1)
                    AccountMenuAction.MOVE_DOWN -> reorder(account.id, +1)
                    AccountMenuAction.EDIT -> startActivity(
                        Intent(this, SetupActivity::class.java)
                            .putExtra(SetupActivity.EXTRA_ACCOUNT_ID, account.id)
                    )
                    AccountMenuAction.REMOVE -> requestRemoval(account)
                }
            }
            .showWithSoftKeys()
    }

    private fun showUnavailable() {
        if (!isFinishing) Toast.makeText(this, R.string.account_store_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun reorder(accountId: String, delta: Int) {
        lifecycleScope.launch {
            val reordered = withContext(Dispatchers.IO) {
                runCatching { AccountStore.move(applicationContext, accountId, delta) }
            }
            if (!isFinishing && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                if (reordered.isSuccess) reload(accountId)
                else Toast.makeText(this@AccountsActivity, R.string.account_order_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private var removalInProgress = false

    private fun requestRemoval(account: MailAccount) {
        if (removalInProgress) return
        val dialog = AlertDialog.Builder(this)
            .setMessage(getString(R.string.confirm_remove_account, account.email))
            .setPositiveButton(R.string.remove_account_confirm) { _, _ -> removeIfNoUnsent(account.id) }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
        dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).apply {
            isFocusableInTouchMode = true
            requestFocus()
        }
    }

    private fun removeIfNoUnsent(id: String) {
        if (removalInProgress) return
        removalInProgress = true
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { AccountRemoval.tryRemove(applicationContext, id) }
            removalInProgress = false
            if (isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            when (result) {
                AccountRemoval.Result.Removed -> reload()
                AccountRemoval.Result.CleanupPending -> {
                    Toast.makeText(this@AccountsActivity, R.string.remove_account_cleanup_pending, Toast.LENGTH_LONG).show()
                    reload()
                }
                AccountRemoval.Result.Failed -> AlertDialog.Builder(this@AccountsActivity)
                    .setMessage(R.string.remove_account_failed)
                    .setPositiveButton(android.R.string.ok, null).showWithSoftKeys()
                is AccountRemoval.Result.Blocked -> {
                    val detail = AlertDialog.Builder(this@AccountsActivity)
                        .setTitle(R.string.remove_account_blocked)
                        .setMessage(getString(R.string.remove_account_unsent_counts, result.drafts,
                            result.outbox, result.recovered, result.openComposers, result.sentCopies,
                            result.draftCleanups))
                        .setPositiveButton(android.R.string.ok, null)
                    if (result.sentCopies > 0) detail.setNeutralButton(R.string.sent_manage_copies) { _, _ ->
                        SentCopyRecovery.show(this@AccountsActivity, id)
                    }
                    if (result.draftCleanups > 0) detail.setNegativeButton(R.string.draft_cleanup_title) { _, _ ->
                        com.shomer.email.mail.PendingMail.showDraftCleanup(this@AccountsActivity, id)
                    }
                    detail.show()
                }
            }
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {
        init { setHasStableIds(true) }

        override fun getItemId(position: Int): Long =
            rows.getOrNull(position)?.let { stableIds.getOrPut(it.account.id) { nextStableId++ } }
                ?: RecyclerView.NO_ID

        inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.accountName)
            val email: TextView = v.findViewById(R.id.accountEmail)
            val unread: TextView = v.findViewById(R.id.accountUnread)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_account, parent, false))

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = rows[position]
            holder.name.text = row.account.displayName.ifBlank { row.account.email }
            holder.email.text = row.account.email
            val label = resources.getQuantityString(R.plurals.unread_count, row.unread, row.unread)
            holder.unread.text = if (row.live) label else getString(R.string.unread_count_cached, label)
            // Cached status is already explicit in its label. Keep the small
            // email/count legible in Light/System-day; retain Night opacities.
            val light = (holder.itemView.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) != android.content.res.Configuration.UI_MODE_NIGHT_YES
            holder.email.alpha = if (light) 0.85f else 0.7f
            holder.unread.alpha = if (row.live) 1f else if (light) 0.95f else 0.6f
            holder.itemView.setOnFocusChangeListener { _, focused ->
                if (focused) accountAt(holder)?.account?.let { lastAccountFocus = it.id }
            }
            holder.itemView.setOnClickListener { accountAt(holder)?.account?.let(::open) }
            holder.itemView.setOnLongClickListener {
                accountAt(holder)?.account?.let { longPress(it); true } ?: false
            }
        }
    }
}
