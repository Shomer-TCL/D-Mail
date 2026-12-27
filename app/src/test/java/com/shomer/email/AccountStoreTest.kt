package com.shomer.email

import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = AccountStoreOnlyTestApp::class, manifest = Config.NONE)
class AccountStoreTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val a = MailAccount("acct", "Test", "test@example.test", "fixture-password",
        "imap.example.test", 993, true, "smtp.example.test", 465, true)

    private fun prefs(name: String) = EncryptedSharedPreferences.create(
        ctx, name, MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    @Before @After fun isolateEncryptedAccountPreferences() {
        // Robolectric can reuse preferences when editions reuse a test process.
        assertTrue(prefs("dmail_accounts").edit().clear().commit())
        assertTrue(prefs("dmail_credentials").edit().clear().commit())
    }

    @Test fun olderRecordsDefaultBothLoginNamesToEmail() {
        val rows = JSONArray(AccountStore.encode(listOf(a)))
        rows.getJSONObject(0).apply { remove("imapUsername"); remove("smtpUsername"); remove("senderName") }
        assertEquals(a, AccountStore.decode(rows.toString()).single())
        val custom = a.copy(imapUsername = "reader", smtpUsername = "writer", senderName = "Renée Sender")
        assertEquals(custom, AccountStore.decode(AccountStore.encode(listOf(custom))).single())
        assertFalse(custom.toString().contains(custom.password))
    }

    @Test fun damagedRecordsFailClosedAndAreNotPartiallyOverwritten() {
        val stored = prefs("dmail_accounts")
        val damaged = JSONArray(AccountStore.encode(listOf(a, a.copy(id = "other")))).apply {
            getJSONObject(1).put("imapPort", "wrong")
        }.toString()
        assertTrue(stored.edit().putString("accounts", damaged).commit())
        assertThrows(AccountStore.Unavailable::class.java) { AccountStore.list(ctx) }
        assertThrows(AccountStore.Unavailable::class.java) { AccountStore.save(ctx, a.copy(id = "new")) }
        assertEquals(damaged, stored.getString("accounts", null))
    }

    @Test fun migrationWithPartialLegacyDataDoesNotClaimThereAreNoAccounts() {
        val old = prefs("dmail_credentials")
        assertTrue(old.edit().putString("email", a.email).commit())
        assertThrows(AccountStore.Unavailable::class.java) { AccountStore.list(ctx) }
        assertEquals(a.email, old.getString("email", null))
        assertTrue(old.edit().putString("password", a.password).putString("imapHost", a.imapHost)
            .putString("smtpHost", a.smtpHost).commit())
        val migrated = AccountStore.list(ctx).single()
        assertEquals(a.copy(id = migrated.id, displayName = ""), migrated)
        assertEquals(migrated.id, AccountStore.list(ctx).single().id)
        assertFalse(old.contains("password"))
    }

    @Test fun opaqueConfigAndMailboxRevisionsDistinguishEditsWithoutReplacingAccounts() {
        AccountStore.save(ctx, a)
        val first = AccountStore.versioned(ctx).single()
        val other = a.copy(id = "second", email = "other@example.test")
        AccountStore.save(ctx, other)
        AccountStore.move(ctx, "second", -1)
        assertEquals(first, AccountStore.versioned(ctx).first { it.account.id == a.id })
        val passwordEdited = a.copy(password = "new-fixture")
        assertTrue(AccountStore.saveIfCurrent(ctx, passwordEdited, a))
        val changed = AccountStore.versioned(ctx).first { it.account.id == a.id }
        assertNotEquals(first.configurationRevision, changed.configurationRevision)
        assertEquals(first.mailboxRevision, changed.mailboxRevision)
        assertTrue(AccountStore.saveIfCurrent(ctx, a, passwordEdited))
        val reverted = AccountStore.versioned(ctx).first { it.account.id == a.id }
        assertNotEquals(first.configurationRevision, reverted.configurationRevision)
        assertEquals(first.mailboxRevision, reverted.mailboxRevision)
        val route = a.copy(imapHost = "different.example.test")
        assertTrue(AccountStore.saveIfCurrent(ctx, route, a))
        val moved = AccountStore.versioned(ctx).first { it.account.id == a.id }
        assertNotEquals(reverted.configurationRevision, moved.configurationRevision)
        assertNotEquals(first.mailboxRevision, moved.mailboxRevision)
        assertEquals(route, moved.account)
        assertFalse(moved.configurationRevision.contains(route.password))
        assertFalse(moved.mailboxRevision.contains(route.imapUsername))
    }

    @Test fun validatedSaveCannotReplaceAnAccountChangedWhileSetupWasTesting() {
        assertTrue(AccountStore.saveIfCurrent(ctx, a, null))
        val current = a.copy(password = "newer-fixture")
        assertTrue(AccountStore.saveIfCurrent(ctx, current, a))
        assertFalse(AccountStore.saveIfCurrent(ctx, a.copy(displayName = "older edit"), a))
        assertEquals(current, AccountStore.get(ctx, a.id))
    }
}

/** No notification startup: the fixture controls when the legacy store is first read. */
class AccountStoreOnlyTestApp : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        FakeAndroidKeyStore.install()
    }
}
