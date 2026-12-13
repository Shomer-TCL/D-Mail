package com.shomer.email

import com.shomer.email.ui.MessageListActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InboxOpenPolicyTest {
    @Test fun offDoesNotConnectEvenForAnEmptyOrOldCache() {
        assertFalse(MessageListActivity.shouldAutoRefresh(0, 0L, 2_000_000L))
        assertFalse(MessageListActivity.shouldAutoRefresh(0, 1L, 2_000_000L))
    }

    @Test fun onOpenUsesStalenessAndPeriodicEnablesAutomaticCheck() {
        assertTrue(MessageListActivity.shouldAutoRefresh(-1, 0L, 1L))
        assertFalse(MessageListActivity.shouldAutoRefresh(-1, 999_000L, 1_000_000L))
        assertTrue(MessageListActivity.shouldAutoRefresh(-1, 1L, 1_000_000L))
        assertTrue(MessageListActivity.shouldAutoRefresh(5, 999_000L, 1_000_000L))
    }
}
