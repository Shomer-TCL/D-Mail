package com.shomer.email.mail

import com.shomer.email.mail.ComposerResumePolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class ComposerResumePolicyTest {
    @Test fun untouchedComposerCanReopenItsSeedOrUnchangedSavedDraft() {
        assertEquals(Decision.SEED_OR_UNCHANGED_DRAFT,
            ComposerResumePolicy.decide(false, false, null, false, null))
    }

    @Test fun requiredOrExplicitRecoveryCannotFallBackToAnotherEditor() {
        assertEquals(Decision.UNAVAILABLE, ComposerResumePolicy.decide(false, true, null, false, null))
        assertEquals(Decision.UNAVAILABLE, ComposerResumePolicy.decide(true, false, null, false, null))
        assertEquals(Decision.UNAVAILABLE, ComposerResumePolicy.decide(false, false, "new", false, null))
    }

    @Test fun olderJournalCannotStandInForANewerCheckpoint() {
        assertEquals(Decision.UNAVAILABLE, ComposerResumePolicy.decide(false, true, "new", true, "old"))
        assertEquals(Decision.UNAVAILABLE, ComposerResumePolicy.decide(false, true, "new", true, null))
    }

    @Test fun exactCheckpointCanRestoreButAnOpaqueMarkerIsNotJournalData() {
        assertEquals(Decision.RESTORE, ComposerResumePolicy.decide(false, true, "match", true, "match"))
        assertEquals(Decision.UNAVAILABLE, ComposerResumePolicy.decide(false, true, "match", false, "match"))
    }

    @Test fun legacyAndExplicitSavedCopiesStillOpenDeliberately() {
        assertEquals(Decision.RESTORE, ComposerResumePolicy.decide(true, false, null, true, null))
        assertEquals(Decision.RESTORE, ComposerResumePolicy.decide(true, false, null, true, "old"))
    }
}
