package com.shomer.email.ui

import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.shomer.email.R
import com.shomer.email.db.MailDb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

/** Text-only recovery is staged before asking where the owner wants to save it. */
internal class PendingMailExport(
    private val activity: AppCompatActivity, private val currentAccount: () -> String?
) {
    private data class Snapshot(val account: String, val file: File)
    private var pickerSnapshot: Snapshot? = null
    private var preparing = false
    private val app get() = activity.applicationContext
    private val dir get() = File(app.cacheDir, "legacy-message-recovery")
    private val picker = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val snapshot = pickerSnapshot
        pickerSnapshot = null
        if (snapshot != null) {
            if (uri == null || currentAccount() != snapshot.account) {
                snapshot.file.delete()
            } else {
                activity.lifecycleScope.launch {
                    val exported = withContext(Dispatchers.IO + NonCancellable) {
                        try {
                            // Open the app-private source first so a missing snapshot never truncates the destination.
                            snapshot.file.inputStream().buffered().use { input ->
                                val output = checkNotNull(app.contentResolver.openOutputStream(uri, "wt"))
                                output.buffered().use { input.copyTo(it) }
                            }
                            true
                        } catch (_: Exception) { false } finally { snapshot.file.delete() }
                    }
                    toast(if (exported) R.string.pending_export_saved else R.string.pending_export_failed)
                }
            }
        } else if (uri != null) toast(R.string.pending_export_failed)
    }

    fun restore() {
        activity.savedStateRegistry.consumeRestoredStateForKey(STATE)?.let { state ->
            val account = state.getString("account")
            val name = state.getString("file")?.takeIf { FILE.matches(it) }
            if (account != null && name != null) pickerSnapshot = Snapshot(account, File(dir, name))
        }
        activity.savedStateRegistry.registerSavedStateProvider(STATE) {
            Bundle().apply {
                pickerSnapshot?.let {
                    putString("account", it.account)
                    putString("file", it.file.name)
                }
            }
        }
    }

    fun offer(table: String, accountId: String, id: Long, revision: Long, allowNormal: Boolean = false) {
        AlertDialog.Builder(activity).setMessage(if (allowNormal) R.string.outbox_export_explanation else R.string.pending_export_explanation)
            .setPositiveButton(R.string.pending_export_action) { _, _ -> prepare(table, accountId, id, revision, allowNormal) }
            .setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
    }

    private fun prepare(table: String, accountId: String, id: Long, revision: Long, allowNormal: Boolean) {
        if (preparing || pickerSnapshot != null || currentAccount() != accountId) return
        preparing = true
        activity.lifecycleScope.launch {
            var temp: File? = null
            try {
                withContext(Dispatchers.IO) {
                    check(dir.isDirectory || dir.mkdirs() || dir.isDirectory)
                    // Remove only abandoned recovery snapshots; never the original or a recent chooser.
                    dir.listFiles()?.filter {
                        FILE.matches(it.name) && System.currentTimeMillis() - it.lastModified() > 2 * 24 * 60 * 60_000L
                    }?.forEach { it.delete() }
                    val stage = File.createTempFile("legacy-", ".txt", dir)
                    temp = stage
                    val scope = coroutineContext
                    val complete = stage.outputStream().buffered().use {
                        MailDb.get(app).writeLegacyMailText(table, accountId, id, revision, it, allowNormal) { scope.ensureActive() }
                    }
                    check(complete)
                }
                if (currentAccount() != accountId || activity.isFinishing || !activity.hasWindowFocus() ||
                    !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
                val staged = checkNotNull(temp)
                pickerSnapshot = Snapshot(accountId, staged)
                picker.launch("D-Mail-recovered-message.txt")
                temp = null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                pickerSnapshot = null
                toast(R.string.pending_export_failed)
            } finally {
                temp?.delete()
                preparing = false
            }
        }
    }

    private fun toast(message: Int) =
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val STATE = "DMail-legacy-export"
        val FILE = Regex("legacy-[0-9a-zA-Z_-]+\\.txt")
    }
}
