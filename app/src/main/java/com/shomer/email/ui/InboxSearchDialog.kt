package com.shomer.email.ui

import android.content.Context
import android.text.InputFilter
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import com.shomer.email.R

internal fun showInboxSearchDialog(
    context: Context,
    initialQuery: String,
    maxLength: Int,
    submit: (String) -> Unit
): AlertDialog {
    val field = EditText(context).apply {
        setSingleLine()
        textSize = 14f
        filters = arrayOf(InputFilter.LengthFilter(maxLength))
        hint = context.getString(R.string.search_hint)
        setText(initialQuery)
        setSelection(text.length)
    }
    val dialog = AlertDialog.Builder(context)
        .setTitle(R.string.search_title)
        .setView(field)
        .setPositiveButton(R.string.search_go, null)
        .setNegativeButton(android.R.string.cancel, null)
        .showWithSoftKeys()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val query = field.text.toString().trim()
        if (query.isEmpty()) {
            field.requestFocus()
            field.error = context.getString(R.string.search_empty)
        } else {
            dialog.dismiss()
            submit(query)
        }
    }
    field.requestFocus()
    return dialog
}
