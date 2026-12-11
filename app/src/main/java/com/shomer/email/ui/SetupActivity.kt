package com.shomer.email.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.shomer.email.R
import com.shomer.email.mail.ConnectionFailure
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.SmtpService
import com.shomer.email.security.AccountStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Add a new account (EXTRA_ACCOUNT_ID absent) or edit one (present).
 * Known providers pre-fill the server settings so only name, email, and
 * app password are needed; "Custom" exposes the full form.
 */
class SetupActivity : SoftKeyActivity() {

    companion object {
        const val EXTRA_ACCOUNT_ID = "accountId"
    }

    override val okClicksOnRelease = true

    private data class Preset(
        val label: String,
        val imapHost: String, val imapPort: Int, val imapSsl: Boolean,
        val smtpHost: String, val smtpPort: Int, val smtpSsl: Boolean,
        val hintRes: Int
    )

    private val presets = listOf(
        Preset("Gmail / Google Workspace",
            "imap.gmail.com", 993, true, "smtp.gmail.com", 465, true,
            R.string.hint_provider_gmail),
        Preset("Outlook / Hotmail / Office 365",
            "outlook.office365.com", 993, true, "smtp.office365.com", 587, false,
            R.string.hint_provider_outlook),
        Preset("Yahoo Mail",
            "imap.mail.yahoo.com", 993, true, "smtp.mail.yahoo.com", 465, true,
            R.string.hint_provider_yahoo),
        Preset("iCloud Mail",
            "imap.mail.me.com", 993, true, "smtp.mail.me.com", 587, false,
            R.string.hint_provider_icloud),
        Preset("AOL Mail",
            "imap.aol.com", 993, true, "smtp.aol.com", 465, true,
            R.string.hint_provider_aol)
    )
    // presets.size == index of "Custom" in the spinner

    private lateinit var status: TextView
    private lateinit var providerHint: TextView
    private lateinit var serverSection: View
    private lateinit var provider: Spinner
    private var editingId: String? = null
    private var validation: Job? = null
    private var attempt = 0L
    private lateinit var controls: List<View>

    internal var connectionCheck: suspend (MailAccount) -> Pair<Int, ConnectionFailure>? =
        ::runConnectionChecks

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        com.shomer.email.input.SoftKeys.maybeOfferSetup(this)
        findViewById<android.widget.TextView>(R.id.setupNote).setText(
            when {
                !com.shomer.email.FlavorConfig.ATTACHMENTS -> R.string.setup_note
                !com.shomer.email.FlavorConfig.IMAGES -> R.string.setup_note_plus
                else -> R.string.setup_note_pro
            }
        )

        val displayName = findViewById<EditText>(R.id.displayName)
        val email = findViewById<EditText>(R.id.email)
        val password = findViewById<EditText>(R.id.password)
        val imapHost = findViewById<EditText>(R.id.imapHost)
        val imapPort = findViewById<EditText>(R.id.imapPort)
        val imapSecurity = findViewById<Spinner>(R.id.imapSecurity)
        val smtpHost = findViewById<EditText>(R.id.smtpHost)
        val smtpPort = findViewById<EditText>(R.id.smtpPort)
        val smtpSecurity = findViewById<Spinner>(R.id.smtpSecurity)
        val saveButton = findViewById<Button>(R.id.saveButton)
        provider = findViewById(R.id.providerSpinner)
        providerHint = findViewById(R.id.providerHint)
        serverSection = findViewById(R.id.serverSection)
        status = findViewById(R.id.setupStatus)
        controls = listOf(saveButton, provider, displayName, email, password,
            imapHost, imapPort, imapSecurity, smtpHost, smtpPort, smtpSecurity)

