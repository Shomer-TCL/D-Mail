package com.shomer.email

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class MailboxStorageTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    @Before fun blank() { ctx.deleteDatabase("dmail.db") }
    @After fun clean() { ctx.deleteDatabase("dmail.db") }

    @Test fun freshSchemaRoundTripsThreadingAndAddressHeaders() {
        MailDb(ctx).use { db ->
            db.upsertEnvelope("a", "INBOX", envelope())
            val row = checkNotNull(db.message("a", "INBOX", 9, 52))
            assertEquals("<sample>", row.messageId)
            assertEquals("<origin>", row.inReplyTo)
            assertEquals("<other>", row.refs)
            assertTrue(row.hasReplyHeaders)
            assertEquals("reply@example.test", row.replyToAddresses)
            assertEquals("mailbox@example.test", row.originalToAddresses)
            assertEquals("", row.originalCcAddresses)
            assertEquals(unsubscribeHeader, row.listUnsubscribe)
            assertEquals(13, db.readableDatabase.version)
            db.readableDatabase.rawQuery("SELECT bodyAccessOrder FROM messages WHERE accountId='a' AND folder='INBOX' AND uid=9", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(0L, it.getLong(0))
            }
            assertTrue(db.saveBody("a", "INBOX", 9, "Current body", null, 0, null, 52))
            db.readableDatabase.rawQuery("SELECT bodyAccessOrder FROM messages WHERE accountId='a' AND folder='INBOX' AND uid=9", null).use {
                assertTrue(it.moveToFirst())
                assertTrue(it.getLong(0) > 0)
            }
        }
    }

    @Test fun damagedV3UpgradesAndPreservesPendingMail() {
        val f = ctx.getDatabasePath("dmail.db")
        f.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(f, null).use { old ->
            old.execSQL("""CREATE TABLE messages(
                accountId TEXT NOT NULL, folder TEXT NOT NULL, uid INTEGER NOT NULL,
                fromName TEXT NOT NULL DEFAULT '', fromEmail TEXT NOT NULL DEFAULT '',
                subject TEXT NOT NULL DEFAULT '', dateMillis INTEGER NOT NULL DEFAULT 0,
                seen INTEGER NOT NULL DEFAULT 0, flagged INTEGER NOT NULL DEFAULT 0,
                hasAttachment INTEGER NOT NULL DEFAULT 0, bodyPlain TEXT, bodyHtml TEXT,
                blockedParts INTEGER NOT NULL DEFAULT 0, bodyFetched INTEGER NOT NULL DEFAULT 0,
                attachmentsJson TEXT, PRIMARY KEY(accountId,folder,uid))""")
            for (table in listOf("drafts", "outbox")) {
                old.execSQL("""CREATE TABLE $table(
                    id INTEGER PRIMARY KEY AUTOINCREMENT, accountId TEXT NOT NULL,
                    toAddr TEXT NOT NULL DEFAULT '', cc TEXT NOT NULL DEFAULT '',
                    subject TEXT NOT NULL DEFAULT '', body TEXT NOT NULL DEFAULT '',
                    inReplyTo TEXT NOT NULL DEFAULT '', refs TEXT NOT NULL DEFAULT '',
                    files TEXT NOT NULL DEFAULT '[]', serverUid INTEGER NOT NULL DEFAULT -1,
                    serverFolder TEXT NOT NULL DEFAULT '', attempts INTEGER NOT NULL DEFAULT 0,
                    lastError TEXT NOT NULL DEFAULT '', updatedMillis INTEGER NOT NULL DEFAULT 0)""")
                old.execSQL("INSERT INTO $table(accountId,body,serverUid) VALUES('a','Preserve $table',20)")
            }
            old.execSQL("INSERT INTO messages(accountId,folder,uid,bodyPlain,bodyFetched) VALUES('a','INBOX',9,'Offline old body',1)")
            old.version = 3
        }
        MailDb(ctx).use { db ->
            assertEquals("Preserve drafts", db.pending("drafts", 1)?.body)
            assertEquals(-1, db.pending("drafts", 1)?.replyQuoteOffset)
            assertEquals(-1, db.pending("outbox", 1)?.replyQuoteOffset)
            assertEquals("", db.pending("drafts", 1)?.responseOrigin)
            assertEquals("", db.pending("outbox", 1)?.responseOrigin)
            assertEquals("Preserve outbox", db.pending("outbox", 1)?.body)
            assertEquals(20L, checkNotNull(db.pending("drafts", 1)).serverUid)
            assertEquals(0L, checkNotNull(db.pending("drafts", 1)).serverUidValidity)
            assertEquals("Offline old body", db.message("a", "INBOX", 9)?.bodyPlain)
            assertFalse(checkNotNull(db.message("a", "INBOX", 9)).bodyPlainPartial)
            assertNull(db.message("a", "INBOX", 9)?.listUnsubscribe)
            assertEquals(13, db.readableDatabase.version)
            // This genuinely lacks the V13 column before upgrade. Legacy fetched
            // bodies retain insertion order; drafts/outbox and body content above survive.
            db.readableDatabase.rawQuery("SELECT rowid,bodyAccessOrder FROM messages WHERE accountId='a' AND folder='INBOX' AND uid=9", null).use {
                assertTrue(it.moveToFirst())
                assertTrue(it.getLong(0) > 0)
                assertEquals(it.getLong(0), it.getLong(1))
            }
            db.readableDatabase.rawQuery("SELECT 1 FROM sqlite_master WHERE type='index' AND name='idx_messages_body_access'", null).use {
                assertTrue(it.moveToFirst())
            }
            db.upsertEnvelope("a", "INBOX", envelope())
            assertNull(db.message("a", "INBOX", 9, 52)?.bodyPlain)
            assertTrue(db.message("a", "INBOX", 9, 52)?.hasReplyHeaders == true)
            assertEquals(unsubscribeHeader, db.message("a", "INBOX", 9, 52)?.listUnsubscribe)
        }
    }

    @Test fun partialBodyAndMetadataCoverageSurviveReopenWithoutHidingReadableText() {
        val largeMetadata = org.json.JSONArray().apply {
            repeat(128) { n -> put(org.json.JSONObject().put("i", n).put("n", "x".repeat(1024))
                .put("m", "application/octet-stream").put("s", 12)) }
        }.toString()
        MailDb(ctx).use { db ->
            db.upsertEnvelope("a", "INBOX", envelope())
            db.saveBody("a", "INBOX", 9, "Readable current reply", null, 128, largeMetadata, 52,
                plainPartial = true, htmlPartial = true)
        }
        MailDb(ctx).use { db ->
            val row = checkNotNull(db.message("a", "INBOX", 9, 52))
            assertEquals("Readable current reply", row.bodyPlain)
            assertTrue(row.bodyFetched)
            assertTrue(row.bodyPlainPartial)
            assertTrue(row.bodyHtmlPartial)
            assertTrue(row.attachmentMetadataPartial)
            assertFalse(row.bodyTooLarge)
            val metadata = org.json.JSONArray(checkNotNull(row.attachmentsJson))
            assertTrue(metadata.length() in 1..127)
            assertEquals(0, metadata.getJSONObject(0).getInt("i"))
            db.upsertEnvelope("a", "INBOX", envelope(53, 2))
            val replacement = checkNotNull(db.message("a", "INBOX", 9, 53))
            assertFalse(replacement.bodyFetched)
            assertFalse(replacement.bodyPlainPartial)
            assertFalse(replacement.bodyHtmlPartial)
            assertFalse(replacement.attachmentMetadataPartial)
        }
    }

    @Test fun anOldGenerationCannotModifyTheReusedUid() {
        MailDb(ctx).use { db ->
            db.upsertEnvelope("a", "INBOX", envelope())
            db.upsertEnvelope("a", "Archive", envelope())
            db.upsertEnvelope("b", "INBOX", envelope())
            db.saveBody("a", "INBOX", 9, "first body", null, 0, null, 52)
            db.upsertEnvelope("a", "INBOX", envelope(53, 2))
            db.upsertEnvelope("a", "INBOX", envelope(52, 1).copy(uid = 10))
            db.saveBody("a", "INBOX", 9, "stale body", null, 0, null, 52)
            db.setSeen("a", "INBOX", 9, true, 52)
            db.setFlagged("a", "INBOX", 9, true, 52)
            db.delete("a", "INBOX", 9, 52)
            assertNull(db.message("a", "INBOX", 9, 52))
            assertNull(db.message("a", "INBOX", 10))
            val row = checkNotNull(db.message("a", "INBOX", 9, 53))
            assertNull(row.bodyPlain)
            assertFalse(row.seen)
            assertFalse(row.flagged)
            assertNotNull(db.message("a", "Archive", 9, 52))
            assertNotNull(db.message("b", "INBOX", 9, 52))
            assertTrue(db.observeMailbox("a", "INBOX", 54, 3))
            assertTrue(db.messages("a", "INBOX").isEmpty())
        }
    }

    @Test fun draftEditCannotUndoNewServerCopyIdentity() {
        MailDb(ctx).use { db ->
            val id = db.savePending("drafts", MailDb.Pending(accountId = "a", to = "", cc = "", subject = "", body = "old"))
            val original = checkNotNull(db.pending("drafts", id))
            assertTrue(db.updateDraftCopy(id, "Drafts", ImapService.DraftCopy(55, 72)))
            assertEquals(id, db.savePending("drafts", original.copy(body = "new")))
            val removed = checkNotNull(db.removeDraft(id))
            assertEquals("new", removed.body)
            assertEquals(55L, removed.serverUid)
            assertEquals(72L, removed.serverUidValidity)
            assertEquals(-1L, db.savePending("drafts", original))
        }
    }

    private val unsubscribeHeader = "<MAILTO:Leave+Token@Example.test?subject=Unsubscribe%20me>"

    private fun envelope(validity: Long = 52, stamp: Long = 1) =
        ImapService.Envelope(9, "Sender", "sender@example.test", "Subject", 0, false, false, false,
            messageId = "<sample>", inReplyTo = "<origin>", refs = "<other>", uidValidity = validity,
            mailboxObservation = stamp, replyToAddresses = "reply@example.test",
            originalToAddresses = "mailbox@example.test", originalCcAddresses = "",
            listUnsubscribe = unsubscribeHeader)
}
