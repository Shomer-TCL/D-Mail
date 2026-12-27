package com.shomer.email

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.shomer.email.db.MailDb
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.AccountsActivity
import com.shomer.email.ui.ComposeActivity
import com.shomer.email.ui.MessageListActivity
import com.shomer.email.ui.ReadActivity
import com.shomer.email.ui.SettingsActivity
import com.shomer.email.ui.SetupActivity
import com.shomer.email.ui.TclMenuBar
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Real key presses on the emulator, offline, with made-up mail: the main action of each screen
 * is on the right soft key, the secondary one on the left, and TCL's empty bar stays hidden.
 */
@RunWith(AndroidJUnit4::class)
class SoftKeySidesDeviceTest {
    private val inst: Instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = inst.targetContext
    private val id = "device-test"

    /** Stand-in for the strip TCL's framework adds: same id, class name contains "MenuBar". */
    class FakeTclMenuBar(c: Context) : FrameLayout(c) {
        init {
            id = TclMenuBar.MENUBAR_ID
            setBackgroundColor(Color.RED)
        }
    }

    @Before fun seed() {
        SoftKeys.setCustomCodes(ctx, KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_SOFT_RIGHT)
        SoftKeys.setMode(ctx, "custom")
        Settings.setAutoRefreshMinutes(ctx, -1)
        AccountStore.save(ctx, MailAccount(id, "Test", "me@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true))
        Settings.setLastRefresh(ctx, id, "INBOX")
        val now = System.currentTimeMillis()
        val db = MailDb.get(ctx)
        listOf("Lunch on Sunday", "Photos from the trip", "Your receipt").forEachIndexed { i, subject ->
            db.upsertEnvelope(id, "INBOX", ImapService.Envelope(uid = 11L + i, fromName = "Sender ${i + 1}",
                fromEmail = "sender${i + 1}@example.test", subject = subject, dateMillis = now - i * 3_600_000L,
                seen = true, flagged = false, hasAttachment = false, uidValidity = 7L, mailboxObservation = 1L + i,
                replyToAddresses = "", originalToAddresses = "me@example.test", originalCcAddresses = "copy@example.test",
                replied = i == 0, forwarded = i == 0))
        }
        db.saveBody(id, "INBOX", 11L, "Are you free on Sunday at one?\n\nBring the folding chairs.", null, 0, null, 7L)
        ctx.getSharedPreferences("imap_folder_choices", Context.MODE_PRIVATE).edit()
            .putString(id, JSONObject().put("names", JSONArray(listOf("INBOX", "Archive", "Sent")))
                .put("limited", false).toString()).commit()
    }

    private fun resumed(): Activity? {
        var found: Activity? = null
        inst.runOnMainSync {
            found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()
        }
        return found
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end) {
            if (condition()) return
            Thread.sleep(100)
        }
        shot("failed")
        throw AssertionError("Timed out waiting for $what; on top: ${resumed()?.javaClass?.simpleName}")
    }

    private fun focused(activity: Activity?): Boolean {
        var focus = false
        inst.runOnMainSync { focus = activity?.hasWindowFocus() == true }
        return focus
    }

    private fun <T : Activity> on(type: Class<T>): T {
        waitFor(type.simpleName) { resumed().let { type.isInstance(it) && focused(it) } }
        return type.cast(resumed())!!
    }

    private fun <T : Activity> open(type: Class<T>, build: Intent.() -> Unit = {}): T {
        ctx.startActivity(Intent(ctx, type).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply(build))
        return on(type)
    }

    /**
     * One press as a real key sends it: the release carries the time its press began. Dialogs and Send
     * check that; Instrumentation.sendKeyDownUpSync gives the release a press time of its own.
     */
    private fun press(key: Int) {
        val down = SystemClock.uptimeMillis()
        inst.sendKeySync(KeyEvent(down, down, KeyEvent.ACTION_DOWN, key, 0))
        Thread.sleep(60)
        inst.sendKeySync(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, key, 0))
        inst.waitForIdleSync()
    }
    private fun left() = press(KeyEvent.KEYCODE_SOFT_LEFT)
    private fun right() = press(KeyEvent.KEYCODE_SOFT_RIGHT)

