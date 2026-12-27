package com.shomer.email

import android.content.Intent
import android.os.Bundle
import android.widget.EditText
import com.shomer.email.mail.ComposerJournal
import com.shomer.email.mail.MailAccount
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.ComposeActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = TestDMailApp::class)
class ComposeRecoveryCheckpointTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun missingDirtyJournalReportsRecoveryInsteadOfOpeningAnEmptyEditor() {
        val intent = intent("lost-checkpoint")
        val saved = savedDirtyEditor(intent)
        val journal = ComposerJournal(context)
        val token = checkNotNull(saved.getString(ComposeActivity.EXTRA_RECOVERY_ID))
        assertEquals(saved.getString("composeRecoveryCheckpoint"), journal.get(token)?.resumeCheckpoint)
        journal.remove(token) // Simulate a restart after loss of the private file, not a UI discard.

        val restored = Robolectric.buildActivity(ComposeActivity::class.java, intent).create(saved).awaitComposer()
        try {
            assertTrue(restored.get().isFinishing)
            assertNull(restored.get().findViewById<EditText>(R.id.composeBody))
            assertEquals(restored.get().getString(R.string.compose_latest_edit_unavailable), ShadowToast.getTextOfLatestToast())
        } finally {
            restored.destroy()
        }
    }

    @Test fun olderJournalIsPreservedForDeliberateRecoveryButNotSilentlyOpened() {
        val intent = intent("stale-checkpoint")
        val saved = savedDirtyEditor(intent)
        val journal = ComposerJournal(context)
        val token = checkNotNull(saved.getString(ComposeActivity.EXTRA_RECOVERY_ID))
        val current = checkNotNull(journal.get(token))
        val older = current.copy(resumeCheckpoint = ComposerJournal.newKey(),
            draft = current.draft.copy(body = "Previous durable edit"))
        journal.put(older)

        val restored = Robolectric.buildActivity(ComposeActivity::class.java, intent).create(saved).awaitComposer()
        try {
            assertTrue(restored.get().isFinishing)
            assertNull(restored.get().findViewById<EditText>(R.id.composeBody))
            assertEquals(older.draft.body, journal.get(token)?.draft?.body)
        } finally {
            restored.destroy()
        }
    }

    @Test fun unchangedSeedStillRecreatesWithoutPrivateCheckpointOrBundleText() {
        val intent = intent("unchanged-seed").putExtra(ComposeActivity.EXTRA_BODY, "Seed from original Intent")
        val editor = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
        val saved = Bundle()
        val startingField = editor.get().findViewById<EditText>(R.id.composeBody)
        assertFalse(startingField.isSaveEnabled)
        editor.pause().saveInstanceState(saved).stop().destroy()
        assertNull(saved.getString("composeRecoveryCheckpoint"))
        assertFalse(saved.getBoolean("composeRecoveryRequired"))

        val restored = Robolectric.buildActivity(ComposeActivity::class.java, intent).create(saved).awaitComposer()
        try {
            assertFalse(restored.get().isFinishing)
            assertEquals("Seed from original Intent", restored.get().findViewById<EditText>(R.id.composeBody).text.toString())
        } finally {
            restored.destroy()
        }
    }

    @Test fun terminalBackExitCannotReseedAnEditorWhenLifecycleStillRecreatesIt() {
        val intent = intent("closed-editor").putExtra(ComposeActivity.EXTRA_BODY, "Unchanged starting text")
        val editor = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
        @Suppress("DEPRECATION")
        editor.get().onBackPressed()
        assertTrue(editor.get().isFinishing)
        val saved = Bundle()
        editor.pause().saveInstanceState(saved).stop().destroy()
        assertTrue(saved.getBoolean("composeEditorClosed"))

        val restored = Robolectric.buildActivity(ComposeActivity::class.java, intent).create(saved).awaitComposer()
        try {
            assertTrue(restored.get().isFinishing)
            assertNull(restored.get().findViewById<EditText>(R.id.composeBody))
        } finally {
            restored.destroy()
        }
    }

    private fun savedDirtyEditor(intent: Intent): Bundle {
        val editor = Robolectric.buildActivity(ComposeActivity::class.java, intent).setup().awaitComposer()
        val body = editor.get().findViewById<EditText>(R.id.composeBody)
        assertFalse(body.isSaveEnabled)
        body.setText("Latest private edit")
        val state = Bundle()
        editor.pause().saveInstanceState(state).stop().destroy()
        assertTrue(state.getBoolean("composeRecoveryRequired"))
        assertTrue(checkNotNull(state.getString("composeRecoveryCheckpoint")).matches(Regex("[a-f0-9-]{36}")))
        ComposerJournal(context).awaitWrites()
        return state
    }

    private fun intent(id: String): Intent {
        AccountStore.save(context, MailAccount(id, "Fixture", "$id@example.test", "fixture",
            "imap.example.test", 993, true, "smtp.example.test", 465, true))
        return Intent(context, ComposeActivity::class.java).putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, id)
    }
}
