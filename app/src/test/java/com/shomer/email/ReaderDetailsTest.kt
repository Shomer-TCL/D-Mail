package com.shomer.email

import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.shomer.email.db.MailDb
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ReadActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class ReaderDetailsTest {
    @Test fun keypadActionsRevealExactAddressAndSelectedAccountWithoutGuessing() {
        val activity = reader("addresses", "real@example.test", "alias@example.test",
            "shared@example.test, team@example.test", "copy@example.test")
        val details = openDetails(activity)
        assertTrue(details.contains("Subject\nSubject"))
        assertTrue(details.contains("From\nreal@example.test"))
        assertTrue(details.contains("Reply-To\nalias@example.test"))
        assertTrue(details.contains("To\nshared@example.test, team@example.test"))
        assertTrue(details.contains("Cc\ncopy@example.test"))
        assertTrue(details.contains("Mailbox account\naddresses@example.test"))
        assertFalse(details.contains("Display name"))
        assertFalse(details.contains("unselected@example.test"))
        val meta = activity.findViewById<TextView>(R.id.readMeta)
        assertEquals(FlavorConfig.IMAGES, meta.isClickable)
        assertEquals(FlavorConfig.IMAGES, meta.isFocusable)
    }

    @Test fun distinguishesUncachedMetadataFromKnownMissingHeaders() {
        val details = openDetails(reader("missing", "", "", null, ""))
        assertTrue(details.contains("From\nAddress unavailable"))
        assertTrue(details.contains("Reply-To\nNot included"))
        assertTrue(details.contains("To\nNot saved on this phone"))
        assertTrue(details.contains("Cc\nNot included"))
    }

    @Test fun viewModeSelectedFromActionsUpdatesTheModeLabel() {
        assumeTrue(FlavorConfig.IMAGES)
        val activity = reader("mode", "from@example.test", "", "mode@example.test", "")
        val menu = openActions(activity)
        choose(menu, activity.getString(R.string.read_view_mode))
        val modes = awaitNewReaderMenu(menu)
        choose(modes, activity.getString(R.string.reader_mode_embedded))
        val meta = activity.findViewById<TextView>(R.id.readMeta)
        assertTrue(meta.text.toString().contains(activity.getString(R.string.reader_mode_embedded)))
    }

    @Test fun fourthModeRequiresCurrentMessageConfirmationAndDoesNotRewriteDefault() {
        assumeTrue(FlavorConfig.IMAGES)
        val activity = reader("auto-mode", "from@example.test", "", "auto-mode@example.test", "")
        val prior = Settings.viewMode(activity)
        val meta = activity.findViewById<TextView>(R.id.readMeta)
        val previous = meta.text.toString()
        fun openWarning(): AlertDialog {
            val priorDialog = ShadowDialog.getLatestDialog()
            assertTrue(meta.performClick())
            val menu = awaitNewReaderMenu(priorDialog)
            choose(menu, activity.getString(R.string.reader_mode_auto))
            awaitSyncUi("Explicit auto-image tracking warning opened") {
                val dialog = ShadowDialog.getLatestDialog()
                dialog !== menu && dialog is AlertDialog && dialog.isShowing &&
                    dialog.findViewById<TextView>(android.R.id.message) != null
            }
            return ShadowDialog.getLatestDialog() as AlertDialog
        }
        val warning = openWarning()
        assertTrue(checkNotNull(warning.findViewById<TextView>(android.R.id.message)).text.toString().contains("IP address"))
        warning.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
        awaitSyncUi("Cancelled warning actually dismissed") { !warning.isShowing }
        assertEquals(previous, meta.text.toString())
        assertEquals(prior, Settings.viewMode(activity))
        val approved = openWarning()
        assertTrue(approved !== warning)
        approved.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        awaitSyncUi("Fourth mode selected only after confirmation") {
            !approved.isShowing && meta.text.toString() == activity.getString(R.string.reader_mode_auto)
        }
        assertEquals(activity.getString(R.string.reader_mode_auto), meta.text.toString())
        assertEquals(prior, Settings.viewMode(activity))
    }

    @Test fun configuredSoftKeyOpensActionsWhenRedundantNativeButtonIsHidden() {
        val activity = reader("physical-softkey", "real@example.test", "", "physical-softkey@example.test", "",
            physicalSoftKeys = true)
        assertEquals(View.GONE, activity.findViewById<Button>(R.id.deleteButton).visibility)
        assertEquals(activity.getString(R.string.select_actions),
            activity.findViewById<TextView>(R.id.softLeftLabel).text.toString())
        assertEquals(activity.getString(R.string.read_reply),
            activity.findViewById<TextView>(R.id.softRightLabel).text.toString())
        val prior = ShadowDialog.getLatestDialog()
        val time = SystemClock.uptimeMillis()
        activity.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SOFT_LEFT, 0))
        activity.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SOFT_LEFT, 0))
        val actions = awaitNewReaderMenu(prior)
        choose(actions, activity.getString(R.string.read_details_title))
        val details = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(checkNotNull(details.findViewById<TextView>(android.R.id.message)).text.toString()
            .contains("From\nreal@example.test"))
    }

    private fun openDetails(activity: ReadActivity): String {
        choose(openActions(activity), activity.getString(R.string.read_details_title))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        return checkNotNull(dialog.findViewById<TextView>(android.R.id.message)).text.toString()
    }

    private fun openActions(activity: ReadActivity): AlertDialog {
        val prior = ShadowDialog.getLatestDialog()
        val actions = activity.findViewById<Button>(R.id.deleteButton)
        // This fixture explicitly uses the no-softkey fallback toolbar.
        // Robolectric starts in touch mode; make the control focusable as it is on a keypad.
        assertEquals(View.VISIBLE, actions.visibility)
        actions.isFocusableInTouchMode = true
        assertTrue(actions.requestFocus())
        val time = SystemClock.uptimeMillis()
        actions.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0))
        actions.dispatchKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
        return awaitNewReaderMenu(prior)
    }

    private fun choose(menu: AlertDialog, label: String) {
        val items = checkNotNull(menu.listView)
        val position = (0 until items.adapter.count).first { items.adapter.getItem(it) == label }
        // Same ListView selection callback as OK on the selected menu item.
        assertTrue(items.performItemClick(null, position, items.adapter.getItemId(position)))
    }

    private fun reader(id: String, from: String, replyTo: String?, to: String?, cc: String?,
                       physicalSoftKeys: Boolean = false): ReadActivity {
        val ctx = RuntimeEnvironment.getApplication()
        // The emulator's auto detection can resolve feature-phone keys. Pick
        // the relevant fixture configuration instead of focusing a GONE control.
        SoftKeys.setCustomCodes(ctx, KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_SOFT_RIGHT)
        SoftKeys.setMode(ctx, if (physicalSoftKeys) "custom" else "off")
        Settings.setViewMode(ctx, "textimg")
        AccountStore.save(ctx, MailAccount("unselected", "Wrong account", "unselected@example.test", "x",
            "imap.example.test", 993, true, "smtp.example.test", 465, true))
        AccountStore.save(ctx, MailAccount(id, "Test", "$id@example.test", "x",
            "imap.example.test", 993, true, "smtp.example.test", 465, true))
        val db = MailDb.get(ctx)
        db.upsertEnvelope(id, "INBOX", ImapService.Envelope(1L, "Display name", from, "Subject",
            0L, true, false, false, uidValidity = 8L, mailboxObservation = 1L,
            replyToAddresses = replyTo, originalToAddresses = to, originalCcAddresses = cc,
            listUnsubscribe = ""))
        db.saveBody(id, "INBOX", 1L, "Cached body", null, 0, null, 8L)
        val intent = Intent(ctx, ReadActivity::class.java)
            .putExtra(ReadActivity.EXTRA_ACCOUNT_ID, id)
            .putExtra(ReadActivity.EXTRA_FOLDER, "INBOX")
            .putExtra(ReadActivity.EXTRA_UID_VALIDITY, 8L)
            .putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(1L))
        val activity = Robolectric.buildActivity(ReadActivity::class.java, intent)
            .setup().windowFocusChanged(true).get()
        awaitReaderSubject(activity, "Subject")
        return activity
    }
}
