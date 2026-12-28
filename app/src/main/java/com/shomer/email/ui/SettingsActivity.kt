package com.shomer.email.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.Toast
import android.widget.ScrollView
import android.widget.TextView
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
import com.shomer.email.security.AccountDirectory
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException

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
    private val viewModes = listOf("text", "textimg", "html", "auto")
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

    private data class Category(val menu: Int, val body: Int, val title: Int)
    private val categories = listOf(
        Category(R.id.settingsCatAppearance, R.id.settingsAppearance, R.string.ux_settings_appearance),
        Category(R.id.settingsCatSync, R.id.settingsSync, R.string.ux_settings_sync),
        Category(R.id.settingsCatNotifications, R.id.settingsNotifications, R.string.ux_settings_notifications),
        Category(R.id.settingsCatAccounts, R.id.settingsAccounts, R.string.ux_settings_accounts),
        Category(R.id.settingsCatKeypad, R.id.settingsKeypad, R.string.ux_settings_keypad),
        Category(R.id.settingsCatIdentity, R.id.settingsIdentity, R.string.ux_settings_identity)
    )
    private var activeCategory: Int = 0
    private var lastCategory = R.id.settingsCatAppearance
    private var imageModePrompt = false
    private var accountPickerJob: Job? = null
    private var notificationPolicyJob: Job? = null

    /** One category at a time. Hidden groups keep their IDs and state, but
     * cannot take focus or key input. Back restores the exact category row. */
    private fun showCategory(menuId: Int, focusedId: Int = View.NO_ID, scrollY: Int = 0) {
        val cat = categories.firstOrNull { it.menu == menuId }
        activeCategory = cat?.menu ?: 0
        val menu = findViewById<View>(R.id.settingsCategoryMenu)
        menu.visibility = if (cat == null) View.VISIBLE else View.GONE
        categories.forEach {
            findViewById<View>(it.body).visibility = if (it == cat) View.VISIBLE else View.GONE
        }
        findViewById<TextView>(R.id.settingsHeader).setText(cat?.title ?: R.string.settings_title)
        setSoftKeys(getString(R.string.soft_back), { navigateBack() })
        setCenterHint(getString(if (cat == null) R.string.ux_open else R.string.ux_choose))
        val scroll = findViewById<ScrollView>(R.id.settingsScroll)
        val target = if (cat == null) findViewById<View>(lastCategory) else {
            lastCategory = cat.menu
            val group = findViewById<ViewGroup>(cat.body)
            val requested = if (focusedId != View.NO_ID) group.findViewById<View>(focusedId) else null
            requested?.takeIf { it.visibility == View.VISIBLE && it.isFocusable } ?: firstControl(group)
        }
        target?.requestFocus()
        scroll.post {
            if (activeCategory == (cat?.menu ?: 0)) {
                target?.requestFocus()
                if (scrollY > 0) scroll.scrollTo(0, scrollY)
                else if (target != null) target.requestRectangleOnScreen(android.graphics.Rect(0, 0, target.width, target.height), false)
            }
        }
    }

    private fun firstControl(group: ViewGroup): View? {
        val focusables = ArrayList<View>()
        group.addFocusables(focusables, View.FOCUS_DOWN)
        return focusables.firstOrNull { it !== group && it.visibility == View.VISIBLE && it.isFocusable && it.isEnabled }
    }

    private fun navigateBack() {
        if (activeCategory != 0) showCategory(0) else finish()
    }

    @Deprecated("Kept for supported Android 11 hardware Back")
    override fun onBackPressed() = navigateBack()

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("category", activeCategory)
        outState.putInt("lastCategory", lastCategory)
        outState.putInt("settingsFocus", currentFocus?.id ?: View.NO_ID)
        outState.putInt("settingsScroll", findViewById<ScrollView>(R.id.settingsScroll).scrollY)
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        categories.forEach { c -> findViewById<View>(c.menu).setOnClickListener { showCategory(c.menu) } }
        lastCategory = savedInstanceState?.getInt("lastCategory", R.id.settingsCatAppearance) ?: R.id.settingsCatAppearance
        findViewById<View>(R.id.settingsManageAccounts).setOnClickListener {
            startActivity(Intent(this, AccountsActivity::class.java))
        }
        findViewById<View>(R.id.settingsAddAccount).setOnClickListener {
            startActivity(Intent(this, SetupActivity::class.java))
        }
        findViewById<View>(R.id.settingsKeyGuide).setOnClickListener {
            AlertDialog.Builder(this).setTitle(R.string.ux_key_guide).setMessage(R.string.ux_key_guide_text)
                .setPositiveButton(android.R.string.ok, null).showWithSoftKeys()
        }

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
        ) {
            val minutes = refreshMinutes[it]
            if (minutes != Settings.autoRefreshMinutes(this)) {
                Settings.setAutoRefreshMinutes(this, minutes)
                com.shomer.email.mail.AutoRefreshScheduler.configure(this)
            }
        }

        bindSpinner(
            R.id.linksSpinner,
            listOf(getString(R.string.settings_links_show), getString(R.string.settings_links_hide)),
            if (Settings.showLinks(this)) 0 else 1
        ) { Settings.setShowLinks(this, it == 0) }

        if (FlavorConfig.IMAGES) {
            findViewById<View>(R.id.viewModeLabel).visibility = View.VISIBLE
            findViewById<View>(R.id.viewModeSpinner).visibility = View.VISIBLE
            (findViewById<View>(R.id.viewModeSpinner).parent as View).visibility = View.VISIBLE
            bindSpinner(
                R.id.viewModeSpinner,
                listOf(
                    getString(R.string.reader_mode_text),
                    getString(R.string.reader_mode_manual),
                    getString(R.string.reader_mode_embedded),
                    getString(R.string.reader_mode_auto)
                ),
                viewModes.indexOf(Settings.viewMode(this)).coerceAtLeast(0)
            ) { selected -> chooseImageMode(viewModes[selected]) }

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
                changeNotificationPolicy(
                    change = { context -> Settings.setNotifyMode(context, mode) },
                    permission = mode != "off"
                )
            } else updateNotificationControls()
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
                changeNotificationPolicy(change = { context -> Settings.setNotifyShowHeader(context, it == 0) })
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

        bindSpinner(
            R.id.threadedSpinner, listOf(getString(R.string.settings_off_label), getString(R.string.settings_on)),
            if (Settings.threaded(this)) 1 else 0
        ) { Settings.setThreaded(this, it == 1) }

        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "?"
        findViewById<android.widget.TextView>(R.id.versionText).text =
            getString(R.string.version_fmt, version)

        findViewById<android.widget.Button>(R.id.keyInfoButton).setOnClickListener { openKeyInfo() }
        updateKeyInfoVisibility()
        findViewById<android.widget.Button>(R.id.signatureButton).setOnClickListener { pickSignatureAccount() }
        showCategory(savedInstanceState?.getInt("category") ?: 0,
            savedInstanceState?.getInt("settingsFocus") ?: View.NO_ID,
            savedInstanceState?.getInt("settingsScroll") ?: 0)
    }

    private fun chooseImageMode(value: String) {
        val previous = Settings.viewMode(this)
        if (value == previous || imageModePrompt) return
        if (value != "auto") {
            Settings.setViewMode(this, value)
            return
        }
        // Selecting the new remote-auto option is deliberate consent. No
        // automatic migration of a previously saved text/textimg/html mode.
        imageModePrompt = true
        val spinner = findViewById<Spinner>(R.id.viewModeSpinner)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.ux_auto_images_title)
            .setMessage(R.string.ux_auto_images_privacy)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.ux_auto_images_enable) { _, _ -> Settings.setViewMode(this, "auto") }
            .create()
        dialog.setOnDismissListener {
            spinner.setSelection(viewModes.indexOf(Settings.viewMode(this)).coerceAtLeast(0), false)
            imageModePrompt = false
            spinner.requestFocus()
        }
        dialog.show()
        // Explicit opt-in: Cancel stays focused; use complete, matching
        // physical softkeys rather than a broad right-confirm rule.
        dialog.wireExplicitConfirmationKeys(focusPositive = false)
    }

    private fun withAccountSummaries(block: (List<AccountDirectory.Summary>) -> Unit) {
        accountPickerJob?.cancel()
        val category = activeCategory
        accountPickerJob = lifecycleScope.launch {
            val roster = try { AccountDirectory.get(applicationContext).load() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (!isFinishing && category == activeCategory)
                    Toast.makeText(this@SettingsActivity, R.string.account_store_unavailable, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (!isFinishing && category == activeCategory &&
                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) block(roster.summaries)
        }
    }

    /** Only a worker may decrypt the account roster or wait on notification policy. */
    private fun changeNotificationPolicy(change: (android.content.Context) -> Unit, permission: Boolean = false) {
        if (notificationPolicyJob?.isActive == true) return
        val mode = findViewById<Spinner>(R.id.notifySpinner)
        val preview = findViewById<Spinner>(R.id.notifyContentSpinner)
        val accounts = findViewById<View>(R.id.notifyAccountsButton)
        listOf(mode, preview, accounts).forEach { it.isEnabled = false }
        notificationPolicyJob = lifecycleScope.launch {
            val ctx = applicationContext
            val success = try {
                withContext(Dispatchers.IO) { Notifier.updatePolicy(ctx) { change(ctx) } }
                true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            finally { listOf(mode, preview, accounts).forEach { it.isEnabled = true } }
            if (!success && !isFinishing) {
                mode.setSelection(notifyModes.indexOf(Settings.notifyMode(this@SettingsActivity)).coerceAtLeast(0), false)
                preview.setSelection(if (Settings.notifyShowHeader(this@SettingsActivity)) 0 else 1, false)
                Toast.makeText(this@SettingsActivity, R.string.account_store_unavailable, Toast.LENGTH_SHORT).show()
            } else if (!isFinishing) {
                Notifier.applyDeliverySettings(this@SettingsActivity, fromVisibleUi = true)
                if (permission && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
                    requestNotifyPermission()
            }
            updateNotificationControls()
        }
    }

    /** Signatures: choose the account (if more than one), then edit its text. */
    private fun pickSignatureAccount() = withAccountSummaries { accounts ->
        when (accounts.size) {
            0 -> Toast.makeText(this, R.string.signature_no_account, Toast.LENGTH_SHORT).show()
            1 -> editSignature(accounts[0].id, accounts[0].email, accounts[0].revision)
            else -> AlertDialog.Builder(this)
                .setTitle(R.string.signature_pick_account)
                .setItems(accounts.map { it.email }.toTypedArray()) { _, i ->
                    editSignature(accounts[i].id, accounts[i].email, accounts[i].revision)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .showWithSoftKeys()
        }
    }

    private fun editSignature(accountId: String, email: String, revision: String) {
        val field = android.widget.EditText(this).apply {
            minLines = 3
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setText(Settings.signature(this@SettingsActivity, accountId))
            setSelection(text.length)
            hint = getString(R.string.signature_hint)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.signature_title_fmt, email))
            .setView(field)
            .setPositiveButton(R.string.signature_save) { _, _ ->
                if (AccountDirectory.get(this).current()?.entry(accountId)?.revision == revision) {
                    Settings.setSignature(this, accountId, field.text.toString().trimEnd())
                    Toast.makeText(this, R.string.signature_saved, Toast.LENGTH_SHORT).show()
                } else Toast.makeText(this, R.string.inbox_account_removed, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.show()
        dialog.wireExplicitConfirmationKeys(focusPositive = true)
        field.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        updateKeyInfoVisibility() // appears once custom keys have been learned
        updateNotificationControls()
        Notifier.applyDeliverySettings(this, fromVisibleUi = true)
    }

    private fun showMailCheckStatus() = withAccountSummaries { accounts ->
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
    private fun pickNotifyAccounts() = withAccountSummaries { accounts ->
        if (accounts.isEmpty()) return@withAccountSummaries
        val names = accounts.map { it.email }.toTypedArray()
        val selected = Settings.notifyAccountIds(this).toMutableSet()
        val checks = BooleanArray(accounts.size) { accounts[it].id in selected }
        AlertDialog.Builder(this)
            .setTitle(R.string.notify_pick_title)
            .setMultiChoiceItems(names, checks) { _, i, checked ->
                if (checked) selected.add(accounts[i].id) else selected.remove(accounts[i].id)
            }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                changeNotificationPolicy(change = { context -> Settings.setNotifyAccountIds(context, selected) })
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
                refreshSoftKeyBar()
            }
        }
    }

    private fun openKeyInfo() {
        startActivity(Intent(this, KeyInfoActivity::class.java))
    }

    private fun bindSpinner(id: Int, labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val spinner = findViewById<Spinner>(id)
        val adapter = ArrayAdapter(this, R.layout.ux_spinner_value, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = adapter
        spinner.setSelection(selected, false)
        spinner.setOnFocusChangeListener { _, focused ->
            (spinner.parent as? View)?.isActivated = focused
        }
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, idL: Long) {
                if (spinner.selectedItemPosition == position) onPick(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }
}
