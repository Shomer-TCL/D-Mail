package com.shomer.email

import android.content.Context
import android.view.View
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.ui.SettingsActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Synthetic on-disk settings and recovery records in the exact 0.1.12 shape. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w240dp-h320dp-mdpi", application = TestDMailApp::class)
class RegularUpgradeTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Test fun preRedesignReaderPreferencesStayIntactAndRestrictedEditionsDoNotShowImageMode() {
        val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        for (legacy in listOf("text", "textimg", "html")) {
            assertTrue(prefs.edit().putString("viewMode", legacy)
                .putString("signature_legacy-account", "Saved signature")
                .putInt("unreadCountDays", 30).commit())
            assertEquals(legacy, Settings.viewMode(ctx))
            assertEquals("Saved signature", Settings.signature(ctx, "legacy-account"))
            assertEquals(30, Settings.unreadCountDays(ctx))
            val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
            try {
                val activity = controller.get()
                activity.findViewById<View>(R.id.settingsCatAppearance).performClick()
                assertEquals(FlavorConfig.IMAGES, activity.findViewById<View>(R.id.viewModeSpinner).isShown)
                assertEquals(legacy, Settings.viewMode(ctx))
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun legacyJournalWithoutQuoteEditFieldRecoversExactBodyAndReplyMetadata() {
        val key = ComposerJournal.newKey()
        val body = "Unfinished reply\r\n\r\n> Original text\r\n> > Earlier text 😀"
        val dir = File(ctx.filesDir, "composer-journal/$key").apply { mkdirs() }
        val file = File(dir, "draft.json")
        // The earlier version saved this format without the optional quoteEdit field.
        val raw = JSONObject().put("id", 17L).put("account", "legacy-account")
            .put("baseline", "old-baseline").put("to", "one@example.test")
            .put("cc", "two@example.test").put("subject", "Re: Synthetic")
            .put("body", body).put("inReplyTo", "<one@example.test>")
            .put("refs", "<older@example.test> <one@example.test>")
            .put("files", JSONArray()).put("responseOrigin", "legacy-origin")
            .put("replyQuoteOffset", body.indexOf("> Original"))
            .put("sourceRevision", 4L).put("sharedCursor", 0)
        file.writeText(raw.toString(), Charsets.UTF_8)
        val before = file.readBytes()
        val restored = checkNotNull(ComposerJournal(ctx).get(key))
        assertNull(restored.quoteEdit)
        assertEquals(4L, restored.sourceRevision)
        assertEquals("legacy-account", restored.draft.accountId)
        assertEquals("one@example.test", restored.draft.to)
        assertEquals("two@example.test", restored.draft.cc)
        assertEquals("Re: Synthetic", restored.draft.subject)
        assertEquals("<one@example.test>", restored.draft.inReplyTo)
        assertEquals("<older@example.test> <one@example.test>", restored.draft.refs)
        assertEquals("legacy-origin", restored.draft.responseOrigin)
        assertEquals(body, restored.draft.body)
        assertEquals(body.indexOf("> Original"), restored.draft.replyQuoteOffset)
        assertArrayEquals(before, file.readBytes())
    }
}
