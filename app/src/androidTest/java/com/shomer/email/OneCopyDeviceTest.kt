package com.shomer.email

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.ActivityManager
import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.shomer.email.db.MailDb
import com.shomer.email.input.SoftKeys
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.MailSyncEngine
import com.shomer.email.mail.MailSyncCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import com.shomer.email.notify.Notifier
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.AccountsActivity
import com.shomer.email.ui.ComposeActivity
import com.shomer.email.ui.MessageListActivity
import com.shomer.email.ui.ReadActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * However D-Mail is entered (icon, new-mail notification, Share), one after the other, there is one copy of
 * it: one Back from the inbox leaves. Seeing the inbox takes the notification away; later mail brings a new one.
 * Offline, with made-up mail; the activities are counted by the system (dumpsys), not by the app.
 */
@RunWith(AndroidJUnit4::class)
class OneCopyDeviceTest {
    private val inst: Instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = inst.targetContext
    // New ones for every check: a removed account's id is never used again.
    private val id = "one-copy-${System.nanoTime()}"
    private val second = "$id-second"
    private val list = "MessageListActivity"
    private val log = StringBuilder()
    private fun account(id: String, name: String) = MailAccount(id, name, "$name@example.test", "unused",
        "imap.example.test", 993, true, "smtp.example.test", 465, true)

    companion object { private var nextUid = 1000L }

    @Before fun seed() {
        SoftKeys.setCustomCodes(ctx, KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_SOFT_RIGHT)
        SoftKeys.setMode(ctx, "custom")
        Settings.setAutoRefreshMinutes(ctx, -1)
        AccountStore.list(ctx).forEach { AccountStore.remove(ctx, it.id) }
        AccountStore.save(ctx, account(id, "me"))
        Settings.setLastRefresh(ctx, id, "INBOX")
        Notifier.updatePolicy(ctx) { Settings.setNotifyMode(ctx, "all") }
        accept(emptyList())
        closeAll()
    }

    @After fun clean() {
        shell("cmd statusbar collapse")
        closeAll()
        Notifier.updatePolicy(ctx) { Settings.setNotifyMode(ctx, "off") }
        AccountStore.list(ctx).forEach { AccountStore.remove(ctx, it.id) }
        val dir = File(ctx.filesDir, "shots").apply { mkdirs() }
        File(dir, "one-copy.txt").appendText(log.toString())
    }

