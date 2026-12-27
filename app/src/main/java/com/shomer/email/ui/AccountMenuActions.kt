package com.shomer.email.ui

import com.shomer.email.R

internal enum class AccountMenuAction(val label: Int) {
    MOVE_UP(R.string.account_move_up),
    MOVE_DOWN(R.string.account_move_down),
    REFRESH(R.string.list_refresh),
    EDIT(R.string.account_edit),
    REMOVE(R.string.account_remove)
}

/** Only offer moves that apply to this exact currently rendered account. */
internal fun accountMenuActions(rowIds: List<String>, accountId: String): List<AccountMenuAction> {
    val row = rowIds.indexOf(accountId)
    if (row < 0) return emptyList()
    return buildList {
        if (row > 0) add(AccountMenuAction.MOVE_UP)
        if (row < rowIds.lastIndex) add(AccountMenuAction.MOVE_DOWN)
        add(AccountMenuAction.REFRESH)
        add(AccountMenuAction.EDIT)
        add(AccountMenuAction.REMOVE)
    }
}
