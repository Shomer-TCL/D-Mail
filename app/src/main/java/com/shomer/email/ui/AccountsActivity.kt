package com.shomer.email.ui

import android.content.Intent
import android.os.Bundle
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
import com.shomer.email.dpad.stepRow
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.MailSyncEngine
import com.shomer.email.security.AccountDirectory
import com.shomer.email.security.AccountStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Account picker: every signed-in account with its unread count. */
class AccountsActivity : SoftKeyActivity() {

    private data class Row(val value: MailSyncEngine.AccountRow) {
        val account: AccountDirectory.Summary get() = value.account
    }

    private companion object { const val COUNT_PAYLOAD = "count" }
    private val rows = ArrayList<Row>()
    private lateinit var adapter: Adapter
    private var list: RecyclerView? = null
    private val stableIds = mutableMapOf<String, Long>()
    private var nextStableId = 0L
    private var lastAccountFocus: String? = null
    private var reloadVersion = 0L
    private var navigationVersion = 0L
    private var loadingRoster: Job? = null
    internal var syncEngineOverride: MailSyncEngine? = null
    private val engine get() = syncEngineOverride ?: MailSyncEngine.get(applicationContext)
    private var shown: MailSyncEngine.AccountsSnapshot? = null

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
            accountMenu()
        }

        // Snapshots contain no credentials, and the producer does all disk work on IO.
        // Rebind only changed accounts; a slow socket cannot stall this collector.
        lifecycleScope.launch {
            engine.accounts.collect { snapshot ->
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing) return@collect
                if (snapshot == null) {
                    if (loadingRoster?.isActive != true) reload()
                } else if (engine.cachedAccounts() == snapshot) {
                    render(snapshot)
                    engine.requestCounts(snapshot, focusedId = lastAccountFocus)
                }
            }
        }

        // Soft keys (when enabled).
        setCenterHint(getString(R.string.structured_open))
        setSoftKeys(
            getString(R.string.list_soft_menu), { accountMenu() },
            getString(R.string.add_account), { startActivity(Intent(this, SetupActivity::class.java)) }
        )
    }

    override fun onResume() {
        super.onResume()
        com.shomer.email.mail.AutoRefreshScheduler.clearFolder()
        findViewById<View>(R.id.accountTouchBar).visibility =
            if (com.shomer.email.input.SoftKeys.resolve(this) != null) View.GONE else View.VISIBLE
        reload()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("focusedAccount", lastAccountFocus)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        // Cancel only this screen's snapshot load. Count work belongs to the application.
        loadingRoster?.cancel()
        ++reloadVersion
        ++navigationVersion
        super.onPause()
    }

    private fun reload(explicitFocus: String? = null) {
        val revision = ++reloadVersion
        loadingRoster?.cancel()
        val cached = engine.cachedAccounts()
        if (cached != null) {
            render(cached, explicitFocus)
            engine.requestCounts(cached, focusedId = lastAccountFocus)
        } else if (shown != null) {
            // Never label an old period or account route as the current count
            // while credentials and the new precise scope are being loaded.
            shown = null
            for (i in rows.indices) {
                val data = rows[i].value
                rows[i] = Row(data.copy(summary = data.summary.copy(
                    serverCount = null, verifiedAtWallMillis = null, dirty = true,
                    serverUidValidity = null, localCachedCount = null),
                    checking = false, failed = false))
                adapter.notifyItemChanged(i, COUNT_PAYLOAD)
            }
        }
        loadingRoster = lifecycleScope.launch {
            val result = runCatching { engine.loadAccounts() }
            if (revision != reloadVersion || isFinishing) return@launch
            result.getOrElse {
                if (it is kotlinx.coroutines.CancellationException) throw it
                // Do not pretend an unavailable account store is empty.
                showUnavailable()
                return@launch
            }
            // loadAccounts may have returned a checking snapshot, then a
            // worker completed before this continuation reached Main. Apply
            // the current view rather than overwrite that finished result.
            val snapshot = engine.cachedAccounts() ?: run {
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) reload(explicitFocus)
                return@launch
            }
            if (snapshot.rows.isEmpty()) {
                startActivity(Intent(this@AccountsActivity, SetupActivity::class.java))
                finish()
                return@launch
            }
            render(snapshot, explicitFocus)
            engine.requestCounts(snapshot, focusedId = lastAccountFocus)
        }
    }

    private fun render(observed: MailSyncEngine.AccountsSnapshot, explicitFocus: String? = null) {
        // Both the StateFlow collector and a resumed screen's snapshot loader
        // can deliver an outdated result. Even if a stale callback runs last,
        // only render the latest exact period/roster view from the engine.
        val snapshot = engine.cachedAccounts()?.takeIf {
            it.rosterRevision == observed.rosterRevision && it.period == observed.period
        } ?: return
        val recycler = list ?: return
        val focus = currentFocus
        val oldFocused = focus?.let(recycler::findContainingViewHolder)
        val restore = explicitFocus ?: accountAt(oldFocused)?.account?.id ?: lastAccountFocus
        val takeFocus = explicitFocus != null || focus == null || focus === recycler || oldFocused != null
        val incoming = snapshot.rows.map(::Row)
        val sameOrder = rows.map { it.account.id } == incoming.map { it.account.id }
        shown = snapshot
        findViewById<TextView>(R.id.accountStatus).text = when {
            snapshot.rows.any { it.checking } -> getString(R.string.mailbox_count_checking)
            snapshot.rows.any { it.failed } -> getString(R.string.mailbox_account_offline)
            snapshot.rows.any { MailboxUx.countKind(it, engine.isFresh(it)) in
                setOf(MailboxUx.CountKind.STALE, MailboxUx.CountKind.CACHED) } -> getString(R.string.mailbox_count_note)
            else -> getString(R.string.mailbox_account_count, snapshot.rows.size)
        }
        if (sameOrder) {
            for (i in incoming.indices) {
                if (rows[i] != incoming[i]) {
                    val sameIdentity = rows[i].account == incoming[i].account
                    rows[i] = incoming[i]
                    if (sameIdentity) adapter.notifyItemChanged(i, COUNT_PAYLOAD)
                    else adapter.notifyItemChanged(i)
                }
            }
            // A refreshed count must never move D-pad focus or scroll position.
            if (explicitFocus == null) return
        } else {
            rows.clear()
            rows.addAll(incoming)
            adapter.notifyDataSetChanged()
        }
        if (takeFocus && rows.isNotEmpty()) {
            val position = rows.indexOfFirst { it.account.id == restore }.takeIf { it >= 0 } ?: 0
            val chosen = adapter.getItemId(position)
            val revision = reloadVersion
            val keyboard = navigationVersion
            recycler.doOnNextLayout {
                if (revision == reloadVersion && keyboard == navigationVersion && !isFinishing)
                    recycler.findViewHolderForItemId(chosen)?.itemView?.requestFocus()
            }
            recycler.scrollToPosition(position)
        }
    }

    private fun open(account: AccountDirectory.Summary) {
        // The referenced account and opaque version must still be in the process
        // roster. The destination independently prepares its exact remote cache.
        if (engine.cachedRoster()?.entry(account.id)?.revision != account.revision) {
            reload(account.id)
            return
        }
        lastAccountFocus = account.id
        startActivity(Intent(this, MessageListActivity::class.java)
            .putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, account.id)
            .putExtra(MessageListActivity.EXTRA_OPENED_FROM_ACCOUNTS, true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }

    private fun accountMenu() {
        val recycler = list ?: return
        val focused = recycler.findFocus()?.let(recycler::findContainingViewHolder)?.let(::accountAt)?.account
            ?: rows.firstOrNull { it.account.id == lastAccountFocus }?.account
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        if (focused != null) {
            // Capture the exact account revision; commands from a stale menu must not target an edited account.
            for (action in accountMenuActions(rows.map { it.account.id }, focused.id).sortedBy {
                when (it) { AccountMenuAction.REFRESH -> 0; AccountMenuAction.EDIT -> 1;
                    AccountMenuAction.MOVE_UP, AccountMenuAction.MOVE_DOWN -> 2; AccountMenuAction.REMOVE -> 3 }
            }) {
                entries += getString(action.label) to {
                    if (engine.cachedRoster()?.entry(focused.id)?.revision == focused.revision)
                        runAccountAction(focused, action)
                    else reload(focused.id)
                }
            }
        }
        entries += getString(R.string.mailbox_refresh_all) to {
            shown?.let { snapshot -> snapshot.rows.forEach { engine.requestCounts(snapshot, manualAccount = it.account.id) } }
        }
        entries += getString(R.string.settings) to { startActivity(Intent(this, SettingsActivity::class.java)) }
        entries += getString(R.string.add_account) to { startActivity(Intent(this, SetupActivity::class.java)) }
        AlertDialog.Builder(this).setTitle(focused?.let { it.displayName.ifBlank { it.email } } ?: getString(R.string.list_soft_menu))
            .setItems(entries.map { it.first }.toTypedArray()) { _, i -> entries.getOrNull(i)?.second?.invoke() }
            .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
    }

    private fun runAccountAction(account: AccountDirectory.Summary, action: AccountMenuAction) {
        when (action) {
            AccountMenuAction.MOVE_UP -> reorder(account.id, -1)
            AccountMenuAction.MOVE_DOWN -> reorder(account.id, +1)
            AccountMenuAction.REFRESH -> shown?.let { engine.requestCounts(it, manualAccount = account.id) }
            AccountMenuAction.EDIT -> startActivity(Intent(this, SetupActivity::class.java)
                .putExtra(SetupActivity.EXTRA_ACCOUNT_ID, account.id))
            AccountMenuAction.REMOVE -> requestRemoval(account)
        }
    }

    private fun longPress(account: AccountDirectory.Summary) {
        val actions = accountMenuActions(rows.map { it.account.id }, account.id)
        if (actions.isEmpty()) return
        lastAccountFocus = account.id
        val items = actions.map { getString(it.label) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(account.email)
            .setItems(items) { _, which ->
                if (engine.cachedRoster()?.entry(account.id)?.revision == account.revision)
                    runAccountAction(account, actions[which])
                else reload(account.id)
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

    private fun requestRemoval(account: AccountDirectory.Summary) {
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

        override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it == COUNT_PAYLOAD }) {
                bindCount(holder, rows[position])
            } else super.onBindViewHolder(holder, position, payloads)
        }

        private fun bindCount(holder: Holder, row: Row) {
            val data = row.value
            val fresh = engine.isFresh(data)
            holder.unread.text = MailboxUx.count(this@AccountsActivity, data, fresh)
            val label = data.count?.let { resources.getQuantityString(R.plurals.unread_count, it, it) }
                ?: getString(R.string.unread_count_unknown)
            holder.unread.contentDescription = when {
                data.summary.localDelta != 0L -> getString(R.string.unread_count_locally_adjusted, label)
                data.checking -> getString(R.string.unread_count_checking, label)
                data.failed -> getString(R.string.unread_count_offline, label)
                fresh -> label
                data.summary.prefersCached && data.summary.localCachedCount != null -> getString(R.string.unread_count_cached, label)
                data.summary.serverCount != null -> getString(R.string.unread_count_last_verified, label)
                data.summary.localCachedCount != null -> getString(R.string.unread_count_cached, label)
                else -> label
            }
            val light = (holder.itemView.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) != android.content.res.Configuration.UI_MODE_NIGHT_YES
            holder.email.alpha = if (light) 0.85f else 0.7f
            holder.unread.alpha = if (fresh) 1f else if (light) 0.95f else 0.6f
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = rows[position]
            holder.name.text = row.account.displayName.ifBlank { row.account.email }
            holder.email.text = row.account.email
            bindCount(holder, row)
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
