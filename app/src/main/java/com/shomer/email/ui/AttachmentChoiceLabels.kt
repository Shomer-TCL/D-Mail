package com.shomer.email.ui

import com.shomer.email.attach.AttachmentOps
import com.shomer.email.mail.BodyExtractor

/** Disambiguate rendered collisions without changing a choice's position in the original list. */
internal fun attachmentChoiceLabels(
    parts: List<BodyExtractor.AttachmentMeta>,
    duplicateLabel: (occurrence: Int, total: Int, label: String) -> String
): List<String> {
    val labels = parts.map { part ->
        val size = AttachmentOps.sizeLabel(part.sizeBytes)
        val name = AttachmentOps.sanitize(part.name)
        if (size.isBlank()) name else "$name ($size)"
    }
    val totals = labels.groupingBy { it }.eachCount()
    val seen = mutableMapOf<String, Int>()
    return labels.map { label ->
        val total = totals.getValue(label)
        if (total == 1) label
        else {
            val occurrence = (seen[label] ?: 0) + 1
            seen[label] = occurrence
            duplicateLabel(occurrence, total, label)
        }
    }
}
