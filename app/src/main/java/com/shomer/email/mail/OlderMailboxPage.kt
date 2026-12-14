package com.shomer.email.mail

/** The next boundary is only established by a bounded, strictly older result
 * from the same mailbox generation. An error never supplies a replacement UID. */
internal object OlderMailboxPage {
    enum class Verdict { ACCEPT, MAILBOX_CHANGED, INVALID_BOUNDARY }

    data class Request(val generation: Long, val beforeUid: Long) {
        fun verify(receivedGeneration: Long, currentGeneration: Long, next: Long?): Verdict = when {
            generation <= 0L || receivedGeneration != generation || currentGeneration != generation ->
                Verdict.MAILBOX_CHANGED
            beforeUid !in 1L..UidPaging.MAX_UID || (next != null && next !in 1L until beforeUid) ->
                Verdict.INVALID_BOUNDARY
            else -> Verdict.ACCEPT
        }
    }

    sealed interface Feedback {
        data object Idle : Feedback
        data object Loading : Feedback
        data class Failed(val reason: Int) : Feedback
    }

    sealed interface Presentation {
        data object Hidden : Presentation
        data object Loading : Presentation
        data class Failed(val reason: Int, val showingSaved: Boolean) : Presentation
    }

    fun present(feedback: Feedback, inMailbox: Boolean, hasSavedRows: Boolean): Presentation = when {
        !inMailbox -> Presentation.Hidden
        feedback is Feedback.Loading -> Presentation.Loading
        feedback is Feedback.Failed -> Presentation.Failed(feedback.reason, hasSavedRows)
        else -> Presentation.Hidden
    }
}
