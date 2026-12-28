package com.shomer.email.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.ListUnsubscribe
import com.shomer.email.mail.OutboxState
import com.shomer.email.mail.SmtpRoute
import com.shomer.email.mail.PendingTextBudget
import com.shomer.email.mail.MailboxLimits
import com.shomer.email.mail.BodyExtractor
import com.shomer.email.mail.MailPartLimits
import com.shomer.email.mail.UidPaging
import com.shomer.email.mail.AttachmentState
import com.shomer.email.mail.SearchCriteria
import com.shomer.email.mail.SearchOrigin
import com.shomer.email.mail.cacheSql
import com.shomer.email.mail.containsTerm
import com.shomer.email.mail.matches
import org.jsoup.Jsoup

internal data class SearchCacheCursor(val uidValidity: Long, val dateMillis: Long, val uid: Long)
internal data class SearchCachePage(val rows: List<MailDb.CachedMessage>, val next: SearchCacheCursor?, val incomplete: Boolean)

/**
 * Offline message cache. Plain SQLite (no annotation processing) so the CI
 * build stays simple and deterministic. Envelopes are cached on every refresh;
 * bodies are cached when a message is opened or prefetched. The list and any
 * cached message render fully offline.
 *
 * Note: bodies stored here are the SAME text-only content produced by
 * BodyExtractor — attachments were never fetched, so nothing non-kosher can
 * end up in this cache.
 */
class MailDb internal constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "dmail.db", null, 13) {

    data class CachedMessage(
        val accountId: String,
        val folder: String,
        val uid: Long,
        val fromName: String,
        val fromEmail: String,
        val subject: String,
        val dateMillis: Long,
        val seen: Boolean,
        val flagged: Boolean,
        val hasAttachment: Boolean,
        val bodyPlain: String?,
        val bodyHtml: String?,
        val blockedParts: Int,
        val bodyFetched: Boolean,
        /** JSON array [{"i":..,"n":..,"m":..,"s":..}] of attachment metadata. */
        val attachmentsJson: String?,
        /** Threading headers (v3): Message-ID, In-Reply-To, References. */
        val messageId: String = "",
        val inReplyTo: String = "",
        val refs: String = "",
        val uidValidity: Long = 0,
        val replyToAddresses: String? = null,
        val originalToAddresses: String? = null,
        val originalCcAddresses: String? = null,
        val bodyTooLarge: Boolean = false,
        val replied: Boolean = false,
        val forwarded: Boolean = false,
        val listUnsubscribe: String? = null,
        val attachmentState: AttachmentState = AttachmentState.UNKNOWN,
        val bodyPlainPartial: Boolean = false,
        val bodyHtmlPartial: Boolean = false,
        val attachmentMetadataPartial: Boolean = false
    ) {
        val hasReplyHeaders: Boolean get() =
            replyToAddresses != null && originalToAddresses != null && originalCcAddresses != null
    }

    /** A file kept with a draft or outbox mail (copied into app storage). */
    data class PendingFile(val path: String, val name: String, val mime: String)