    private fun sees(text: String): Boolean =
        inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)?.isNotEmpty() == true

    /** A dialog with this text is open, over a screen that no longer has the focus. */
    private fun dialog(owner: Activity, text: Int, name: String) {
        waitFor("$name dialog") { !focused(owner) && sees(ctx.getString(text)) }
        shot(name)
    }

    private fun back(owner: Activity) {
        press(KeyEvent.KEYCODE_BACK)
        waitFor("dialog closed") { focused(owner) }
    }

    private fun shot(name: String) {
        inst.waitForIdleSync()
        Thread.sleep(400)
        val dir = File(ctx.filesDir, "shots").apply { mkdirs() }
        val bitmap = inst.uiAutomation.takeScreenshot() ?: return
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Labels of the screen, a picture of it, and TCL's bar put on it the way the phone does. */
    private fun check(a: Activity, name: String, left: Int?, right: Int?) {
        var bar: FakeTclMenuBar? = null
        inst.runOnMainSync {
            assertEquals(name, View.VISIBLE, a.findViewById<View>(R.id.softkeyBar).visibility)
            assertEquals("$name left", left?.let { ctx.getString(it) }.orEmpty(),
                a.findViewById<TextView>(R.id.softLeftLabel).text.toString())
            assertEquals("$name right", right?.let { ctx.getString(it) }.orEmpty(),
                a.findViewById<TextView>(R.id.softRightLabel).text.toString())
            bar = FakeTclMenuBar(a).also {
                (a.window.decorView as ViewGroup).addView(it, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 30, Gravity.BOTTOM))
            }
        }
        waitFor("$name: the empty TCL bar to be hidden") { bar?.visibility == View.GONE }
        shot(name)
    }

    /** 0.1.4 has no forced initial field focus for Compose or Forward.
     * New reply focus must not move these launches into the body; the keypad
     * must still let the user reach the initially empty recipient field. */
    private fun assertRecipientEntryUnchanged(editor: ComposeActivity) {
        waitFor("Composer is ready") { var ready = false; inst.runOnMainSync { ready = editor.composerReady }; ready }
        inst.runOnMainSync {
            val recipient = editor.findViewById<EditText>(R.id.composeTo)
            assertTrue(recipient.text.isEmpty() && recipient.isFocusable && recipient.isEnabled)
            assertFalse("Only replies should force initial body focus",
                editor.findViewById<EditText>(R.id.composeBody).hasFocus())
        }
        fun recipientFocused(): Boolean {
            var focused = false
            inst.runOnMainSync { focused = editor.findViewById<EditText>(R.id.composeTo).hasFocus() }
            return focused
        }
        if (!recipientFocused()) press(KeyEvent.KEYCODE_DPAD_DOWN)
        repeat(8) { if (!recipientFocused()) press(KeyEvent.KEYCODE_DPAD_UP) }
        repeat(8) { if (!recipientFocused()) press(KeyEvent.KEYCODE_DPAD_DOWN) }
        assertTrue("Recipient remains reachable with the physical keypad", recipientFocused())
    }

    private fun assertReplyReady(reply: ComposeActivity): String {
        waitFor("Reply composer and quote preview ready") {
            var ready = false
            inst.runOnMainSync { ready = reply.composerReady && reply.findViewById<TextView>(R.id.replyQuotePreview).text.toString().contains("Are you free on Sunday") }
            ready
        }
        var original = ""
        inst.runOnMainSync {
            assertTrue(reply.findViewById<EditText>(R.id.composeTo).text.contains("sender1@example.test"))
            val body = reply.findViewById<EditText>(R.id.composeBody)
            assertTrue("Fresh reply body focused", body.hasFocus())
            assertEquals(0, body.selectionStart)
            assertEquals(0, body.selectionEnd)
            original = body.text.toString()
            assertFalse("Quoted original is not editable by default", original.contains("> Are you free on Sunday"))
            val quote = reply.findViewById<EditText>(R.id.replyQuoteEditor)
            assertEquals(View.GONE, quote.visibility)
            assertTrue("Hidden quote editor is not eagerly populated", quote.text.isEmpty())
            assertTrue(reply.findViewById<TextView>(R.id.replyQuotePreview).text.toString().contains("Are you free on Sunday"))
        }
        return original
    }

    /** Open the real keypad action menu, then activate its exact accessible row. */
    private fun chooseReaderAction(read: ReadActivity, action: Int) {
        val label = ctx.getString(action)
        left()
        waitFor("reader action $label") { !focused(read) && sees(label) }
        val entry = inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label)
            ?.firstOrNull { it.text?.toString() == label }
        assertTrue("Activate actual reader action $label",
            entry?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true)
        inst.waitForIdleSync()
    }

    /** Jump the test fixture to a specific setting, then wait for the same visible
     * keypad target a user would reach by scrolling. Focus alone can be offscreen. */
    private fun focusVisibleSetting(activity: SettingsActivity, viewId: Int) {
        waitFor("Settings owns window focus") { focused(activity) }
        waitFor("setting is laid out") {
            var laidOut = false
            inst.runOnMainSync {
                val view = activity.findViewById<View>(viewId)
                laidOut = view.width > 0 && view.height > 0
            }
            laidOut
        }
        inst.runOnMainSync {
            val view = activity.findViewById<View>(viewId)
            assertTrue("Delivery control can take keypad focus", view.requestFocus())
            view.requestRectangleOnScreen(android.graphics.Rect(0, 0, view.width, view.height), true)
        }
        waitFor("setting is visible and focused") { settingReady(activity, viewId) }
    }

    private fun settingReady(activity: SettingsActivity, viewId: Int): Boolean {
        var ready = false
        inst.runOnMainSync {
            val view = activity.findViewById<View>(viewId)
            val visible = android.graphics.Rect()
            ready = activity.hasWindowFocus() && view.hasFocus() && view.height > 0 &&
                view.getGlobalVisibleRect(visible) && visible.height() >= view.height
        }
        return ready
    }

    private fun settingFocused(activity: SettingsActivity, viewId: Int): Boolean {
        var focused = false
        inst.runOnMainSync { focused = activity.findViewById<View>(viewId).hasFocus() }
        return focused
    }

    /** In normal use, move from the delivery spinner down past its battery
     * explanation to the polling interval with actual keypad navigation. */
    private fun reachIntervalByDpad(activity: SettingsActivity) {
        waitFor("delivery focus restored") {
            settingReady(activity, R.id.notifyDeliverySpinner)
        }
        repeat(8) {
            if (!settingFocused(activity, R.id.notifyPollSpinner)) press(KeyEvent.KEYCODE_DPAD_DOWN)
        }
        waitFor("polling interval reached and visible by keypad") {
            settingReady(activity, R.id.notifyPollSpinner)
        }
    }

    private fun findPickerList(node: android.view.accessibility.AccessibilityNodeInfo?):
        android.view.accessibility.AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.className?.toString()?.endsWith("ListView") == true) return node
        for (i in 0 until node.childCount) {
            findPickerList(node.getChild(i))?.let { return it }
        }
        return null
    }

    private fun chooseDeliveryOption(activity: SettingsActivity, spinnerId: Int, label: String,
                                     viaDeliveryDpad: Boolean = false) {
        if (viaDeliveryDpad) {
            assertEquals(R.id.notifyPollSpinner, spinnerId)
            reachIntervalByDpad(activity)
        } else {
            focusVisibleSetting(activity, spinnerId)
        }
        var optionCount = 0
        var initial = 0
        var target = -1
        inst.runOnMainSync {
            val spinner = activity.findViewById<android.widget.Spinner>(spinnerId)
            optionCount = spinner.adapter.count
            initial = spinner.selectedItemPosition
            target = (0 until optionCount).firstOrNull { spinner.adapter.getItem(it).toString() == label } ?: -1
            assertTrue("Expected option belongs to this spinner", target >= 0 && target != initial)
        }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        fun picker() = findPickerList(inst.uiAutomation.rootInActiveWindow)
        waitFor("actual spinner picker is open") { picker() != null }
        fun visibleEntry() = picker()?.findAccessibilityNodeInfosByText(label)
            ?.firstOrNull { it.isVisibleToUser && it.text?.toString() == label }
        // On the small display the last item can lie beyond the visible popup.
        // Scroll its real ListView with physical D-pad presses, never guess a tap.
        val direction = if (target > initial) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        repeat(optionCount + 1) {
            if (visibleEntry() == null) {
                press(direction)
                waitFor("picker remains open while scrolling") { picker() != null }
            }
        }
        waitFor("visible picker option $label") { visibleEntry() != null }
        val entry = checkNotNull(visibleEntry())
        assertTrue("Pick actual displayed option $label",
            entry.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
        inst.waitForIdleSync()
        waitFor("picker closed and selected $label") {
            var selected = false
            inst.runOnMainSync {
                val spinner = activity.findViewById<android.widget.Spinner>(spinnerId)
                selected = activity.hasWindowFocus() && spinner.hasFocus() &&
                    spinner.selectedItem.toString() == label
            }
            selected && picker() == null
        }
    }

    @Test fun deliveryControlsOpenWithKeypadAndPersistWithoutEnablingNotifications() {
        // The synthetic test never enables notifications or starts a push connection.
        val oldMode = Settings.notifyMode(ctx)
        val oldDelivery = Settings.notifyDeliveryMode(ctx)
        val oldInterval = Settings.notifyPollMinutes(ctx)
        Settings.setNotifyMode(ctx, "off")
        Settings.setNotifyDeliveryMode(ctx, "polling")
        Settings.setNotifyPollMinutes(ctx, 15)
        val settings = open(SettingsActivity::class.java)
        try {
            waitFor("Settings categories shown") { sees(ctx.getString(R.string.ux_settings_notifications)) }
            inst.runOnMainSync { settings.findViewById<View>(R.id.settingsCatNotifications).requestFocus() }
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("Notification category shown") { sees(ctx.getString(R.string.settings_notify_delivery)) }
            chooseDeliveryOption(settings, R.id.notifyDeliverySpinner, "Push (IMAP IDLE)")
            assertEquals("push", Settings.notifyDeliveryMode(ctx))
            chooseDeliveryOption(settings, R.id.notifyPollSpinner, "Every 60 min", viaDeliveryDpad = true)
            assertEquals(60, Settings.notifyPollMinutes(ctx))
            assertEquals("off", Settings.notifyMode(ctx))
            shot("delivery-push-settings")
            focusVisibleSetting(settings, R.id.notifyStatusButton)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("selected delivery status") { sees("Selected delivery: Push (IMAP IDLE)") &&
                sees("Fallback polling interval: 60 min") && sees("Notifications are off.") }
            shot("delivery-status")
            back(settings)
            chooseDeliveryOption(settings, R.id.notifyDeliverySpinner, "Polling (battery friendly)")
            assertEquals("polling", Settings.notifyDeliveryMode(ctx))
            assertEquals(60, Settings.notifyPollMinutes(ctx))
            assertEquals("off", Settings.notifyMode(ctx))
        } finally {
            if (!settings.isFinishing) inst.runOnMainSync { settings.finish() }
            Settings.setNotifyDeliveryMode(ctx, oldDelivery)
            Settings.setNotifyPollMinutes(ctx, oldInterval)
            Settings.setNotifyMode(ctx, oldMode)
        }
    }

    @Test fun prefetchedUnreadEnvelopeIsVisibleWhenOpeningAccountOffline() {
        val fixture = MailAccount("metadata-device-fixture", "Cached fixture", "metadata@example.test", "unused",
            "imap.example.test", 993, true, "smtp.example.test", 465, true)
        AccountStore.save(ctx, fixture)
        Settings.setLastRefresh(ctx, fixture.id, "INBOX")
        val db = MailDb.get(ctx)
        val stamp = ImapService.observationBarrier()
        assertTrue(db.cacheInboxEnvelopes(fixture.id, 81L, stamp, listOf(
            ImapService.Envelope(44L, "Cached sender", "cached-sender@example.test", "New cached mail",
                System.currentTimeMillis(), seen = false, flagged = true, hasAttachment = true,
                uidValidity = 81L, mailboxObservation = stamp)
        )))
        val accounts = open(AccountsActivity::class.java)
        try {
            val position = AccountStore.list(ctx).indexOfFirst { it.id == fixture.id }
            assertTrue(position >= 0)
            waitFor("account roster bound before scrolling to the offline fixture") {
                var ready = false
                inst.runOnMainSync {
                    ready = (accounts.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.accountList)
                        .adapter?.itemCount ?: 0) > position
                }
                ready
            }
            inst.runOnMainSync {
                accounts.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.accountList)
                    .scrollToPosition(position)
            }
            waitFor("cached fixture account") { sees(fixture.email) }
            inst.runOnMainSync {
                val list = accounts.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.accountList)
                val row = (0 until list.childCount).map { list.getChildAt(it) }.first {
                    it.findViewById<TextView>(R.id.accountEmail).text.toString() == fixture.email
                }
                assertTrue(row.requestFocus())
            }
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            val inbox = on(MessageListActivity::class.java)
            waitFor("prefetched sender and subject without network") { sees("Cached sender") && sees("New cached mail") }
            inst.runOnMainSync {
                assertEquals(View.VISIBLE, inbox.findViewById<View>(R.id.unreadDot).visibility)
            }
            assertTrue(db.message(fixture.id, "INBOX", 44L, 81L)?.bodyFetched == false)
            assertTrue(db.message(fixture.id, "INBOX", 44L, 81L)?.seen == false)
            shot("prefetched-inbox")
            inst.runOnMainSync { inbox.finish() }
            on(AccountsActivity::class.java)
        } finally {
            inst.runOnMainSync { if (!accounts.isFinishing) accounts.finish() }
            com.shomer.email.mail.AccountRemoval.tryRemove(ctx, fixture.id)
        }
    }

    @Test fun mainActionIsOnTheRightSoftKey() {
        // Message list: Menu / Compose
        val list = open(MessageListActivity::class.java) { putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, id) }
        waitFor("the made-up mail") { sees("Lunch on Sunday") }
        check(list, "1-list", R.string.list_soft_menu, R.string.list_compose)
        inst.runOnMainSync {
            val replied = list.findViewById<View>(R.id.repliedFlag)
            val forwarded = list.findViewById<View>(R.id.forwardedFlag)
            assertEquals(View.VISIBLE, replied.visibility)
            assertEquals(View.VISIBLE, forwarded.visibility)
            assertEquals("Replied", replied.contentDescription)
            assertEquals("Forwarded", forwarded.contentDescription)
        }
        left()
        waitFor("menu") { !focused(list) && sees("Refresh") && sees("Folders") && sees("Search") }
        shot("2-menu")
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        right()
        waitFor("folders") { !focused(list) && sees("Archive") }
        shot("2-folders")
        left() // Cancel
        waitFor("folders closed by the left key") { focused(list) }
        left()
        waitFor("menu again") { !focused(list) && sees("Refresh") && sees("Folders") && sees("Search") }
        back(list)
        right()
        val compose = on(ComposeActivity::class.java)
        assertRecipientEntryUnchanged(compose)

        // Writing: Attach or Options / Send. The press that opened it must not reach Send.
        check(compose, "3-compose", R.string.compose_options, R.string.compose_send)
        inst.runOnMainSync {
            compose.findViewById<EditText>(R.id.composeTo).setText("friend@example.test")
            compose.findViewById<EditText>(R.id.composeBody).setText("Hello")
        }
        left()
        // The consolidated Options menu has five rows in an attachment edition.
        // Its last row need not be in the initial 240x320 accessibility viewport.
        // First verify the actual dialog, then navigate its real rows with the
        // physical D-pad instead of timing out waiting for an off-screen label.
        dialog(compose, R.string.compose_options, "4-compose-left")
        fun visibleOption(label: String): android.view.accessibility.AccessibilityNodeInfo? =
            inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label)
                ?.firstOrNull { it.text?.toString() == label && it.isVisibleToUser }
        fun findOptionByKey(label: String, key: Int) {
            repeat(8) { if (visibleOption(label) == null) press(key) }
            assertNotNull("Options row must be reachable with the physical keypad: $label", visibleOption(label))
        }
        val recipients = ctx.getString(R.string.compose_recipients)
        val contacts = ctx.getString(R.string.contacts_add_to)
        val save = ctx.getString(R.string.draft_save)
        findOptionByKey(recipients, KeyEvent.KEYCODE_DPAD_UP)
        findOptionByKey(contacts, KeyEvent.KEYCODE_DPAD_DOWN)
        findOptionByKey(save, KeyEvent.KEYCODE_DPAD_DOWN)
        shot("4-compose-save-option")
        if (FlavorConfig.ATTACHMENTS) {
            val attachLabel = ctx.getString(R.string.compose_attach)
            findOptionByKey(attachLabel, KeyEvent.KEYCODE_DPAD_UP)
            val node = visibleOption(attachLabel)
            assertTrue("Attachment source remains available from Options",
                node?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true)
            dialog(compose, R.string.attach_source_title, "4a-attach-sources")
        }
        back(compose)
        right()
        waitFor("send confirmation") { !focused(compose) && sees("Confirm sending?") && sees("Go back") && sees("Send") }
        shot("5-send-review")
        val down = SystemClock.uptimeMillis()
        inst.sendKeySync(KeyEvent(down, down, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SOFT_RIGHT, 0))
        inst.sendKeySync(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SOFT_RIGHT, 1))
        inst.sendKeySync(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SOFT_RIGHT, 0))
        assertTrue(sees("Confirm sending?"))
        right()
        waitFor("back to draft") { focused(compose) }
        assertTrue(MailDb.get(ctx).pendingList("outbox", id).isEmpty())
        assertFalse(compose.isFinishing)
        inst.runOnMainSync { compose.finish() }
        on(MessageListActivity::class.java)

        // Reading: Actions / Reply
        val read = open(ReadActivity::class.java) {
            putExtra(ReadActivity.EXTRA_ACCOUNT_ID, id)
            putExtra(ReadActivity.EXTRA_FOLDER, "INBOX")
            putExtra(ReadActivity.EXTRA_UID_VALIDITY, 7L)
            putExtra(ReadActivity.EXTRA_UIDS, longArrayOf(11L))
            putExtra(ReadActivity.EXTRA_INDEX, 0)
        }
        waitFor("exact cached reader subject and ready reply") {
            var ready = false
            inst.runOnMainSync {
                ready = read.findViewById<TextView>(R.id.readSubject).text.toString() == "Lunch on Sunday" &&
                    read.findViewById<TextView>(R.id.softRightLabel).text.toString() == ctx.getString(R.string.read_reply)
            }
            ready
        }
        check(read, "6-read", R.string.select_actions, R.string.read_reply)
        left()
        waitFor("reader actions") { !focused(read) }
        shot("7-read-actions")
        back(read)
        right()
        val reply = on(ComposeActivity::class.java)
        val original = assertReplyReady(reply)
        press(KeyEvent.KEYCODE_A)
        inst.runOnMainSync {
            val body = reply.findViewById<EditText>(R.id.composeBody)
            assertTrue("Typing immediately inserts before quoted original",
                body.text.toString().equals("a$original", ignoreCase = true))
            body.setText(original)
            body.setSelection(0)
        }
        shot("8-reply")
        // Real Android traversal, rather than only a simulated ViewRoot:
        // prove the old screen's focused subject and both carets survive
        // replacing the async composer content on the 240x320 device.
        val sampleBody = "Draft focus check"
        inst.runOnMainSync {
            reply.findViewById<View>(R.id.replyRecipientSummary).performClick()
            val body = reply.findViewById<EditText>(R.id.composeBody)
            body.setText(sampleBody)
            body.setSelection(4)
        }
        inst.waitForIdleSync()
        inst.runOnMainSync {
            val subject = reply.findViewById<EditText>(R.id.composeSubject)
            assertTrue("Expanded recipient header remains visible", subject.isShown)
            assertTrue(subject.requestFocus())
            subject.setSelection(2)
        }
        waitFor("Subject and carets in the actual visible reply") {
            var ready = false
            inst.runOnMainSync {
                val subject = reply.findViewById<EditText>(R.id.composeSubject)
                val body = reply.findViewById<EditText>(R.id.composeBody)
                ready = reply.hasWindowFocus() && reply.currentFocus === subject &&
                    subject.selectionStart == 2 && body.selectionStart == 4
            }
            ready
        }
        inst.runOnMainSync { reply.recreate() }
        waitFor("Restored reply on the new Android window") {
            val current = resumed() as? ComposeActivity
            var ready = false
            inst.runOnMainSync {
                if (current != null && current !== reply && current.composerReady) {
                    val subject = current.findViewById<EditText>(R.id.composeSubject)
                    val body = current.findViewById<EditText>(R.id.composeBody)
                    ready = current.hasWindowFocus() && current.currentFocus === subject &&
                        subject.selectionStart == 2 && body.selectionStart == 4 && body.text.toString() == sampleBody
                }
            }
            ready
        }
        val restoredReply = on(ComposeActivity::class.java)
        inst.runOnMainSync { restoredReply.finish() }
        on(ReadActivity::class.java)

        chooseReaderAction(read, R.string.action_reply_all)
        val replyAll = on(ComposeActivity::class.java)
        assertReplyReady(replyAll)
        inst.runOnMainSync {
            assertTrue(replyAll.findViewById<EditText>(R.id.composeCc).text.contains("copy@example.test"))
        }
        shot("8a-reply-all")
        inst.runOnMainSync { replyAll.finish() }
        on(ReadActivity::class.java)

        chooseReaderAction(read, R.string.action_forward)
        val forward = on(ComposeActivity::class.java)
        assertRecipientEntryUnchanged(forward)
        shot("8b-forward")
        inst.runOnMainSync { forward.finish() }
        on(ReadActivity::class.java)

        // Accounts: Menu / Add account; Settings is now an exact menu choice.
        val accounts = open(AccountsActivity::class.java)
        check(accounts, "9-accounts", R.string.list_soft_menu, R.string.add_account)
        left()
        val settingsLabel = ctx.getString(R.string.settings)
        fun settingsRow() = inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(settingsLabel)
            ?.firstOrNull { it.text?.toString() == settingsLabel && it.isVisibleToUser }
        waitFor("accounts menu opened") { !focused(accounts) }
        repeat(8) { if (settingsRow() == null) press(KeyEvent.KEYCODE_DPAD_DOWN) }
        assertTrue("Settings menu option", settingsRow()?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true)
        check(on(SettingsActivity::class.java), "10-settings", R.string.soft_back, null)
        left()
        on(AccountsActivity::class.java)
        right()
        val setup = on(SetupActivity::class.java)
        waitFor("Setup account lookup completes") {
            var ready = false; inst.runOnMainSync { ready = setup.setupReady }; ready
        }
        check(setup, "11-setup-provider", null, R.string.setup_ux_next)
        left()
        assertFalse(setup.isFinishing)
        right() // Provider -> Basic
        waitFor("Basic setup fields") {
            var ready = false
            inst.runOnMainSync { ready = setup.findViewById<View>(R.id.email).isShown &&
                setup.findViewById<TextView>(R.id.softRightLabel).text.toString() == ctx.getString(R.string.setup_ux_test) }
            ready
        }
        inst.runOnMainSync { setup.findViewById<View>(R.id.password).requestFocus() }
        right() // Test checks the empty address first and goes to it.
        waitFor("Test asking for the address") {
            var asked = false
            inst.runOnMainSync { asked = setup.findViewById<View>(R.id.email).hasFocus() }
            asked
        }

    }
}
