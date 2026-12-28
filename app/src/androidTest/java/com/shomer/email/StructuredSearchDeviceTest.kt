package com.shomer.email

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.shomer.email.db.MailDb
import com.shomer.email.mail.AttachmentState
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailSyncEngine
import com.shomer.email.security.AccountDirectory
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.MessageListActivity
import com.shomer.email.ui.StructuredSearchActivity
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real native search views on the offline 240x320 emulator, using only synthetic cache data. */
@RunWith(AndroidJUnit4::class)
class StructuredSearchDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    private fun <T> ui(block: () -> T): T {
        var value: T? = null
        var failure: Throwable? = null
        inst.runOnMainSync { try { value = block() } catch (t: Throwable) { failure = t } }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }
    private fun waitFor(label: String, predicate: () -> Boolean) {
        repeat(80) { if (predicate()) return; Thread.sleep(150) }
        fail("Timed out: $label")
    }
    private fun key(code: Int) {
        // Instrumentation.sendKeyDownUpSync builds two independent KeyEvents;
        // sendKeySync can assign a different downTime to each. A real hardware
        // release carries the original press's downTime. Keep the exact press
        // identity so OkHold's production stale-release guard remains tested.
        val down = SystemClock.uptimeMillis()
        inst.sendKeySync(KeyEvent(down, down, KeyEvent.ACTION_DOWN, code, 0))
        Thread.sleep(40)
        inst.sendKeySync(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0))
        inst.waitForIdleSync()
        Thread.sleep(100)
    }
    private fun orphanCenterRelease() {
        val now = SystemClock.uptimeMillis()
        inst.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
        inst.waitForIdleSync()
    }
    private fun screenshot(name: String) {
        val image = inst.uiAutomation.takeScreenshot() ?: return
        try {
            val dir = File(ctx.filesDir, "shots").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { image.recycle() }
    }
    private fun views(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
    }
    private fun choose(activity: StructuredSearchActivity, index: Int) {
        waitFor("native choice dialog") { ui { activity.activeChoiceDialog?.isShowing == true } }
        val dialog = ui { activity.activeChoiceDialog!! }
        ui { dialog.listView.requestFocus() }
        key(KeyEvent.KEYCODE_DPAD_DOWN) // leave touch mode before setting the native selection
        ui { dialog.listView.requestFocus(); dialog.listView.setSelection(index) }
        inst.waitForIdleSync()
        // Native ListView selection, then physical keypad Center. No offscreen
        // accessibility lookup or simulated click on a hidden choice.
        assertEquals(index, ui { dialog.listView.selectedItemPosition })
        key(KeyEvent.KEYCODE_DPAD_CENTER)
    }

    @Test fun quickAndAdvancedSearchUsesExactScopeAndNeverChangesCachedMail() {
        val id = "structured-fixture-${System.nanoTime()}"
        val a = MailAccount("$id-a", "Synthetic A", "alpha@example.test", "unused",
            "127.0.0.1", 1, true, "127.0.0.1", 1, true)
        val b = MailAccount("$id-b", "Synthetic B", "beta@example.test", "unused",
            "127.0.0.1", 1, true, "127.0.0.1", 1, true)
        AccountStore.save(ctx, a)
        AccountStore.save(ctx, b)
        val db = MailDb.get(ctx)
        fun add(account: MailAccount, folder: String, validity: Long, uid: Long, sender: String,
                subject: String, seen: Boolean, attachment: AttachmentState, body: String? = null) {
            val stamp = uid + 100
            db.upsertEnvelope(account.id, folder, ImapService.Envelope(uid, sender.substringBefore("@"), sender,
                subject, 1_700_000_000_000 + uid, seen, false, false, uidValidity = validity,
                mailboxObservation = stamp, attachmentState = attachment))
            if (body != null) db.saveBody(account.id, folder, uid, body, null, 0, "[]", validity)
        }
        add(a, "INBOX", 7, 1, "alice@example.test", "Search Alpha", false, AttachmentState.PRESENT, "Local needle")
        add(a, "INBOX", 7, 2, "bob@example.test", "Other mail", false, AttachmentState.UNKNOWN)
        add(a, "INBOX", 7, 3, "alice@example.test", "Already read", true, AttachmentState.ABSENT)
        add(a, "Trash", 8, 1, "alice@example.test", "Search excluded trash", false, AttachmentState.PRESENT)
        add(b, "Archive", 9, 1, "alice@example.test", "Search Beta", false, AttachmentState.PRESENT)
        val originalMode = com.shomer.email.input.SoftKeys.mode(ctx)
        val originalCodes = com.shomer.email.input.SoftKeys.customCodes(ctx)
        com.shomer.email.input.SoftKeys.setCustomCodes(ctx, KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_SOFT_RIGHT)
        com.shomer.email.input.SoftKeys.setMode(ctx, "custom")
        val inbox = inst.startActivitySync(Intent(ctx, MessageListActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, a.id)
            .putExtra(MessageListActivity.EXTRA_FOLDER, "INBOX")) as MessageListActivity
        var search: StructuredSearchActivity? = null
        val monitor = inst.addMonitor(StructuredSearchActivity::class.java.name, null, false)
        try {
            waitFor("underlying inbox") { ui { inbox.hasWindowFocus() &&
                (inbox.findViewById<RecyclerView>(R.id.messageList).adapter?.itemCount ?: 0) >= 3 } }
            val inboxTitle = ui { inbox.findViewById<TextView>(R.id.listTitle).text.toString() }
            assertEquals(View.GONE, ui { inbox.findViewById<View>(R.id.mailTouchBar).visibility })
            val labels = listOf(ctx.getString(R.string.list_refresh), ctx.getString(R.string.list_folders),
                ctx.getString(R.string.menu_search))
            // Inspect the actual native dialog window, not an accessibility proxy
            // (ACTION_CLICK can report success without proving a physical row
            // activation). This device QA runs on API 30, WindowInspector is API 29.
            fun menuList(): ListView? = WindowInspector.getGlobalWindowViews().asSequence()
                .flatMap(::views).filterIsInstance<ListView>().firstOrNull { list ->
                    list.isShown && list.hasWindowFocus() && list.adapter?.let { adapter ->
                        adapter.count >= labels.size && labels.indices.all { adapter.getItem(it).toString() == labels[it] }
                    } == true
                }
            fun guardState(): String = ui {
                // Test-only diagnostics, strictly read-only. No credential or
                // message values are read/logged; only menu guard counters and
                // whether its account owner is still valid.
                fun field(name: String): Any? =
                    runCatching { MessageListActivity::class.java.getDeclaredField(name).apply {
                        isAccessible = true
                    }.get(inbox) }.getOrNull()
                val bound = field("syncEntry") as? AccountDirectory.Entry
                val ownerCurrent = bound?.let { MailSyncEngine.get(ctx).isCurrent(it) }
                val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .map { it.javaClass.simpleName }
                val menu = menuList()
                "resumed=$resumed, inboxLife=${inbox.lifecycle.currentState}, inboxFocus=${inbox.hasWindowFocus()}, " +
                    "finishing=${inbox.isFinishing}, folderVisit=${field("folderVisit")}, " +
                    "menuRevision=${field("moreMenuActionRevision")}, validity=${field("renderedValidity")}, " +
                    "ownerCurrent=$ownerCurrent, nativeMenuFocus=${menu?.hasFocus()}, " +
                    "selectedPosition=${menu?.selectedItemPosition}"
            }
            val before = guardState()
            key(KeyEvent.KEYCODE_SOFT_LEFT)
            try {
                waitFor("visible native Inbox More menu") { ui { menuList() != null } }
                waitFor("Refresh is the initial selected More row") { ui {
                    menuList()?.let { it.hasFocus() && it.selectedItemPosition == 0 } == true
                } }
                val opened = guardState()
                key(KeyEvent.KEYCODE_DPAD_DOWN)
                waitFor("Folders is selected using Down") { ui { menuList()?.selectedItemPosition == 1 } }
                key(KeyEvent.KEYCODE_DPAD_DOWN)
                waitFor("Search is selected using Down") { ui {
                    menuList()?.let { list ->
                        list.hasFocus() && list.selectedItemPosition == 2 &&
                            list.selectedItem?.toString() == labels[2] && list.selectedView?.isShown == true
                    } == true
                } }
                val selected = guardState()
                screenshot("structured-more-search-selected")
                key(KeyEvent.KEYCODE_DPAD_CENTER)
                search = inst.waitForMonitorWithTimeout(monitor, 10_000) as? StructuredSearchActivity
                assertNotNull("Physical Search activation failed: before=$before; opened=$opened; selected=$selected; after=${guardState()}", search)
            } catch (failure: Throwable) {
                throw AssertionError("Keypad More > Search failed: before=$before; after=${guardState()}", failure)
            }
            val activity = search ?: error("Search activity not launched from Inbox")
            val list = ui { activity.findViewById<RecyclerView>(R.id.structuredResults) }
            fun count() = ui { list.adapter?.itemCount ?: 0 }
            fun rowText(position: Int, id: Int): String {
                ui { list.scrollToPosition(position) }
                waitFor("native result row $position") { ui { list.findViewHolderForAdapterPosition(position) != null } }
                return ui { list.findViewHolderForAdapterPosition(position)!!.itemView.findViewById<TextView>(id).text.toString() }
            }
            choose(activity, 1) // Unread, current Inbox.
            waitFor("two unread cached Inbox results") { count() == 2 }
            assertEquals(setOf("Search Alpha [attachment]", "Other mail"),
                (0..1).map { rowText(it, R.id.structuredRowSubject) }.toSet())

            ui { activity.findViewById<Button>(R.id.structuredEdit).performClick() }
            waitFor("advanced form visible") { ui { activity.activeFormDialog?.isShowing == true } }
            val form = ui { activity.activeFormDialog!! }
            fun field(hint: Int, value: String) {
                ui {
                    val field = views(form.window!!.decorView).filterIsInstance<EditText>()
                        .first { it.hint?.toString() == ctx.getString(hint) }
                    field.setText(value)
                }
            }
            field(R.string.structured_from, "alice@example.test")
            field(R.string.structured_subject, "Search")
            ui {
                val scope = views(form.window!!.decorView).filterIsInstance<Button>()
                    .first { it.text.toString() == ctx.getString(R.string.structured_current_fmt, "INBOX") }
                scope.requestFocus()
                scope.performClick()
            }
            choose(activity, 3) // All accounts.
            choose(activity, 0) // Exclude Trash/Junk explicitly.
            ui { form.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick() }
            waitFor("two exact scoped matches in distinct accounts") {
                count() == 2 && ui { activity.findViewById<TextView>(R.id.structuredTitle).text.toString() ==
                    ctx.getString(R.string.structured_all_accounts) }
            }
            val subjects = (0..1).map { rowText(it, R.id.structuredRowSubject) }.toSet()
            assertEquals(setOf("Search Alpha [attachment]", "Search Beta [attachment]"), subjects)
            val origins = (0..1).map { rowText(it, R.id.structuredRowOrigin) }
            assertTrue(origins.any { it.contains("alpha@example.test / INBOX") })
            assertTrue(origins.any { it.contains("beta@example.test / Archive") })
            assertTrue(origins.none { it.contains("Trash") })
            val image = inst.uiAutomation.takeScreenshot()
            if (image != null) try {
                val dir = File(ctx.filesDir, "shots").apply { mkdirs() }
                File(dir, "structured-search.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally { image.recycle() }

            // Both same-UID results retain distinct checkbox identities in Select mode.
            waitFor("offline search settles before bulk selection") {
                ui { activity.findViewById<TextView>(R.id.structuredStatus).text.toString()
                    .contains(ctx.getString(R.string.mailbox_search_partial, 2, 2)) }
            }
            assertEquals(View.GONE, ui { activity.findViewById<View>(R.id.searchTouchBar).visibility })
            key(KeyEvent.KEYCODE_SOFT_RIGHT)
            waitFor("Select mode's native controls and settled adapter") {
                ui { activity.hasWindowFocus() && !list.hasPendingAdapterUpdates() &&
                    activity.findViewById<Button>(R.id.structuredSelect).text.toString() == ctx.getString(R.string.search_bulk_done) &&
                    list.findViewHolderForAdapterPosition(0)?.itemView?.findViewById<CheckBox>(R.id.structuredRowCheck)?.visibility == View.VISIBLE }
            }
            fun checked(position: Int): Boolean {
                if (ui { list.findViewHolderForAdapterPosition(position) == null }) ui { list.scrollToPosition(position) }
                waitFor("native checkbox row $position") { ui { list.findViewHolderForAdapterPosition(position) != null } }
                return ui {
                    val check = list.findViewHolderForAdapterPosition(position)!!.itemView.findViewById<CheckBox>(R.id.structuredRowCheck)
                    check.visibility == View.VISIBLE && check.isChecked
                }
            }
            fun focusedCenter(position: Int) {
                ui { list.scrollToPosition(position) }
                waitFor("row $position laid out") { ui { list.findViewHolderForAdapterPosition(position) != null } }
                ui { list.findViewHolderForAdapterPosition(position)!!.itemView.requestFocus() }
                waitFor("row $position owns exact native keypad focus") {
                    ui {
                        val holder = list.findViewHolderForAdapterPosition(position)
                        holder != null && activity.hasWindowFocus() && activity.currentFocus === holder.itemView &&
                            !list.hasPendingAdapterUpdates() && holder.bindingAdapterPosition == position &&
                            holder.itemView.findViewById<CheckBox>(R.id.structuredRowCheck).isShown
                    }
                }
                key(KeyEvent.KEYCODE_DPAD_CENTER)
            }
            ui { list.findViewHolderForAdapterPosition(0)!!.itemView.requestFocus() }
            waitFor("first selectable row owns focus") { ui {
                activity.currentFocus === list.findViewHolderForAdapterPosition(0)?.itemView &&
                    activity.hasWindowFocus() && !list.hasPendingAdapterUpdates()
            } }
            orphanCenterRelease()
            assertFalse("An orphan release cannot toggle a row", checked(0))
            focusedCenter(0)
            try { waitFor("first exact origin checked") { checked(0) } }
            catch (failure: AssertionError) {
                val diagnostic = ui {
                    val h = list.findViewHolderForAdapterPosition(0)
                    "window=${activity.hasWindowFocus()}, focus=${activity.currentFocus?.javaClass?.simpleName}, " +
                        "rowFocus=${h?.itemView?.hasFocus()}, pending=${list.hasPendingAdapterUpdates()}, " +
                        "checkbox=${h?.itemView?.findViewById<CheckBox>(R.id.structuredRowCheck)?.isChecked}, " +
                        "status=${activity.findViewById<TextView>(R.id.structuredStatus).text}"
                }
                throw AssertionError("Physical Center failed: $diagnostic", failure)
            }
            assertFalse("same UID in another folder/account is not selected", checked(1))
            focusedCenter(1)
            waitFor("both exact origins checked") { checked(1) }
            assertTrue(checked(0))
            ui { activity.findViewById<Button>(R.id.structuredEdit).performClick() }
            waitFor("bulk action menu") { ui { activity.activeChoiceDialog?.isShowing == true } }
            val entries = ui {
                val items = activity.activeChoiceDialog!!.listView.adapter
                (0 until items.count).map { items.getItem(it).toString() }
            }
            assertTrue(entries.contains(ctx.getString(R.string.search_bulk_all_loaded_fmt, 2)))
            assertTrue(entries.contains(ctx.getString(R.string.search_bulk_all_server)))
            assertTrue(entries.contains(ctx.getString(R.string.action_mark_read)))
            assertTrue(entries.contains(ctx.getString(R.string.action_mark_unread)))
            assertTrue(entries.contains(ctx.getString(R.string.action_star)))
            assertTrue(entries.contains(ctx.getString(R.string.action_unstar)))
            assertTrue(entries.contains(ctx.getString(R.string.action_move)))
            assertTrue(entries.contains(ctx.getString(R.string.action_trash)))
            assertFalse("No permanent-delete bulk option", entries.contains(ctx.getString(R.string.action_delete_perm)))
            choose(activity, 0) // Select all loaded explicitly.
            assertTrue(checked(0))
            assertTrue(checked(1))
            val bulkImage = inst.uiAutomation.takeScreenshot()
            if (bulkImage != null) try {
                val dir = File(ctx.filesDir, "shots").apply { mkdirs() }
                File(dir, "structured-bulk-selected.png").outputStream().use { bulkImage.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally { bulkImage.recycle() }

            // An offline all-server enumeration may not silently select only cached rows.
            ui { activity.findViewById<Button>(R.id.structuredEdit).performClick() }
            choose(activity, 1)
            waitFor("explicit incomplete server selection alert") {
                ui { activity.activeBulkDialog?.let { it.isShowing &&
                    it.findViewById<TextView>(android.R.id.message)?.text?.toString() ==
                    ctx.getString(R.string.search_bulk_all_partial) } == true }
            }
            ui { activity.activeBulkDialog!!.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick() }
            assertTrue("prior explicit loaded selection is retained", checked(0))
            assertTrue(checked(1))
            ui { activity.findViewById<Button>(R.id.structuredEdit).performClick() }
            choose(activity, 3) // Mark read, but cancel the exact-count confirmation.
            waitFor("bulk confirmation") { ui { activity.activeBulkDialog?.let { it.isShowing &&
                it.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.isShown == true } == true } }
            val confirmation = ui { activity.activeBulkDialog!!.findViewById<TextView>(android.R.id.message)?.text.toString() }
            assertTrue(confirmation.contains(ctx.getString(R.string.search_bulk_confirm_fmt, 2,
                ctx.getString(R.string.search_bulk_loaded_scope), ctx.getString(R.string.structured_all_accounts), 2)))
            ui { activity.activeBulkDialog!!.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).performClick() }
            ui { activity.findViewById<Button>(R.id.structuredClear).performClick() }
            waitFor("clear selection does not clear search") { !checked(0) && !checked(1) && count() == 2 }
            key(KeyEvent.KEYCODE_BACK)
            waitFor("Back exits selection, preserves results") {
                ui { activity.hasWindowFocus() && activity.findViewById<Button>(R.id.structuredSelect).text.toString() ==
                    ctx.getString(R.string.search_bulk_select) } && count() == 2
            }

            // Clear/reset restores current Inbox; attachment-only ignores unknown metadata.
            ui { activity.findViewById<Button>(R.id.structuredClear).performClick() }
            choose(activity, 4)
            waitFor("only the known attachment matches") { count() == 1 }
            assertEquals("Search Alpha [attachment]", rowText(0, R.id.structuredRowSubject))
            assertFalse(db.message(a.id, "INBOX", 1, 7)!!.seen)
            assertFalse(db.message(a.id, "INBOX", 2, 7)!!.bodyFetched)
            assertEquals("Local needle", db.message(a.id, "INBOX", 1, 7)!!.bodyPlain)
            assertFalse(db.message(b.id, "Archive", 1, 9)!!.seen)
            assertFalse(db.message(a.id, "Trash", 1, 8)!!.seen)
            key(KeyEvent.KEYCODE_BACK)
            waitFor("Back returns to unchanged originating Inbox") { ui { inbox.hasWindowFocus() &&
                inbox.findViewById<TextView>(R.id.listTitle).text.toString() == inboxTitle } }
        } catch (failure: Throwable) {
            runCatching { screenshot("structured-bulk-failure") }
            throw failure
        } finally {
            com.shomer.email.input.SoftKeys.setCustomCodes(ctx, originalCodes?.first ?: 0, originalCodes?.second ?: 0)
            com.shomer.email.input.SoftKeys.setMode(ctx, originalMode)
            inst.removeMonitor(monitor)
            ui { search?.finish(); inbox.finish() }
            AccountStore.remove(ctx, a.id)
            AccountStore.remove(ctx, b.id)
            db.clearMailboxCache(a.id)
            db.clearMailboxCache(b.id)
        }
    }
}
