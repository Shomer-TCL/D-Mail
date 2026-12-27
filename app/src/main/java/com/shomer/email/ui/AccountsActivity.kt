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
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.InboxOpenHandoff
import com.shomer.email.mail.InboxOpenReceipt
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailboxMarkRead
import com.shomer.email.mail.UnreadCountPeriod
import com.shomer.email.security.AccountStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Account picker: every signed-in account with its unread count. */
class AccountsActivity : SoftKeyActivity() {

    private data class Row(val account: MailAccount, var unread: Int, var live: Boolean,
                           var receipt: InboxOpenReceipt? = null)

    private val rows = ArrayList<Row>()
    private lateinit var adapter: Adapter
    private var list: RecyclerView? = null
    private val stableIds = mutableMapOf<String, Long>()
    private var nextStableId = 0L
    private var lastAccountFocus: String? = null
    private var reloadVersion = 0L
    private var navigationVersion = 0L
    private var counters: Job? = null
    // Instance-local transport seam for the account-list Activity regression tests.
    // The real path always uses the existing TLS-verifying ImapService on Dispatchers.IO.
    internal var fetchInboxOverview: (MailAccount, Long, Long, Int, Long?, java.util.TimeZone) -> ImapService.InboxOverview =
        { account, validity, newest, size, cutoff, zone ->
            ImapService(account, "INBOX").inboxOverview(validity, newest, size, cutoff, zone)
        }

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

        // A process-owned mark-read may finish while the account list is visible.
        // Reload once for a new terminal operation, not for every progress batch.
        lifecycleScope.launch {
            var completed = MailboxMarkRead.states.value.values.filterNot { it.running }.map { it.token }.toSet()
            MailboxMarkRead.states.collect { states ->
                val next = states.values.filterNot { it.running }.map { it.token }.toSet()
                val changed = (next - completed).isNotEmpty()
                completed = next
                if (changed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing) reload()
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
            rows.clear()
            adapter.notifyDataSetChanged()
            showUnavailable()
            return
        }
        if (accounts.isEmpty()) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        val db = MailDb.get(this)
        rows.clear()
        val countZone = java.util.TimeZone.getDefault()
        val cutoff = UnreadCountPeriod.cutoff(Settings.unreadCountDays(this), zone = countZone)
        for (a in accounts) rows.add(Row(a, db.unreadCount(a.id, "INBOX", cutoff), live = false))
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
        // Responses from previous visits/settings cannot update the new adapter.
        val snapshot = rows.toList()
        counters = lifecycleScope.launch {
            for (row in snapshot) launch {
                val live = withContext(Dispatchers.IO) {
                    runCatching {
                        val validity = db.mailboxUidValidity(row.account.id, "INBOX")
                        val newest = if (validity > 0) db.newestUid(row.account.id, "INBOX", validity) else 0L
                        val pageSize = Settings.pageSize(this@AccountsActivity)
                        val result = fetchInboxOverview(row.account, validity, newest, pageSize, cutoff, countZone)
                        AccountRemoval.withCurrentAccount(this@AccountsActivity, row.account) {
                            // Cache before advertising the live count. Count alone is never
                            // a receipt; failed, missing or superseded metadata does not qualify.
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
                                    InboxOpenReceipt.create(row.account, head, accepted, cache, pageSize, fetched,
                                        SystemClock.elapsedRealtime())
                                }
                            }.getOrNull() else null
                            result.unread to receipt
                        }
                    }.getOrNull()
                }
                if (live != null && revision == reloadVersion &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    val position = rows.indexOfFirst { it === row }
                    if (position != RecyclerView.NO_POSITION) {
                        row.live = live.first >= 0
                        row.unread = if (row.live) live.first else db.unreadCount(row.account.id, "INBOX", cutoff)
                        row.receipt = live.second
                        adapter.notifyItemChanged(position)
                    }
                }
            }
        }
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
        val receipt = row?.receipt?.takeIf {
            val now = SystemClock.elapsedRealtime()
            now >= it.completedAt && now - it.completedAt <= InboxOpenReceipt.FRESH_MS
        }
        // Only transfer a receipt from this completed visit, once.
        row?.receipt = null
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
