package com.shomer.email

import android.content.Intent
import android.os.Looper
import android.os.Parcelable
import android.util.SparseArray
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.ConnectionFailure
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.SetupActivity
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class SetupValidationTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Test fun locksFormAndSavesOnlyTheExactCheckedDetails() {
        val activity = setup().get()
        val result = CompletableDeferred<Pair<Int, ConnectionFailure>?>()
        var checked: MailAccount? = null
        activity.connectionCheck = { checked = it; result.await() }
        advanceToTest(activity)
        idle()
        assertFalse(activity.findViewById<EditText>(R.id.password).isEnabled)
        assertFalse(activity.findViewById<EditText>(R.id.senderName).isEnabled)
        assertFalse(activity.findViewById<Spinner>(R.id.providerSpinner).isEnabled)
        assertFalse(activity.findViewById<Button>(R.id.saveButton).isEnabled)
        assertEquals("fixture-secret", checked!!.password)
        assertTrue(AccountStore.list(ctx).isEmpty())
        result.complete(null)
        idle()
        assertTrue(AccountStore.list(ctx).isEmpty())
        saveChecked(activity)
        assertEquals(listOf(checked), AccountStore.list(ctx))
    }

    @Test fun programmaticEditWhileLockedRequiresRetesting() {
        val activity = setup().get()
        val gate = CompletableDeferred<Pair<Int, ConnectionFailure>?>()
        activity.connectionCheck = { gate.await() }
        advanceToTest(activity)
        idle()
        val password = activity.findViewById<EditText>(R.id.password)
        password.setText("new-fixture-secret")
        gate.complete(null)
        idle()
        assertTrue(AccountStore.list(ctx).isEmpty())
        assertFalse(activity.isFinishing)
        assertTrue(password.isEnabled)
        assertEquals("new-fixture-secret", password.text.toString())
        assertEquals(ctx.getString(R.string.setup_details_changed), status(activity))
    }

    @Test fun leavingSetupCancelsThePendingCommit() {
        val controller = setup()
        val activity = controller.get()
        val gate = CompletableDeferred<Pair<Int, ConnectionFailure>?>()
        activity.connectionCheck = { gate.await() }
        advanceToTest(activity)
        idle()
        controller.pause()
        gate.complete(null)
        idle()
        assertTrue(AccountStore.list(ctx).isEmpty())
        assertEquals(ctx.getString(R.string.setup_validation_interrupted), status(activity))
        assertTrue(activity.findViewById<Button>(R.id.saveButton).isEnabled)
    }

    @Test fun matchedHostWithCustomPortDoesNotSelectProviderPreset() {
        val custom = MailAccount("custom", "Test", "test@example.test", "fixture-secret",
            "imap.gmail.com", 1993, true, "smtp.gmail.com", 1465, true)
        AccountStore.save(ctx, custom)
        SoftKeys.setMode(ctx, "off")
        val activity = editSetup(custom.id).get()
        val provider = activity.findViewById<Spinner>(R.id.providerSpinner)
        assertEquals(provider.count - 1, provider.selectedItemPosition)
        assertEquals("1993", activity.findViewById<EditText>(R.id.imapPort).text.toString())
        activity.connectionCheck = { error("Invalid inputs must not attempt a connection") }
        activity.findViewById<EditText>(R.id.smtpPort).setText("65536")
        advanceToTest(activity, custom = true)
        idle()
        assertEquals(ctx.getString(R.string.setup_invalid_port), status(activity))
        assertTrue(activity.findViewById<EditText>(R.id.smtpPort).isFocused)
        assertEquals(custom, AccountStore.get(ctx, custom.id))
    }

    @Test fun invalidCustomPortsFocusTheFirstFieldWithoutCheckingTheServer() {
        val activity = setup().get()
        val provider = activity.findViewById<Spinner>(R.id.providerSpinner)
        provider.setSelection(provider.count - 1)
        activity.connectionCheck = { error("Invalid ports must never contact a server") }
        val incoming = activity.findViewById<EditText>(R.id.imapPort)
        val outgoing = activity.findViewById<EditText>(R.id.smtpPort)
        val save = activity.findViewById<Button>(R.id.saveButton)
        incoming.setText("0")
        outgoing.setText("65536")

        save.requestFocus()
        advanceToTest(activity, custom = true)
        idle()
        assertTrue(incoming.isFocused)
        assertEquals(ctx.getString(R.string.setup_invalid_port), status(activity))
        assertEquals(status(activity), incoming.error.toString())

        incoming.setText("993")
        save.requestFocus()
        save.performClick() // Next to outgoing
        save.performClick() // Test
        idle()
        assertTrue(outgoing.isFocused)
        assertEquals(ctx.getString(R.string.setup_invalid_port), status(activity))
        assertTrue(AccountStore.list(ctx).isEmpty())
    }

    @Test fun missingAndMalformedCredentialsFocusTheLocalCorrectionWithoutAConnection() {
        val activity = setup().get()
        activity.connectionCheck = { error("Local validation failures must never contact a server") }
        val email = activity.findViewById<EditText>(R.id.email)
        val password = activity.findViewById<EditText>(R.id.password)
        val save = activity.findViewById<Button>(R.id.saveButton)
        email.setText(" ")
        password.setText("")

        save.requestFocus()
        advanceToTest(activity)
        idle()
        assertTrue(email.isFocused)
        assertEquals(ctx.getString(R.string.setup_missing_fields), status(activity))

        email.setText("test@example.test")
        save.requestFocus()
        save.performClick()
        idle()
        assertTrue(password.isFocused)
        assertEquals(ctx.getString(R.string.setup_missing_fields), status(activity))

        email.setText("bad@")
        password.setText("fixture-secret")
        save.requestFocus()
        save.performClick()
        idle()
        assertTrue(email.isFocused)
        assertEquals(ctx.getString(R.string.setup_invalid_email), status(activity))
        assertTrue(AccountStore.list(ctx).isEmpty())
    }

    @Test fun passwordNeverEntersViewHierarchyState() {
        val activity = setup().get()
        val hierarchy = SparseArray<Parcelable>()
        activity.window.decorView.saveHierarchyState(hierarchy)
        assertFalse(activity.findViewById<EditText>(R.id.password).isSaveEnabled)
        assertNull(hierarchy[R.id.password])
    }

    @Test fun outlookPresetClearlyRefusesPasswordOnlyAndDoesNotContactServer() {
        val activity = setup().get()
        activity.findViewById<Spinner>(R.id.providerSpinner).setSelection(1)
        activity.connectionCheck = { error("Outlook password-only must not reach the server") }
        activity.findViewById<Button>(R.id.saveButton).performClick()
        idle()
        assertEquals(ctx.getString(R.string.hint_provider_outlook), status(activity))
        assertTrue(AccountStore.list(ctx).isEmpty())
    }

    @Test fun customLoginsAreValidatedAndStoredSeparatelyFromVisibleAddress() {
        val activity = setup().get()
        val provider = activity.findViewById<Spinner>(R.id.providerSpinner)
        provider.setSelection(provider.count - 1)
        activity.findViewById<EditText>(R.id.imapHost).setText("imap.example.test")
        activity.findViewById<EditText>(R.id.smtpHost).setText("smtp.example.test")
        activity.findViewById<EditText>(R.id.imapUsername).setText("incoming-alias")
        activity.findViewById<EditText>(R.id.smtpUsername).setText("tenant/outgoing-alias")
        var checked: MailAccount? = null
        activity.connectionCheck = { checked = it; null }
        advanceToTest(activity, custom = true)
        idle()
        assertNotNull(checked)
        assertEquals("test@example.test", checked!!.email)
        assertEquals("incoming-alias", checked!!.imapUsername)
        assertEquals("tenant/outgoing-alias", checked!!.smtpUsername)
        assertTrue(AccountStore.list(ctx).isEmpty())
        saveChecked(activity)
        assertEquals(checked, AccountStore.list(ctx).single())
    }

    @Test fun editCannotSilentlyChangeIncomingMailboxIdentity() {
        val a = MailAccount("custom", "", "test@example.test", "test-password", "imap.example.test",
            993, true, "smtp.example.test", 465, true, "mailbox-name", "outgoing-name")
        AccountStore.save(ctx, a)
        SoftKeys.setMode(ctx, "off")
        val activity = editSetup(a.id).get()
        activity.findViewById<EditText>(R.id.imapUsername).setText("different-mailbox")
        activity.connectionCheck = { error("Changing mailbox identity requires a separate account") }
        advanceToTest(activity, custom = true)
        idle()
        assertEquals(ctx.getString(R.string.setup_new_account_for_changed_mailbox), status(activity))
        assertEquals(a, AccountStore.get(ctx, a.id))
    }

    @Test fun senderNameIsStoredSeparateFromAccountLabelAndCanBeEdited() {
        val activity = setup().get()
        activity.findViewById<EditText>(R.id.displayName).setText("Work mailbox")
        activity.findViewById<EditText>(R.id.senderName).setText("  Renée Sender  ")
        activity.connectionCheck = { null }
        advanceToTest(activity)
        idle()
        assertTrue(AccountStore.list(ctx).isEmpty())
        saveChecked(activity)
        val saved = AccountStore.list(ctx).single()
        assertEquals("Work mailbox", saved.displayName)
        assertEquals("Renée Sender", saved.senderName)
        val edit = editSetup(saved.id).get()
        val field = edit.findViewById<EditText>(R.id.senderName)
        assertEquals("Renée Sender", field.text.toString())
        field.setText("")
        edit.connectionCheck = { null }
        edit.commitAccount = { account, prior -> AccountRemoval.saveValidatedAccount(ctx, account, prior) }
        advanceToTest(edit)
        idle()
        assertEquals(saved, AccountStore.get(ctx, saved.id))
        saveChecked(edit)
        assertEquals(saved.copy(senderName = ""), AccountStore.get(ctx, saved.id))
    }

    @Test fun invalidSenderNameIsRejectedBeforeConnection() {
        val activity = setup().get()
        val field = activity.findViewById<EditText>(R.id.senderName)
        field.setText("name" + "\u0001")
        activity.connectionCheck = { error("invalid sender name must not contact server") }
        advanceToTest(activity)
        idle()
        assertEquals(ctx.getString(R.string.setup_invalid_sender_name), status(activity))
        assertTrue(field.isFocused)
        assertTrue(AccountStore.list(ctx).isEmpty())
    }

    @Test fun cancelDuringTestRetainsTypedDetailsAndAllowsRetry() {
        val activity = setup().get()
        val gate = CompletableDeferred<Pair<Int, ConnectionFailure>?>()
        activity.connectionCheck = { gate.await() }
        advanceToTest(activity)
        assertFalse(activity.findViewById<Button>(R.id.saveButton).isEnabled)
        activity.findViewById<Button>(R.id.setupBackButton).performClick()
        gate.complete(null)
        idle()
        assertTrue(AccountStore.list(ctx).isEmpty())
        assertEquals("fixture-secret", activity.findViewById<EditText>(R.id.password).text.toString())
        activity.connectionCheck = { null }
        activity.findViewById<Button>(R.id.saveButton).performClick()
        idle()
        assertTrue(AccountStore.list(ctx).isEmpty())
        saveChecked(activity)
        assertEquals("fixture-secret", AccountStore.list(ctx).single().password)
    }

    @Test fun changedDetailsAfterSuccessRequireRetestingBeforeSave() {
        val activity = setup().get()
        var checkedCount = 0
        activity.connectionCheck = { checkedCount++; null }
        advanceToTest(activity)
        activity.findViewById<EditText>(R.id.password).setText("new-fixture-secret")
        activity.findViewById<Button>(R.id.saveButton).performClick()
        idle()
        assertEquals(ctx.getString(R.string.setup_details_changed), status(activity))
        assertTrue(AccountStore.list(ctx).isEmpty())
        activity.findViewById<Button>(R.id.saveButton).performClick()
        idle()
        assertEquals(2, checkedCount)
        saveChecked(activity)
        assertEquals("new-fixture-secret", AccountStore.list(ctx).single().password)
    }

    private fun advanceToTest(activity: SetupActivity, custom: Boolean = false) {
        val next = activity.findViewById<Button>(R.id.saveButton)
        assertEquals(ctx.getString(R.string.setup_ux_next), next.text.toString())
        next.performClick() // provider to basic
        if (custom) {
            next.performClick() // basic to incoming
            next.performClick() // incoming to outgoing
        }
        assertEquals(ctx.getString(R.string.setup_ux_test), next.text.toString())
        next.performClick()
        idle()
    }

    private fun saveChecked(activity: SetupActivity) {
        val next = activity.findViewById<Button>(R.id.saveButton)
        assertEquals(ctx.getString(R.string.learn_save), next.text.toString())
        next.performClick()
        idle()
    }

    @Test fun initialReadKeepsFormLockedAndCancelVisible() {
        SoftKeys.setMode(ctx, "off")
        val gate = CompletableDeferred<MailAccount?>()
        val controller = Robolectric.buildActivity(SetupActivity::class.java).apply {
            get().loadAccount = { gate.await() }
        }.setup()
        val activity = controller.get()
        idle()
        val next = activity.findViewById<Button>(R.id.saveButton)
        val cancel = activity.findViewById<Button>(R.id.setupBackButton)
        assertFalse(activity.setupReady)
        assertFalse(next.isEnabled)
        assertFalse(activity.findViewById<EditText>(R.id.password).isEnabled)
        assertEquals(android.view.View.VISIBLE, cancel.visibility)
        assertEquals(ctx.getString(R.string.setup_ux_cancel), cancel.text.toString())
        assertTrue(cancel.isEnabled)
        // A programmatic click must not bypass the admission gate.
        next.performClick()
        assertEquals(ctx.getString(R.string.setup_ux_loading), status(activity))
        gate.complete(null)
        idle()
        assertTrue(activity.setupReady)
        assertTrue(next.isEnabled)
        assertTrue(activity.findViewById<EditText>(R.id.password).isEnabled)
    }

    private fun editSetup(id: String) =
        Robolectric.buildActivity(SetupActivity::class.java, Intent(ctx, SetupActivity::class.java)
            .putExtra(SetupActivity.EXTRA_ACCOUNT_ID, id)).apply {
                get().loadAccount = { AccountStore.get(ctx, it) }
            }.setup().also {
                idle()
                assertTrue(it.get().setupReady)
            }

    private fun setup() = Robolectric.buildActivity(SetupActivity::class.java).apply {
        SoftKeys.setMode(ctx, "off")
        get().loadAccount = { AccountStore.get(ctx, it) }
    }.setup().also { c ->
        idle()
        assertTrue(c.get().setupReady)
        // The IO handoff needs no real concurrency in this UI contract fixture.
        c.get().commitAccount = { account, prior -> AccountRemoval.saveValidatedAccount(ctx, account, prior) }
        c.get().findViewById<Spinner>(R.id.providerSpinner).setSelection(0)
        c.get().findViewById<EditText>(R.id.email).setText("test@example.test")
        c.get().findViewById<EditText>(R.id.password).setText("fixture-secret")
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun status(activity: SetupActivity) = activity.findViewById<TextView>(R.id.setupStatus).text.toString()
}
