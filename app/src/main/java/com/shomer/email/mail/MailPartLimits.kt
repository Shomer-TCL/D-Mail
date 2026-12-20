package com.shomer.email.mail

/** The reader walks the multipart container and the text body as well as named file parts. */
internal object MailPartLimits {
    const val MAX_READER_PARTS = 128
    const val MAX_DRAFT_ATTACHMENTS = MAX_READER_PARTS - 2
    const val MAX_FILES_PER_PICK = 32
    fun canAddAttachment(currentCount: Int) = currentCount < MAX_DRAFT_ATTACHMENTS

    /** Also guards paths which do not use the Compose UI. */
    fun requireOutgoingCount(count: Int) {
        require(count in 0..MAX_DRAFT_ATTACHMENTS) { "Too many attachments" }
    }
}
