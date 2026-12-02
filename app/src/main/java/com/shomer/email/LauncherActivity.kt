package com.shomer.email

import android.content.Intent
import android.os.Bundle
import com.shomer.email.ui.ScaledActivity
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.AccountsActivity
import com.shomer.email.ui.MessageListActivity
import com.shomer.email.ui.SetupActivity

class LauncherActivity : ScaledActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val accounts = AccountStore.list(this)
        val intent = when {
            accounts.isEmpty() -> Intent(this, SetupActivity::class.java)
            accounts.size == 1 -> Intent(this, MessageListActivity::class.java)
                .putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, accounts[0].id)
            else -> Intent(this, AccountsActivity::class.java)
        }
        startActivity(intent)
        finish()
    }
}
