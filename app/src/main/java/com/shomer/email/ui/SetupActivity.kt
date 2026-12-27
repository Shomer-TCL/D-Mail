package com.shomer.email.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.ScrollView
import androidx.lifecycle.Lifecycle
import com.shomer.email.input.SoftKeys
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
        Preset("Outlook / Office 365 (unavailable)",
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

    private enum class Step { PROVIDER, BASIC, INCOMING, OUTGOING, REVIEW }
    private enum class Review { TESTING, FAILED, READY, SAVING }
    private var step = Step.PROVIDER
    private var entryStep = Step.BASIC
    private var review = Review.TESTING
    private var checked: MailAccount? = null
    private var initialAccount: MailAccount? = null
    private lateinit var snapshot: (String) -> MailAccount?
    private lateinit var next: Button
    private lateinit var back: Button
    private lateinit var providerList: ListView
    private lateinit var incomingResult: TextView
    private lateinit var outgoingResult: TextView
    private var unavailable = false
    internal var setupReady = false
        private set
    internal var loadAccount: suspend (String) -> MailAccount? = { id ->
        withContext(Dispatchers.IO) { AccountStore.get(applicationContext, id) }
    }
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
                else -> R.string.setup_ux_note_images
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
        next = saveButton
        back = findViewById(R.id.setupBackButton)
        providerList = findViewById(R.id.setupProviderList)
        incomingResult = findViewById(R.id.setupIncomingResult)
        outgoingResult = findViewById(R.id.setupOutgoingResult)
        provider = findViewById(R.id.providerSpinner)
        providerHint = findViewById(R.id.providerHint)
        serverSection = findViewById(R.id.serverSection)
        status = findViewById(R.id.setupStatus)
        controls = listOf(saveButton, provider, providerList, displayName, senderName, email, password,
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
        // Backing spinner is intentionally hidden. Explicitly select the first
        // provider before the wizard uses its value, even before a layout pass.
        provider.setSelection(0, false)
        providerList.adapter = ArrayAdapter(this, R.layout.setup_provider_row, providerLabels)
        providerList.choiceMode = ListView.CHOICE_MODE_SINGLE
        providerList.setOnItemClickListener { _, _, position, _ ->
            provider.setSelection(position)
            applyProviderUi(position)
        }
        providerList.setOnKeyListener { _, key, event ->
            if (event.action == android.view.KeyEvent.ACTION_UP &&
                (key == android.view.KeyEvent.KEYCODE_DPAD_UP || key == android.view.KeyEvent.KEYCODE_DPAD_DOWN)) {
                val position = providerList.selectedItemPosition
                if (position in providerLabels.indices) {
                    provider.setSelection(position)
                    applyProviderUi(position)
                }
            }
            false
        }
        provider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                applyProviderUi(position)
                if (step == Step.BASIC) updateActions()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // Edit mode: prefill; select the matching provider, else Custom.
        editingId = intent.getStringExtra(EXTRA_ACCOUNT_ID)
        newAccountId = savedInstanceState?.getString("newAccountId") ?: AccountStore.newId()
        fun readSnapshot(id: String): MailAccount? {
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

        snapshot = ::readSnapshot
        back.setOnClickListener { goBack() }
        saveButton.setOnClickListener {
            if (validation != null || unavailable || !setupReady) return@setOnClickListener
            when (step) {
                Step.PROVIDER -> {
                    if (presets.getOrNull(provider.selectedItemPosition)?.supportsPassword == false) {
                        showStatus(getString(R.string.hint_provider_outlook))
                    } else showStep(Step.BASIC)
                    return@setOnClickListener
                }
                Step.BASIC -> if (provider.selectedItemPosition == presets.size) {
                    showStep(Step.INCOMING)
                    return@setOnClickListener
                }
                Step.INCOMING -> {
                    showStep(Step.OUTGOING)
                    return@setOnClickListener
                }
                Step.REVIEW -> if (review == Review.READY) {
                    commitChecked()
                    return@setOnClickListener
                }
                else -> Unit
            }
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
            val prior = initialAccount
            if (editingId != null && (prior == null || !account.email.equals(prior.email, true) ||
                    !account.imapHost.equals(prior.imapHost, true) ||
                    account.imapPort != prior.imapPort || account.imapSsl != prior.imapSsl ||
                    account.imapUsername != prior.imapUsername)) {
                showStatus(getString(R.string.setup_new_account_for_changed_mailbox))
                return@setOnClickListener
            }
            if (step != Step.REVIEW) entryStep = step
            validateConnection(account)
        }
        // Display the wizard immediately, but do not admit edits or test/save
        // until the encrypted store has been read on IO. A previous successful
        // save can be discovered by its retained new-account ID.
        val restoredReady = savedInstanceState?.getBoolean("setupReady") == true
        val restored = if (restoredReady) savedInstanceState?.getString("setupStep")?.let {
            runCatching { Step.valueOf(it) }.getOrNull()
        } else null
        showStep(restored?.takeUnless { it == Step.REVIEW } ?: Step.PROVIDER)
        controls.forEach { it.isEnabled = false }
        showStatus(getString(R.string.setup_ux_loading))
        lifecycleScope.launch {
            val initial = try {
                loadAccount(editingId ?: newAccountId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                unavailable = true
                showStep(Step.PROVIDER)
                showStatus(getString(R.string.account_store_unavailable))
                return@launch
            }
            if (isFinishing || isDestroyed) return@launch
            if (editingId == null && initial != null) {
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) finishSaved(initial)
                else savedToOpen = initial
                return@launch
            }
            if (editingId != null && initial == null) {
                unavailable = true
                showStep(Step.PROVIDER)
                showStatus(getString(R.string.inbox_account_removed))
                return@launch
            }
            initialAccount = initial
            initial?.let { a ->
                // Android restores ordinary fields separately. On a recreated
                // ready form, leave those values intact; password was explicitly
                // excluded and may only be prefilled from the saved account.
                password.setText(a.password)
                if (!restoredReady) {
                    displayName.setText(a.displayName)
                    senderName.setText(a.senderName)
                    email.setText(a.email)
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
            }
            if (restoredReady) {
                val position = savedInstanceState?.getInt("setupProvider", 0) ?: 0
                if (position in 0..presets.size) provider.setSelection(position)
            }
            setupReady = true
            controls.forEach { it.isEnabled = true }
            showStep(restored?.takeUnless { it == Step.REVIEW } ?: Step.PROVIDER)
        }
    }

    private fun showStep(target: Step, moveFocus: Boolean = true) {
        step = target
        statusRevision++
        status.text = ""
        status.visibility = View.GONE
        findViewById<View>(R.id.setupProviderPage).visibility = if (target == Step.PROVIDER) View.VISIBLE else View.GONE
        findViewById<ScrollView>(R.id.setupFormScroll).visibility = if (target == Step.PROVIDER) View.GONE else View.VISIBLE
        findViewById<View>(R.id.setupBasicPage).visibility = if (target == Step.BASIC) View.VISIBLE else View.GONE
        serverSection.visibility = if (target == Step.INCOMING || target == Step.OUTGOING) View.VISIBLE else View.GONE
        findViewById<View>(R.id.setupIncomingPage).visibility = if (target == Step.INCOMING) View.VISIBLE else View.GONE
        findViewById<View>(R.id.setupOutgoingPage).visibility = if (target == Step.OUTGOING) View.VISIBLE else View.GONE
        findViewById<View>(R.id.setupReviewPage).visibility = if (target == Step.REVIEW) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.setupTitle).setText(when (target) {
            Step.INCOMING, Step.OUTGOING -> R.string.setup_ux_server_title
            Step.REVIEW -> R.string.setup_ux_test_title
            else -> if (editingId != null) R.string.setup_ux_edit_title else R.string.setup_ux_add_title
        })
        val subtitle = findViewById<TextView>(R.id.setupSubtitle)
        if (target == Step.REVIEW) subtitle.text = findViewById<EditText>(R.id.displayName).text.toString()
            .trim().ifBlank { findViewById<EditText>(R.id.email).text.toString().trim() }
        else subtitle.setText(when (target) {
            Step.PROVIDER -> R.string.setup_ux_choose
            Step.BASIC -> R.string.setup_ux_basic
            Step.INCOMING -> R.string.setup_ux_incoming
            else -> R.string.setup_ux_outgoing
        })
        updateActions()
        if (target == Step.PROVIDER) {
            val position = provider.selectedItemPosition.coerceAtLeast(0)
            applyProviderUi(position)
            providerList.setSelection(position)
        }
        if (!moveFocus) return
        val focus = when (target) {
            Step.PROVIDER -> providerList
            Step.BASIC -> findViewById<View>(R.id.displayName)
            Step.INCOMING -> findViewById<View>(R.id.imapHost)
            Step.OUTGOING -> findViewById<View>(R.id.smtpHost)
            Step.REVIEW -> if (next.isEnabled) next else back
        }
        focus.requestFocus()
        // Avoid carrying an off-screen scroll position between different forms.
        findViewById<ScrollView>(R.id.setupFormScroll).scrollTo(0, 0)
    }

    private fun updateActions() {
        val waiting = step == Step.REVIEW && (review == Review.TESTING || review == Review.SAVING)
        val left = if (!setupReady || step == Step.REVIEW && review == Review.TESTING) R.string.setup_ux_cancel else R.string.soft_back
        val right = when (step) {
            Step.PROVIDER, Step.INCOMING -> R.string.setup_ux_next
            Step.BASIC -> if (provider.selectedItemPosition == presets.size) R.string.setup_ux_next else R.string.setup_ux_test
            Step.OUTGOING -> R.string.setup_ux_test
            Step.REVIEW -> if (review == Review.READY) R.string.learn_save else R.string.learn_soft_retry
        }
        val physical = SoftKeys.resolve(this) != null
        next.setText(right)
        back.setText(left)
        next.isEnabled = !waiting && !unavailable && setupReady
        back.isEnabled = !committing
        next.visibility = if (waiting || (physical && step != Step.REVIEW)) View.GONE else View.VISIBLE
        back.visibility = if (committing || (physical && step != Step.REVIEW)) View.GONE else View.VISIBLE
        setSoftKeys(
            if (committing || step == Step.PROVIDER) null else getString(left),
            if (committing || step == Step.PROVIDER) null else ({ goBack() }),
            if (waiting || unavailable || !setupReady) null else getString(right),
            if (waiting || unavailable || !setupReady) null else ({ next.performClick() })
        )
    }

    private fun cancelCheck() {
        attempt++
        validation?.cancel()
        validation = null
        checked = null
        controls.forEach { it.isEnabled = true }
        showStep(entryStep)
    }

    private fun goBack() {
        if (committing) return
        if (!setupReady) { finish(); return }
        when (step) {
            Step.PROVIDER -> finish()
            Step.BASIC -> showStep(Step.PROVIDER)
            Step.INCOMING -> showStep(Step.BASIC)
            Step.OUTGOING -> showStep(Step.INCOMING)
            Step.REVIEW -> cancelCheck()
        }
    }

    override fun onBackPressed() = goBack()

    private fun validPort(value: String): Int? = value.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("newAccountId", newAccountId)
        outState.putBoolean("setupReady", setupReady)
        outState.putInt("setupProvider", provider.selectedItemPosition)
        outState.putString("setupStep", (if (step == Step.REVIEW) entryStep else step).name)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        savedToOpen?.let(::finishSaved)
        if (!isFinishing && ::next.isInitialized) updateActions()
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
            cancelCheck()
            if (!isFinishing) showStatus(getString(R.string.setup_validation_interrupted))
        }
        super.onPause()
    }

    private fun applyProviderUi(position: Int) {
        val preset = presets.getOrNull(position)
        providerList.setItemChecked(position, true)
        providerHint.setText(preset?.hintRes ?: R.string.setup_custom_auth_note)
    }

    private suspend fun runConnectionChecks(account: MailAccount): Pair<Int, ConnectionFailure>? {
        val tests = listOf(
            Triple(R.string.setup_stage_incoming, incomingResult, { ImapService(account).testConnection(); Unit }),
            Triple(R.string.setup_stage_outgoing, outgoingResult, { SmtpService(account).testConnection(); Unit })
        )
        for ((stage, field, test) in tests) {
            field.setText(R.string.setup_ux_checking)
            try {
                withContext(Dispatchers.IO) { test() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return stage to ConnectionFailure.from(e)
            }
            field.setText(R.string.setup_ux_connected)
        }
        return null
    }

    private fun validateConnection(account: MailAccount) {
        val token = ++attempt
        checked = null
        review = Review.TESTING
        showStep(Step.REVIEW)
        controls.forEach { it.isEnabled = false }
        incomingResult.setText(R.string.setup_ux_checking)
        outgoingResult.setText(R.string.setup_ux_waiting)
        showStatus(getString(R.string.setup_testing))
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
            if (snapshot(account.id) != account) {
                showStep(entryStep)
                showStatus(getString(R.string.setup_details_changed))
                return@launch
            }
            if (error == null) {
                checked = account
                review = Review.READY
                incomingResult.setText(R.string.setup_ux_connected)
                outgoingResult.setText(R.string.setup_ux_connected)
                showStep(Step.REVIEW)
                showStatus(getString(R.string.setup_ux_ready))
            } else {
                review = Review.FAILED
                val incoming = error.first == R.string.setup_stage_incoming
                incomingResult.setText(if (incoming) R.string.setup_ux_failed else R.string.setup_ux_connected)
                outgoingResult.setText(if (incoming) R.string.setup_ux_not_checked else R.string.setup_ux_failed)
                val tip = when (error.second) {
                    ConnectionFailure.SIGN_IN -> R.string.setup_sign_in_failure
                    ConnectionFailure.SECURITY -> R.string.setup_secure_failure
                    ConnectionFailure.NETWORK -> R.string.setup_network_failure
                    ConnectionFailure.INBOX -> R.string.setup_inbox_failure
                    ConnectionFailure.SERVER -> R.string.setup_server_failure
                }
                showStep(Step.REVIEW)
                showStatus(getString(R.string.setup_stage_failure_fmt, getString(error.first), getString(tip)))
            }
        }
        validation?.start()
    }

    private fun commitChecked() {
        val account = checked ?: return
        if (snapshot(account.id) != account) {
            checked = null
            showStep(entryStep)
            showStatus(getString(R.string.setup_details_changed))
            return
        }
        checked = null
        val token = ++attempt
        committing = true
        review = Review.SAVING
        showStep(Step.REVIEW)
        controls.forEach { it.isEnabled = false }
        showStatus(getString(R.string.setup_saving))
        validation = lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val saved = try {
                commitAccount(account, initialAccount)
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
                showStep(entryStep)
                showStatus(getString(if (saved == false) R.string.setup_details_changed else R.string.setup_store_failure))
                return@launch
            }
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) finishSaved(account)
            else savedToOpen = account
        }
        validation?.start()
    }

    private fun showStatus(text: String, invalidField: EditText? = null) {
        if (invalidField != null) {
            val target = when (invalidField.id) {
                R.id.imapHost, R.id.imapPort, R.id.imapUsername -> Step.INCOMING
                R.id.smtpHost, R.id.smtpPort, R.id.smtpUsername -> Step.OUTGOING
                else -> Step.BASIC
            }
            if (step != target) showStep(target, moveFocus = false)
        }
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
