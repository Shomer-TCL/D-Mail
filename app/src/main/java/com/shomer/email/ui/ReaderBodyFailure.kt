package com.shomer.email.ui

import com.shomer.email.R
import com.shomer.email.mail.ConnectionFailure
import com.shomer.email.mail.BodyExtractor
import com.shomer.email.mail.ImapService
import com.shomer.email.security.AccountStore

internal enum class ReaderBodyFailure(val message: Int, val retryable: Boolean = true) {
    SIGN_IN(R.string.mail_sync_sign_in),
    ACCOUNT_STORE(R.string.account_store_unavailable),
    SECURITY(R.string.mail_sync_security),
    NETWORK(R.string.mail_sync_network),
    FOLDER(R.string.mail_sync_folder, false),
    SERVER(R.string.read_body_server),
    MISSING(R.string.read_body_missing, false),
    TOO_LARGE(R.string.read_body_too_large, false),
    MAILBOX_CHANGED(R.string.mailbox_changed_refresh, false);

    companion object {
        fun from(error: Throwable): ReaderBodyFailure =
            if (error is AccountStore.Unavailable) ACCOUNT_STORE
            else if (error is ImapService.MailboxChanged) MAILBOX_CHANGED
            else if (error is BodyExtractor.LimitExceeded) TOO_LARGE
            else when (ConnectionFailure.from(error)) {
                ConnectionFailure.SIGN_IN -> SIGN_IN
                ConnectionFailure.SECURITY -> SECURITY
                ConnectionFailure.NETWORK -> NETWORK
                ConnectionFailure.INBOX -> FOLDER
                ConnectionFailure.SERVER -> SERVER
            }
    }
}
