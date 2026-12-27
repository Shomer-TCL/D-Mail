package com.shomer.email

import android.Manifest
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import androidx.appcompat.app.AlertDialog
import com.shomer.email.contacts.ContactEmails
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ComposeActivity
import javax.mail.internet.InternetAddress
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class ComposeContactPickerTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val contact = ContactEmails.Entry("Levy, Dana", "dana@example.test")

    @Test fun onlyNewestPickerCanInsertIntoItsBoundField() {
        val activity = composer().get()
        val first = CompletableDeferred<List<ContactEmails.Entry>>()
        val second = CompletableDeferred<List<ContactEmails.Entry>>()
        var calls = 0
        activity.loadContactEmails = { if (++calls == 1) first.await() else second.await() }
        activity.findViewById<Button>(R.id.contactsToButton).performClick()
        idle()
        activity.findViewById<Button>(R.id.contactsCcButton).performClick()
        idle()
        val prior = ShadowDialog.getLatestDialog()
        first.complete(listOf(contact))
        idle()
        assertSame(prior, ShadowDialog.getLatestDialog())
        second.complete(listOf(contact))
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        deliverDialogFocus(dialog)
        val list = findList(dialog.window!!.decorView)!!
        list.performItemClick(list.adapter.getView(0, null, list), 0, list.adapter.getItemId(0))
        idle()
        assertEquals("first@example.test", activity.findViewById<EditText>(R.id.composeTo).text.toString())
        val cc = InternetAddress.parse(activity.findViewById<EditText>(R.id.composeCc).text.toString().trim()
            .trimEnd(',')).single()
        assertEquals("dana@example.test", cc.address)
        assertEquals("Levy, Dana", cc.personal)
    }

    @Test fun lookupCannotOpenOverSendReview() {
        val activity = composer().get()
        val gate = CompletableDeferred<List<ContactEmails.Entry>>()
        activity.loadContactEmails = { gate.await() }
        activity.findViewById<Button>(R.id.contactsCcButton).performClick()
        idle()
        activity.findViewById<Button>(R.id.sendButton).performClick()
        val review = ShadowDialog.getLatestDialog() as AlertDialog
        gate.complete(listOf(contact))
        idle()
        assertSame(review, ShadowDialog.getLatestDialog())
        assertTrue(review.isShowing)
        assertEquals("", activity.findViewById<EditText>(R.id.composeCc).text.toString())
    }

    @Test fun losingWindowAndReturningDoesNotReviveLookup() {
        val controller = composer()
        val activity = controller.get()
        val gate = CompletableDeferred<List<ContactEmails.Entry>>()
        activity.loadContactEmails = { gate.await() }
        activity.findViewById<Button>(R.id.contactsToButton).performClick()
        idle()
        val prior = ShadowDialog.getLatestDialog()
        controller.windowFocusChanged(false).windowFocusChanged(true)
        gate.complete(listOf(contact))
        idle()
        assertSame(prior, ShadowDialog.getLatestDialog())
    }

    private fun composer() = Robolectric.buildActivity(ComposeActivity::class.java,
        Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, "contact-fixture")
            .putExtra(ComposeActivity.EXTRA_TO, "first@example.test"))
        .apply {
            shadowOf(ctx).grantPermissions(Manifest.permission.READ_CONTACTS)
            AccountStore.save(ctx, MailAccount("contact-fixture", "Test", "owner@example.test", "placeholder",
                "imap.example.test", 993, true, "smtp.example.test", 465, true))
            SoftKeys.setMode(ctx, "off")
        }.setup().awaitComposer().windowFocusChanged(true)

    private fun findList(v: View): ListView? = when (v) {
        is ListView -> v
        is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { findList(v.getChildAt(it)) }
        else -> null
    }

    private fun deliverDialogFocus(dialog: AlertDialog) {
        val decor = dialog.window!!.decorView
        val viewRoot = ReflectionHelpers.callInstanceMethod<Any>(decor, "getViewRootImpl")
        Shadow.extract<ShadowViewRootImpl>(viewRoot).callWindowFocusChanged(true)
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
