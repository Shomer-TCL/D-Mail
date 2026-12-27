package com.shomer.email

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.recyclerview.widget.RecyclerView
import com.shomer.email.db.MailDb
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.MessageAdapter
import com.shomer.email.ui.MessageListActivity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class InboxSearchRecoveryTest {
    @Test fun backFromRestoredSearchReturnsToPriorMailboxPage() {
        val ctx = RuntimeEnvironment.getApplication()
        val id = "search-viewport-fixture"
        val folder = "INBOX"
        val validity = 41L
        val latest = MessageListActivity.DISPLAY_WINDOW.toLong() + 1L
        shadowOf(ctx).grantPermissions(Manifest.permission.READ_CONTACTS)
        Settings.setAutoRefreshMinutes(ctx, -1)
        Settings.setLastRefresh(ctx, id, folder)
        Settings.setThreaded(ctx, false)
        com.shomer.email.input.SoftKeys.setMode(ctx, "off")
        shadowOf(ctx.getSystemService(android.net.ConnectivityManager::class.java)).setDefaultNetworkActive(false)
        syncFixtureIo {
            AccountStore.save(ctx, MailAccount(id, "Fixture", "fixture@example.test", "fixture",
                "127.0.0.1", 993, true, "127.0.0.1", 465, true))
            val db = MailDb.get(ctx)
            val observation = ImapService.observationBarrier()
            for (uid in 1..latest) db.upsertEnvelope(id, folder, ImapService.Envelope(uid,
                "Sender", "sender@example.test", if (uid == latest) "queryonly" else "Old mail",
                uid, true, false, false, uidValidity = validity, mailboxObservation = observation
            ))
        }
        val saved = Bundle().apply {
            putString(MessageListActivity.EXTRA_FOLDER, folder)
            putString("savedAccount", id)
            putLong("savedValidity", validity)
            putString("searchQuery", "queryonly")
            putLong("searchReturnValidity", validity)
            putInt("searchReturnOffset", MessageListActivity.DISPLAY_WINDOW)
            putLong("searchReturnUid", 1L)
        }
        val fixture = AccountSyncUiFixture(ctx)
        val controller = Robolectric.buildActivity(MessageListActivity::class.java,
            Intent(ctx, MessageListActivity::class.java).putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, id))
        controller.get().syncEngineOverride = fixture.engine
        controller.setup(saved)
        try {
            val activity = controller.get()
            awaitInboxBound(activity, "Restored inbox exact account did not bind")
            val adapter = activity.findViewById<RecyclerView>(R.id.messageList).adapter as MessageAdapter
            awaitFirst(adapter, latest)
            @Suppress("DEPRECATION")
            activity.onBackPressed()
            awaitFirst(adapter, 1L)
            assertEquals(1, adapter.itemCount)
        } finally {
            controller.pause().stop().destroy()
            fixture.close()
        }
    }

    private fun awaitFirst(adapter: MessageAdapter, uid: Long) {
        repeat(250) {
            shadowOf(Looper.getMainLooper()).idle()
            if (adapter.keyAt(0)?.uid == uid) return
            Thread.sleep(10)
        }
        assertEquals(uid, adapter.keyAt(0)?.uid)
    }
}
