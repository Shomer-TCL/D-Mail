package com.shomer.email

import android.content.ActivityNotFoundException
import android.content.Intent
import android.view.View
import android.widget.Button
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ComposeActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class ComposeAttachmentPickerTest {
    @Test fun pickerUnavailableOrRestrictedLeavesTheEditorAndShowsOneNotice() = withCompose { a ->
        val attach = a.findViewById<Button>(R.id.attachButton)
        if (!FlavorConfig.ATTACHMENTS) {
            assertEquals(View.GONE, attach.visibility)
            return@withCompose
        }
        val editor = a.findViewById<EditText>(R.id.composeBody)
        editor.setText("Synthetic unsaved text")
        var launches = 0
        for (error in listOf(ActivityNotFoundException(), SecurityException())) {
            a.launchSystemAttachmentPicker = { launches++; throw error }
            ShadowToast.reset()
            chooseSystem(a, attach)
            assertEquals(1, ShadowToast.shownToastCount())
            assertEquals(a.getString(R.string.compose_system_picker_failed), ShadowToast.getTextOfLatestToast())
            assertFalse(a.isFinishing)
            assertEquals("Synthetic unsaved text", editor.text.toString())
            assertNull(shadowOf(a).nextStartedActivity)
        }
        assertEquals(2, launches)
    }

    @Test fun successfulExplicitSystemChoiceDispatchesOnceWithoutFailureNotice() = withCompose { a ->
        val attach = a.findViewById<Button>(R.id.attachButton)
        if (!FlavorConfig.ATTACHMENTS) {
            assertEquals(View.GONE, attach.visibility)
            return@withCompose
        }
        var launches = 0
        a.launchSystemAttachmentPicker = { launches++ }
        ShadowToast.reset()
        chooseSystem(a, attach)
        assertEquals(1, launches)
        assertEquals(0, ShadowToast.shownToastCount())
        assertFalse(a.isFinishing)
        assertNull(shadowOf(a).nextStartedActivity)
    }

    @Test fun galleryAndAppChoicesAreDistinctAndCancellationLeavesDraft() = withCompose { a ->
        val attach = a.findViewById<Button>(R.id.attachButton)
        if (!FlavorConfig.ATTACHMENTS) {
            assertEquals(View.GONE, attach.visibility)
            return@withCompose
        }
        val body = a.findViewById<EditText>(R.id.composeBody)
        body.setText("Keep this draft")
        var gallery = 0
        var app: Intent? = null
        a.launchGalleryAttachmentPicker = { mime -> assertEquals("image/*", mime); gallery++ }
        a.launchAppAttachmentPicker = { app = it }
        choose(a, attach, 1)
        assertEquals(1, gallery)
        assertNull(app)
        choose(a, attach, 2)
        val chooser = checkNotNull(app)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION")
        val underlying = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_GET_CONTENT, underlying.action)
        assertEquals("*/*", underlying.type)
        assertTrue(underlying.hasCategory(Intent.CATEGORY_OPENABLE))
        assertTrue(underlying.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        attach.performClick()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(android.content.DialogInterface.BUTTON_NEGATIVE).performClick()
        assertEquals("Keep this draft", body.text.toString())
        a.launchGalleryAttachmentPicker = { throw ActivityNotFoundException() }
        ShadowToast.reset()
        choose(a, attach, 1)
        assertEquals(a.getString(R.string.compose_gallery_picker_failed), ShadowToast.getTextOfLatestToast())
        assertFalse(a.isFinishing)
        assertEquals("Keep this draft", body.text.toString())
    }

    private fun chooseSystem(a: ComposeActivity, attach: Button) = choose(a, attach, 0)

    private fun choose(a: ComposeActivity, attach: Button, choice: Int) {
        attach.performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val list = dialog.listView
        assertEquals(3, list.adapter.count)
        assertEquals(a.getString(R.string.attach_source_file_manager), list.adapter.getItem(0).toString())
        assertEquals(a.getString(R.string.attach_source_gallery), list.adapter.getItem(1).toString())
        assertEquals(a.getString(R.string.attach_source_choose_app), list.adapter.getItem(2).toString())
        assertTrue(list.performItemClick(list.adapter.getView(choice, null, list), choice, list.adapter.getItemId(choice)))
    }

    private fun withCompose(run: (ComposeActivity) -> Unit) {
        val ctx = RuntimeEnvironment.getApplication()
        val id = "synthetic-picker-account"
        AccountStore.save(ctx, MailAccount(id, "", "sender@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true))
        val controller = Robolectric.buildActivity(ComposeActivity::class.java,
            Intent(ctx, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, id)).setup().awaitComposer()
        try {
            run(controller.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
