package com.shomer.email

import com.shomer.email.ui.showWithSoftKeys
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.shomer.email.mail.AccountRemoval
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.shomer.email.ui.ScaledActivity
import com.shomer.email.security.AccountStore
import com.shomer.email.ui.AccountsActivity
import com.shomer.email.ui.MessageListActivity
import com.shomer.email.ui.SetupActivity

class LauncherActivity : ScaledActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // singleTask always brings the icon to D-Mail's own task. When D-Mail is already open there,
        // show it as it was left (perhaps a mail being written) instead of adding a second inbox.
        if (!isTaskRoot) {
            finish()
            return
        }
        lifecycleScope.launch {
            val state = withContext(Dispatchers.IO) {
                runCatching {
                    val accounts = AccountStore.list(applicationContext)
                    accounts to AccountRemoval.retryCleanup(applicationContext)
                }
            }
            if (isFinishing) return@launch
            val (accounts, cleaned) = state.getOrElse {
                AlertDialog.Builder(this@LauncherActivity).setMessage(R.string.account_store_unavailable)
                    .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
                    .setOnCancelListener { finish() }.showWithSoftKeys()
                return@launch
            }
            if (!cleaned) Toast.makeText(this@LauncherActivity, R.string.remove_account_cleanup_pending,
                Toast.LENGTH_LONG).show()
            val intent = when {
                accounts.isEmpty() -> Intent(this@LauncherActivity, SetupActivity::class.java)
                accounts.size == 1 -> Intent(this@LauncherActivity, MessageListActivity::class.java)
                    .putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, accounts[0].id)
                else -> Intent(this@LauncherActivity, AccountsActivity::class.java)
            }
            startActivity(intent)
            finish()
        }
    }
}
