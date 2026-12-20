package com.shomer.email.ui

import com.shomer.email.mail.BodyExtractor.AttachmentMeta
import org.junit.Assert.assertEquals
import org.junit.Test

class AttachmentChoiceLabelsTest {
    @Test fun sanitizedUnknownAndRoundedSizesGetOrdinalsInOriginalOrderOnlyWhenTheyCollide() {
        val parts = listOf(
            AttachmentMeta(9, "report:final.pdf", "application/pdf", -1),
            AttachmentMeta(2, "image.png", "image/png", 1024),
            AttachmentMeta(6, "separate.txt", "text/plain", 14),
            AttachmentMeta(1, "report?final.pdf", "application/pdf", -1),
            AttachmentMeta(7, "image.png", "image/png", 2047),
            AttachmentMeta(3, "image.png", "image/png", 2048)
        )

        val labels = attachmentChoiceLabels(parts) { i, total, label -> "$i/$total · $label" }

        assertEquals(listOf(
            "1/2 · report_final.pdf", "1/2 · image.png (1 KB)", "separate.txt (14 B)",
            "2/2 · report_final.pdf", "2/2 · image.png (1 KB)", "image.png (2 KB)"
        ), labels)
        assertEquals(listOf(9, 2, 6, 1, 7, 3), parts.indices.map { parts[it].index })
    }
}