        val securityOptions = listOf(getString(R.string.security_ssl), getString(R.string.security_starttls))
        val secAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, securityOptions)
        secAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        imapSecurity.adapter = secAdapter
        smtpSecurity.adapter = secAdapter

        val providerLabels = presets.map { it.label } + getString(R.string.provider_custom)
        val provAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, providerLabels)
        provAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        provider.adapter = provAdapter
        provider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                applyProviderUi(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // Edit mode: prefill; select the matching provider, else Custom.
        editingId = intent.getStringExtra(EXTRA_ACCOUNT_ID)
        AccountStore.get(this, editingId)?.let { a ->
            displayName.setText(a.displayName)
            email.setText(a.email)
            password.setText(a.password)
            imapHost.setText(a.imapHost)
            imapPort.setText(a.imapPort.toString())
            imapSecurity.setSelection(if (a.imapSsl) 0 else 1)
            smtpHost.setText(a.smtpHost)
            smtpPort.setText(a.smtpPort.toString())
            smtpSecurity.setSelection(if (a.smtpSsl) 0 else 1)
            val match = presets.indexOfFirst {
                it.imapHost.equals(a.imapHost, true) && it.smtpHost.equals(a.smtpHost, true) &&
                    it.imapPort == a.imapPort && it.smtpPort == a.smtpPort &&
                    it.imapSsl == a.imapSsl && it.smtpSsl == a.smtpSsl
            }
            provider.setSelection(if (match >= 0) match else presets.size)
        }

        // Soft key (when enabled).
        setSoftKeys(getString(R.string.setup_save), { saveButton.performClick() })

        fun snapshot(id: String): MailAccount? {
            val preset = presets.getOrNull(provider.selectedItemPosition)
            val incomingPort = preset?.imapPort ?: validPort(imapPort.text.toString()) ?: return null
            val outgoingPort = preset?.smtpPort ?: validPort(smtpPort.text.toString()) ?: return null
            return MailAccount(
                id = id,
                displayName = displayName.text.toString().trim(),
                email = email.text.toString().trim(),
                password = password.text.toString(),
                imapHost = preset?.imapHost ?: imapHost.text.toString().trim(),
                imapPort = incomingPort,
                imapSsl = preset?.imapSsl ?: (imapSecurity.selectedItemPosition == 0),
                smtpHost = preset?.smtpHost ?: smtpHost.text.toString().trim(),
                smtpPort = outgoingPort,
                smtpSsl = preset?.smtpSsl ?: (smtpSecurity.selectedItemPosition == 0)
            )
        }

        saveButton.setOnClickListener {
            if (validation != null) return@setOnClickListener
            val account = snapshot(editingId ?: AccountStore.newId())
            if (account == null) {
                showStatus(getString(R.string.setup_invalid_port))
                return@setOnClickListener
            }
            if (account.email.isBlank() || account.password.isBlank() ||
                account.imapHost.isBlank() || account.smtpHost.isBlank()
            ) {
                showStatus(getString(R.string.setup_missing_fields))
                return@setOnClickListener
            }
            val prior = editingId?.let { AccountStore.get(this, it) }
            if (editingId != null && (prior == null || !account.email.equals(prior.email, true) ||
                    !account.imapHost.equals(prior.imapHost, true) ||
                    account.imapPort != prior.imapPort || account.imapSsl != prior.imapSsl)) {
                showStatus(getString(R.string.setup_new_account_for_changed_mailbox))
                return@setOnClickListener
            }
            validateAndSave(account, prior) { snapshot(account.id) }
        }
    }

    private fun validPort(value: String): Int? = value.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    override fun onPause() {
        if (validation != null) {
            attempt++
            validation?.cancel()
            validation = null
            controls.forEach { it.isEnabled = true }
            if (!isFinishing) showStatus(getString(R.string.setup_validation_interrupted))
        }
        super.onPause()
    }

    private fun applyProviderUi(position: Int) {
        val preset = presets.getOrNull(position)
        if (preset == null) { // Custom
            serverSection.visibility = View.VISIBLE
            providerHint.visibility = View.GONE
        } else {
            serverSection.visibility = View.GONE
            providerHint.visibility = View.VISIBLE
            providerHint.text = getString(preset.hintRes)
        }
    }

    private suspend fun runConnectionChecks(account: MailAccount): Pair<Int, ConnectionFailure>? =
        withContext(Dispatchers.IO) {
            val tests = listOf<Pair<Int, () -> Unit>>(
                R.string.setup_stage_incoming to { ImapService(account).testConnection() },
                R.string.setup_stage_outgoing to { SmtpService(account).testConnection() }
            )
            for ((stage, test) in tests) {
                try {
                    test()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withContext stage to ConnectionFailure.from(e)
                }
            }
            null
        }

    private fun validateAndSave(account: MailAccount, prior: MailAccount?, current: () -> MailAccount?) {
        val token = ++attempt
        controls.forEach { it.isEnabled = false }
        showStatus(getString(R.string.setup_testing))
        // LAZY ensures that even a synchronous checker cannot finish before
        // its Job is registered; all UI changes and the guarded commit are on main.
        validation = lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val error = try {
                connectionCheck(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                R.string.setup_stage_incoming to ConnectionFailure.from(e)
            }
            if (token != attempt || isFinishing) return@launch
            validation = null
            controls.forEach { it.isEnabled = true }
            if (current() != account ||
                (editingId != null && AccountStore.get(this@SetupActivity, account.id) != prior)) {
                showStatus(getString(R.string.setup_details_changed))
                return@launch
            }
            if (error == null) {
                if (runCatching { AccountStore.save(this@SetupActivity, account) }.isFailure) {
                    showStatus(getString(R.string.setup_store_failure))
                    return@launch
                }
                if (isTaskRoot) {
                    startActivity(
                        Intent(this@SetupActivity, MessageListActivity::class.java)
                            .putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, account.id)
                    )
                }
                finish()
            } else {
                val tip = when (error.second) {
                    ConnectionFailure.SIGN_IN -> R.string.setup_sign_in_failure
                    ConnectionFailure.SECURITY -> R.string.setup_secure_failure
                    ConnectionFailure.NETWORK -> R.string.setup_network_failure
                    ConnectionFailure.INBOX -> R.string.setup_inbox_failure
                    ConnectionFailure.SERVER -> R.string.setup_server_failure
                }
                showStatus(getString(R.string.setup_stage_failure_fmt, getString(error.first), getString(tip)))
            }
        }
        validation?.start()
    }

    private fun showStatus(text: String) {
        status.visibility = View.VISIBLE
        status.text = text
    }
}