    // ---- What the system says ----

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command))
            .use { it.readBytes().decodeToString() }

    /** D-Mail's screens in every task, by class name, from dumpsys activity. */
    private fun screens(): List<String> = shell("dumpsys activity activities").lines()
        .filter { it.trim().startsWith("* Hist") && " ${ctx.packageName}/" in it }
        .map { it.substringAfter(" ${ctx.packageName}/").substringBefore(' ').substringAfterLast('.') }

    private fun tasks(): Int =
        ctx.getSystemService(ActivityManager::class.java).appTasks.count { it.taskInfo.numActivities > 0 }

    private fun onTop(): String = shell("dumpsys activity activities").lines()
        .firstOrNull { "mResumedActivity" in it }.orEmpty()

    private fun away() = onTop().let { it.isNotBlank() && " ${ctx.packageName}/" !in it }

    private fun resumed(): Activity? {
        var found: Activity? = null
        inst.runOnMainSync {
            found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()
        }
        return found
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 12_000
        while (System.currentTimeMillis() < end) {
            if (condition()) return
            Thread.sleep(150)
        }
        shot("one-copy-failed")
        throw AssertionError("Timed out waiting for $what; on top: ${onTop().trim()}; screens: ${screens()}\n$log")
    }

    private fun focused(a: Activity?): Boolean {
        var focus = false
        inst.runOnMainSync { focus = a?.hasWindowFocus() == true }
        return focus
    }

    private fun <T : Activity> on(type: Class<T>): T {
        waitFor(type.simpleName) {
            val activity = resumed()
            var ready = true
            if (activity is ComposeActivity) inst.runOnMainSync {
                ready = activity.composerReady && activity.findViewById<EditText>(R.id.composeBody) != null
            }
            type.isInstance(activity) && focused(activity) && ready
        }
        return type.cast(resumed())!!
    }

    private fun shot(name: String) {
        inst.waitForIdleSync()
        Thread.sleep(500)
        val dir = File(ctx.filesDir, "shots").apply { mkdirs() }
        val bitmap = inst.uiAutomation.takeScreenshot() ?: return
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun find(text: String): AccessibilityNodeInfo? =
        inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)?.firstOrNull()

    private fun tap(text: String) {
        waitFor("\"$text\"") { find(text) != null }
        var node = find(text)
        while (node != null && !node.isClickable) node = node.parent
        assertTrue("$text can be chosen", node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        inst.waitForIdleSync()
    }

    /** Every window on the screen: Android's open notification shade is never the "active" one. */
    private fun windows(): List<AccessibilityNodeInfo> {
        val automation = inst.uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        return automation.windows.mapNotNull { it.root }
    }

    /** Every text to be seen in Android's own windows, walked node by node: its search by text misses the shade's rows. */
    private fun systemTexts(): List<Pair<String, Rect>> {
        val found = mutableListOf<Pair<String, Rect>>()
        fun walk(node: AccessibilityNodeInfo) {
            val text = node.text ?: node.contentDescription
            if (text != null && node.isVisibleToUser && node.packageName == "com.android.systemui") {
                found += text.toString() to Rect().also(node::getBoundsInScreen)
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let(::walk)
        }
        windows().forEach(::walk)
        return found
    }

    private fun inShade(text: String): Rect? = systemTexts().firstOrNull { it.first == text && !it.second.isEmpty }?.second

    /** What is on the screen and what Android holds for D-Mail, so that one run tells what happened. */
    private fun shadeLog(at: String) {
        log.append("shade, $at; active window: ${inst.uiAutomation.rootInActiveWindow?.packageName}\n")
        systemTexts().forEach { (text, bounds) -> log.append("  ${bounds.toShortString()} $text\n") }
        shell("dumpsys notification").lines().filter { "NotificationRecord(" in it && ctx.packageName in it }
            .forEach { log.append("  ${it.trim()}\n") }
    }

    // ---- The ways in and out ----

    private fun home() {
        shell("input keyevent KEYCODE_HOME")
        waitFor("the home screen") { away() }
    }

    private fun back() { shell("input keyevent KEYCODE_BACK") }

    /** Back out of a changed mail without keeping it. The first Back may only close the on-screen keyboard. */
    private fun throwAway(compose: Activity) {
        fun asked() = find(ctx.getString(R.string.draft_ask_title)) != null
        repeat(3) {
            if (!asked()) {
                back()
                val end = System.currentTimeMillis() + 2_000
                while (!asked() && System.currentTimeMillis() < end) Thread.sleep(100)
            }
        }
        tap(ctx.getString(if (find(ctx.getString(R.string.draft_discard)) != null) R.string.draft_discard
            else R.string.draft_discard_changes))
        waitFor("explicit discard confirmation") { find(ctx.getString(R.string.compose_discard_confirmation)) != null }
        tap(ctx.getString(R.string.draft_discard))
        waitFor("the mail closed") { compose.isDestroyed }
    }

    private fun closeAll() {
        ctx.getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() }
        shell("input keyevent KEYCODE_HOME")
        waitFor("every D-Mail screen closed") { screens().isEmpty() && away() }
    }

    /** Exactly what Shomer Launcher (Launch.app) and Android's own home screen send. */
    private fun pressIcon() {
        shell("am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f 0x10200000 " +
            "-n ${ctx.packageName}/com.shomer.email.LauncherActivity")
    }

    private fun icon() {
        pressIcon()
        settle("icon")
    }

    /** Waits until the opening screen has handed over, without judging how many copies there are. */
    private fun opened(entry: String) {
        waitFor("D-Mail open after $entry") {
            !away() && screens().let { it.isNotEmpty() && "LauncherActivity" !in it } && focused(resumed())
        }
        Thread.sleep(700)
        log.append("after $entry: tasks=${tasks()} screens=${screens()}\n")
    }

    /** How many times a person has to press Back to get out, looking at Android's own list each time. */
    private fun backsToLeave(): Int {
        var presses = 0
        while (!away() && presses < 10) {
            back()
            presses++
            Thread.sleep(1_500)
            log.append("Back $presses: ${onTop().trim()} left open=${screens()}\n")
        }
        return presses
    }

    /** In a menu longer than the screen: down with the D-pad until the row is there, as a person does. */
    private fun choose(first: String, text: String) {
        waitFor("the menu") { find(first) != null }
        repeat(30) {
            if (find(text)?.isVisibleToUser != true) {
                shell("input keyevent KEYCODE_DPAD_DOWN")
                Thread.sleep(150)
            }
        }
        assertTrue("Requested menu row is visible", find(text)?.isVisibleToUser == true)
        tap(text)
    }

    /** What Open in Shomer Store and Shomer Settings sends (getLaunchIntentForPackage names the package too). */
    private fun openButton() {
        val sent = checkNotNull(ctx.packageManager.getLaunchIntentForPackage(ctx.packageName))
        assertEquals(ctx.packageName, sent.`package`)
        shell("am start -W -a ${sent.action} -c ${sent.categories.single()} -f 0x10000000 " +
            "-p ${sent.`package`} -n ${checkNotNull(sent.component).flattenToString()}")
    }

    private fun shareText(text: String): ComposeActivity {
        log.append(shell("am start -W -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT $text " +
            "-n ${ctx.packageName}/com.shomer.email.ui.ComposeShareActivity").lines()
            .filter { "Warning" in it || "Error" in it || it.startsWith("Status") }.joinToString("; ", "share $text: ", "\n"))
        waitFor("a mail with $text") { resumed().let { it is ComposeActivity && focused(it) && text in body(it) } }
        return on(ComposeActivity::class.java)
    }

    private fun body(compose: Activity): String {
        var text = ""
        inst.runOnMainSync { text = compose.findViewById<EditText>(R.id.composeBody)?.text.toString() }
        return text
    }

    private fun share() {
        shareText("Shared")
        settle("share")
    }

    private fun notice(): Notification? = ctx.getSystemService(NotificationManager::class.java)
        .activeNotifications.firstOrNull { it.tag == id }?.notification

    /** The actual active notification records; separate from the publisher's accumulated badge count. */
    private fun dot(): Int = ctx.getSystemService(NotificationManager::class.java)
        .activeNotifications.count { it.isClearable }

    private fun accept(uids: List<Long>) {
        val through = nextUid
        MailDb.get(ctx).observeMailbox(id, "INBOX", 7L, through)
        assertTrue(Notifier.acceptBatch(ctx, account(id, "me"), Notifier.begin(ctx, id),
            ImapService.NotificationBatch(7L, through, through, false, uids, emptyMap())) { true })
    }

    private fun listMail(uid: Long) {
        MailDb.get(ctx).upsertEnvelope(id, "INBOX", ImapService.Envelope(uid = uid, fromName = "New sender",
            fromEmail = "new@example.test", subject = "New mail $uid", dateMillis = System.currentTimeMillis(),
            seen = false, flagged = false, hasAttachment = false, uidValidity = 7L, mailboxObservation = uid,
            replyToAddresses = "", originalToAddresses = "me@example.test", originalCcAddresses = ""))
    }

    /** One new unread mail as the background check announces it. [listed]: the saved list has it too. */
    private fun newMail(listed: Boolean = true): Long {
        val uid = ++nextUid
        if (listed) listMail(uid)
        accept(listOf(uid))
        waitFor("the new-mail notification") { notice() != null }
        return uid
    }

    private fun notification() {
        if (notice() == null) newMail()
        checkNotNull(notice()).contentIntent.send()
        on(MessageListActivity::class.java)
        settle("notification")
    }

    /** One task, no screen twice. */
    private fun settle(entry: String) {
        waitFor("one copy after $entry") {
            !away() && screens().let { it.isNotEmpty() && "LauncherActivity" !in it && "ComposeShareActivity" !in it &&
                it.toSet().size == it.size } && tasks() == 1
        }
        log.append("after $entry: tasks=${tasks()} screens=${screens()}\n")
    }

    private fun oneBackLeaves() {
        on(MessageListActivity::class.java)
        assertEquals(1, screens().count { it == list })
        back()
        waitFor("one Back to leave D-Mail") { away() }
        Thread.sleep(500)
        assertTrue("still out", away())
        log.append("one Back from the inbox: ${onTop().trim()} left open=${screens()}\n\n")
    }

    // ---- The checks ----

    @Test fun oneCopyInAnyOrderAndOneBackLeaves() {
        val byIcon: Pair<String, () -> Unit> = "icon" to ::icon
        val byNotification: Pair<String, () -> Unit> = "notification" to ::notification
        val byOpen: Pair<String, () -> Unit> = "Open button" to { openButton(); settle("Open button") }
        fun orders(left: List<Pair<String, () -> Unit>>): List<List<Pair<String, () -> Unit>>> =
            if (left.isEmpty()) listOf(emptyList())
            else left.flatMap { first -> orders(left - first).map { listOf(first) + it } }
        val all = orders(listOf(byIcon, byNotification, byOpen)) +
            if (FlavorConfig.ATTACHMENTS) orders(listOf(byIcon, byNotification, "share" to ::share)) else emptyList()
        for (order in all) {
            closeAll()
            log.append("order: ${order.joinToString { it.first }}\n")
            for ((_, enter) in order + order.first()) {
                enter()
                home()
            }
            // Come back by the icon: D-Mail as it was left. Leave a shared mail to get to the inbox.
            icon()
            waitFor("D-Mail in front") { focused(resumed()) }
            val compose = resumed()
            if (compose is ComposeActivity) {
                throwAway(compose)
                if (screens().isEmpty()) icon()
            }
            oneBackLeaves()
        }
    }

    /** The owner's complaint: opened from Store or Settings, then by the icon a few times, then Back, Back, Back. */
    @Test fun oneBackIsEnoughAfterTheOpenButtonAndTheIcon() {
        openButton()
        opened("Open button")
        home()
        repeat(2) {
            pressIcon()
            opened("icon")
            home()
        }
        openButton()
        opened("Open button")
        val open = screens()
        val presses = backsToLeave()
        assertEquals("Back presses to leave; open were $open\n$log", 1, presses)
    }

    /** The same with the notification pressed in Android's own notification shade, and a mail open. */
    @Test fun oneBackIsEnoughAfterPressingTheNotificationInTheShade() {
        openButton()
        opened("Open button")
        home()
        pressIcon()
        opened("icon")
        val inbox = on(MessageListActivity::class.java)
        home()
        // An actual visible inbox now correctly acknowledges a newly rendered
        // arrival. Generate the shade fixture only after Home is verified, so
        // it cannot legitimately disappear before we press its notification.
        val uid = newMail()
        val shown = checkNotNull(notice()).extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        // On 320 lines Android's own shade has room for the notifications' icons only, not for a row to press.
        // So the screen is taller for this one press. (Shomer Launcher shows them in its own Alerts instead.)
        shell("wm size 240x640")
        try {
            Thread.sleep(2_000)
            shell("cmd statusbar expand-notifications")
            var at: Rect? = null
            try {
                waitFor("\"$shown\" standing still in the shade") {
                    val before = at
                    Thread.sleep(500)
                    at = inShade(shown)
                    at != null && at == before
                }
            } finally {
                shadeLog("looking for \"$shown\"")
            }
            shot("24-notification-in-shade")
            // A finger's press on the row itself, through Android's own shade.
            val row = checkNotNull(at)
            shell("input tap ${row.centerX()} ${row.centerY()}")
            waitFor("D-Mail in front") { !away() }
        } finally {
            shell("wm size 240x320")
        }
        Thread.sleep(1_500)
        waitFor("the inbox from the notification") {
            resumed().let { it is MessageListActivity && it !== inbox && focused(it) } && find("New mail $uid") != null
        }
        opened("notification pressed in the shade")
        tap("New mail $uid")
        waitFor("the open mail") { resumed() is ReadActivity }
        home()
        pressIcon()
        opened("icon with a mail open")
        assertEquals("the mail as it was left\n$log", "ReadActivity", screens().first())
        back()
        on(MessageListActivity::class.java)
        val open = screens()
        val presses = backsToLeave()
        assertEquals("Back presses to leave the inbox; open were $open\n$log", 1, presses)
    }

    /** Each share opens its own mail, also when D-Mail was started by an earlier share; none is lost. */
    @Test fun everyShareOpensAMailWithWhatWasShared() {
        if (!FlavorConfig.ATTACHMENTS) return
        val one = shareText("First")
        home()
        val two = shareText("Second")
        assertFalse("not the first one again", "First" in body(two))
        assertEquals(1, tasks())
        log.append("two shares: tasks=${tasks()} screens=${screens()}\n")
        shot("25-second-share")
        throwAway(two)
        assertTrue("the first is still there", on(ComposeActivity::class.java) === one && "First" in body(one))
        throwAway(one)
        waitFor("out") { away() }
    }

    @Test fun aMailBeingWrittenIsKeptWhicheverWayIsUsed() {
        icon()
        val inbox = on(MessageListActivity::class.java)
        inst.runOnMainSync {
            inbox.startActivity(android.content.Intent(inbox, ComposeActivity::class.java)
                .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, id))
        }
        val compose = on(ComposeActivity::class.java)
        inst.runOnMainSync {
            compose.findViewById<EditText>(R.id.composeSubject).setText("Half a subject")
            compose.findViewById<EditText>(R.id.composeBody).setText("Half written")
        }
        home()
        icon()
        assertTrue("the same screen", on(ComposeActivity::class.java) === compose)
        inst.runOnMainSync {
            assertEquals("Half written", compose.findViewById<EditText>(R.id.composeBody).text.toString())
        }
        shot("20-writing-after-icon")

        // The notification opens one clean inbox; the mail waits under Drafts.
        newMail()
        notification()
        assertEquals(listOf(list), screens())
        shot("21-inbox-after-notification")
        val again = on(MessageListActivity::class.java)
        inst.runOnMainSync { again.findViewById<View>(R.id.moreButton).performClick() }
        choose(ctx.getString(R.string.list_refresh), ctx.getString(R.string.drafts_title))
        waitFor("the kept mail") { find("Half a subject") != null }
        shot("22-kept-in-drafts")
        tap("Half a subject")
        tap(ctx.getString(R.string.draft_edit))
        val kept = on(ComposeActivity::class.java)
        inst.runOnMainSync {
            assertEquals("Half written", kept.findViewById<EditText>(R.id.composeBody).text.toString())
        }
        throwAway(kept)
        oneBackLeaves()
    }

    @Test fun seeingTheInboxTakesTheNotificationAwayAndLaterMailNotifiesAgain() {
        val first = newMail()
        assertEquals(1, dot())
        assertEquals(1, notice()?.number)
        newMail()
        waitFor("second arrival replaced the same notification") { notice()?.number == 2 }
        newMail()
        waitFor("third arrival kept one notification with the exact badge count") {
            dot() == 1 && notice()?.number == 3 && notice()?.publicVersion?.number == 3
        }
        icon()
        on(MessageListActivity::class.java)
        waitFor("the notification to go after opening by the icon") { notice() == null }
        assertEquals("nothing left for the launcher's dot", 0, dot())
        waitFor("the new mail in the list") { find("New mail $first") != null }
        assertFalse("still unread", checkNotNull(MailDb.get(ctx).message(id, "INBOX", first, 7L)).seen)
        shot("23-still-unread-notification-gone")
        log.append("opened by icon: notification gone, dot=${dot()}, mail $first still unread\n")
        home()

        // The next one notifies again, also with D-Mail still open behind the home screen.
        val secondUid = newMail(listed = false)
        assertNotNull(notice())
        assertEquals("one new mail, not the seen one too", ctx.resources.getQuantityString(R.plurals.new_messages, 1, 1),
            notice()?.extras?.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("it may sound", 0, checkNotNull(notice()).flags and Notification.FLAG_ONLY_ALERT_ONCE)
        assertEquals(1, dot())
        assertEquals(1, notice()?.number)
        log.append("next mail: notified again, dot=${dot()}\n")
        icon()
        on(MessageListActivity::class.java)
        // Arrival has not actually reached the displayed list; opening and
        // leaving the inbox must not erase it. No real mailbox is contacted.
        assertNull(find("New mail $secondUid"))
        assertNotNull("uncovered notice remains", notice())
        home()
        assertNotNull("leaving before refresh keeps the notice", notice())
        listMail(secondUid)
        icon()
        waitFor("the previously uncovered mail to be rendered") { find("New mail $secondUid") != null }
        waitFor("the second notification to go") { notice() == null && dot() == 0 }
        home()

        newMail()
        notification()
        waitFor("the third notification to go when opened itself") { notice() == null && dot() == 0 }
        oneBackLeaves()
    }

    @Test fun scheduledAccountsUpdateWhileReadingAndAfterLeavingWithoutLosingOtherNotice() {
        // This fixture invokes the same process-owned due admission with a
        // test clock and synthetic transport, never any real IMAP server.
        val primaryUid = newMail()
        val other = account(second, "other")
        AccountStore.save(ctx, other)
        val priorDays = Settings.unreadCountDays(ctx)
        Settings.setUnreadCountDays(ctx, 0)
        val wall = AtomicLong(System.currentTimeMillis())
        val elapsed = AtomicLong(10_000L)
        val calls = ConcurrentHashMap<String, Int>()
        val observation = AtomicLong(nextUid + 100L)
        val lane = MailSyncCoordinator(Dispatchers.IO)
        val engine = MailSyncEngine(ctx, lane, object : MailSyncEngine.Transport {
            override fun unread(account: MailAccount, cutoff: Long?, zone: TimeZone): ImapService.InboxUnreadTotal =
                error("scheduled refresh must use a combined exact overview")
            override fun overview(account: MailAccount, cutoff: Long?, zone: TimeZone, pageSize: Int): ImapService.InboxOverview {
                val tick = calls.merge(account.id, 1) { x, y -> x + y }!!
                val uid = if (account.id == id) primaryUid else tick.toLong()
                val stamp = observation.incrementAndGet()
                val seen = account.id == id && tick > 1
                val e = ImapService.Envelope(uid, "Fixture", "fixture@example.test",
                    if (account.id == id) "New mail $uid" else "Scheduled $uid",
                    wall.get(), seen, false, false, uidValidity = 7L, mailboxObservation = stamp)
                val page = ImapService.Page(listOf(e), 1, null, 7L, stamp, verifiedRange = 1L..uid)
                return ImapService.InboxOverview(ImapService.InboxUnreadTotal(if (seen) 0 else 1, 7L), page)
            }
            override fun page(account: MailAccount, folder: String, before: Long?, size: Int, validity: Long?): ImapService.Page =
                error("separate page not expected")
            override fun body(account: MailAccount, folder: String, validity: Long, uid: Long): ImapService.FullMessage? =
                error("scheduled refresh never fetches bodies")
        }, wall::get, elapsed::get)
        try {
            // Prewarm actual durable exact heads and cached reader body before
            // entering the activity. The real UI can reuse these, rather than
            // racing an unrelated offline socket against this synthetic engine.
            runBlocking(Dispatchers.IO) {
                assertTrue("initial overview", engine.scheduledAccounts(60_000L, wait = true))
                assertTrue(MailDb.get(ctx).saveBody(id, "INBOX", primaryUid, "Fixture reader body", null, 0, "[]", 7L))
            }
            assertEquals(1, calls[id] ?: 0)
            assertEquals(1, calls[second] ?: 0)
            icon()
            on(AccountsActivity::class.java)
            tap("me@example.test")
            on(MessageListActivity::class.java)
            waitFor("primary mail on screen") { find("New mail $primaryUid") != null }
            tap("New mail $primaryUid")
            waitFor("reader remains open") { resumed() is ReadActivity }
            waitFor("reader's exact read flag is durable before scheduled sweep") {
                MailDb.get(ctx).seenIntents().any { it.accountId == id && it.folder == "INBOX" &&
                    it.generation == 7L && it.uid == primaryUid && it.seen }
            }
            wall.addAndGet(60_000L); elapsed.addAndGet(60_000L)
            runBlocking(Dispatchers.IO) {
                assertTrue("metadata refresh while local flag is pending", engine.scheduledAccounts(60_000L, wait = true))
                val row = engine.cachedAccounts()!!.rows.single { it.account.id == id }
                assertEquals(7L, row.summary.pendingSeenGeneration ?: -1L)
                assertEquals(1, row.summary.serverCount)
                assertEquals(0, row.count)
                assertTrue("authoritative server count must still be stale", row.summary.dirty)
                assertEquals(wall.get(), row.head?.verifiedAtWallMillis ?: -1L)
                repeat(3) {
                    wall.addAndGet(10_000L); elapsed.addAndGet(10_000L)
                    assertTrue(engine.scheduledAccounts(60_000L, wait = true))
                }
            }
            assertEquals(2, calls[id] ?: 0); assertEquals(2, calls[second] ?: 0)
            assertTrue(resumed() is ReadActivity)
            // New arrival on another account, while reading primary, posts an
            // exact distinct shade surface. Home/End-like backgrounding must
            // not acknowledge it (physical TCL End mapping is handset-specific).
            assertTrue(Notifier.acceptBatch(ctx, other, Notifier.begin(ctx, second),
                ImapService.NotificationBatch(7L, observation.incrementAndGet(), 2L, false, emptyList(), emptyMap())) { true })
            assertTrue(Notifier.acceptBatch(ctx, other, Notifier.begin(ctx, second),
                ImapService.NotificationBatch(7L, observation.incrementAndGet(), 3L, false, listOf(3L), emptyMap())) { true })
            val manager = ctx.getSystemService(NotificationManager::class.java)
            assertTrue(manager.activeNotifications.any { it.tag == second })
            home()
            wall.addAndGet(30_000L); elapsed.addAndGet(30_000L)
            runBlocking(Dispatchers.IO) { assertTrue("due after home", engine.scheduledAccounts(60_000L, wait = true)) }
            assertEquals(3, calls[id] ?: 0); assertEquals(3, calls[second] ?: 0)
            assertTrue(manager.activeNotifications.any { it.tag == second })
        } finally {
            engine.closeForTests()
            lane.shutdown()
            Settings.setUnreadCountDays(ctx, priorDays)
        }
    }

    @Test fun switchingAccountsDoesNotStackInboxes() {
        AccountStore.save(ctx, account(second, "other"))
        icon()
        on(AccountsActivity::class.java)
        tap("me@example.test")
        repeat(2) { round ->
            val inbox = on(MessageListActivity::class.java)
            inst.runOnMainSync { inbox.findViewById<View>(R.id.moreButton).performClick() }
            choose(ctx.getString(R.string.list_refresh), ctx.getString(R.string.menu_accounts))
            on(AccountsActivity::class.java)
            tap(if (round == 0) "other@example.test" else "me@example.test")
            waitFor("another inbox") { resumed().let { it is MessageListActivity && it !== inbox && focused(it) } }
            settle("account switch ${round + 1}")
        }
        // With several accounts the first screen is the account list, so Back shows that once.
        back()
        on(AccountsActivity::class.java)
        back()
        waitFor("out") { away() }

        // From the notification there is only the inbox, whatever was open.
        icon()
        on(AccountsActivity::class.java)
        newMail()
        notification()
        assertEquals(listOf(list), screens())
        oneBackLeaves()
    }
}
