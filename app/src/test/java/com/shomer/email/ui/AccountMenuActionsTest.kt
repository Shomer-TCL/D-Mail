package com.shomer.email.ui

import com.shomer.email.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountMenuActionsTest {
    @Test fun boundaryActionsAndStableEditRemoveIdentityFollowRenderedOrder() {
        val rows = listOf("first", "middle", "last")
        assertEquals(listOf(AccountMenuAction.MOVE_DOWN, AccountMenuAction.REFRESH, AccountMenuAction.EDIT, AccountMenuAction.REMOVE),
            accountMenuActions(rows, "first"))
        assertEquals(listOf(AccountMenuAction.MOVE_UP, AccountMenuAction.MOVE_DOWN,
            AccountMenuAction.REFRESH, AccountMenuAction.EDIT, AccountMenuAction.REMOVE), accountMenuActions(rows, "middle"))
        assertEquals(listOf(AccountMenuAction.MOVE_UP, AccountMenuAction.REFRESH, AccountMenuAction.EDIT, AccountMenuAction.REMOVE),
            accountMenuActions(rows, "last"))
        assertEquals(listOf(AccountMenuAction.REFRESH, AccountMenuAction.EDIT, AccountMenuAction.REMOVE), accountMenuActions(listOf("one"), "one"))
        assertEquals(listOf(R.string.list_refresh, R.string.account_edit, R.string.account_remove),
            accountMenuActions(listOf("one"), "one").map { it.label })
        assertTrue(accountMenuActions(rows, "old-id").isEmpty())
    }
}