    /** A mail being written (drafts) or waiting to go (outbox). */
    data class Pending(
        val id: Long = 0,
        val accountId: String,
        val to: String,
        val cc: String,
        val subject: String,
        val body: String,
        val inReplyTo: String = "",
        val refs: String = "",
        val files: List<PendingFile> = emptyList(),
        /** Drafts: UID of our copy in the server Drafts folder, -1 = none yet. */
        val serverUid: Long = -1,
        val serverFolder: String = "",
        /** Outbox: send tries so far and the last error. */
        val attempts: Int = 0,
        val lastError: String = "",
        val updatedMillis: Long = System.currentTimeMillis(),
        val serverUidValidity: Long = 0,
        val smtpRoute: String = "",
        val tooLarge: Boolean = false,
        val responseOrigin: String = "",
        /** Local editor boundary only; body contains the complete unchanged MIME text. */
        val replyQuoteOffset: Int = -1
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE messages(
                accountId TEXT NOT NULL,
                folder TEXT NOT NULL,
                uid INTEGER NOT NULL,
                fromName TEXT NOT NULL DEFAULT '',
                fromEmail TEXT NOT NULL DEFAULT '',
                subject TEXT NOT NULL DEFAULT '',
                dateMillis INTEGER NOT NULL DEFAULT 0,
                seen INTEGER NOT NULL DEFAULT 0,
                flagged INTEGER NOT NULL DEFAULT 0,
                hasAttachment INTEGER NOT NULL DEFAULT 0,
                bodyPlain TEXT,
                bodyHtml TEXT,
                blockedParts INTEGER NOT NULL DEFAULT 0,
                bodyFetched INTEGER NOT NULL DEFAULT 0,
                attachmentsJson TEXT,
                messageId TEXT NOT NULL DEFAULT '',
                inReplyTo TEXT NOT NULL DEFAULT '',
                refs TEXT NOT NULL DEFAULT '',
                uidValidity INTEGER NOT NULL DEFAULT 0,
                replyToAddresses TEXT,
                originalToAddresses TEXT,
                originalCcAddresses TEXT,
                PRIMARY KEY(accountId, folder, uid))"""
        )
        db.execSQL("CREATE INDEX idx_messages_list ON messages(accountId, folder, dateMillis DESC)")
        createPendingTables(db)
        createMailboxes(db)
        migratePendingV5(db)
        migrateResponsesV6(db)
        migrateUnsubscribeV7(db)
        migrateStructuredSearchV8(db)
        migrateReplyQuoteV9(db)
        migrateUnreadSummaryV10(db)
        migrateSeenV11(db)
        migrateBodyCoverageV12(db)
        migrateBodyRecencyV13(db)
    }

    private fun createPendingTables(db: SQLiteDatabase) {
        for (t in listOf("drafts", "outbox")) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS $t(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    accountId TEXT NOT NULL,
                    toAddr TEXT NOT NULL DEFAULT '',
                    cc TEXT NOT NULL DEFAULT '',
                    subject TEXT NOT NULL DEFAULT '',
                    body TEXT NOT NULL DEFAULT '',
                    inReplyTo TEXT NOT NULL DEFAULT '',
                    refs TEXT NOT NULL DEFAULT '',
                    files TEXT NOT NULL DEFAULT '[]',
                    serverUid INTEGER NOT NULL DEFAULT -1,
                    serverFolder TEXT NOT NULL DEFAULT '',
                    serverUidValidity INTEGER NOT NULL DEFAULT 0,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    lastError TEXT NOT NULL DEFAULT '',
                    updatedMillis INTEGER NOT NULL DEFAULT 0)"""
            )
        }
    }

    private fun createMailboxes(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS mailboxes(
            accountId TEXT NOT NULL, folder TEXT NOT NULL, uidValidity INTEGER NOT NULL,
            PRIMARY KEY(accountId, folder))""")
    }

    private fun ensureColumn(db: SQLiteDatabase, table: String, column: String, spec: String) {
        val exists = db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            val i = c.getColumnIndexOrThrow("name")
            generateSequence { if (c.moveToNext()) c.getString(i) else null }.any { it == column }
        }
        if (!exists) db.execSQL("ALTER TABLE $table ADD COLUMN $column $spec")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 4) upgradeMailboxesV4(db)
        if (oldVersion < 5) migratePendingV5(db)
        if (oldVersion < 6) migrateResponsesV6(db)
        if (oldVersion < 7) migrateUnsubscribeV7(db)
        if (oldVersion < 8) migrateStructuredSearchV8(db)
        if (oldVersion < 9) migrateReplyQuoteV9(db)
        if (oldVersion < 10) migrateUnreadSummaryV10(db)
        if (oldVersion < 11) migrateSeenV11(db)
        if (oldVersion < 12) migrateBodyCoverageV12(db)
        if (oldVersion < 13) migrateBodyRecencyV13(db)
    }

    /** Existing fetched rows were all-or-nothing. New coverage flags apply
     * only to the disposable remote-message cache, never drafts/outbox. */
    private fun migrateBodyCoverageV12(db: SQLiteDatabase) {
        for (name in listOf("bodyPlainPartial", "bodyHtmlPartial", "attachmentMetadataPartial"))
            ensureColumn(db, "messages", name, "INTEGER NOT NULL DEFAULT 0")
    }

    /** Add recency to the disposable body cache only. Existing fetched
     * bodies retain their prior insertion ordering until actually read again. */
    private fun migrateBodyRecencyV13(db: SQLiteDatabase) {
        ensureColumn(db, "messages", "bodyAccessOrder", "INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE messages SET bodyAccessOrder=rowid WHERE bodyFetched<>0 AND bodyAccessOrder=0")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_body_access ON messages(accountId,bodyAccessOrder DESC) WHERE bodyFetched<>0")
    }

    /** Only additive cache tables; no pending/draft/outbox/journal migration. */
    private fun migrateUnreadSummaryV10(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS mailbox_cache_scopes(
            accountId TEXT PRIMARY KEY NOT NULL, mailboxRevision TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS unread_account_state(
            accountId TEXT PRIMARY KEY NOT NULL, configurationRevision TEXT NOT NULL,
            epoch TEXT NOT NULL, dirtyFence INTEGER NOT NULL, requestSequence INTEGER NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS unread_summaries(
            accountId TEXT NOT NULL, days INTEGER NOT NULL, cutoffKey INTEGER NOT NULL, zoneId TEXT NOT NULL,
            serverCount INTEGER NOT NULL CHECK(serverCount>=0), verifiedAtWallMillis INTEGER NOT NULL,
            serverUidValidity INTEGER, verifiedEpoch TEXT NOT NULL, verifiedFence INTEGER NOT NULL,
            PRIMARY KEY(accountId,days,cutoffKey,zoneId))""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS metadata_heads(
            accountId TEXT NOT NULL, folder TEXT NOT NULL, pageSize INTEGER NOT NULL,
            epoch TEXT NOT NULL, requestSequence INTEGER NOT NULL,
            uidValidity INTEGER, newestUid INTEGER, totalCount INTEGER, nextBeforeUid INTEGER,
            rangeFirst INTEGER, rangeLast INTEGER, uids TEXT, verifiedAtWallMillis INTEGER,
            verifiedFence INTEGER,
            PRIMARY KEY(accountId,folder,pageSize))""")
    }

    private fun migrateSeenV11(db: SQLiteDatabase) {
        ensureColumn(db, "unread_summaries", "localDelta", "INTEGER NOT NULL DEFAULT 0")
        db.execSQL("""CREATE TABLE IF NOT EXISTS pending_seen(
            accountId TEXT NOT NULL, folder TEXT NOT NULL, generation INTEGER NOT NULL,
            uid INTEGER NOT NULL, mailboxRevision TEXT NOT NULL, seen INTEGER NOT NULL,
            token TEXT NOT NULL, PRIMARY KEY(accountId,folder,generation,uid))""")
    }

    private fun migrateReplyQuoteV9(db: SQLiteDatabase) {
        for (table in listOf("drafts", "outbox")) ensureColumn(db, table, "replyQuoteOffset", "INTEGER NOT NULL DEFAULT -1")
    }

    private fun migrateStructuredSearchV8(db: SQLiteDatabase) {
        // The previous hasAttachment flag is a heuristic, not a proven MIME classification.
        ensureColumn(db, "messages", "attachmentState", "INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_search ON messages(accountId,folder,uidValidity,dateMillis DESC,uid DESC)")
    }

    private fun migrateUnsubscribeV7(db: SQLiteDatabase) {
        ensureColumn(db, "messages", "listUnsubscribe", "TEXT")
        db.execSQL("""CREATE TABLE IF NOT EXISTS unsubscribe_requests(
            accountId TEXT NOT NULL, folder TEXT NOT NULL, generation INTEGER NOT NULL, uid INTEGER NOT NULL,
            outboxId INTEGER NOT NULL UNIQUE, status INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(accountId,folder,generation,uid))""")
    }

    private fun migrateResponsesV6(db: SQLiteDatabase) {
        for (name in listOf("replied", "forwarded")) ensureColumn(db, "messages", name, "INTEGER NOT NULL DEFAULT 0")
        for (table in listOf("drafts", "outbox")) ensureColumn(db, table, "responseOrigin", "TEXT NOT NULL DEFAULT ''")
        db.execSQL("""CREATE TABLE IF NOT EXISTS sent_responses(
            accountId TEXT NOT NULL, folder TEXT NOT NULL, generation INTEGER NOT NULL, uid INTEGER NOT NULL,
            forwarded INTEGER NOT NULL, PRIMARY KEY(accountId,folder,generation,uid,forwarded))""")
    }

    private fun migratePendingV5(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS removed_mailbox_accounts(accountId TEXT PRIMARY KEY)")
        for (table in listOf("drafts", "outbox")) {
            ensureColumn(db, table, "smtpRoute", "TEXT NOT NULL DEFAULT ''")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_${table}_account_recent ON $table(accountId,updatedMillis DESC,id DESC)")
        }
        db.execSQL("""CREATE TABLE IF NOT EXISTS draft_cleanup(
            accountId TEXT NOT NULL, folder TEXT NOT NULL, generation INTEGER NOT NULL, uid INTEGER NOT NULL,
            messageId TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT '', PRIMARY KEY(accountId,folder,generation,uid,messageId))""")
    }

    private fun upgradeMailboxesV4(db: SQLiteDatabase) {
        ensureColumn(db, "messages", "attachmentsJson", "TEXT")
        listOf("messageId", "inReplyTo", "refs").forEach {
            ensureColumn(db, "messages", it, "TEXT NOT NULL DEFAULT ''")
        }
        listOf("replyToAddresses", "originalToAddresses", "originalCcAddresses").forEach {
            ensureColumn(db, "messages", it, "TEXT")
        }
        ensureColumn(db, "messages", "uidValidity", "INTEGER NOT NULL DEFAULT 0")
        createMailboxes(db)
        createPendingTables(db)
        for (table in listOf("drafts", "outbox")) {
            ensureColumn(db, table, "serverUidValidity", "INTEGER NOT NULL DEFAULT 0")
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (db.isReadOnly) return
        // Older installations can already exceed today's budget. The cleanup
        // contains no statements targeting drafts, outbox or local sent copies.
        db.beginTransaction()
        try {
            trimEnvelopeCache(db)
            db.execSQL("UPDATE messages SET " +
                "fromName=substr(fromName,1,${MailboxLimits.NAME})," +
                "fromEmail=CASE WHEN length(fromEmail)>${MailboxLimits.ADDRESS} THEN '' ELSE fromEmail END," +
                "subject=substr(subject,1,${MailboxLimits.SUBJECT})," +
                "messageId=CASE WHEN length(messageId)>${MailboxLimits.THREAD_HEADER} THEN '' ELSE messageId END," +
                "inReplyTo=CASE WHEN length(inReplyTo)>${MailboxLimits.THREAD_HEADER} THEN '' ELSE inReplyTo END," +
                "refs=CASE WHEN length(refs)>${MailboxLimits.THREAD_HEADER} THEN '' ELSE refs END," +
                "replyToAddresses=CASE WHEN length(replyToAddresses)>${MailboxLimits.ADDRESS_HEADER} THEN '${MailboxLimits.HEADER_TOO_LARGE}' ELSE replyToAddresses END," +
                "originalToAddresses=CASE WHEN length(originalToAddresses)>${MailboxLimits.ADDRESS_HEADER} THEN '${MailboxLimits.HEADER_TOO_LARGE}' ELSE originalToAddresses END," +
                "originalCcAddresses=CASE WHEN length(originalCcAddresses)>${MailboxLimits.ADDRESS_HEADER} THEN '${MailboxLimits.HEADER_TOO_LARGE}' ELSE originalCcAddresses END " +
                "WHERE length(fromName)>${MailboxLimits.NAME} OR length(fromEmail)>${MailboxLimits.ADDRESS} " +
                "OR length(subject)>${MailboxLimits.SUBJECT} OR length(messageId)>${MailboxLimits.THREAD_HEADER} " +
                "OR length(inReplyTo)>${MailboxLimits.THREAD_HEADER} OR length(refs)>${MailboxLimits.THREAD_HEADER} " +
                "OR length(replyToAddresses)>${MailboxLimits.ADDRESS_HEADER} OR length(originalToAddresses)>${MailboxLimits.ADDRESS_HEADER} " +
                "OR length(originalCcAddresses)>${MailboxLimits.ADDRESS_HEADER}")
            db.execSQL("UPDATE messages SET bodyPlain=NULL, bodyHtml=NULL, bodyFetched=0, blockedParts=0, " +
                "attachmentsJson=NULL,bodyPlainPartial=0,bodyHtmlPartial=0,attachmentMetadataPartial=0 " +
                "WHERE length(CAST(COALESCE(bodyPlain,'') AS BLOB)) + " +
                "length(CAST(COALESCE(bodyHtml,'') AS BLOB)) > ${BodyExtractor.MAX_BODY_BYTES}")
            // Metadata overflow is independent: it must not destroy readable text.
            db.execSQL("UPDATE messages SET attachmentsJson=NULL,attachmentMetadataPartial=1 " +
                "WHERE length(CAST(COALESCE(attachmentsJson,'') AS BLOB)) > $MAX_ATTACHMENT_METADATA_BYTES")
            trimBodyCache(db, -1)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    // ---- Durable account refresh state (worker-only entry points) ----

    private val unreadSummaryEvents = kotlinx.coroutines.flow.MutableSharedFlow<String>(
        extraBufferCapacity = 128, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    internal val unreadSummaryChanges: kotlinx.coroutines.flow.SharedFlow<String> get() = unreadSummaryEvents
    private val metadataCacheEvents = kotlinx.coroutines.flow.MutableSharedFlow<Pair<String, String>>(
        extraBufferCapacity = 128, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    internal val metadataCacheChanges: kotlinx.coroutines.flow.SharedFlow<Pair<String, String>> get() = metadataCacheEvents

    // Refuse main-loop entry BEFORE entering the helper's DB monitor. Workers
    // may wait for SQLite; UI collectors must only consume immutable snapshots.
    private fun requireRefreshWorker() {
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            "Account refresh storage is worker-only"
        }
    }

    private inline fun <T> refreshTransaction(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }
    private data class RefreshState(val config: String, val epoch: String, val fence: Long, val sequence: Long)
    private fun route(db: SQLiteDatabase, id: String): String? =
        db.rawQuery("SELECT mailboxRevision FROM mailbox_cache_scopes WHERE accountId=?", arrayOf(id))
            .use { if (it.moveToFirst()) it.getString(0) else null }
    private fun state(db: SQLiteDatabase, id: String): RefreshState? =
        db.rawQuery("SELECT configurationRevision,epoch,dirtyFence,requestSequence FROM unread_account_state WHERE accountId=?",
            arrayOf(id)).use { if (it.moveToFirst()) RefreshState(it.getString(0), it.getString(1), it.getLong(2), it.getLong(3)) else null }
    private fun putState(db: SQLiteDatabase, id: String, s: RefreshState) {
        val cv = ContentValues().apply {
            put("accountId", id); put("configurationRevision", s.config); put("epoch", s.epoch)
            put("dirtyFence", s.fence); put("requestSequence", s.sequence)
        }
        check(db.insertWithOnConflict("unread_account_state", null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0)
    }
    private fun clearRefreshRecords(db: SQLiteDatabase, id: String) {
        val args = arrayOf(id)
        db.delete("unread_summaries", "accountId=?", args)
        db.delete("metadata_heads", "accountId=?", args)
        db.delete("unread_account_state", "accountId=?", args)
    }
    private fun newRefreshState(config: String) = RefreshState(config, java.util.UUID.randomUUID().toString(), 0L, 0L)
    private fun ensureState(db: SQLiteDatabase, id: String, config: String): RefreshState {
        val prior = state(db, id)
        if (prior != null && prior.config == config) return prior
        clearRefreshRecords(db, id)
        return newRefreshState(config).also { putState(db, id, it) }
    }

    /** Exact credential-store mailbox route binding; changing it drops only disposable remote cache. */
    @androidx.annotation.WorkerThread
    internal fun ensureMailboxCacheScope(accountId: String, mailboxRevision: String): Boolean {
        requireRefreshWorker()
        require(accountId.isNotBlank() && validRevision(mailboxRevision))
        var reset = false
        val accepted = synchronized(this) {
            val result = refreshTransaction { db ->
                if (accountRemoved(accountId)) return@refreshTransaction false
                val prior = route(db, accountId)
                if (prior == mailboxRevision) return@refreshTransaction true
                if (prior != null) {
                    // Same UIDVALIDITY on two IMAP routes is not identity. Preserve
                    // unsent mail, durable unsubscribe/cleanup journals and receipts.
                    val args = arrayOf(accountId)
                    db.delete("messages", "accountId=?", args)
                    db.delete("pending_seen", "accountId=?", args)
                    db.delete("mailboxes", "accountId=?", args)
                    db.delete("sent_responses", "accountId=?", args)
                    clearRefreshRecords(db, accountId)
                    reset = true
                }
                if (prior == null) clearRefreshRecords(db, accountId)
                val cv = ContentValues().apply { put("accountId", accountId); put("mailboxRevision", mailboxRevision) }
                check(db.insertWithOnConflict("mailbox_cache_scopes", null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0)
                true
            }
            if (result && reset) {
                observations.keys.removeAll { it.first == accountId }
                accountObservationFloors[accountId] = ImapService.observationBarrier()
            }
            result
        }
        if (accepted && reset) {
            unreadSummaryEvents.tryEmit(accountId)
            metadataCacheEvents.tryEmit(accountId to "INBOX")
        }
        return accepted
    }

    /** Account settings edits/cache reset invalidate all outstanding tickets, not local mail. */
    @androidx.annotation.WorkerThread
    internal fun resetUnreadSummaries(accountId: String) {
        requireRefreshWorker()
        synchronized(this) { refreshTransaction { clearRefreshRecords(it, accountId) } }
        unreadSummaryEvents.tryEmit(accountId)
        metadataCacheEvents.tryEmit(accountId to "INBOX")
    }

    /** Transaction-local dirtiness, preserving every last verified total. */
    private fun dirtyUnreadInTransaction(db: SQLiteDatabase, accountId: String): Boolean {
        val current = state(db, accountId) ?: return false
        val next = if (current.fence == Long.MAX_VALUE) newRefreshState(current.config).copy(fence = 1L)
            else current.copy(fence = current.fence + 1)
        putState(db, accountId, next)
        return true
    }

    @androidx.annotation.WorkerThread
    internal fun markUnreadSummaryDirty(accountId: String) {
        requireRefreshWorker()
        val changed = synchronized(this) { refreshTransaction { dirtyUnreadInTransaction(it, accountId) } }
        if (changed) unreadSummaryEvents.tryEmit(accountId)
    }

    @androidx.annotation.WorkerThread
    internal fun readUnreadSummary(scope: UnreadSummaryScope): UnreadSummaryView {
        requireRefreshWorker()
        return synchronized(this) { refreshTransaction { db ->
            if (accountRemoved(scope.accountId) || route(db, scope.accountId) != scope.mailboxRevision)
                return@refreshTransaction UnreadSummaryView(null, null, true, null, null)
            val generation = mailboxUidValidity(scope.accountId, "INBOX")
            val local = if (generation > 0L) unreadCount(scope.accountId, "INBOX", scope.cutoffMillis) else null
            val owner = state(db, scope.accountId)?.takeIf { it.config == scope.configurationRevision }
                ?: return@refreshTransaction UnreadSummaryView(null, null, true, null, local)
            // Exact current route and generation, read within the same local
            // snapshot. An older generation's pending intent cannot defer this total.
            val pending = generation.takeIf { it > 0L && hasPendingInbox(db, scope.accountId, it) }
            db.rawQuery("SELECT serverCount,verifiedAtWallMillis,serverUidValidity,verifiedEpoch,verifiedFence,localDelta " +
                "FROM unread_summaries WHERE accountId=? AND days=? AND cutoffKey=? AND zoneId=?",
                arrayOf(scope.accountId, scope.days.toString(), scope.cutoffKey.toString(), scope.zoneId)).use { c ->
                if (!c.moveToFirst()) UnreadSummaryView(null, null, true, null, local, pendingSeenGeneration = pending)
                else UnreadSummaryView(c.getInt(0), c.getLong(1), c.getString(3) != owner.epoch || c.getLong(4) != owner.fence,
                    if (c.isNull(2)) null else c.getLong(2), local, c.getLong(5), pending)
            }
        } }
    }

    @androidx.annotation.WorkerThread
    internal fun beginUnreadSummary(scope: UnreadSummaryScope): UnreadSummaryTicket? {
        requireRefreshWorker()
        return synchronized(this) { refreshTransaction { db ->
            if (accountRemoved(scope.accountId) || route(db, scope.accountId) != scope.mailboxRevision)
                return@refreshTransaction null
            var owner = ensureState(db, scope.accountId, scope.configurationRevision)
            if (owner.sequence >= Long.MAX_VALUE - 1) owner = newRefreshState(owner.config).copy(fence = owner.fence)
            owner = owner.copy(sequence = owner.sequence + 1)
            putState(db, scope.accountId, owner)
            UnreadSummaryTicket(scope, owner.epoch, owner.fence, owner.sequence,
                mailboxUidValidity(scope.accountId, "INBOX"))
        } }
    }

    @androidx.annotation.WorkerThread
    internal fun commitUnreadSummary(ticket: UnreadSummaryTicket, count: Int, verifiedAtWallMillis: Long,
                                     uidValidity: Long? = null): Boolean {
        requireRefreshWorker()
        if (count < 0 || verifiedAtWallMillis < 0 || uidValidity?.let { it !in 1..UidPaging.MAX_UID } == true) return false
        val scope = ticket.scope
        var generationChanged = false
        val accepted = synchronized(this) {
          val result = refreshTransaction { db ->
            val owner = state(db, scope.accountId) ?: return@refreshTransaction false
            if (accountRemoved(scope.accountId) || route(db, scope.accountId) != scope.mailboxRevision ||
                owner.config != scope.configurationRevision || owner.epoch != ticket.epoch ||
                owner.fence != ticket.dirtyFence || owner.sequence != ticket.requestSequence ||
                mailboxUidValidity(scope.accountId, "INBOX") != ticket.cacheGeneration) return@refreshTransaction false
            if (hasPendingInbox(db, scope.accountId, uidValidity ?: ticket.cacheGeneration))
                return@refreshTransaction false
            // A positive server generation is evidence even without envelopes.
            // Do not expose old-generation cached bodies while showing a new
            // generation's count. Consume the exact ticket in the same transaction.
            if (uidValidity != null && uidValidity != ticket.cacheGeneration) {
                syncMailboxRow(db, scope.accountId, "INBOX", uidValidity)
                dirtyUnreadInTransaction(db, scope.accountId)
                generationChanged = true
            }
            val verifiedOwner = checkNotNull(state(db, scope.accountId))
            val cv = ContentValues().apply {
                put("accountId", scope.accountId); put("days", scope.days); put("cutoffKey", scope.cutoffKey)
                put("zoneId", scope.zoneId); put("serverCount", count); put("verifiedAtWallMillis", verifiedAtWallMillis)
                if (uidValidity == null) putNull("serverUidValidity") else put("serverUidValidity", uidValidity)
                put("verifiedEpoch", verifiedOwner.epoch); put("verifiedFence", verifiedOwner.fence)
            }
            val row = db.insertWithOnConflict("unread_summaries", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            check(row >= 0)
            // Consume the exact ticket; duplicate callbacks cannot renew freshness.
            putState(db, scope.accountId, verifiedOwner.copy(sequence = verifiedOwner.sequence + 1))
            // Old cutoff/zone rows are disposable facts for obsolete scopes. Keep
            // a small bounded history per account, always preserving this commit.
            db.execSQL("DELETE FROM unread_summaries WHERE rowid IN (SELECT rowid FROM unread_summaries " +
                "WHERE accountId=? ORDER BY CASE WHEN rowid=? THEN 0 ELSE 1 END, verifiedAtWallMillis DESC,rowid DESC LIMIT -1 OFFSET 24)",
                arrayOf(scope.accountId, row))
            true
          }
          if (result && generationChanged)
              observations[scope.accountId to "INBOX"] = ImapService.observationBarrier()
          result
        }
        if (accepted) {
            unreadSummaryEvents.tryEmit(scope.accountId)
            if (generationChanged) metadataCacheEvents.tryEmit(scope.accountId to "INBOX")
        }
        return accepted
    }

    private fun metadataKey(scope: MetadataHeadScope) = arrayOf(scope.accountId, scope.folder, scope.pageSize.toString())
    @androidx.annotation.WorkerThread
    internal fun beginMetadataHead(scope: MetadataHeadScope): MetadataHeadTicket? {
        requireRefreshWorker()
        return synchronized(this) { refreshTransaction { db ->
            if (accountRemoved(scope.accountId) || route(db, scope.accountId) != scope.mailboxRevision)
                return@refreshTransaction null
            val owner = ensureState(db, scope.accountId, scope.configurationRevision)
            val old = db.rawQuery("SELECT epoch,requestSequence FROM metadata_heads WHERE accountId=? AND folder=? AND pageSize=?",
                metadataKey(scope)).use { if (it.moveToFirst() && it.getString(0) == owner.epoch) it.getLong(1) else null }
            // New owner starts a new checkpoint; overflow fails closed rather than reusing a ticket.
            if (old != null && old >= Long.MAX_VALUE - 1) return@refreshTransaction null
            val seq = (old ?: 0L) + 1
            val cv = ContentValues().apply { put("epoch", owner.epoch); put("requestSequence", seq) }
            if (old == null) {
                db.delete("metadata_heads", "accountId=? AND folder=? AND pageSize=?", metadataKey(scope))
                cv.put("accountId", scope.accountId); cv.put("folder", scope.folder); cv.put("pageSize", scope.pageSize)
                check(db.insertOrThrow("metadata_heads", null, cv) >= 0)
            } else check(db.update("metadata_heads", cv, "accountId=? AND folder=? AND pageSize=?", metadataKey(scope)) == 1)
            MetadataHeadTicket(scope, owner.epoch, owner.fence, seq, mailboxUidValidity(scope.accountId, scope.folder))
        } }
    }

    @androidx.annotation.WorkerThread
    internal fun commitMetadataHead(ticket: MetadataHeadTicket, page: ImapService.Page, verifiedAtWallMillis: Long): Boolean {
        requireRefreshWorker()
        if (verifiedAtWallMillis < 0) return false
        val scope = ticket.scope
        val proof = MetadataHeadProof.from(page, scope.pageSize) ?: return false
        var write = CachePageWrite(false, false, false)
        val accepted = synchronized(this) {
            val result = refreshTransaction { db ->
                val owner = state(db, scope.accountId) ?: return@refreshTransaction false
                if (accountRemoved(scope.accountId) || route(db, scope.accountId) != scope.mailboxRevision ||
                    owner.config != scope.configurationRevision || owner.epoch != ticket.epoch || owner.fence != ticket.dirtyFence ||
                    mailboxUidValidity(scope.accountId, scope.folder) != ticket.cacheGeneration) return@refreshTransaction false
                val currentRequest = db.rawQuery("SELECT epoch,requestSequence FROM metadata_heads WHERE accountId=? AND folder=? AND pageSize=?",
                    metadataKey(scope)).use { it.moveToFirst() && it.getString(0) == owner.epoch && it.getLong(1) == ticket.requestSequence }
                if (!currentRequest) return@refreshTransaction false
                write = applyCachePage(db, scope.accountId, scope.folder, page, proof.uids)
                if (!write.accepted) return@refreshTransaction false
                val updatedOwner = checkNotNull(state(db, scope.accountId))
                val cv = ContentValues().apply {
                    put("uidValidity", proof.validity); put("newestUid", proof.newestUid); put("totalCount", proof.totalCount)
                    if (proof.nextBeforeUid == null) putNull("nextBeforeUid") else put("nextBeforeUid", proof.nextBeforeUid)
                    if (proof.verifiedRange == null) { putNull("rangeFirst"); putNull("rangeLast") }
                    else { put("rangeFirst", proof.verifiedRange.first); put("rangeLast", proof.verifiedRange.last) }
                    put("uids", proof.uids.joinToString(",")); put("verifiedAtWallMillis", verifiedAtWallMillis)
                    put("verifiedFence", updatedOwner.fence); put("epoch", updatedOwner.epoch)
                    put("requestSequence", ticket.requestSequence + 1)
                }
                check(db.update("metadata_heads", cv, "accountId=? AND folder=? AND pageSize=?", metadataKey(scope)) == 1)
                true
            }
            if (result) observations[scope.accountId to scope.folder] = page.mailboxObservation
            result
        }
        if (accepted) {
            if (write.unreadDirty) unreadSummaryEvents.tryEmit(scope.accountId)
            metadataCacheEvents.tryEmit(scope.accountId to scope.folder)
        }
        return accepted
    }

    /** One exact INBOX observation, from one read-only connection, for both badge and recent rows. */
    @androidx.annotation.WorkerThread
    internal fun beginInboxRefresh(countScope: UnreadSummaryScope,
                                   headScope: MetadataHeadScope): InboxRefreshTicket? {
        requireRefreshWorker()
        if (headScope.folder != "INBOX" || countScope.accountId != headScope.accountId ||
            countScope.configurationRevision != headScope.configurationRevision ||
            countScope.mailboxRevision != headScope.mailboxRevision) return null
        val id = countScope.accountId
        return synchronized(this) { refreshTransaction { db ->
            if (accountRemoved(id) || route(db, id) != countScope.mailboxRevision)
                return@refreshTransaction null
            var owner = ensureState(db, id, countScope.configurationRevision)
            if (owner.sequence >= Long.MAX_VALUE - 1) owner = newRefreshState(owner.config).copy(fence = owner.fence)
            val oldHead = db.rawQuery("SELECT epoch,requestSequence FROM metadata_heads WHERE accountId=? AND folder=? AND pageSize=?",
                metadataKey(headScope)).use { if (it.moveToFirst() && it.getString(0) == owner.epoch) it.getLong(1) else null }
            if (oldHead != null && oldHead >= Long.MAX_VALUE - 1) return@refreshTransaction null
            owner = owner.copy(sequence = owner.sequence + 1)
            putState(db, id, owner)
            val headSequence = (oldHead ?: 0L) + 1
            val cv = ContentValues().apply { put("epoch", owner.epoch); put("requestSequence", headSequence) }
            if (oldHead == null) {
                db.delete("metadata_heads", "accountId=? AND folder=? AND pageSize=?", metadataKey(headScope))
                cv.put("accountId", id); cv.put("folder", "INBOX"); cv.put("pageSize", headScope.pageSize)
                check(db.insertOrThrow("metadata_heads", null, cv) >= 0)
            } else check(db.update("metadata_heads", cv, "accountId=? AND folder=? AND pageSize=?", metadataKey(headScope)) == 1)
            val generation = mailboxUidValidity(id, "INBOX")
            InboxRefreshTicket(
                UnreadSummaryTicket(countScope, owner.epoch, owner.fence, owner.sequence, generation),
                MetadataHeadTicket(headScope, owner.epoch, owner.fence, headSequence, generation))
        } }
    }

    /**
     * Apply an authoritative whole-Inbox count plus verified bounded newest page
     * in one transaction. A fresh badge never precedes its associated metadata.
     * The page may itself dirty the mailbox; both proofs use the post-page fence.
     */
    @androidx.annotation.WorkerThread
    internal fun commitInboxRefresh(ticket: InboxRefreshTicket, count: Int, page: ImapService.Page,
                                    verifiedAtWallMillis: Long, uidValidity: Long): Boolean {
        requireRefreshWorker()
        val ct = ticket.count
        val ht = ticket.head
        val scope = ct.scope
        val headScope = ht.scope
        val id = scope.accountId
        val proof = MetadataHeadProof.from(page, headScope.pageSize) ?: return false
        if (count !in 0..proof.totalCount || verifiedAtWallMillis < 0L ||
            uidValidity != proof.validity || headScope.folder != "INBOX" ||
            id != headScope.accountId || scope.configurationRevision != headScope.configurationRevision ||
            scope.mailboxRevision != headScope.mailboxRevision || ct.epoch != ht.epoch ||
            ct.dirtyFence != ht.dirtyFence || ct.cacheGeneration != ht.cacheGeneration) return false

        val accepted = synchronized(this) {
            val result = refreshTransaction { db ->
                val owner = state(db, id) ?: return@refreshTransaction false
                if (accountRemoved(id) || route(db, id) != scope.mailboxRevision ||
                    owner.config != scope.configurationRevision || owner.epoch != ct.epoch ||
                    owner.fence != ct.dirtyFence || owner.sequence != ct.requestSequence ||
                    mailboxUidValidity(id, "INBOX") != ct.cacheGeneration) return@refreshTransaction false
                val currentHead = db.rawQuery("SELECT epoch,requestSequence FROM metadata_heads WHERE accountId=? AND folder=? AND pageSize=?",
                    metadataKey(headScope)).use { it.moveToFirst() && it.getString(0) == owner.epoch && it.getLong(1) == ht.requestSequence }
                if (!currentHead) return@refreshTransaction false
                // A zero-range response cannot prove deletion of previously
                // cached UIDs in the same generation. Do not publish a false head.
                if (ct.cacheGeneration == proof.validity &&
                    newestUid(id, "INBOX", proof.validity) > (proof.verifiedRange?.last ?: 0L))
                    return@refreshTransaction false
                val write = applyCachePage(db, id, "INBOX", page, proof.uids)
                if (!write.accepted) return@refreshTransaction false
                // All subsequent failures throw, so the enclosing transaction
                // rolls back both the envelopes and count/checkpoint changes.
                val verifiedOwner = checkNotNull(state(db, id))
                val headValues = ContentValues().apply {
                    put("uidValidity", proof.validity); put("newestUid", proof.newestUid); put("totalCount", proof.totalCount)
                    if (proof.nextBeforeUid == null) putNull("nextBeforeUid") else put("nextBeforeUid", proof.nextBeforeUid)
                    if (proof.verifiedRange == null) { putNull("rangeFirst"); putNull("rangeLast") }
                    else { put("rangeFirst", proof.verifiedRange.first); put("rangeLast", proof.verifiedRange.last) }
                    put("uids", proof.uids.joinToString(",")); put("verifiedAtWallMillis", verifiedAtWallMillis)
                    put("verifiedFence", verifiedOwner.fence); put("epoch", verifiedOwner.epoch)
                    put("requestSequence", ht.requestSequence + 1)
                }
                check(db.update("metadata_heads", headValues, "accountId=? AND folder=? AND pageSize=?", metadataKey(headScope)) == 1)
                // Metadata may still refresh while offline flag writes are awaiting verification.
                // Do not replace the authoritative baseline until every exact-generation local
                // intent is resolved: the server total may already include any subset of them.
                if (hasPendingInbox(db, id, uidValidity)) {
                    putState(db, id, verifiedOwner.copy(sequence = ct.requestSequence + 1))
                    return@refreshTransaction true
                }
                val countValues = ContentValues().apply {
                    put("accountId", id); put("days", scope.days); put("cutoffKey", scope.cutoffKey)
                    put("zoneId", scope.zoneId); put("serverCount", count); put("verifiedAtWallMillis", verifiedAtWallMillis)
                    put("serverUidValidity", uidValidity); put("verifiedEpoch", verifiedOwner.epoch)
                    put("verifiedFence", verifiedOwner.fence)
                }
                val row = db.insertWithOnConflict("unread_summaries", null, countValues, SQLiteDatabase.CONFLICT_REPLACE)
                check(row >= 0)
                // Consume both request identities even when the page advanced the dirty fence.
                putState(db, id, verifiedOwner.copy(sequence = ct.requestSequence + 1))
                db.execSQL("DELETE FROM unread_summaries WHERE rowid IN (SELECT rowid FROM unread_summaries " +
                    "WHERE accountId=? ORDER BY CASE WHEN rowid=? THEN 0 ELSE 1 END, verifiedAtWallMillis DESC,rowid DESC LIMIT -1 OFFSET 24)",
                    arrayOf(id, row))
                true
            }
            if (result) observations[id to "INBOX"] = page.mailboxObservation
            result
        }
        if (accepted) {
            unreadSummaryEvents.tryEmit(id)
            metadataCacheEvents.tryEmit(id to "INBOX")
            inboxEnvelopeChanges.tryEmit(id)
        }
        return accepted
    }

    @androidx.annotation.WorkerThread
    internal fun readMetadataHead(scope: MetadataHeadScope): MetadataHeadCheckpoint? {
        requireRefreshWorker()
        return synchronized(this) { refreshTransaction { db ->
            if (accountRemoved(scope.accountId) || route(db, scope.accountId) != scope.mailboxRevision) return@refreshTransaction null
            val owner = state(db, scope.accountId)?.takeIf { it.config == scope.configurationRevision } ?: return@refreshTransaction null
            db.rawQuery("SELECT uidValidity,newestUid,totalCount,nextBeforeUid,rangeFirst,rangeLast,uids,verifiedAtWallMillis,verifiedFence,epoch " +
                "FROM metadata_heads WHERE accountId=? AND folder=? AND pageSize=?", metadataKey(scope)).use { c ->
                if (!c.moveToFirst() || c.isNull(0) || c.isNull(6) || c.isNull(7) || c.isNull(8) || c.getString(9) != owner.epoch)
                    return@use null
                val validity = c.getLong(0)
                val newest = c.getLong(1)
                val range = if (c.isNull(4) && c.isNull(5)) null
                    else if (c.isNull(4) || c.isNull(5)) return@use null else c.getLong(4)..c.getLong(5)
                val encoded = c.getString(6)
                if (encoded.length > UidPaging.MAX_PAGE_SIZE * 12 ||
                    validity !in 1..UidPaging.MAX_UID || newest !in 0..UidPaging.MAX_UID ||
                    (range != null && (range.isEmpty() || range.first !in 1..UidPaging.MAX_UID ||
                        range.last !in range.first..UidPaging.MAX_UID))) return@use null
                val expected = if (encoded.isEmpty()) emptyList() else encoded.split(',').map { it.toLongOrNull() ?: return@use null }
                val total = c.getInt(2)
                val next = if (c.isNull(3)) null else c.getLong(3)
                if (total < 0 || expected.size != minOf(total, scope.pageSize) ||
                    expected != expected.distinct().sortedDescending() ||
                    expected.any { it !in 1..UidPaging.MAX_UID || range == null || it !in range } ||
                    (expected.firstOrNull() ?: 0L) != newest ||
                    (total <= scope.pageSize && (next != null || (range != null && range.first != 1L))) ||
                    (total > scope.pageSize && (range == null || next != range.first || next != expected.lastOrNull()))) return@use null
                val current = mailboxUidValidity(scope.accountId, scope.folder)
                val cacheNewest = if (current == validity) newestUid(scope.accountId, scope.folder, validity) else -1L
                val covered = if (current != validity || cacheNewest != newest) false
                else if (range == null) expected.isEmpty() && newest == 0L
                else db.rawQuery("SELECT uid FROM messages WHERE accountId=? AND folder=? AND uidValidity=? AND uid>=? AND uid<=? ORDER BY uid DESC",
                    arrayOf(scope.accountId, scope.folder, validity.toString(), range.first.toString(), range.last.toString())).use { rows ->
                    val present = buildList { while (rows.moveToNext()) add(rows.getLong(0)) }
                    present == expected
                }
                MetadataHeadCheckpoint(validity, newest, total, next, range,
                    c.getLong(7), covered, c.getLong(8) != owner.fence)
            }
        } }
    }

    private val observations = mutableMapOf<Pair<String, String>, Long>()
    private val accountObservationFloors = mutableMapOf<String, Long>()

    fun mailboxUidValidity(accountId: String, folder: String): Long =
        readableDatabase.rawQuery("SELECT uidValidity FROM mailboxes WHERE accountId=? AND folder=?",
            arrayOf(accountId, folder)).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    /** The newest mail this folder's list has fetched, whatever its date or flags. 0 when there is none. */
    fun newestUid(accountId: String, folder: String, uidValidity: Long): Long =
        readableDatabase.rawQuery("SELECT MAX(uid) FROM messages WHERE accountId=? AND folder=? AND uidValidity=?",
            arrayOf(accountId, folder, uidValidity.toString()))
            .use { if (it.moveToFirst()) it.getLong(0) else 0L }

    private fun accountRemoved(accountId: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM removed_mailbox_accounts WHERE accountId=?", arrayOf(accountId))
            .use { it.moveToFirst() }

    private fun canObserve(accountId: String, folder: String, uidValidity: Long, observedAt: Long): Boolean =
        uidValidity > 0 && observedAt > 0 &&
            observedAt >= maxOf(observations[accountId to folder] ?: 0L, accountObservationFloors[accountId] ?: 0L) &&
            !accountRemoved(accountId)

    private fun fenceConfirmedMutation(accountId: String, folder: String, uidValidity: Long): Boolean {
        if (uidValidity <= 0L || mailboxUidValidity(accountId, folder) != uidValidity || accountRemoved(accountId))
            return false
        val key = accountId to folder
        // Snapshot sequence is acquired before SELECT. Neither a started page nor a
        // viewed reader envelope should undo a confirmed subsequent mutation.
        observations[key] = maxOf(observations[key] ?: 0L, ImapService.observationBarrier())
        return true
    }

    private fun cacheCounts(db: SQLiteDatabase, bodiesOnly: Boolean): Map<String, Int> =
        db.rawQuery("SELECT accountId,COUNT(*) FROM messages" +
            (if (bodiesOnly) " WHERE bodyFetched<>0" else "") + " GROUP BY accountId", null).use { c ->
            buildMap { while (c.moveToNext()) put(c.getString(0), c.getInt(1)) }
        }

    private fun trimEnvelopeCache(db: SQLiteDatabase, headAccount: String? = null,
                                  headFolder: String? = null, headUids: List<Long> = emptyList()) {
        // Within the unchanged global cap, keep a fair share of disposable rows
        // per account. Only evict oldest insertions from accounts above quota.
        // A freshly verified head may pin its newest members *within* its share.
        val counts = cacheCounts(db, bodiesOnly = false)
        if (counts.values.sumOf { it.toLong() } <= MAX_CACHE_ROWS) return
        for ((id, keep) in CacheFairShare.retain(counts, MAX_CACHE_ROWS, headAccount)) {
            if (keep >= counts.getValue(id)) continue
            if (id == headAccount && headFolder != null && headUids.isNotEmpty()) {
                val pins = headUids.joinToString(",") { "?" }
                val condition = "(folder=? AND uid IN ($pins))"
                val args = mutableListOf<Any>(id, headFolder).apply {
                    addAll(headUids); add(headFolder); addAll(headUids); add(keep)
                }
                db.execSQL("DELETE FROM messages WHERE rowid IN (SELECT rowid FROM messages WHERE accountId=? " +
                    "ORDER BY CASE WHEN $condition THEN 0 ELSE 1 END," +
                    "CASE WHEN $condition THEN uid ELSE rowid END DESC LIMIT -1 OFFSET ?)", args.toTypedArray())
            } else db.execSQL(
                "DELETE FROM messages WHERE rowid IN (SELECT rowid FROM messages WHERE accountId=? " +
                    "ORDER BY rowid DESC LIMIT -1 OFFSET ?)", arrayOf(id, keep))
        }
    }

    private fun trimBodyCache(db: SQLiteDatabase, protectedRowId: Long) {
        val counts = cacheCounts(db, bodiesOnly = true)
        if (counts.values.sumOf { it.toLong() } <= MAX_CACHE_BODIES) return
        val protectedAccount = db.rawQuery("SELECT accountId FROM messages WHERE rowid=? AND bodyFetched<>0",
            arrayOf(protectedRowId.toString())).use { if (it.moveToFirst()) it.getString(0) else null }
        for ((id, keep) in CacheFairShare.retain(counts, MAX_CACHE_BODIES, protectedAccount)) {
            if (keep < counts.getValue(id)) db.execSQL(
                "UPDATE messages SET bodyPlain=NULL,bodyHtml=NULL,bodyFetched=0,blockedParts=0,attachmentsJson=NULL," +
                    "bodyPlainPartial=0,bodyHtmlPartial=0,attachmentMetadataPartial=0,bodyAccessOrder=0 " +
                    "WHERE rowid IN (SELECT rowid FROM messages WHERE accountId=? AND bodyFetched<>0 " +
                    "ORDER BY CASE WHEN rowid=? THEN 0 ELSE 1 END,bodyAccessOrder DESC,rowid DESC LIMIT -1 OFFSET ?)",
                arrayOf(id, protectedRowId, keep))
        }
    }

    /** A monotonic cache-local order avoids wall-clock changes and keeps no
     * separate history. At most MAX_CACHE_BODIES rows have a live value. */
    private fun nextBodyAccessOrder(db: SQLiteDatabase): Long =
        db.rawQuery("SELECT COALESCE(MAX(bodyAccessOrder),0) FROM messages WHERE bodyFetched<>0", null)
            .use { check(it.moveToFirst()); it.getLong(0) + 1L }

    /** Best-effort worker touch only after an actual reader visit can present
     * the body. No flags, body bytes, notification, or network work here. */
    @Synchronized
    internal fun touchReaderBody(accountId: String, folder: String, generation: Long, uid: Long,
                                 mailboxRevision: String): Boolean {
        requireRefreshWorker()
        val db = writableDatabase
        if (accountRemoved(accountId) || route(db, accountId) != mailboxRevision ||
            generation !in 1..UidPaging.MAX_UID || uid !in 1..UidPaging.MAX_UID ||
            mailboxUidValidity(accountId, folder) != generation) return false
        val next = nextBodyAccessOrder(db)
        val args = seenKey(accountId, folder, generation, uid)
        val rowOrder = db.rawQuery("SELECT bodyAccessOrder FROM messages WHERE accountId=? AND folder=? AND uidValidity=? AND uid=? AND bodyFetched<>0",
            args).use { if (it.moveToFirst()) it.getLong(0) else return false }
        // Reading the newest body again does not need another SQLite write.
        if (rowOrder == next - 1L) return true
        return db.update("messages", ContentValues().apply { put("bodyAccessOrder", next) },
            "accountId=? AND folder=? AND uidValidity=? AND uid=? AND bodyFetched<>0", args) == 1
    }

    private fun syncMailboxRow(db: SQLiteDatabase, accountId: String, folder: String, uidValidity: Long) {
        if (mailboxUidValidity(accountId, folder) == uidValidity) return
        db.delete("messages", "accountId=? AND folder=?", arrayOf(accountId, folder))
        db.delete("pending_seen", "accountId=? AND folder=? AND generation<>?", arrayOf(accountId, folder, uidValidity.toString()))
        db.delete("sent_responses", "accountId=? AND folder=? AND generation<>?", arrayOf(accountId, folder, uidValidity.toString()))
        db.delete("unsubscribe_requests", "accountId=? AND folder=? AND generation<>?", arrayOf(accountId, folder, uidValidity.toString()))
        val row = ContentValues().apply {
            put("accountId", accountId)
            put("folder", folder)
            put("uidValidity", uidValidity)
        }
        check(db.insertWithOnConflict("mailboxes", null, row, SQLiteDatabase.CONFLICT_REPLACE) >= 0)
    }

    @Synchronized
    fun observeMailbox(accountId: String, folder: String, uidValidity: Long, observedAt: Long): Boolean {
        if (!canObserve(accountId, folder, uidValidity, observedAt)) return false
        var dirty = false
        val generationChanged = mailboxUidValidity(accountId, folder) != uidValidity
        if (generationChanged) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                syncMailboxRow(db, accountId, folder, uidValidity)
                dirty = dirtyUnreadInTransaction(db, accountId)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        observations[accountId to folder] = observedAt
        if (dirty) unreadSummaryEvents.tryEmit(accountId)
        if (generationChanged) metadataCacheEvents.tryEmit(accountId to folder)
        return true
    }

    private data class CachePageWrite(val accepted: Boolean, val metadataChanged: Boolean, val unreadDirty: Boolean)

    /** Called only under the DB monitor and an enclosing transaction. */
    private fun applyCachePage(db: SQLiteDatabase, accountId: String, folder: String, page: ImapService.Page,
                               pinnedHeadUids: List<Long> = emptyList()): CachePageWrite {
        val validity = page.uidValidity
        val stamp = page.mailboxObservation
        if (!canObserve(accountId, folder, validity, stamp)) return CachePageWrite(false, false, false)
        val range = page.verifiedRange
        val uids = page.envelopes.map { it.uid }
        if (uids.size > UidPaging.MAX_PAGE_SIZE || uids.toSet().size != uids.size ||
            (range != null && (range.isEmpty() || range.first < 1 || range.last > UidPaging.MAX_UID)) ||
            page.envelopes.any { it.uidValidity != validity || it.mailboxObservation != stamp ||
                it.uid !in 1..UidPaging.MAX_UID || (range != null && it.uid !in range) }) return CachePageWrite(false, false, false)
        val generationChanged = mailboxUidValidity(accountId, folder) != validity
        val previousNewest = if (generationChanged) 0L else newestUid(accountId, folder, validity)
        var dirty = generationChanged
        var changed = generationChanged
        syncMailboxRow(db, accountId, folder, validity)
        for (envelope in page.envelopes) {
            val effectiveSeen = pendingSeen(db, accountId, folder, validity, envelope.uid)?.seen ?: envelope.seen
            // Merely observing the same cached flags/head cannot dirty a verified
            // count. A new UID beyond the prior head or verified flag/date change
            // can. Older-cache filling below the head is not a new arrival.
            db.rawQuery("SELECT seen,flagged,dateMillis FROM messages WHERE accountId=? AND folder=? AND uidValidity=? AND uid=?",
                arrayOf(accountId, folder, validity.toString(), envelope.uid.toString())).use { old ->
                if (!old.moveToFirst()) {
                    changed = true
                    if (envelope.uid > previousNewest) dirty = true
                } else if ((old.getInt(0) != 0) != effectiveSeen || (old.getInt(1) != 0) != envelope.flagged ||
                    old.getLong(2) != envelope.dateMillis) {
                    changed = true
                    dirty = true
                }
            }
            writeEnvelope(db, accountId, folder, envelope)
        }
        if (range != null) {
            val present = if (uids.isEmpty()) "" else " AND uid NOT IN (" + uids.joinToString(",") { "?" } + ")"
            val args = listOf(accountId, folder, validity.toString(), range.first.toString(), range.last.toString()) +
                uids.map(Long::toString)
            if (db.delete("messages", "accountId=? AND folder=? AND uidValidity=? AND uid>=? AND uid<=?$present",
                    args.toTypedArray()) > 0) {
                changed = true
                dirty = true
            }
        }
        // Eviction is cache-only, never a provider mutation/count adjustment.
        trimEnvelopeCache(db, accountId.takeIf { pinnedHeadUids.isNotEmpty() }, folder, pinnedHeadUids)
        return CachePageWrite(true, changed || page.envelopes.isNotEmpty(),
            dirty && dirtyUnreadInTransaction(db, accountId))
    }

    /**
     * Atomically apply envelopes and remove absent UIDs only from the range
     * actually verified for this account, folder, and mailbox generation.
     * Search pages never delete rows just because they did not match.
     */
    @Synchronized
    fun cachePage(accountId: String, folder: String, page: ImapService.Page): Boolean {
        val db = writableDatabase
        var write = CachePageWrite(false, false, false)
        db.beginTransaction()
        try {
            write = applyCachePage(db, accountId, folder, page)
            if (write.accepted) db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (!write.accepted) return false
        observations[accountId to folder] = page.mailboxObservation
        if (write.unreadDirty) unreadSummaryEvents.tryEmit(accountId)
        if (write.metadataChanged) metadataCacheEvents.tryEmit(accountId to folder)
        return true
    }

    /** Live signal for metadata arriving just as the user opens the inbox. No mail data in the signal. */
    internal val inboxEnvelopeChanges = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 16)

    /**
     * Commit a partial metadata delta under the same generation/observation fence as a regular page.
     * Never use a verifiedRange here: unread-only membership cannot prove that omitted mail was deleted.
     */
    @Synchronized
    internal fun cacheInboxEnvelopes(accountId: String, validity: Long, observation: Long,
                                     envelopes: List<ImapService.Envelope>): Boolean {
        if (envelopes.size > com.shomer.email.mail.InboxMetadataWindow.MAX_MEMBERS) return false
        val previousValidity = mailboxUidValidity(accountId, "INBOX")
        val accepted = if (envelopes.isEmpty()) observeMailbox(accountId, "INBOX", validity, observation)
        else cachePage(accountId, "INBOX", ImapService.Page(envelopes, totalCount = 0,
            nextBeforeUid = null, uidValidity = validity, mailboxObservation = observation))
        if (accepted && (previousValidity != validity || envelopes.isNotEmpty()))
            inboxEnvelopeChanges.tryEmit(accountId)
        return accepted
    }

    /** Bounded, generation-qualified cache proof for the account picker's one-shot inbox entry. */
    @Synchronized
    internal fun inboxMetadataCache(accountId: String): com.shomer.email.mail.InboxMetadataCache {
        val validity = mailboxUidValidity(accountId, "INBOX")
        val observation = observations[accountId to "INBOX"] ?: 0L
        val args = arrayOf(accountId, validity.toString())
        val count = readableDatabase.rawQuery("SELECT COUNT(*) FROM messages WHERE accountId=? AND folder='INBOX' AND uidValidity=?",
            args).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val newest = readableDatabase.rawQuery(
            "SELECT uid FROM messages WHERE accountId=? AND folder='INBOX' AND uidValidity=? ORDER BY uid DESC LIMIT " +
                com.shomer.email.mail.InboxMetadataWindow.MAX_MEMBERS, args).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) }
        }
        return com.shomer.email.mail.InboxMetadataCache(validity, observation, count, newest)
    }

    /** Upsert envelope fields, preserving any cached body. */
    @Synchronized
    fun upsertEnvelope(accountId: String, folder: String, e: ImapService.Envelope) {
        if (e.uid <= 0) return
        cachePage(accountId, folder, ImapService.Page(listOf(e), 0, null, e.uidValidity, e.mailboxObservation))
    }

    private fun writeEnvelope(db: SQLiteDatabase, accountId: String, folder: String, e: ImapService.Envelope) {
        val cv = ContentValues().apply {
            put("fromName", MailboxLimits.text(e.fromName, MailboxLimits.NAME))
            put("fromEmail", e.fromEmail.takeIf { it.length <= MailboxLimits.ADDRESS }.orEmpty())
            put("subject", MailboxLimits.text(e.subject, MailboxLimits.SUBJECT))
            put("dateMillis", e.dateMillis)
            put("seen", if (pendingSeen(db, accountId, folder, e.uidValidity, e.uid)?.seen ?: e.seen) 1 else 0)
            put("flagged", if (e.flagged) 1 else 0)
            put("replied", if (e.replied) 1 else 0)
            put("forwarded", if (e.forwarded) 1 else 0)
            put("hasAttachment", if (e.hasAttachment) 1 else 0)
            // Ordinary envelope refreshes do not prove attachment absence. Preserve an earlier
            // definitive classification for this UID/generation; new rows remain UNKNOWN.
            if (e.attachmentState != AttachmentState.UNKNOWN) put("attachmentState", e.attachmentState.stored)
            put("uidValidity", e.uidValidity)
            MailboxLimits.optionalAddress(e.replyToAddresses)?.let { put("replyToAddresses", it) }
            MailboxLimits.optionalAddress(e.originalToAddresses)?.let { put("originalToAddresses", it) }
            MailboxLimits.optionalAddress(e.originalCcAddresses)?.let { put("originalCcAddresses", it) }
            e.listUnsubscribe?.let { put("listUnsubscribe", ListUnsubscribe.cachedHeader(arrayOf(it))) }
            // Only overwrite threading headers when the fetch brought them.
            if (e.messageId.isNotEmpty()) put("messageId", MailboxLimits.thread(e.messageId))
            if (e.inReplyTo.isNotEmpty()) put("inReplyTo", MailboxLimits.threadChain(e.inReplyTo))
            if (e.refs.isNotEmpty()) put("refs", MailboxLimits.threadChain(e.refs))
        }
        val updated = db.update(
            "messages", cv,
            "accountId=? AND folder=? AND uid=?",
            arrayOf(accountId, folder, e.uid.toString())
        )
        if (updated == 0) {
            cv.put("accountId", accountId)
            cv.put("folder", folder)
            cv.put("uid", e.uid)
            db.insertWithOnConflict("messages", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    @Synchronized
    fun saveBody(
        accountId: String, folder: String, uid: Long,
        plain: String?, html: String?, blockedParts: Int, attachmentsJson: String?, uidValidity: Long,
        plainPartial: Boolean = false, htmlPartial: Boolean = false, attachmentsPartial: Boolean = false
    ): Boolean {
        if (accountRemoved(accountId)) return false
        val bytes = (plain?.toByteArray(Charsets.UTF_8)?.size ?: 0).toLong() +
            (html?.toByteArray(Charsets.UTF_8)?.size ?: 0)
        if (bytes > BodyExtractor.MAX_BODY_BYTES) return false
        // Keep the exact prefix of metadata whose original part indexes fit
        // the independent cache budget. Omission never makes the body fail.
        val metadataTooLarge =
            (attachmentsJson?.toByteArray(Charsets.UTF_8)?.size ?: 0) > MAX_ATTACHMENT_METADATA_BYTES
        val safeMetadata = if (!metadataTooLarge) attachmentsJson else runCatching {
            val input = org.json.JSONArray(attachmentsJson)
            val out = org.json.JSONArray()
            var used = 2 // []
            for (index in 0 until minOf(input.length(), MailPartLimits.MAX_READER_PARTS)) {
                val element = input.getJSONObject(index)
                val added = element.toString().toByteArray(Charsets.UTF_8).size + if (index == 0) 0 else 1
                if (used + added > MAX_ATTACHMENT_METADATA_BYTES) break
                out.put(element)
                used += added
            }
            out.toString()
        }.getOrNull()
        val cv = ContentValues().apply {
            put("bodyPlain", plain)
            put("bodyHtml", html)
            put("blockedParts", blockedParts)
            put("bodyFetched", 1)
            put("attachmentsJson", safeMetadata)
            put("bodyPlainPartial", if (plainPartial) 1 else 0)
            put("bodyHtmlPartial", if (htmlPartial) 1 else 0)
            put("attachmentMetadataPartial", if (attachmentsPartial || metadataTooLarge) 1 else 0)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val args = arrayOf(accountId, folder, uid.toString(), uidValidity.toString())
            cv.put("bodyAccessOrder", nextBodyAccessOrder(db))
            val saved = db.update("messages", cv, "accountId=? AND folder=? AND uid=? AND uidValidity=?", args) > 0
            if (saved) {
                val keep = db.rawQuery("SELECT rowid FROM messages WHERE accountId=? AND folder=? AND uid=? AND uidValidity=?", args)
                    .use { c -> check(c.moveToFirst()); c.getLong(0) }
                trimBodyCache(db, keep)
            }
            db.setTransactionSuccessful()
            return saved
        } finally { db.endTransaction() }
    }

    fun messages(accountId: String, folder: String, unreadFirst: Boolean = false): List<CachedMessage> =
        listRows(accountId, folder, unreadFirst).mapNotNull { message(accountId, folder, it.uid, it.uidValidity) }

    // Identity fields are never truncated. Display/thread fields are bounded in
    // SQLite too, to keep older oversized rows out of Android's CursorWindow.
    private val listColumns = arrayOf("accountId", "folder", "uid",
        "substr(fromName,1,${MailboxLimits.NAME}) AS fromName",
        "CASE WHEN length(fromEmail)>${MailboxLimits.ADDRESS} THEN '' ELSE fromEmail END AS fromEmail",
        "substr(subject,1,${MailboxLimits.SUBJECT}) AS subject",
        "dateMillis", "seen", "flagged",
        "CASE attachmentState WHEN 1 THEN 1 WHEN 2 THEN 0 ELSE hasAttachment END AS hasAttachment",
        "attachmentState",
        responseColumn("replied", 0), responseColumn("forwarded", 1),
        checkedThreadColumn("messageId"), checkedThreadColumn("inReplyTo"), checkedThreadColumn("refs"), "uidValidity")

    private fun responseColumn(name: String, type: Int) =
        "CASE WHEN $name<>0 OR EXISTS(SELECT 1 FROM sent_responses r WHERE r.accountId=messages.accountId " +
            "AND r.folder=messages.folder AND r.generation=messages.uidValidity AND r.uid=messages.uid " +
            "AND r.forwarded=$type) THEN 1 ELSE 0 END AS $name"

    private fun checkedThreadColumn(name: String) =
        "CASE WHEN length($name)>${MailboxLimits.THREAD_HEADER} THEN '' ELSE $name END AS $name"

    private fun checkedAddressColumn(name: String) =
        "CASE WHEN length($name)>${MailboxLimits.ADDRESS_HEADER} THEN '${MailboxLimits.HEADER_TOO_LARGE}' ELSE $name END AS $name"

    private fun rowWindow(limit: Int, offset: Int): String =
        "${limit.coerceIn(1, MAX_DISPLAY_ROWS + 1)} OFFSET ${offset.coerceIn(0, MAX_CACHE_ROWS)}"

    fun listRows(accountId: String, folder: String, unreadFirst: Boolean = false,
                 limit: Int = MAX_DISPLAY_ROWS, offset: Int = 0): List<CachedMessage> {
        val order = if (unreadFirst) "seen ASC, dateMillis DESC, uid DESC" else "dateMillis DESC, uid DESC"
        return readableDatabase.query("messages", listColumns, "accountId=? AND folder=?",
            arrayOf(accountId, folder), null, null, order, rowWindow(limit, offset)).use { c ->
            buildList { while (c.moveToNext()) add(read(c, includeBody = false)) }
        }
    }

    /** Merge cached matches with at most the verified server-hit cap. */
    fun searchRows(
        accountId: String, folder: String, query: String, serverUidValidity: Long = 0L,
        serverUids: Collection<Long> = emptyList(), limit: Int = MAX_DISPLAY_ROWS, offset: Int = 0
    ): List<CachedMessage> {
        val like = searchPattern(query)
        val server = serverUids.asSequence().filter { it in 1..UidPaging.MAX_UID }.distinct()
            .take(UidPaging.MAX_SEARCH_HITS).toList().takeIf { serverUidValidity > 0L }.orEmpty()
        val args = mutableListOf(accountId, folder, like, like, like, like)
        val extra = if (server.isEmpty()) "" else {
            args.add(serverUidValidity.toString())
            args.addAll(server.map(Long::toString))
            " OR (uidValidity=? AND uid IN (" + server.joinToString(",") { "?" } + "))"
        }
        return readableDatabase.query("messages", listColumns, "accountId=? AND folder=? AND ($localSearch$extra)",
            args.toTypedArray(), null, null, "dateMillis DESC, uid DESC", rowWindow(limit, offset)).use { c ->
            buildList { while (c.moveToNext()) add(read(c, includeBody = false)) }
        }
    }

    private fun searchPattern(query: String): String =
        "%" + query.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    private val localSearch = "fromName LIKE ? ESCAPE '\\' OR fromEmail LIKE ? ESCAPE '\\' " +
        "OR subject LIKE ? ESCAPE '\\' OR bodyPlain LIKE ? ESCAPE '\\'"

    /** Offline search of the cached folder: sender, subject and any cached body. */
    fun search(accountId: String, folder: String, query: String): List<CachedMessage> =
        searchRows(accountId, folder, query).mapNotNull { message(accountId, folder, it.uid, it.uidValidity) }


    /** Current-generation cache folders only; no message bodies or mail-server access. */
    internal fun cachedSearchFolders(accountId: String): List<String> =
        readableDatabase.rawQuery(
            "SELECT folder FROM mailboxes WHERE accountId=? AND uidValidity>0 AND length(folder) BETWEEN 1 AND ? " +
                "ORDER BY folder LIMIT ${MailboxLimits.FOLDERS}",
            arrayOf(accountId, MailboxLimits.FOLDER_NAME.toString())
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    // Include the current mailbox generation in the SQL itself, not just in a preceding query.
    // A reset between the generation read and result read therefore cannot expose stale rows.
    private val searchGeneration = "accountId=? AND folder=? AND uidValidity=? AND uid BETWEEN 1 AND ${UidPaging.MAX_UID}" +
        " AND EXISTS(SELECT 1 FROM mailboxes m WHERE m.accountId=messages.accountId" +
        " AND m.folder=messages.folder AND m.uidValidity=messages.uidValidity)"

    /** Read exact verified server UIDs using the narrow list projection, never cached bodies. */
    internal fun searchResultRows(accountId: String, folder: String, validity: Long,
                                  uids: Collection<Long>): List<CachedMessage> {
        if (validity <= 0) return emptyList()
        val ids = uids.asSequence().filter { it in 1..UidPaging.MAX_UID }.distinct()
            .take(UidPaging.MAX_SEARCH_HITS).toList()
        if (ids.isEmpty()) return emptyList()
        val args = listOf(accountId, folder, validity.toString()) + ids.map(Long::toString)
        val where = "$searchGeneration AND uid IN (" + ids.joinToString(",") { "?" } + ")"
        return readableDatabase.query("messages", listColumns, where, args.toTypedArray(), null, null,
            "dateMillis DESC, uid DESC").use { c ->
            buildList { while (c.moveToNext()) add(read(c, includeBody = false)) }
        }
    }

    internal fun searchResultRow(origin: SearchOrigin): CachedMessage? =
        searchResultRows(origin.accountId, origin.folder, origin.uidValidity, listOf(origin.uid)).singleOrNull()

    /**
     * Initial offline results and bounded continuation. Indexed flags, dates and identity plus
     * escaped text predicates narrow the candidates; a bounded Unicode/HTML post-check handles
     * terms that SQLite's ASCII-only LIKE cannot answer. No body leaves SQLite unless a text/body
     * criterion needs an already-cached bounded body. The cursor tracks consumed candidates,
     * including false positives, not the last matching row.
     */
    internal fun searchCached(accountId: String, folder: String, criteria: SearchCriteria,
                              limit: Int = UidPaging.MAX_SEARCH_HITS,
                              before: SearchCacheCursor? = null): SearchCachePage {
        val generation = mailboxUidValidity(accountId, folder)
        if (generation <= 0 || before != null && before.uidValidity != generation)
            return SearchCachePage(emptyList(), null, true)
        val filter = criteria.cacheSql()
        val args = mutableListOf(accountId, folder, generation.toString()).apply { addAll(filter.args) }
        val where = StringBuilder("$searchGeneration AND (${filter.where})")
        if (before != null) {
            where.append(" AND (dateMillis<? OR (dateMillis=? AND uid<?))")
            args.add(before.dateMillis.toString())
            args.add(before.dateMillis.toString())
            args.add(before.uid.toString())
        }
        val cap = limit.coerceIn(1, UidPaging.MAX_SEARCH_HITS)
        return readableDatabase.query("messages", searchColumns(criteria), where.toString(),
            args.toTypedArray(), null, null, "dateMillis DESC, uid DESC",
            (MAX_SEARCH_SCAN + 1).toString()).use { c ->
            val rows = ArrayList<CachedMessage>(cap)
            var last: SearchCacheCursor? = null
            var scanned = 0
            var uncertain = criteria.mayNeedRemoteEvidence
            while (scanned < MAX_SEARCH_SCAN && rows.size < cap && c.moveToNext()) {
                scanned++
                val row = read(c, includeBody = false)
                last = SearchCacheCursor(generation, row.dateMillis, row.uid)
                when (cachedCriteriaMatch(row, c, criteria)) {
                    true -> rows.add(row)
                    null -> uncertain = true
                    false -> Unit
                }
            }
            val next = if (last != null && !c.isAfterLast && c.moveToNext()) last else null
            SearchCachePage(rows, next, uncertain)
        }
    }

    /**
     * Re-evaluate a specific result against current metadata after a reader/flag operation.
     * False is a definitive local contradiction; null means the old generation/row or some
     * required evidence is unavailable locally (e.g. server body search matched an uncached body).
     */
    internal fun matchesCachedSearch(origin: SearchOrigin, criteria: SearchCriteria): Boolean? {
        if (origin.uidValidity <= 0 || origin.uid !in 1..UidPaging.MAX_UID) return null
        return readableDatabase.query("messages", searchColumns(criteria), "$searchGeneration AND uid=?",
            arrayOf(origin.accountId, origin.folder, origin.uidValidity.toString(), origin.uid.toString()),
            null, null, null, "1").use { c ->
            if (c.moveToFirst()) cachedCriteriaMatch(read(c, includeBody = false), c, criteria) else null
        }
    }

    private fun searchColumns(criteria: SearchCriteria): Array<String> {
        val cols = mutableListOf<String>()
        if (criteria.general.isNotBlank() || criteria.toCc.isNotBlank()) {
            cols.add(checkedAddressColumn("originalToAddresses"))
            cols.add(checkedAddressColumn("originalCcAddresses"))
        }
        if (criteria.hasBodySearch) {
            val cap = BodyExtractor.MAX_BODY_BYTES
            val available = "(bodyFetched<>0 AND length(CAST(COALESCE(bodyPlain,'') AS BLOB)) +" +
                " length(CAST(COALESCE(bodyHtml,'') AS BLOB)) <= $cap)"
            cols.add("CASE WHEN $available THEN bodyPlain ELSE NULL END AS bodyPlain")
            cols.add("CASE WHEN $available THEN bodyHtml ELSE NULL END AS bodyHtml")
        }
        return listColumns + cols.toTypedArray()
    }

    private fun cachedCriteriaMatch(row: CachedMessage, c: Cursor, criteria: SearchCriteria): Boolean? {
        if (!criteria.read.matches(row.seen) || !criteria.starred.matches(row.flagged)) return false
        var uncertain = false
        if (!criteria.matchesDate(row.dateMillis)) {
            if (row.dateMillis == 0L) uncertain = true else return false
        }
        when (criteria.matchesAttachment(row.attachmentState)) {
            false -> return false
            null -> uncertain = true
            true -> Unit
        }

        // A cached sender is the displayed From address, not necessarily every address
        // in a multi-address From header. The server's exact check remains authoritative.
        if (!criteria.matchesFrom(row.fromName, row.fromEmail)) uncertain = true
        if (criteria.subject.isNotBlank() && !row.subject.containsTerm(criteria.subject.trim())) {
            if (row.subject.length >= MailboxLimits.SUBJECT - 1) uncertain = true else return false
        }

        fun recipient(term: String): Boolean {
            fun address(column: String): String? = c.getString(c.getColumnIndexOrThrow(column))
                ?.takeUnless { it == MailboxLimits.HEADER_TOO_LARGE }
            return address("originalToAddresses").containsTerm(term) || address("originalCcAddresses").containsTerm(term)
        }

        val htmlText by lazy {
            if (!criteria.hasBodySearch) null
            else c.getString(c.getColumnIndexOrThrow("bodyHtml"))?.let {
                // Jsoup parses the cached string only, never a URL or a resource.
                runCatching { Jsoup.parse(it).text() }.getOrNull()
            }
        }
        fun body(term: String): Boolean =
            c.getString(c.getColumnIndexOrThrow("bodyPlain")).containsTerm(term) || htmlText.containsTerm(term)

        // Negative local text checks are not evidence against a verified server hit:
        // recipient/body headers may be absent/truncated; body caches are optional and capped.
        if (criteria.toCc.isNotBlank() && !recipient(criteria.toCc.trim())) uncertain = true
        if (criteria.body.isNotBlank() && !body(criteria.body.trim())) uncertain = true
        if (criteria.general.isNotBlank()) {
            val term = criteria.general.trim()
            if (!row.fromName.containsTerm(term) && !row.fromEmail.containsTerm(term) &&
                !row.subject.containsTerm(term) && !recipient(term) && !body(term)) uncertain = true
        }
        return if (uncertain) null else true
    }

    /** Exact narrow preview query for the newest pending notice; no cached body is read. */
    internal fun notificationLocallySeen(accountId: String, validity: Long, uid: Long): Boolean =
        uid in notificationLocallySeenUids(accountId, validity, listOf(uid))

    /** Bounded narrow queries avoid per-UID cursor churn under the notification lock.
     * A pending flag remains authoritative even when metadata was evicted. */
    internal fun notificationLocallySeenUids(accountId: String, validity: Long,
                                             uids: Collection<Long>): Set<Long> {
        if (uids.isEmpty()) return emptySet()
        val seen = mutableSetOf<Long>()
        val db = readableDatabase
        // Both halves share one SQLite snapshot; 400 UIDs fit even the older 999-bind limit.
        for (chunk in uids.distinct().chunked(400)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = (listOf(accountId, validity.toString()) + chunk.map { it.toString() }).toTypedArray()
            db.rawQuery("SELECT uid FROM pending_seen WHERE accountId=? AND folder='INBOX' AND generation=? AND seen=1 AND uid IN ($placeholders) " +
                "UNION SELECT m.uid FROM messages m WHERE m.accountId=? AND m.folder='INBOX' AND m.uidValidity=? AND m.seen=1 " +
                "AND m.uid IN ($placeholders) AND NOT EXISTS (SELECT 1 FROM pending_seen p WHERE p.accountId=m.accountId " +
                "AND p.folder=m.folder AND p.generation=m.uidValidity AND p.uid=m.uid AND p.seen=0)",
                args + args).use { cursor ->
                while (cursor.moveToNext()) seen.add(cursor.getLong(0))
            }
        }
        return seen
    }

    internal fun notificationPreview(accountId: String, validity: Long, uid: Long): Pair<String, String>? =
        readableDatabase.query("messages", arrayOf("substr(fromName,1,${MailboxLimits.NAME}) AS fromName",
            "substr(subject,1,${MailboxLimits.SUBJECT}) AS subject"),
            "accountId=? AND folder=? AND uidValidity=? AND uid=? AND seen=0",
            arrayOf(accountId, "INBOX", validity.toString(), uid.toString()), null, null, null).use { c ->
            if (c.moveToFirst()) c.getString(0) to c.getString(1) else null
        }

    fun messagesByUid(accountId: String, folder: String, uids: Collection<Long>): List<CachedMessage> =
        uids.mapNotNull { message(accountId, folder, it) }

    fun message(accountId: String, folder: String, uid: Long, uidValidity: Long? = null): CachedMessage? {
        // Older installations may already have written multi-megabyte values.
        // Check them in SQLite before copying into Android's CursorWindow.
        val max = com.shomer.email.mail.BodyExtractor.MAX_BODY_BYTES
        val tooLarge = "(length(CAST(COALESCE(bodyPlain,'') AS BLOB)) + " +
            "length(CAST(COALESCE(bodyHtml,'') AS BLOB)) > $max)"
        val metadataTooLarge = "length(CAST(COALESCE(attachmentsJson,'') AS BLOB)) > $MAX_ATTACHMENT_METADATA_BYTES"
        val cols = listColumns + arrayOf(checkedAddressColumn("replyToAddresses"), checkedAddressColumn("originalToAddresses"),
            checkedAddressColumn("originalCcAddresses"), "bodyFetched", "blockedParts",
            "CASE WHEN length(listUnsubscribe)>${ListUnsubscribe.MAX_HEADER_LENGTH} THEN '' ELSE listUnsubscribe END AS listUnsubscribe",
            "CASE WHEN $tooLarge THEN NULL ELSE bodyPlain END AS bodyPlain",
            "CASE WHEN $tooLarge THEN NULL ELSE bodyHtml END AS bodyHtml",
            "CASE WHEN $metadataTooLarge THEN NULL ELSE attachmentsJson END AS attachmentsJson",
            "bodyPlainPartial", "bodyHtmlPartial",
            "(attachmentMetadataPartial<>0 OR $metadataTooLarge) AS attachmentMetadataPartial",
            "$tooLarge AS bodyTooLarge")
        readableDatabase.query(
            "messages", cols,
            "accountId=? AND folder=? AND uid=?",
            arrayOf(accountId, folder, uid.toString()),
            null, null, null
        ).use { c ->
            return if (c.moveToFirst()) read(c).copy(bodyTooLarge =
                c.getInt(c.getColumnIndexOrThrow("bodyTooLarge")) != 0)
                    .takeIf { uidValidity == null || it.uidValidity == uidValidity } else null
        }
    }

    internal data class SeenIntent(val accountId: String, val folder: String, val generation: Long,
        val uid: Long, val mailboxRevision: String, val seen: Boolean, val token: String)

    private fun seenKey(accountId: String, folder: String, generation: Long, uid: Long) =
        arrayOf(accountId, folder, generation.toString(), uid.toString())
    private val seenWhere get() = "accountId=? AND folder=? AND generation=? AND uid=?"

    private fun pendingSeen(db: SQLiteDatabase, accountId: String, folder: String, generation: Long, uid: Long): SeenIntent? =
        db.rawQuery("SELECT mailboxRevision,seen,token FROM pending_seen WHERE $seenWhere",
            seenKey(accountId, folder, generation, uid)).use { c ->
            if (c.moveToFirst()) SeenIntent(accountId, folder, generation, uid, c.getString(0), c.getInt(1) != 0, c.getString(2))
            else null
        }

    private fun hasPendingInbox(db: SQLiteDatabase, accountId: String, generation: Long): Boolean =
        db.rawQuery("SELECT 1 FROM pending_seen WHERE accountId=? AND folder='INBOX' AND generation=? LIMIT 1",
            arrayOf(accountId, generation.toString())).use { it.moveToFirst() }

    /** Exact effective local flag after the transaction. An implicit open
     * may be accepted as a no-op because an explicit unread already owns it. */
    internal data class SeenAdmission(val seen: Boolean, val changed: Boolean)

    /** Compatibility for callers/tests that only need the acceptance verdict. */
    internal fun queueSeen(accountId: String, folder: String, generation: Long, uid: Long,
                           mailboxRevision: String, seen: Boolean, explicit: Boolean): Boolean =
        queueSeenResult(accountId, folder, generation, uid, mailboxRevision, seen, explicit) != null

    /** Atomic local flag, durable provider intent, and immediate count delta. No I/O to mail server here. */
    @Synchronized
    internal fun queueSeenResult(accountId: String, folder: String, generation: Long, uid: Long,
                                 mailboxRevision: String, seen: Boolean, explicit: Boolean): SeenAdmission? {
        requireRefreshWorker()
        val db = writableDatabase
        if (accountRemoved(accountId) || route(db, accountId) != mailboxRevision ||
            generation !in 1..UidPaging.MAX_UID || uid !in 1..UidPaging.MAX_UID ||
            mailboxUidValidity(accountId, folder) != generation) return null
        val accepted: SeenAdmission? = refreshTransaction { tx ->
            val old = tx.rawQuery("SELECT seen,dateMillis FROM messages WHERE accountId=? AND folder=? AND uidValidity=? AND uid=?",
                seenKey(accountId, folder, generation, uid)).use { c ->
                if (c.moveToFirst()) (c.getInt(0) != 0) to c.getLong(1) else null
            } ?: return@refreshTransaction null
            val pending = pendingSeen(tx, accountId, folder, generation, uid)
            // An automatic open may not supersede a deliberate unread already queued.
            if (!explicit && (old.first || pending != null)) return@refreshTransaction SeenAdmission(old.first, false)
            if (pending?.seen == seen) return@refreshTransaction SeenAdmission(old.first, false)
            if (pending == null && old.first == seen && !explicit) return@refreshTransaction SeenAdmission(old.first, false)
            val cv = ContentValues().apply {
                put("accountId", accountId); put("folder", folder); put("generation", generation); put("uid", uid)
                put("mailboxRevision", mailboxRevision); put("seen", if (seen) 1 else 0)
                put("token", java.util.UUID.randomUUID().toString())
            }
            check(tx.insertWithOnConflict("pending_seen", null, cv, SQLiteDatabase.CONFLICT_REPLACE) >= 0)
            if (old.first != seen) {
                tx.update("messages", ContentValues().apply { put("seen", if (seen) 1 else 0) },
                    "accountId=? AND folder=? AND uidValidity=? AND uid=?", seenKey(accountId, folder, generation, uid))
                if (folder == "INBOX") adjustUnreadDelta(tx, accountId, generation, old.second, seen)
            }
            dirtyUnreadInTransaction(tx, accountId)
            SeenAdmission(seen, true)
        }
        if (accepted?.changed == true) {
            fenceConfirmedMutation(accountId, folder, generation)
            unreadSummaryEvents.tryEmit(accountId)
            metadataCacheEvents.tryEmit(accountId to folder)
        }
        return accepted
    }

    private fun adjustUnreadDelta(db: SQLiteDatabase, accountId: String, generation: Long, date: Long, seen: Boolean) {
        db.execSQL("UPDATE unread_summaries SET localDelta=localDelta+? WHERE accountId=? AND serverUidValidity=? " +
            "AND (days=0 OR (? > 0 AND cutoffKey<=?))",
            arrayOf(if (seen) -1 else 1, accountId, generation, date, date))
    }

    @Synchronized
    internal fun seenIntents(limit: Int = 64): List<SeenIntent> =
        readableDatabase.rawQuery("SELECT accountId,folder,generation,uid,mailboxRevision,seen,token FROM pending_seen ORDER BY rowid LIMIT ?",
            arrayOf(limit.coerceIn(1, 128).toString())).use { c ->
            buildList { while (c.moveToNext()) add(SeenIntent(c.getString(0), c.getString(1), c.getLong(2),
                c.getLong(3), c.getString(4), c.getInt(5) != 0, c.getString(6))) }
        }

    @Synchronized
    internal fun ownsSeenIntent(intent: SeenIntent): Boolean =
        pendingSeen(readableDatabase, intent.accountId, intent.folder, intent.generation, intent.uid) == intent &&
            route(readableDatabase, intent.accountId) == intent.mailboxRevision &&
            mailboxUidValidity(intent.accountId, intent.folder) in listOf(0L, intent.generation) && !accountRemoved(intent.accountId)

    /** Never acknowledge a superseding intent. Fence a server snapshot begun before the final STORE. */
    @Synchronized
    internal fun finishSeenIntent(intent: SeenIntent, confirmed: Boolean) {
        val db = writableDatabase
        val changed = refreshTransaction { tx ->
            if (tx.delete("pending_seen", "$seenWhere AND token=?",
                seenKey(intent.accountId, intent.folder, intent.generation, intent.uid) + intent.token) == 0)
                return@refreshTransaction false
            if (!confirmed) {
                // The generation/route may have changed: do not let a stale estimate claim a new mailbox.
                tx.delete("unread_summaries", "accountId=? AND serverUidValidity=?",
                    arrayOf(intent.accountId, intent.generation.toString()))
            }
            dirtyUnreadInTransaction(tx, intent.accountId)
            true
        }
        if (changed) {
            fenceConfirmedMutation(intent.accountId, intent.folder, intent.generation)
            unreadSummaryEvents.tryEmit(intent.accountId)
            metadataCacheEvents.tryEmit(intent.accountId to intent.folder)
        }
    }

    /** Legacy remote bulk writes snapshot the pending-token fence before STORE. An explicit
     * local decision admitted during that network call wins when the worker later drains. */
    @Synchronized
    internal fun seenTokens(accountId: String, folder: String, generation: Long,
                           uids: Collection<Long>): Map<Long, String?> =
        uids.associateWith { pendingSeen(readableDatabase, accountId, folder, generation, it)?.token }

    @Synchronized
    internal fun confirmSeenWithTokens(accountId: String, folder: String, generation: Long,
                                      tokens: Map<Long, String?>, seen: Boolean) {
        val unchanged = tokens.keys.filter {
            pendingSeen(readableDatabase, accountId, folder, generation, it)?.token == tokens[it]
        }
        updateConfirmedFlags(accountId, folder, unchanged, "seen", seen, generation)
    }

    @Synchronized
    internal fun pendingUnreads(accountId: String, folder: String, generation: Long): List<Long> =
        readableDatabase.rawQuery("SELECT uid FROM pending_seen WHERE accountId=? AND folder=? AND generation=? AND seen=0 LIMIT 128",
            arrayOf(accountId, folder, generation.toString())).use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0)) }
        }

    fun setSeen(accountId: String, folder: String, uid: Long, seen: Boolean, uidValidity: Long) =
        updateConfirmedFlags(accountId, folder, listOf(uid), "seen", seen, uidValidity)

    fun setFlagged(accountId: String, folder: String, uid: Long, flagged: Boolean, uidValidity: Long) =
        updateConfirmedFlags(accountId, folder, listOf(uid), "flagged", flagged, uidValidity)

    fun applyConfirmedSeen(accountId: String, folder: String, confirmed: Collection<Long>, uidValidity: Long) =
        updateConfirmedFlags(accountId, folder, confirmed, "seen", true, uidValidity)

    @Synchronized
    private fun updateConfirmedFlags(accountId: String, folder: String, uids: Collection<Long>,
                                     column: String, value: Boolean, validity: Long) {
        if (uids.isEmpty() || validity <= 0L || accountRemoved(accountId)) return
        val compatible = fenceConfirmedMutation(accountId, folder, validity)
        val cv = ContentValues().apply { put(column, if (value) 1 else 0) }
        val db = writableDatabase
        var dirty = false
        var changed = false
        db.beginTransaction()
        try {
            // A confirmed remote write may cover UIDs we have never cached,
            // or another label of the same Inbox mail. Never infer its count delta.
            dirty = column == "seen" && dirtyUnreadInTransaction(db, accountId)
            if (compatible) uids.distinct().chunked(200).forEach { ids ->
                if (column == "seen") ids.forEach { uid ->
                    // A later explicit confirmed server operation supersedes an older pending intent.
                    // Undo the local projection when its desired value differs, without touching the
                    // last authoritative server count itself.
                    val pending = pendingSeen(db, accountId, folder, validity, uid)
                    if (pending != null && folder == "INBOX" && pending.seen != value) {
                        db.rawQuery("SELECT dateMillis FROM messages WHERE accountId=? AND folder=? AND uidValidity=? AND uid=?",
                            seenKey(accountId, folder, validity, uid)).use { c ->
                            if (c.moveToFirst()) adjustUnreadDelta(db, accountId, validity, c.getLong(0), value)
                        }
                    }
                    db.delete("pending_seen", seenWhere, seenKey(accountId, folder, validity, uid))
                }
                val placeholders = ids.joinToString(",") { "?" }
                if (db.update("messages", cv, "accountId=? AND folder=? AND uidValidity=? AND uid IN ($placeholders)",
                        (listOf(accountId, folder, validity.toString()) + ids.map(Long::toString)).toTypedArray()) > 0)
                    changed = true
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (dirty) unreadSummaryEvents.tryEmit(accountId)
        if (changed) metadataCacheEvents.tryEmit(accountId to folder)
    }

    /** Remove a local row (after verified server delete or move). */
    @Synchronized
    fun delete(accountId: String, folder: String, uid: Long, uidValidity: Long) {
        if (uid <= 0L || uidValidity <= 0L || accountRemoved(accountId)) return
        val compatible = fenceConfirmedMutation(accountId, folder, uidValidity)
        val db = writableDatabase
        var dirty = false
        var changed = false
        db.beginTransaction()
        try {
            dirty = dirtyUnreadInTransaction(db, accountId)
            if (compatible) db.delete("pending_seen", seenWhere, seenKey(accountId, folder, uidValidity, uid))
            if (compatible) changed = db.delete(
                "messages", "accountId=? AND folder=? AND uid=? AND uidValidity=?",
                arrayOf(accountId, folder, uid.toString(), uidValidity.toString())
            ) > 0
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (dirty) unreadSummaryEvents.tryEmit(accountId)
        if (changed) metadataCacheEvents.tryEmit(accountId to folder)
    }

    fun unreadCount(accountId: String, folder: String = "INBOX", cutoff: Long? = null): Int {
        val extra = if (cutoff == null) "" else " AND dateMillis>=? AND dateMillis>0"
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM messages WHERE accountId=? AND folder=? AND seen=0" + extra,
            if (cutoff == null) arrayOf(accountId, folder) else arrayOf(accountId, folder, cutoff.toString())
        ).use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** Unsent work is never removed by cache cleanup. */
    @Synchronized
    fun clearMailboxCache(accountId: String, accountRemoved: Boolean = false) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val onlyAccount = arrayOf(accountId)
            if (accountRemoved) db.insertWithOnConflict("removed_mailbox_accounts", null,
                ContentValues().apply { put("accountId", accountId) }, SQLiteDatabase.CONFLICT_IGNORE)
            db.delete("messages", "accountId=?", onlyAccount)
            if (accountRemoved) db.delete("pending_seen", "accountId=?", onlyAccount)
            db.delete("mailboxes", "accountId=?", onlyAccount)
            db.delete("sent_responses", "accountId=?", onlyAccount)
            if (accountRemoved) {
                db.delete("unsubscribe_requests", "accountId=?", onlyAccount)
                db.delete("mailbox_cache_scopes", "accountId=?", onlyAccount)
            }
            clearRefreshRecords(db, accountId)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        observations.keys.removeAll { it.first == accountId }
        if (accountRemoved) accountObservationFloors.remove(accountId)
        else accountObservationFloors[accountId] = ImapService.observationBarrier()
        unreadSummaryEvents.tryEmit(accountId)
        metadataCacheEvents.tryEmit(accountId to "INBOX")
    }

    fun unsentCounts(accountId: String): Pair<Int, Int> =
        readableDatabase.rawQuery(
            "SELECT (SELECT COUNT(*) FROM drafts WHERE accountId=?), " +
                "(SELECT COUNT(*) FROM outbox WHERE accountId=?)",
            arrayOf(accountId, accountId)
        ).use { c -> check(c.moveToFirst()); c.getInt(0) to c.getInt(1) }

    private fun read(c: Cursor, includeBody: Boolean = true): CachedMessage = CachedMessage(
        accountId = c.getString(c.getColumnIndexOrThrow("accountId")),
        folder = c.getString(c.getColumnIndexOrThrow("folder")),
        uid = c.getLong(c.getColumnIndexOrThrow("uid")),
        fromName = c.getString(c.getColumnIndexOrThrow("fromName")),
        fromEmail = c.getString(c.getColumnIndexOrThrow("fromEmail")),
        subject = c.getString(c.getColumnIndexOrThrow("subject")),
        dateMillis = c.getLong(c.getColumnIndexOrThrow("dateMillis")),
        seen = c.getInt(c.getColumnIndexOrThrow("seen")) == 1,
        flagged = c.getInt(c.getColumnIndexOrThrow("flagged")) == 1,
        replied = c.getInt(c.getColumnIndexOrThrow("replied")) == 1,
        forwarded = c.getInt(c.getColumnIndexOrThrow("forwarded")) == 1,
        hasAttachment = c.getInt(c.getColumnIndexOrThrow("hasAttachment")) == 1,
        bodyPlain = if (includeBody) c.getString(c.getColumnIndexOrThrow("bodyPlain")) else null,
        bodyHtml = if (includeBody) c.getString(c.getColumnIndexOrThrow("bodyHtml")) else null,
        blockedParts = if (includeBody) c.getInt(c.getColumnIndexOrThrow("blockedParts")) else 0,
        bodyFetched = includeBody && c.getInt(c.getColumnIndexOrThrow("bodyFetched")) == 1,
        attachmentsJson = if (includeBody) c.getString(c.getColumnIndexOrThrow("attachmentsJson")) else null,
        messageId = c.getString(c.getColumnIndexOrThrow("messageId")) ?: "",
        inReplyTo = c.getString(c.getColumnIndexOrThrow("inReplyTo")) ?: "",
        refs = c.getString(c.getColumnIndexOrThrow("refs")) ?: "",
        uidValidity = c.getLong(c.getColumnIndexOrThrow("uidValidity")),
        replyToAddresses = if (includeBody) c.getString(c.getColumnIndexOrThrow("replyToAddresses")) else null,
        originalToAddresses = if (includeBody) c.getString(c.getColumnIndexOrThrow("originalToAddresses")) else null,
        originalCcAddresses = if (includeBody) c.getString(c.getColumnIndexOrThrow("originalCcAddresses")) else null,
        listUnsubscribe = if (includeBody) c.getString(c.getColumnIndexOrThrow("listUnsubscribe")) else null,
        attachmentState = AttachmentState.fromStorage(c.getInt(c.getColumnIndexOrThrow("attachmentState"))),
        bodyPlainPartial = includeBody && c.getInt(c.getColumnIndexOrThrow("bodyPlainPartial")) != 0,
        bodyHtmlPartial = includeBody && c.getInt(c.getColumnIndexOrThrow("bodyHtmlPartial")) != 0,
        attachmentMetadataPartial = includeBody && c.getInt(c.getColumnIndexOrThrow("attachmentMetadataPartial")) != 0
    )

    // ---- Drafts and outbox ----

    private fun filesToJson(files: List<PendingFile>): String {
        val arr = org.json.JSONArray()
        for (f in files) arr.put(org.json.JSONObject().put("p", f.path).put("n", f.name).put("m", f.mime))
        return arr.toString()
    }

    private fun filesFromJson(s: String?): List<PendingFile> = runCatching {
        val arr = org.json.JSONArray(s ?: "[]")
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            PendingFile(o.getString("p"), o.optString("n", "file"), o.optString("m", "application/octet-stream"))
        }
    }.getOrDefault(emptyList())

    private fun pendingValues(p: Pending) = ContentValues().apply {
        put("accountId", p.accountId)
        put("toAddr", p.to)
        put("cc", p.cc)
        put("subject", p.subject)
        put("body", p.body)
        put("inReplyTo", p.inReplyTo)
        put("refs", p.refs)
        val entries = filesToJson(p.files)
        require(entries.length <= PendingTextBudget.MAX_FILE_METADATA_BYTES &&
            entries.toByteArray(Charsets.UTF_8).size <= PendingTextBudget.MAX_FILE_METADATA_BYTES)
        put("files", entries)
        put("serverUid", p.serverUid)
        put("serverFolder", p.serverFolder)
        put("serverUidValidity", p.serverUidValidity)
        put("attempts", p.attempts)
        put("lastError", p.lastError)
        put("updatedMillis", p.updatedMillis)
        put("smtpRoute", p.smtpRoute)
        put("responseOrigin", p.responseOrigin)
        put("replyQuoteOffset", p.replyQuoteOffset)
    }

    private val pendingText = listOf("toAddr", "cc", "subject", "body", "inReplyTo", "refs", "files")
    private fun pendingSize(cols: List<String>) = cols.joinToString("+", "(", ")") { "length(CAST($it AS BLOB))" }
    private val oversizedPending = "(${pendingSize(listOf("body"))} > ${PendingTextBudget.MAX_BODY_BYTES} OR " +
        "${pendingSize(pendingText.filterNot { it == "body" || it == "files" })} > ${PendingTextBudget.MAX_HEADER_BYTES} OR " +
        "${pendingSize(listOf("files"))} > ${PendingTextBudget.MAX_FILE_METADATA_BYTES})"
    private val pendingColumns = arrayOf("id","accountId","serverUid","serverFolder","serverUidValidity",
        "attempts","lastError","updatedMillis","smtpRoute","CASE WHEN length(responseOrigin)<=8192 THEN responseOrigin ELSE '' END AS responseOrigin","$oversizedPending AS tooLarge", "replyQuoteOffset") +
        pendingText.map { "CASE WHEN $oversizedPending THEN ${if (it == "files") "'[]'" else "''"} ELSE $it END AS $it" }

    private fun readPending(c: Cursor) = Pending(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        accountId = c.getString(c.getColumnIndexOrThrow("accountId")),
        to = c.getString(c.getColumnIndexOrThrow("toAddr")),
        cc = c.getString(c.getColumnIndexOrThrow("cc")),
        subject = c.getString(c.getColumnIndexOrThrow("subject")),
        body = c.getString(c.getColumnIndexOrThrow("body")),
        inReplyTo = c.getString(c.getColumnIndexOrThrow("inReplyTo")),
        refs = c.getString(c.getColumnIndexOrThrow("refs")),
        files = filesFromJson(c.getString(c.getColumnIndexOrThrow("files"))),
        serverUid = c.getLong(c.getColumnIndexOrThrow("serverUid")),
        serverFolder = c.getString(c.getColumnIndexOrThrow("serverFolder")),
        attempts = c.getInt(c.getColumnIndexOrThrow("attempts")),
        lastError = c.getString(c.getColumnIndexOrThrow("lastError")),
        updatedMillis = c.getLong(c.getColumnIndexOrThrow("updatedMillis")),
        serverUidValidity = c.getLong(c.getColumnIndexOrThrow("serverUidValidity")),
        smtpRoute = c.getString(c.getColumnIndexOrThrow("smtpRoute")),
        responseOrigin = c.getString(c.getColumnIndexOrThrow("responseOrigin")),
        tooLarge = c.getInt(c.getColumnIndexOrThrow("tooLarge")) != 0,
        replyQuoteOffset = c.getInt(c.getColumnIndexOrThrow("replyQuoteOffset"))
    )

    /** Insert (id == 0) or update; returns the row id. table = "drafts" | "outbox". */
    fun savePending(table: String, p: Pending): Long {
        require(PendingTextBudget.accepts(p))
        val cv = pendingValues(p)
        val db = writableDatabase
        if (p.id == 0L) return db.insert(table, null, cv)
        if (table != "drafts") return if (db.update(table, cv, "id=?", arrayOf(p.id.toString())) == 1) p.id else -1L
        db.beginTransaction()
        try {
            val row = pending("drafts", p.id) ?: return -1L
            check(row.accountId == p.accountId)
            listOf("serverUid", "serverFolder", "serverUidValidity").forEach(cv::remove)
            cv.put("updatedMillis", maxOf(p.updatedMillis, row.updatedMillis + 1L))
            val updated = db.update("drafts", cv, "id=? AND accountId=?", arrayOf(p.id.toString(), p.accountId))
            db.setTransactionSuccessful()
            return if (updated == 1) p.id else -1L
        } finally { db.endTransaction() }
    }

    private fun editorVersion(row: Pending) = row.copy(serverUid = -1, serverFolder = "", serverUidValidity = 0)

    fun removeDraft(id: Long, expected: Pending? = null): Pending? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val row = pending("drafts", id) ?: return null
            if (expected != null && editorVersion(row) != editorVersion(expected)) return null
            if (row.tooLarge) return null
            rememberDraftCleanup(db, row)
            deletePending("drafts", id)
            db.setTransactionSuccessful()
            return row
        } finally { db.endTransaction() }
    }

    fun updateDraftCopy(id: Long, folder: String, copy: ImapService.DraftCopy): Boolean {
        val cv = ContentValues().apply {
            put("serverUid", copy.uid)
            put("serverFolder", folder)
            put("serverUidValidity", copy.uidValidity)
        }
        return writableDatabase.update("drafts", cv, "id=?", arrayOf(id.toString())) == 1
    }

    fun pending(table: String, id: Long): Pending? =
        readableDatabase.query(table, pendingColumns, "id=?", arrayOf(id.toString()), null, null, null)
            .use { c -> if (c.moveToFirst()) readPending(c) else null }

    /** accountId null = every account. Newest first. */
    fun pendingList(table: String, accountId: String?): List<Pending> {
        val out = ArrayList<Pending>()
        readableDatabase.query(
            table, pendingColumns,
            if (accountId == null) null else "accountId=?",
            if (accountId == null) null else arrayOf(accountId),
            null, null, "updatedMillis DESC"
        ).use { c -> while (c.moveToNext()) out.add(readPending(c)) }
        return out
    }

    /** Export a stable user-selected row as text without materializing its oversized message. */
    internal fun writeLegacyMailText(table: String, accountId: String, id: Long, revision: Long,
        output: java.io.OutputStream, allowNormal: Boolean = false, checkActive: () -> Unit = {}): Boolean {
        require(table == "drafts" || table == "outbox")
        val projection = listOf("toAddr" to "To: ", "cc" to "Cc: ", "subject" to "Subject: ",
            "inReplyTo" to "In-Reply-To: ", "refs" to "References: ", "body" to "")
        val source = writableDatabase
        val where = "id=? AND accountId=? AND updatedMillis=?"
        val key = arrayOf(id.toString(), accountId, revision.toString())
        source.beginTransactionNonExclusive()
        try {
            if (!source.rawQuery("SELECT 1 FROM $table WHERE $where${if (allowNormal) "" else " AND $oversizedPending"}", key).use { it.moveToFirst() }) return false
            for ((column, prefix) in projection) {
                checkActive()
                output.write(prefix.toByteArray(Charsets.UTF_8))
                var offset = 1L
                do {
                    checkActive()
                    // Hex keeps chunks byte-exact across UTF-8 boundaries and
                    // avoids CursorWindow/SQLite's null representation of an empty BLOB.
                    val encoded = source.rawQuery(
                        "SELECT hex(substr(CAST($column AS BLOB),CAST(? AS INTEGER),8192)) FROM $table WHERE $where",
                        arrayOf(offset.toString()) + key
                    ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0).orEmpty() }
                    check(encoded.length % 2 == 0 && encoded.length <= 16_384)
                    val chunk = ByteArray(encoded.length / 2) { i ->
                        ((encoded[2 * i].digitToInt(16) shl 4) or encoded[2 * i + 1].digitToInt(16)).toByte()
                    }
                    output.write(chunk)
                    offset += chunk.size
                } while (chunk.size == 8192)
                if (column != "body") output.write(if (column == "refs") byteArrayOf(10, 10) else byteArrayOf(10))
            }
            source.setTransactionSuccessful()
            return true
        } finally {
            source.endTransaction()
        }
    }

    internal data class PendingLabel(val id: Long, val accountId: String, val to: String, val subject: String,
        val attempts: Int, val lastError: String, val smtpRoute: String, val tooLarge: Boolean,
        val updatedMillis: Long)

    /** Cursor page; no mail body, recipient list, or attachment metadata is materialized. */
    internal fun pendingLabels(table: String, accountId: String?, limit: Int,
        before: Pair<Long, Long>? = null): List<PendingLabel> {
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (accountId != null) { where += "accountId=?"; args += accountId }
        if (before != null) {
            where += "(updatedMillis<? OR (updatedMillis=? AND id<?))"
            args += listOf(before.first.toString(), before.first.toString(), before.second.toString())
        }
        val cols = arrayOf("id", "accountId", "substr(toAddr,1,160) AS toAddr", "substr(subject,1,120) AS subject",
            "attempts", "substr(lastError,1,200) AS lastError", "smtpRoute", "$oversizedPending AS tooLarge", "updatedMillis")
        return readableDatabase.query(table, cols, where.joinToString(" AND ").takeIf { it.isNotEmpty() },
            args.toTypedArray(), null, null, "updatedMillis DESC,id DESC", limit.coerceIn(1, 101).toString()).use { c ->
            buildList { while (c.moveToNext()) add(PendingLabel(c.getLong(0), c.getString(1), c.getString(2),
                c.getString(3), c.getInt(4), c.getString(5), c.getString(6), c.getInt(7) != 0, c.getLong(8))) }
        }
    }

    /** Lightweight exact owner of a staged filing; never materialize a message body
     * just to list accepted copies or inspect a worker's state. */
    internal data class OutboxFilingOwner(val id: Long, val attempts: Int, val smtpRoute: String)
    internal fun outboxFilingOwner(id: Long, accountId: String): OutboxFilingOwner? =
        readableDatabase.query("outbox", arrayOf("id", "attempts", "smtpRoute"),
            "id=? AND accountId=?", arrayOf(id.toString(), accountId), null, null, null).use { c ->
            if (c.moveToFirst()) OutboxFilingOwner(c.getLong(0), c.getInt(1), c.getString(2)) else null
        }

    internal data class OutboxSchedule(val id: Long, val attempts: Int, val updatedMillis: Long)
    internal fun schedulableOutbox(accountId: String?, limit: Int,
        before: Pair<Long, Long>?): List<OutboxSchedule> {
        val where = mutableListOf("attempts BETWEEN -18 AND 7 AND attempts NOT IN(-9,-10) OR attempts IN(-31,-32,-33,-34,-35,-36,-37)")
        val args = mutableListOf<String>()
        if (accountId != null) { where += "accountId=?"; args += accountId }
        if (before != null) {
            where += "(updatedMillis<? OR (updatedMillis=? AND id<?))"
            args += listOf(before.first.toString(), before.first.toString(), before.second.toString())
        }
        return readableDatabase.query("outbox", arrayOf("id", "attempts", "updatedMillis"),
            where.joinToString(") AND (", "(", ")"), args.toTypedArray(),
            null, null, "updatedMillis DESC,id DESC", limit.coerceIn(1, 100).toString()).use { c ->
            buildList { while (c.moveToNext()) add(OutboxSchedule(c.getLong(0), c.getInt(1), c.getLong(2))) }
        }
    }

    internal data class DraftCleanup(val accountId: String, val folder: String, val validity: Long, val uid: Long,
        val status: String = "", val messageId: String = "")

    private fun rememberDraftCleanup(db: SQLiteDatabase, row: Pending) {
        if (row.serverUid > 0 && row.serverUidValidity > 0 && row.serverFolder.isNotBlank())
            rememberDraftCleanup(db, DraftCleanup(row.accountId, row.serverFolder, row.serverUidValidity, row.serverUid))
    }

    internal fun rememberDraftCleanup(item: DraftCleanup) = rememberDraftCleanup(writableDatabase, item)
    private fun rememberDraftCleanup(db: SQLiteDatabase, item: DraftCleanup) {
        db.insertWithOnConflict("draft_cleanup", null, ContentValues().apply {
            put("accountId", item.accountId); put("folder", item.folder)
            put("generation", item.validity); put("uid", item.uid); put("status", item.status); put("messageId", item.messageId)
        }, SQLiteDatabase.CONFLICT_IGNORE).let { Unit }
    }

    internal fun draftCleanup(accountId: String?, limit: Int = 30, waitingOnly: Boolean = false): List<DraftCleanup> {
        val where = listOfNotNull(accountId?.let { "accountId=?" }, if (waitingOnly) "status=''" else null)
        return readableDatabase.query("draft_cleanup", arrayOf("accountId","folder","generation","uid","status","messageId"),
            where.joinToString(" AND ").takeIf { it.isNotEmpty() }, accountId?.let { arrayOf(it) },
            null, null, "rowid ASC", limit.coerceIn(1, 100).toString()).use { c ->
            buildList { while (c.moveToNext()) add(DraftCleanup(c.getString(0), c.getString(1),
                c.getLong(2), c.getLong(3), c.getString(4), c.getString(5))) }
        }
    }

    internal fun draftCleanupCount(accountId: String): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM draft_cleanup WHERE accountId=?", arrayOf(accountId))
            .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    internal fun dismissDraftCleanup(items: List<DraftCleanup>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (item in items) {
                db.delete("draft_cleanup",
                    "accountId=? AND folder=? AND generation=? AND uid=? AND messageId=? AND status=?",
                    arrayOf(item.accountId, item.folder, item.validity.toString(), item.uid.toString(),
                        item.messageId, item.status))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    internal fun updateDraftCleanup(item: DraftCleanup, status: String?) {
        val where = "accountId=? AND folder=? AND generation=? AND uid=? AND messageId=?"
        val args = arrayOf(item.accountId, item.folder, item.validity.toString(), item.uid.toString(), item.messageId)
        if (status == null) writableDatabase.delete("draft_cleanup", where, args)
        else writableDatabase.update("draft_cleanup", ContentValues().apply { put("status", status) }, where, args)
    }

    internal fun retryDraftCleanup(accountId: String) {
        writableDatabase.update("draft_cleanup", ContentValues().apply { put("status", "") },
            "accountId=?", arrayOf(accountId))
    }

    fun pendingCount(table: String, accountId: String? = null): Int =
        readableDatabase.rawQuery(
            if (accountId == null) "SELECT COUNT(*) FROM $table" else "SELECT COUNT(*) FROM $table WHERE accountId=?",
            accountId?.let { arrayOf(it) }
        )
            .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun deletePending(table: String, id: Long) {
        writableDatabase.delete(table, "id=?", arrayOf(id.toString()))
    }

    private fun ensureQueuedComposers(db: SQLiteDatabase) =
        db.execSQL("CREATE TABLE IF NOT EXISTS queued_composers (token TEXT PRIMARY KEY)")

    fun hasQueuedComposer(token: String): Boolean {
        val db = writableDatabase
        ensureQueuedComposers(db)
        return db.rawQuery("SELECT 1 FROM queued_composers WHERE token=?", arrayOf(token)).use { it.moveToFirst() }
    }

    fun hasFinishedComposer(token: String): Boolean = hasQueuedComposer(token)

    internal data class DraftCommit(val id: Long, val replaced: Pending?, val savedSeparately: Boolean)

    /** The legacy queued_composers table now records either successful terminal operation.
     *  Writing the same token twice (recreation/retry) cannot create another draft or send. */
    internal fun commitComposerDraft(p: Pending, expected: Pending?, token: String): DraftCommit {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ensureQueuedComposers(db)
            db.insertOrThrow("queued_composers", null, ContentValues().apply { put("token", token) })
            val current = p.id.takeIf { it > 0 }?.let { pending("drafts", it) }
            val replace = current != null && expected != null && expected.accountId == p.accountId && current.accountId == p.accountId &&
                editorVersion(current) == editorVersion(expected)
            val id = savePending("drafts", if (replace) p else p.copy(
                id = 0, serverUid = -1, serverFolder = "", serverUidValidity = 0
            ))
            check(id > 0) { "Draft transaction failed" }
            db.setTransactionSuccessful()
            return DraftCommit(id, current.takeIf { replace }, p.id > 0 && !replace)
        } finally { db.endTransaction() }
    }

    data class Enqueued(val id: Long, val replaced: Pending?)

    class StaleDraft : IllegalStateException("The saved draft changed")

    /** The IMAP mirror may update server metadata without changing the local editor revision. */
    fun validateDraftForSend(p: Pending, expected: Pending?): Pending? {
        if (p.id == 0L) return null
        val current = pending("drafts", p.id) ?: throw StaleDraft()
        if (expected == null || current.accountId != p.accountId || editorVersion(current) != editorVersion(expected)) {
            throw StaleDraft()
        }
        return current
    }

    /** Nothing is sent until this transaction commits; rollback preserves the original draft. */
    fun enqueueOutbox(p: Pending, composerToken: String?, expectedDraft: Pending? = null): Enqueued {
        val db = writableDatabase
        db.beginTransaction()
        try {
            require(PendingTextBudget.accepts(p))
            val old = validateDraftForSend(p, expectedDraft)
            if (composerToken != null) {
                ensureQueuedComposers(db)
                db.insertOrThrow("queued_composers", null, ContentValues().apply { put("token", composerToken) })
            }
            val id = db.insertOrThrow("outbox", null,
                pendingValues(p.copy(id = 0, attempts = 0, lastError = "", serverUid = -1, serverFolder = "")))
            if (old != null) {
                rememberDraftCleanup(db, old)
                check(db.delete("drafts", "id=? AND accountId=?", arrayOf(p.id.toString(), p.accountId)) == 1)
            }
            db.setTransactionSuccessful()
            return Enqueued(id, old)
        } finally {
            db.endTransaction()
        }
    }

    internal enum class UnsubscribeStatus { QUEUED, ACCEPTED, UNCERTAIN }

    private fun unsubscribeKey(source: CachedMessage) =
        arrayOf(source.accountId, source.folder, source.uidValidity.toString(), source.uid.toString())

    internal fun unsubscribeStatus(source: CachedMessage): UnsubscribeStatus? =
        readableDatabase.rawQuery("""SELECT status FROM unsubscribe_requests
            WHERE accountId=? AND folder=? AND generation=? AND uid=?""", unsubscribeKey(source)).use {
            if (!it.moveToFirst()) null else when (it.getInt(0)) {
                1 -> UnsubscribeStatus.ACCEPTED
                2 -> UnsubscribeStatus.UNCERTAIN
                else -> UnsubscribeStatus.QUEUED
            }
        }

    /** A previously uncached exact header can be filled without replacing newer envelope flags. */
    @Synchronized
    internal fun fillListUnsubscribe(source: CachedMessage, header: String) {
        if (source.uidValidity <= 0L || mailboxUidValidity(source.accountId, source.folder) != source.uidValidity ||
            accountRemoved(source.accountId)) return
        writableDatabase.update("messages", ContentValues().apply {
            put("listUnsubscribe", ListUnsubscribe.cachedHeader(arrayOf(header)))
        }, "accountId=? AND folder=? AND uidValidity=? AND uid=? AND listUnsubscribe IS NULL",
            unsubscribeKey(source))
    }

    /** Atomic exact-source admission and normal durable Outbox insert. Called under account gate. */
    @Synchronized
    internal fun enqueueUnsubscribe(account: com.shomer.email.mail.MailAccount, source: CachedMessage,
        request: ListUnsubscribe.Request): Long? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            require(source.accountId == account.id && source.uid in 1..UidPaging.MAX_UID && source.uidValidity > 0 &&
                mailboxUidValidity(account.id, source.folder) == source.uidValidity && !accountRemoved(account.id))
            val current = message(account.id, source.folder, source.uid, source.uidValidity)
            require(current != null && current.listUnsubscribe == source.listUnsubscribe &&
                ListUnsubscribe.parse(current.listUnsubscribe) == request)
            if (unsubscribeStatus(source) != null) return null
            val row = Pending(accountId = account.id, to = request.recipient, cc = "",
                subject = request.subject, body = request.body, smtpRoute = SmtpRoute.from(account))
            val saved = enqueueOutbox(row, null)
            db.insertOrThrow("unsubscribe_requests", null, ContentValues().apply {
                put("accountId", account.id); put("folder", source.folder)
                put("generation", source.uidValidity); put("uid", source.uid); put("outboxId", saved.id)
            })
            db.setTransactionSuccessful()
            return saved.id
        } finally { db.endTransaction() }
    }

    fun compareOutbox(id: Long, expected: Int, next: Int, detail: String = ""): Boolean =
        writableDatabase.update("outbox", ContentValues().apply {
            put("attempts", next)
            put("lastError", detail)
        }, "id=? AND attempts=?", arrayOf(id.toString(), expected.toString())) == 1

    /** User actions compare the exact displayed row and invalidate old confirmations,
     * even if a subsequent worker returns to the same state. */
    private fun changeOutbox(expected: Pending, next: Int): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (pending("outbox", expected.id) != expected || accountRemoved(expected.accountId)) return false
            val nextRevision = maxOf(System.currentTimeMillis(), expected.updatedMillis + 1)
            if (db.update("outbox", ContentValues().apply {
                    put("attempts", next)
                    put("lastError", "")
                    put("updatedMillis", nextRevision)
                }, "id=? AND accountId=? AND attempts=? AND updatedMillis=?",
                arrayOf(expected.id.toString(), expected.accountId, expected.attempts.toString(),
                    expected.updatedMillis.toString())) != 1) return false
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }

    private fun retryRouteMatches(expected: Pending, currentRoute: String) =
        !expected.tooLarge && expected.smtpRoute.isNotBlank() &&
            SmtpRoute.matches(expected.smtpRoute, currentRoute)

    internal fun armUncertainRetry(expected: Pending, currentRoute: String): Boolean =
        expected.attempts == OutboxState.UNCERTAIN && retryRouteMatches(expected, currentRoute) &&
            changeOutbox(expected, OutboxState.MANUAL_RETRY)

    internal fun retryUnsent(expected: Pending, currentRoute: String): Boolean =
        OutboxState.unsent(expected.attempts) && retryRouteMatches(expected, currentRoute) &&
            changeOutbox(expected, 0)

    internal fun requestSentCheck(expected: Pending): Boolean =
        expected.attempts == OutboxState.UNCERTAIN &&
            changeOutbox(expected, OutboxState.VERIFY_PENDING)

    internal fun retryAcceptedFiling(expected: Pending): Boolean =
        expected.attempts == OutboxState.ACCEPTED && changeOutbox(expected, OutboxState.ACCEPTED_RETRY)

    internal fun cancelOutbox(expected: Pending): Boolean {
        val desired = OutboxState.canceled(expected.attempts) ?: return false
        // A queued row may have moved to a connection claim while the user
        // confirmed cancellation. Same exact revision/payload, same safety
        // class, but never cross handoff. The final compare is transactional.
        val current = pending("outbox", expected.id) ?: return false
        if (current.copy(attempts = expected.attempts, lastError = expected.lastError) != expected ||
            OutboxState.canceled(current.attempts) != desired) return false
        return changeOutbox(current, desired)
    }

    internal fun cancelUncertainRetry(expected: Pending): Boolean =
        expected.attempts in listOf(OutboxState.MANUAL_RETRY, OutboxState.MANUAL_CLAIM) && cancelOutbox(expected)

    internal val responseChanges = kotlinx.coroutines.flow.MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 16)

    /** Commit the confirmed SMTP acceptance and local source flag together. */
    @Synchronized
    internal fun acceptOutbox(p: Pending, expected: Int, account: com.shomer.email.mail.MailAccount): Boolean {
        require(OutboxState.handoffPhase(expected))
        return confirmOutbox(p, expected, account, OutboxState.ACCEPTED)
    }

    /** Only the exact frozen MIME's verified Sent copy can take this path.
     * Persist proof before cleanup so a crash never causes an APPEND or SMTP retry. */
    @Synchronized
    internal fun confirmSentOutbox(p: Pending, expected: Int, account: com.shomer.email.mail.MailAccount): Boolean {
        require(expected == OutboxState.VERIFY_PENDING || expected == OutboxState.MANUAL_CLAIM)
        return confirmOutbox(p, expected, account, OutboxState.VERIFIED_SENT)
    }

    private fun confirmOutbox(p: Pending, expected: Int, account: com.shomer.email.mail.MailAccount,
        next: Int): Boolean {
        val db = writableDatabase
        var changed: Pair<String, String>? = null
        db.beginTransaction()
        try {
            if (p.accountId != account.id || accountRemoved(p.accountId)) return false
            if (next == OutboxState.VERIFIED_SENT) {
                val current = pending("outbox", p.id) ?: return false
                if (current.updatedMillis != p.updatedMillis || current.accountId != p.accountId) return false
            }
            if (!compareOutbox(p.id, expected, next)) return false
            db.execSQL("UPDATE unsubscribe_requests SET status=1 WHERE outboxId=?", arrayOf(p.id))
            val origin = com.shomer.email.mail.ResponseOrigin.decode(p.responseOrigin)
            if (origin != null && p.accountId == account.id && origin.matches(account) &&
                mailboxUidValidity(account.id, origin.folder) == origin.generation && !accountRemoved(account.id)) {
                db.insertWithOnConflict("sent_responses", null, ContentValues().apply {
                    put("accountId", account.id); put("folder", origin.folder); put("generation", origin.generation)
                    put("uid", origin.uid); put("forwarded", if (origin.forwarded) 1 else 0)
                }, SQLiteDatabase.CONFLICT_IGNORE)
                changed = account.id to origin.folder
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        changed?.let { responseChanges.tryEmit(it) }
        return true
    }

    fun removeOutbox(id: Long, expected: Int, expectedRevision: Long? = null, accountId: String? = null): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val args = arrayOf(id.toString())
            val clauses = mutableListOf("id=?", "attempts=?")
            val rowArgs = mutableListOf(id.toString(), expected.toString())
            expectedRevision?.let { clauses += "updatedMillis=?"; rowArgs += it.toString() }
            accountId?.let { clauses += "accountId=?"; rowArgs += it }
            if (db.delete("outbox", clauses.joinToString(" AND "), rowArgs.toTypedArray()) != 1)
                return false
            // A definitely-unsent canceled or manually edited row permits an intentional new
            // request. An accepted or uncertain row keeps its receipt: never claim it was unsent.
            if (OutboxState.unsent(expected)) db.delete("unsubscribe_requests", "outboxId=?", args)
            else if (expected == OutboxState.UNCERTAIN)
                db.execSQL("UPDATE unsubscribe_requests SET status=2 WHERE outboxId=?", arrayOf(id))
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }

    fun editOutbox(id: Long, expected: Pending? = null): Long? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val p = pending("outbox", id) ?: return null
            if (p.tooLarge || p.attempts < 0 || (expected != null && p != expected) || !removeOutbox(id, p.attempts, p.updatedMillis, p.accountId)) return null
            val draft = db.insertOrThrow("drafts", null, pendingValues(p.copy(id = 0, attempts = 0, lastError = "", smtpRoute = "")))
            db.setTransactionSuccessful()
            return draft
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        const val MAX_DISPLAY_ROWS = 600
        internal const val MAX_CACHE_ROWS = 2400
        internal const val MAX_CACHE_BODIES = 96
        private const val MAX_ATTACHMENT_METADATA_BYTES = 64 * 1024
        private const val MAX_SEARCH_SCAN = 400

        @Volatile private var instance: MailDb? = null
        fun get(context: Context): MailDb =
            instance ?: synchronized(this) {
                instance ?: MailDb(context).also { instance = it }
            }
    }
}
