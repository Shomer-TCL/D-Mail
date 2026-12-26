package com.shomer.email.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.Toast
import androidx.appcompat.app.AppCompatDelegate
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.shomer.email.FlavorConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.shomer.email.R
import com.shomer.email.dpad.pageStep
import com.shomer.email.Settings
import com.shomer.email.input.SoftKeys
import com.shomer.email.notify.Notifier
import com.shomer.email.notify.MailCheckStatus
import com.shomer.email.security.AccountStore

class SettingsActivity : SoftKeyActivity() {

    override val okClicksOnRelease = true

    // up/down: the next setting if it's near, else the page scrolls a fixed step
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (findViewById<ViewGroup>(R.id.settingsScroll)?.pageStep(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    private val pageSizes = listOf(25, 50, 100, 200)
    // -1 = refresh on open only when stale (>15 min); 0 = off; 1440 = daily.
    private val refreshMinutes = listOf(0, -1, 1, 5, 15, 30, 60, 1440)
    private val prefetchCounts = listOf(0, 10, 25)
    private val textScales = listOf(0.7f, 0.85f, 1f, 1.15f, 1.3f, 1.5f)
    private val viewModes = listOf("text", "textimg", "html")
    private val readBgs = listOf(
        "default", "#FFFFFF", "#F5EFE0", "#EEEEEE", "#E7F2E7",
        "#000000", "#1E1E1E", "#101828"
    )
    private val readFonts = listOf("sans", "serif", "mono")
    private val themes = listOf("system", "light", "dark")
    private val softkeyModes = listOf("off", "auto", "custom")
    private val notifyModes = listOf("off", "all", "selected")
    private val notifyDeliveryModes = listOf("polling", "push")
    private val notifyPollIntervals = listOf(15, 30, 60)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        // Shomer: label the left soft key so the bar shows on this screen too.
        setSoftKeys(getString(R.string.soft_back), { finish() })

        bindSpinner(
            R.id.themeSpinner,
            listOf(
                getString(R.string.settings_theme_system),
                getString(R.string.settings_theme_light),
                getString(R.string.settings_theme_dark)
            ),
            themes.indexOf(Settings.theme(this)).coerceAtLeast(0)
        ) {
            if (themes[it] != Settings.theme(this)) {
                Settings.setTheme(this, themes[it])
                AppCompatDelegate.setDefaultNightMode(Settings.nightMode(this))
            }
        }

        bindSpinner(
            R.id.textSizeSpinner,
            listOf(
                getString(R.string.settings_text_xsmall),
                getString(R.string.settings_text_small),
                getString(R.string.settings_text_default),
                getString(R.string.settings_text_large),
                getString(R.string.settings_text_xlarge),
                getString(R.string.settings_text_xxlarge)
            ),
            textScales.indexOf(Settings.textScale(this)).coerceAtLeast(0)
        ) {
            if (textScales[it] != Settings.textScale(this)) {
                Settings.setTextScale(this, textScales[it])
                recreate() // other screens pick it up when reopened
            }
        }

        bindSpinner(
            R.id.sortSpinner,
            listOf(getString(R.string.settings_sort_date), getString(R.string.settings_sort_unread)),
            if (Settings.sortUnreadFirst(this)) 1 else 0
        ) { Settings.setSortUnreadFirst(this, it == 1) }

        val unreadPeriods = com.shomer.email.mail.UnreadCountPeriod.choices
        bindSpinner(
            R.id.unreadCountPeriodSpinner,
            unreadPeriods.map { if (it == 0) getString(R.string.unread_count_all_time)
                else getString(R.string.unread_count_days, it) },
            unreadPeriods.indexOf(Settings.unreadCountDays(this)).coerceAtLeast(0)
        ) { Settings.setUnreadCountDays(this, unreadPeriods[it]) }

        bindSpinner(
            R.id.pageSizeSpinner,
            pageSizes.map { it.toString() },
            pageSizes.indexOf(Settings.pageSize(this)).coerceAtLeast(0)
        ) { Settings.setPageSize(this, pageSizes[it]) }

        bindSpinner(
            R.id.readBgSpinner,
            listOf(
                getString(R.string.bg_default), getString(R.string.bg_white),
                getString(R.string.bg_cream), getString(R.string.bg_gray),
                getString(R.string.bg_mint), getString(R.string.bg_black),
                getString(R.string.bg_dgray), getString(R.string.bg_navy)
            ),
            readBgs.indexOf(Settings.readBg(this)).coerceAtLeast(0)
        ) { Settings.setReadBg(this, readBgs[it]) }

        bindSpinner(
            R.id.readFontSpinner,
            listOf(
                getString(R.string.font_sans), getString(R.string.font_serif),
                getString(R.string.font_mono)
            ),
            readFonts.indexOf(Settings.readFont(this)).coerceAtLeast(0)
        ) { Settings.setReadFont(this, readFonts[it]) }

        bindSpinner(
            R.id.autoRefreshSpinner,
            refreshMinutes.map {
                when (it) {
                    0 -> getString(R.string.settings_off)
                    -1 -> getString(R.string.settings_refresh_on_open)
                    1440 -> getString(R.string.settings_refresh_daily)
                    60 -> getString(R.string.settings_refresh_hourly)
                    else -> getString(R.string.settings_minutes, it)
                }
            },
            refreshMinutes.indexOf(Settings.autoRefreshMinutes(this)).coerceAtLeast(0)
        ) { Settings.setAutoRefreshMinutes(this, refreshMinutes[it]) }

        bindSpinner(
            R.id.linksSpinner,
            listOf(getString(R.string.settings_links_show), getString(R.string.settings_links_hide)),
            if (Settings.showLinks(this)) 0 else 1
        ) { Settings.setShowLinks(this, it == 0) }

        if (FlavorConfig.IMAGES) {
            findViewById<View>(R.id.viewModeLabel).visibility = View.VISIBLE
            findViewById<View>(R.id.viewModeSpinner).visibility = View.VISIBLE
            bindSpinner(
                R.id.viewModeSpinner,
                listOf(
                    getString(R.string.view_text),
                    getString(R.string.view_textimg),
                    getString(R.string.view_html)
                ),
                viewModes.indexOf(Settings.viewMode(this)).coerceAtLeast(0)
            ) { Settings.setViewMode(this, viewModes[it]) }

        }

        bindSpinner(
            R.id.tapContactsSpinner,
            listOf(getString(R.string.settings_on), getString(R.string.settings_off_label)),
            if (Settings.tapContacts(this)) 0 else 1
        ) { Settings.setTapContacts(this, it == 0) }

        bindSpinner(
            R.id.notifySpinner,
            listOf(
                getString(R.string.settings_notify_off),
                getString(R.string.settings_notify_all),
                getString(R.string.settings_notify_selected)
            ),
            notifyModes.indexOf(Settings.notifyMode(this)).coerceAtLeast(0)
        ) {
            val mode = notifyModes[it]
            val changed = mode != Settings.notifyMode(this)
            if (changed) {
                Notifier.updatePolicy(this) { Settings.setNotifyMode(this, mode) }
                Notifier.applyDeliverySettings(this, fromVisibleUi = true)
                if (mode != "off") requestNotifyPermission()
            }
            updateNotificationControls()
        }
        bindSpinner(
            R.id.notifyDeliverySpinner,
            listOf(getString(R.string.settings_notify_polling), getString(R.string.settings_notify_push)),
            notifyDeliveryModes.indexOf(Settings.notifyDeliveryMode(this)).coerceAtLeast(0)
        ) {
            val delivery = notifyDeliveryModes[it]
            if (delivery != Settings.notifyDeliveryMode(this)) {
                Settings.setNotifyDeliveryMode(this, delivery)
                Notifier.applyDeliverySettings(this, fromVisibleUi = true)
            }
        }
        bindSpinner(
            R.id.notifyPollSpinner,
            notifyPollIntervals.map { getString(R.string.settings_minutes, it) },
            notifyPollIntervals.indexOf(Settings.notifyPollMinutes(this)).coerceAtLeast(0)
        ) {
            val minutes = notifyPollIntervals[it]
            if (minutes != Settings.notifyPollMinutes(this)) {
                Settings.setNotifyPollMinutes(this, minutes)
                Notifier.applyDeliverySettings(this, fromVisibleUi = true)
            }
        }
        findViewById<View>(R.id.notifyAccountsButton).setOnClickListener { pickNotifyAccounts() }
        findViewById<View>(R.id.notifyStatusButton).setOnClickListener { showMailCheckStatus() }
        findViewById<View>(R.id.notifySystemButton).setOnClickListener {
            if (Build.VERSION.SDK_INT >= 26) {
                startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
            } else {
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:$packageName")))
            }
        }
        updateNotificationControls()

        bindSpinner(
            R.id.notifyContentSpinner,
            listOf(getString(R.string.settings_notify_show), getString(R.string.settings_notify_hide)),
            if (Settings.notifyShowHeader(this)) 0 else 1
        ) {
            if (Settings.notifyShowHeader(this) != (it == 0))
                Notifier.updatePolicy(this) { Settings.setNotifyShowHeader(this, it == 0) }
        }

        bindSoftkeyMode()
        findViewById<View>(R.id.relearnSoftkeysButton).setOnClickListener {
            configureSoftkeys.launch(Intent(this, SoftKeyLearnActivity::class.java))
        }

        bindSpinner(
            R.id.prefetchSpinner,
            prefetchCounts.map { if (it == 0) getString(R.string.settings_off) else getString(R.string.settings_newest, it) },
            prefetchCounts.indexOf(Settings.prefetchBodies(this)).coerceAtLeast(0)
        ) { Settings.setPrefetchBodies(this, prefetchCounts[it]) }

        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "?"
        findViewById<android.widget.TextView>(R.id.versionText).text =
            getString(R.string.version_fmt, version)

        findViewById<android.widget.Button>(R.id.keyInfoButton).setOnClickListener { openKeyInfo() }
        updateKeyInfoVisibility()
        findViewById<android.widget.Button>(R.id.signatureButton).setOnClickListener { pickSignatureAccount() }
    }

    private fun accountListOrWarn() = runCatching { AccountStore.list(this) }.getOrElse {
        Toast.makeText(this, R.string.account_store_unavailable, Toast.LENGTH_LONG).show()
        null
    }

    /** Signatures: choose the account (if more than one), then edit its text. */
    private fun pickSignatureAccount() {
        val accounts = accountListOrWarn() ?: return
        when (accounts.size) {
            0 -> Toast.makeText(this, R.string.signature_no_account, Toast.LENGTH_SHORT).show()
            1 -> editSignature(accounts[0].id, accounts[0].email)
            else -> AlertDialog.Builder(this)
                .setTitle(R.string.signature_pick_account)
                .setItems(accounts.map { it.email }.toTypedArray()) { _, i ->
                    editSignature(accounts[i].id, accounts[i].email)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .showWithSoftKeys()
        }
    }

    private fun editSignature(accountId: String, email: String) {
        val field = android.widget.EditText(this).apply {
            minLines = 3
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setText(Settings.signature(this@SettingsActivity, accountId))
            setSelection(text.length)
            hint = getString(R.string.signature_hint)
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.signature_title_fmt, email))
            .setView(field)
            .setPositiveButton(R.string.signature_save) { _, _ ->
                Settings.setSignature(this, accountId, field.text.toString().trimEnd())
                Toast.makeText(this, R.string.signature_saved, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
        field.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        updateKeyInfoVisibility() // appears once custom keys have been learned
        updateNotificationControls()
        Notifier.applyDeliverySettings(this, fromVisibleUi = true)
    }

    private fun showMailCheckStatus() {
        val accounts = accountListOrWarn() ?: return
        val available = Notifier.canPost(this)
        val selectedDelivery = getString(
            if (Settings.notifyDeliveryMode(this) == "push") R.string.mailcheck_delivery_push
            else R.string.mailcheck_delivery_polling, Settings.notifyPollMinutes(this))
        val deliverySummary = if (Settings.notifyMode(this) == "off")
            getString(R.string.mailcheck_delivery_disabled, selectedDelivery) else selectedDelivery
        val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        val rows = accounts.map { account ->
            val entry = MailCheckStatus.read(this, account.id)
            val result = entry.visible(Settings.accountNotifiable(this, account.id), available)
            val lastSuccess = if (entry.lastSuccess > 0)
                getString(R.string.mailcheck_last_success, date.format(java.util.Date(entry.lastSuccess)))
            else getString(R.string.mailcheck_no_success)
            buildString {
                append(account.email).append('\n').append(getString(result.label)).append('\n').append(lastSuccess)
                if (entry.lastAttempt > 0 && entry.lastAttempt != entry.lastSuccess) {
                    append('\n').append(getString(R.string.mailcheck_last_attempt,
                        date.format(java.util.Date(entry.lastAttempt))))
                }
            }
        }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.mailcheck_title)
            .setPositiveButton(android.R.string.ok, null)
        if (rows.isEmpty()) dialog.setMessage(deliverySummary + "\n\n" + getString(R.string.mailcheck_no_accounts))
        else dialog.setItems((listOf(deliverySummary) + rows).toTypedArray(), null)
        dialog.showWithSoftKeys()
    }

    private fun updateNotificationControls() {
        val mode = Settings.notifyMode(this)
        findViewById<View>(R.id.notifyAccountsButton).visibility =
            if (mode == "selected") View.VISIBLE else View.GONE
        findViewById<View>(R.id.notifySystemButton).visibility =
            if (mode != "off" && !Notifier.canPost(this)) View.VISIBLE else View.GONE
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 77) {
            updateNotificationControls()
            Notifier.applyDeliverySettings(this, fromVisibleUi = true)
        }
    }

    /** The report entry only exists after custom soft keys are set up. */
    private fun updateKeyInfoVisibility() {
        val visible = SoftKeys.customCodes(this) != null
        findViewById<android.widget.Button>(R.id.keyInfoButton).visibility =
            if (visible) View.VISIBLE else View.GONE
        findViewById<android.view.View>(R.id.keyInfoNote).visibility =
            if (visible) View.VISIBLE else View.GONE
    }

    /** Multi-choice picker for which accounts should notify. */
    private fun pickNotifyAccounts() {
        val accounts = accountListOrWarn() ?: return
        if (accounts.isEmpty()) return
        val names = accounts.map { it.email }.toTypedArray()
        val selected = Settings.notifyAccountIds(this).toMutableSet()
        val checks = BooleanArray(accounts.size) { accounts[it].id in selected }
        AlertDialog.Builder(this)
            .setTitle(R.string.notify_pick_title)
            .setMultiChoiceItems(names, checks) { _, i, checked ->
                if (checked) selected.add(accounts[i].id) else selected.remove(accounts[i].id)
            }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                Notifier.updatePolicy(this) { Settings.setNotifyAccountIds(this, selected) }
                Notifier.applyDeliverySettings(this, fromVisibleUi = true)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
    }

    private fun requestNotifyPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 77)
        }
    }

    private val configureSoftkeys = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { bindSoftkeyMode() }

    private fun bindSoftkeyMode() {
        bindSpinner(
            R.id.softkeySpinner,
            listOf(getString(R.string.settings_softkeys_off), getString(R.string.settings_softkeys_auto),
                getString(R.string.settings_softkeys_custom)),
            softkeyModes.indexOf(SoftKeys.mode(this)).coerceAtLeast(0)
        ) {
            val m = softkeyModes[it]
            if (m == SoftKeys.mode(this)) return@bindSpinner
            if (m == "custom" && SoftKeys.customCodes(this) == null) {
                val saved = softkeyModes.indexOf(SoftKeys.mode(this)).coerceAtLeast(0)
                findViewById<Spinner>(R.id.softkeySpinner).setSelection(saved, false)
                configureSoftkeys.launch(Intent(this, SoftKeyLearnActivity::class.java))
            } else {
                SoftKeys.setMode(this, m)
            }
        }
    }

    private fun openKeyInfo() {
        startActivity(Intent(this, KeyInfoActivity::class.java))
    }

    private fun bindSpinner(id: Int, labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val spinner = findViewById<Spinner>(id)
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = adapter
        spinner.setSelection(selected, false)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, idL: Long) {
                onPick(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }
}
