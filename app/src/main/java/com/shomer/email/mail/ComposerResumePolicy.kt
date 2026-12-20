package com.shomer.email.mail

/** Android's activity Bundle contains only an opaque checkpoint, not the editor
 * contents. An explicitly requested or changed edit must never reopen older text. */
internal object ComposerResumePolicy {
    enum class Decision { SEED_OR_UNCHANGED_DRAFT, RESTORE, UNAVAILABLE }

    fun decide(explicitRecovery: Boolean, checkpointRequired: Boolean, checkpoint: String?,
               journalPresent: Boolean, journalCheckpoint: String?): Decision = when {
        !journalPresent && (explicitRecovery || checkpointRequired || checkpoint != null) -> Decision.UNAVAILABLE
        !journalPresent -> Decision.SEED_OR_UNCHANGED_DRAFT
        checkpoint != null && checkpoint != journalCheckpoint -> Decision.UNAVAILABLE
        else -> Decision.RESTORE
    }
}
