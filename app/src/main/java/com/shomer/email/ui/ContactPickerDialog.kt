package com.shomer.email.ui

import android.content.Context
import android.view.KeyEvent
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.shomer.email.R
import com.shomer.email.contacts.ContactEmails
import com.shomer.email.util.T9

/**
 * Keys-only contact picker: type digits to T9-filter by name or address,
 * Up/Down to move, OK to pick, Back erases a digit (or closes).
 */
object ContactPickerDialog {
    fun create(ctx: Context, title: String, all: List<ContactEmails.Entry>, onPick: (ContactEmails.Entry) -> Unit): AlertDialog {
        val digits = StringBuilder()
        var shown = all
        val indexed = all.map { it to T9.index(it.name, it.email) }
        val pad = (12 * ctx.resources.displayMetrics.density).toInt()
        val filterLine = TextView(ctx).apply { setPadding(pad, pad / 2, pad, pad / 2) }
        val list = ListView(ctx)
        val adapter = ArrayAdapter<String>(ctx, android.R.layout.simple_list_item_1, ArrayList())
        list.adapter = adapter
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(filterLine)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        fun refresh() {
            val query = digits.toString()
            shown = if (query.isEmpty()) all
            else indexed.mapNotNull { (entry, index) -> entry.takeIf { index.matches(query) } }
            adapter.clear()
            adapter.addAll(shown.map { it.label })
            filterLine.text = if (digits.isEmpty()) ctx.getString(R.string.contacts_type_hint)
            else ctx.getString(R.string.contacts_filter_fmt, digits.toString(), shown.size)
            if (shown.isNotEmpty()) { list.setSelection(0); list.requestFocus() }
        }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        list.setOnItemClickListener { _, _, pos, _ ->
            shown.getOrNull(pos)?.let(onPick)
            dialog.dismiss()
        }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when {
                keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 && event.repeatCount == 0 -> {
                    digits.append('0' + (keyCode - KeyEvent.KEYCODE_0)); refresh(); true
                }
                (keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_BACK) && digits.isNotEmpty() -> {
                    digits.setLength(digits.length - 1); refresh(); true
                }
                else -> false
            }
        }
        dialog.setOnShowListener { refresh() }
        return dialog
    }
}
