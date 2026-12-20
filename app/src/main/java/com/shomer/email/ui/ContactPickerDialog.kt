package com.shomer.email.ui

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.shomer.email.R
import com.shomer.email.contacts.ContactEmails
import com.shomer.email.dpad.isOk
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
        val press = ContactPickerPress()
        val adapter = object : ArrayAdapter<ContactEmails.Entry>(
            ctx, android.R.layout.simple_list_item_1, ArrayList()
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent) as TextView
                val entry = getItem(position)
                view.text = entry?.label
                view.tag = entry
                return view
            }
        }
        list.setOnFocusChangeListener { _, focused -> if (!focused) press.invalidate() }
        list.adapter = adapter
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(filterLine)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        fun refresh() {
            press.invalidate()
            val query = digits.toString()
            shown = if (query.isEmpty()) all
            else indexed.mapNotNull { (entry, index) -> entry.takeIf { index.matches(query) } }
            adapter.clear()
            adapter.addAll(shown)
            filterLine.text = if (digits.isEmpty()) ctx.getString(R.string.contacts_type_hint)
            else ctx.getString(R.string.contacts_filter_fmt, digits.toString(), shown.size)
            if (shown.isNotEmpty()) { list.setSelection(0); list.requestFocus() }
        }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        fun pick(entry: ContactEmails.Entry) {
            onPick(entry)
            dialog.dismiss()
        }
        fun boundEntry(view: View?, pos: Int): ContactEmails.Entry? =
            (view?.tag as? ContactEmails.Entry)?.takeIf { it == shown.getOrNull(pos) }
        list.setOnItemClickListener { _, view, pos, _ -> boundEntry(view, pos)?.let(::pick) }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (isOk(keyCode)) {
                if (!list.hasFocus() && (!press.ownsKey || event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)) {
                    press.reset()
                    return@setOnKeyListener false
                }
                val visibleEntry = if (list.hasFocus()) boundEntry(list.selectedView, list.selectedItemPosition) else null
                press.handle(event, visibleEntry)?.let(::pick)
                return@setOnKeyListener true
            }
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            press.invalidate()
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
        dialog.setOnShowListener {
            list.viewTreeObserver.addOnWindowFocusChangeListener { focused -> if (!focused) press.invalidate() }
            refresh()
        }
        return dialog
    }
}
