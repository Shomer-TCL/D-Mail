package com.shomer.email

import com.shomer.email.mail.ConnectionFailure
import com.shomer.email.notify.NotificationCatchUp
import java.net.SocketTimeoutException
import javax.mail.AuthenticationFailedException
import javax.mail.FolderNotFoundException
import javax.mail.MessagingException
import javax.net.ssl.SSLException
import org.junit.Assert.*
import org.junit.Test

class MailNoticePolicyTest {
    @Test fun firstCheckRecordsAnEmptyInboxAndFirstDeliveryIsEligible() {
        assertEquals(NotificationCatchUp.Window(0, false, false), NotificationCatchUp.window(null, 11, 0))
        assertEquals(NotificationCatchUp.Window(1, true, false),
            NotificationCatchUp.window(NotificationCatchUp.Cursor(11, 0), 11, 1))
    }

    @Test fun catchesUpBeyondTenAndDoesNotStopAtAUidGap() {
        val prior = NotificationCatchUp.Cursor(11, 10)
        assertEquals(NotificationCatchUp.Window(522, true, true), NotificationCatchUp.window(prior, 11, 650))
        assertEquals(NotificationCatchUp.Window(650, true, false),
            NotificationCatchUp.window(NotificationCatchUp.Cursor(11, 522), 11, 650))
    }

    @Test fun mailboxReplacementStartsABaselineRatherThanComparingDifferentUidEpochs() {
        assertEquals(NotificationCatchUp.Window(22, false, false),
            NotificationCatchUp.window(NotificationCatchUp.Cursor(11, 650), 12, 22))
        assertEquals(NotificationCatchUp.Window(650, false, false),
            NotificationCatchUp.window(NotificationCatchUp.Cursor(11, 650), 11, 649))
    }

    @Test fun rejectedPostDoesNotAdvanceCheckpoint() {
        var committed = false
        assertFalse(NotificationCatchUp.commitIfHandled(20, post = { false }, commit = { committed = true; true }))
        assertFalse(committed)
        assertTrue(NotificationCatchUp.commitIfHandled(20, post = { true }, commit = { committed = true; true }))
        assertTrue(committed)
    }

    @Test fun readOrMissingMessagesAdvanceWithoutPostingAndRespectWriteFailure() {
        assertTrue(NotificationCatchUp.commitIfHandled(0, post = { error("nothing to post") }, commit = { true }))
        assertFalse(NotificationCatchUp.commitIfHandled(0, post = { error("nothing to post") }, commit = { false }))
    }

    @Test fun separatesSignInTlsNetworkFolderAndServerErrorsIncludingWrappedCauses() {
        assertEquals(ConnectionFailure.NETWORK, ConnectionFailure.from(MessagingException("details", SocketTimeoutException())))
        assertEquals(ConnectionFailure.SECURITY, ConnectionFailure.from(MessagingException("details", SSLException("TLS"))))
        assertEquals(ConnectionFailure.SIGN_IN, ConnectionFailure.from(AuthenticationFailedException()))
        assertEquals(ConnectionFailure.INBOX, ConnectionFailure.from(FolderNotFoundException()))
        assertEquals(ConnectionFailure.SERVER, ConnectionFailure.from(IllegalStateException()))
    }
}
