package com.shomer.email.ui

import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.shomer.email.R
import com.shomer.email.mail.SearchChoice
import com.shomer.email.mail.SearchCriteria
import com.shomer.email.mail.SearchScope
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

internal data class StructuredScope(
    val type: SearchScope, val accountId: String, val folder: String,
    val includeTrashJunk: Boolean = false
)

/** Small native form, with one column of focusable controls and no keyboard syntax. */
internal object StructuredSearchForm {
    private const val MAX_TEXT = 250

    fun show(context: Context, initial: SearchCriteria, initialScope: StructuredScope,
             scopeLabel: (StructuredScope) -> String,
             pickScope: (StructuredScope, (StructuredScope) -> Unit) -> Unit,
             submit: (SearchCriteria, StructuredScope) -> Unit,
             cancelled: () -> Unit): AlertDialog {
        var scope = initialScope
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val p = (8 * resources.displayMetrics.density).toInt()
            setPadding(p, 0, p, p)
        }
        fun label(res: Int) = TextView(context).apply { setText(res); textSize = 12f; column.addView(this) }
        fun field(res: Int, value: String, date: Boolean = false): EditText {
            val title = label(res)
            return EditText(context).apply {
                id = View.generateViewId()
                title.labelFor = id
                setSingleLine()
                textSize = 14f
                minHeight = (36 * resources.displayMetrics.density).toInt()
                inputType = if (date) InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE
                    else InputType.TYPE_CLASS_TEXT
                filters = arrayOf(InputFilter.LengthFilter(if (date) 10 else MAX_TEXT))
                hint = context.getString(res)
                setText(value)
                column.addView(this)
            }
        }
        fun choices(res: Int, labels: IntArray, selected: SearchChoice): () -> SearchChoice {
            label(res)
            var value = selected
            val button = Button(context)
            fun update() { button.text = context.getString(labels[value.ordinal]) }
            update()
            button.setOnClickListener {
                AlertDialog.Builder(context).setTitle(res)
                    .setSingleChoiceItems(labels.map { context.getString(it) }.toTypedArray(), value.ordinal) { dialog, selectedIndex ->
                        value = SearchChoice.values()[selectedIndex]
                        update()
                        dialog.dismiss()
                    }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
            }
            column.addView(button)
            return { value }
        }
        val general = field(R.string.structured_general, initial.general)
        val from = field(R.string.structured_from, initial.from)
        val to = field(R.string.structured_to, initial.toCc)
        val subject = field(R.string.structured_subject, initial.subject)
        val body = field(R.string.structured_body, initial.body)
        val read = choices(R.string.structured_read_status, intArrayOf(R.string.structured_either, R.string.structured_read, R.string.structured_unread), initial.read)
        val starred = choices(R.string.structured_star_status, intArrayOf(R.string.structured_either, R.string.structured_yes, R.string.structured_no), initial.starred)
        val attachment = choices(R.string.structured_attachment_status, intArrayOf(R.string.structured_either, R.string.structured_yes, R.string.structured_no), initial.attachment)
        label(R.string.structured_date)
        val dateButton = Button(context)
        column.addView(dateButton)
        val start = field(R.string.structured_start_date, initial.fromMillis?.let(StructuredSearchDates::format).orEmpty(), true)
        val end = field(R.string.structured_end_date, initial.toExclusiveMillis?.let { StructuredSearchDates.format(it - 1) }.orEmpty(), true)
        var dateMode = if (initial.fromMillis == null && initial.toExclusiveMillis == null) 0 else 3
        val dateOptions = intArrayOf(R.string.structured_any_time, R.string.structured_last_7, R.string.structured_last_30, R.string.structured_custom)
        fun updateDateMode() {
            dateButton.text = context.getString(dateOptions[dateMode])
            // Retain the field views and their labels so D-pad traversal remains predictable.
            start.isEnabled = dateMode == 3
            end.isEnabled = dateMode == 3
        }
        updateDateMode()
        dateButton.setOnClickListener {
            AlertDialog.Builder(context).setTitle(R.string.structured_date)
                .setSingleChoiceItems(dateOptions.map { context.getString(it) }.toTypedArray(), dateMode) { dialog, which ->
                    dateMode = which
                    updateDateMode()
                    dialog.dismiss()
                }.setNegativeButton(android.R.string.cancel, null).showWithSoftKeys()
        }
        val scopeButton = Button(context).apply { text = scopeLabel(scope) }
        label(R.string.structured_scope)
        scopeButton.setOnClickListener { pickScope(scope) { next -> scope = next; scopeButton.text = scopeLabel(next) } }
        column.addView(scopeButton)
        val scroll = ScrollView(context).apply { isFillViewport = false; addView(column) }
        var submitted = false
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.structured_advanced)
            .setView(scroll)
            .setPositiveButton(R.string.search_go, null)
            .setNegativeButton(android.R.string.cancel, null)
            .showWithSoftKeys()
        dialog.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.setOnDismissListener { if (!submitted) cancelled() }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            var lo: Long? = null
            var hi: Long? = null
            if (dateMode == 1 || dateMode == 2) {
                val range = StructuredSearchDates.recent(if (dateMode == 1) 7 else 30)
                lo = range.first
                hi = range.second
            } else if (dateMode == 3) {
                val fromDate = start.text.toString().trim()
                val toDate = end.text.toString().trim()
                lo = StructuredSearchDates.parse(fromDate)
                hi = StructuredSearchDates.parse(toDate)?.let(StructuredSearchDates::dayAfter)
                val invalid = when {
                    fromDate.isNotEmpty() && lo == null -> start
                    toDate.isNotEmpty() && hi == null -> end
                    lo != null && hi != null && lo >= hi -> end
                    else -> null
                }
                if (invalid != null) {
                    invalid.error = context.getString(R.string.structured_bad_date)
                    invalid.requestFocus()
                    return@setOnClickListener
                }
            }
            val criteria = SearchCriteria(general.text.toString().trim(), from.text.toString().trim(),
                to.text.toString().trim(), subject.text.toString().trim(), body.text.toString().trim(),
                read(), starred(), attachment(), lo, hi)
            if ('@' in criteria.from && criteria.exactFromAddress() == null) {
                from.error = context.getString(R.string.structured_invalid_address)
                from.requestFocus()
                return@setOnClickListener
            }
            submitted = true
            dialog.dismiss()
            submit(criteria, scope)
        }
        general.requestFocus()
        return dialog
    }
}

/** Calendar-day boundaries in the device's zone, including DST transitions. */
internal object StructuredSearchDates {
    private fun formatter() = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }

    fun parse(value: String): Long? {
        if (!value.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))) return null
        return runCatching { formatter().parse(value)?.time }.getOrNull()
    }
    fun format(millis: Long): String = formatter().format(java.util.Date(millis))
    fun dayAfter(millis: Long): Long = Calendar.getInstance().apply {
        timeInMillis = millis
        add(Calendar.DATE, 1)
    }.timeInMillis
    fun recent(days: Int, now: Long = System.currentTimeMillis()): Pair<Long, Long> {
        require(days > 0)
        val midnight = parse(format(now))!!
        val from = Calendar.getInstance().apply { timeInMillis = midnight; add(Calendar.DATE, 1 - days) }.timeInMillis
        return from to dayAfter(midnight)
    }
}
