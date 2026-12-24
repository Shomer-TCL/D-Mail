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
import com.shomer.email.mail.AccountRemoval
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import com.shomer.email.mail.SmtpService
import com.shomer.email.mail.SenderIdentity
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
        val hintRes: Int,
        val supportsPassword: Boolean = true
    )

    private val presets = listOf(
        Preset("Gmail / Google Workspace",
            "imap.gmail.com", 993, true, "smtp.gmail.com", 465, true,
            R.string.hint_provider_gmail),
        Preset("Outlook / Hotmail / Office 365 (not supported)",
            "outlook.office365.com", 993, true, "smtp.office365.com", 587, false,
            R.string.hint_provider_outlook, supportsPassword = false),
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
    private var statusRevision = 0L
    private lateinit var providerHint: TextView
    private lateinit var serverSection: View
    private lateinit var provider: Spinner
    private var editingId: String? = null
    private var validation: Job? = null
    private var attempt = 0L
    private lateinit var newAccountId: String
    private var committing = false
    private var savedToOpen: MailAccount? = null
    private lateinit var controls: List<View>

    internal var commitAccount: suspend (MailAccount, MailAccount?) -> Boolean = { account, prior ->
        withContext(Dispatchers.IO) {
            AccountRemoval.saveValidatedAccount(applicationContext, account, prior)
        }
    }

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
        val senderName = findViewById<EditText>(R.id.senderName)
        val email = findViewById<EditText>(R.id.email)
        val password = findViewById<EditText>(R.id.password)
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            password.imeOptions = password.imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        val imapUsername = findViewById<EditText>(R.id.imapUsername)
        val smtpUsername = findViewById<EditText>(R.id.smtpUsername)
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
        controls = listOf(saveButton, provider, displayName, senderName, email, password,
            imapHost, imapPort, imapSecurity, smtpHost, smtpPort, smtpSecurity, imapUsername, smtpUsername)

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
        newAccountId = savedInstanceState?.getString("newAccountId") ?: AccountStore.newId()
        val initial = runCatching { AccountStore.get(this, editingId ?: newAccountId) }.getOrElse {
            controls.forEach { it.isEnabled = false }
            showStatus(getString(R.string.account_store_unavailable))
            return
        }
        if (editingId == null && initial != null) {
            savedToOpen = initial
            return
        }
        if (editingId != null && initial == null) {
            controls.forEach { it.isEnabled = false }
            showStatus(getString(R.string.inbox_account_removed))
            return
        }
        initial?.let { a ->
            displayName.setText(a.displayName)
            senderName.setText(a.senderName)
            email.setText(a.email)
            password.setText(a.password)
            imapUsername.setText(a.imapUsername.takeUnless { it == a.email }.orEmpty())
            smtpUsername.setText(a.smtpUsername.takeUnless { it == a.email }.orEmpty())
            imapHost.setText(a.imapHost)
            imapPort.setText(a.imapPort.toString())
            imapSecurity.setSelection(if (a.imapSsl) 0 else 1)
            smtpHost.setText(a.smtpHost)
            smtpPort.setText(a.smtpPort.toString())
            smtpSecurity.setSelection(if (a.smtpSsl) 0 else 1)
            val match = presets.indexOfFirst {
                it.imapHost.equals(a.imapHost, true) && it.smtpHost.equals(a.smtpHost, true) &&
                    it.imapPort == a.imapPort && it.smtpPort == a.smtpPort &&
                    it.imapSsl == a.imapSsl && it.smtpSsl == a.smtpSsl &&
                    a.imapUsername == a.email && a.smtpUsername == a.email
            }
            provider.setSelection(if (match >= 0) match else presets.size)
        }

        // Soft key (when enabled): Save on the right. The left stays empty, so a press
        // meant for the old place of Save can never throw away what was typed.
        setSoftKeys(null, null, getString(R.string.setup_save), { saveButton.performClick() })

        fun snapshot(id: String): MailAccount? {
            val preset = presets.getOrNull(provider.selectedItemPosition)
            val mailbox = email.text.toString().trim()
            val incomingPort = preset?.imapPort ?: validPort(imapPort.text.toString()) ?: return null
            val outgoingPort = preset?.smtpPort ?: validPort(smtpPort.text.toString()) ?: return null
            return MailAccount(
                id = id,
                displayName = displayName.text.toString().trim(),
                senderName = senderName.text.toString().trim(),
                email = mailbox,
                password = password.text.toString(),
                imapHost = preset?.imapHost ?: imapHost.text.toString().trim(),
                imapPort = incomingPort,
                imapSsl = preset?.imapSsl ?: (imapSecurity.selectedItemPosition == 0),
                smtpHost = preset?.smtpHost ?: smtpHost.text.toString().trim(),
                smtpPort = outgoingPort,
                smtpSsl = preset?.smtpSsl ?: (smtpSecurity.selectedItemPosition == 0),
                imapUsername = if (preset != null) mailbox else imapUsername.text.toString().trim().ifBlank { mailbox },
                smtpUsername = if (preset != null) mailbox else smtpUsername.text.toString().trim().ifBlank { mailbox }
            )
        }

        saveButton.setOnClickListener {
            if (validation != null) return@setOnClickListener
            if (presets.getOrNull(provider.selectedItemPosition)?.supportsPassword == false) {
                showStatus(getString(R.string.hint_provider_outlook))
                return@setOnClickListener
            }
            if (!SenderIdentity.validName(senderName.text.toString())) {
                showStatus(getString(R.string.setup_invalid_sender_name), senderName)
                return@setOnClickListener
            }
            val account = snapshot(editingId ?: newAccountId)
            if (account == null) {
                val invalidPort = if (validPort(imapPort.text.toString()) == null) imapPort else smtpPort
                showStatus(getString(R.string.setup_invalid_port), invalidPort)
                return@setOnClickListener
            }
            val missingField = when {
                account.email.isBlank() -> email
                account.password.isBlank() -> password
                account.imapHost.isBlank() -> imapHost
                account.smtpHost.isBlank() -> smtpHost
                else -> null
            }
            if (missingField != null) {
                showStatus(getString(R.string.setup_missing_fields), missingField)
                return@setOnClickListener
            }
            val validEmail = runCatching {
                val address = javax.mail.internet.InternetAddress(account.email, true)
                address.validate()
                address.personal == null && address.address == account.email && !address.isGroup
            }.getOrDefault(false)
            if (!validEmail) {
                showStatus(getString(R.string.setup_invalid_email), email)
                return@setOnClickListener
            }
            val prior = runCatching { AccountStore.get(this, editingId) }.getOrElse {
                showStatus(getString(R.string.account_store_unavailable))
                return@setOnClickListener
            }
            if (editingId != null && (prior == null || !account.email.equals(prior.email, true) ||
                    !account.imapHost.equals(prior.imapHost, true) ||
                    account.imapPort != prior.imapPort || account.imapSsl != prior.imapSsl ||
                    account.imapUsername != prior.imapUsername)) {
                showStatus(getString(R.string.setup_new_account_for_changed_mailbox))
                return@setOnClickListener
            }
            validateAndSave(account, prior) { snapshot(account.id) }
        }
    }

    private fun validPort(value: String): Int? = value.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("newAccountId", newAccountId)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        savedToOpen?.let(::finishSaved)
    }

    private fun finishSaved(account: MailAccount) {
        savedToOpen = null
        if (isTaskRoot) {
            startActivity(Intent(this, MessageListActivity::class.java)
                .putExtra(MessageListActivity.EXTRA_ACCOUNT_ID, account.id))
        }
        finish()
    }

    override fun onPause() {
        if (validation != null && !committing) {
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
        // its Job is registered. Check the form on main, then commit durably off-main.
        validation = lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val error = try {
                connectionCheck(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                R.string.setup_stage_incoming to ConnectionFailure.from(e)
            }
            if (token != attempt || isFinishing) return@launch
            if (current() != account) {
                validation = null
                controls.forEach { it.isEnabled = true }
                showStatus(getString(R.string.setup_details_changed))
                return@launch
            }
            if (error == null) {
                // The exact user-approved save entered its durable commit phase.
                // Pause can cancel a connection check, but no second account may
                // be created if Android pauses while this short write is finishing.
                committing = true
                showStatus(getString(R.string.setup_saving))
                val saved = try {
                    commitAccount(account, prior)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } finally {
                    committing = false
                }
                if (token != attempt || isFinishing) return@launch
                validation = null
                controls.forEach { it.isEnabled = true }
                if (saved != true) {
                    showStatus(getString(if (saved == false) R.string.setup_details_changed
                        else R.string.setup_store_failure))
                    return@launch
                }
                if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                    finishSaved(account)
                } else {
                    savedToOpen = account
                }
            } else {
                validation = null
                controls.forEach { it.isEnabled = true }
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

    private fun showStatus(text: String, invalidField: EditText? = null) {
        val revision = ++statusRevision
        status.visibility = View.VISIBLE
        status.text = text
        if (invalidField != null) {
            invalidField.error = text
            if (invalidField.requestFocus()) return
        }
        status.post {
            if (!isFinishing && status.isShown && statusRevision == revision && status.text == text) {
                status.requestRectangleOnScreen(android.graphics.Rect(0, 0, status.width, status.height))
            }
        }
    }
}
