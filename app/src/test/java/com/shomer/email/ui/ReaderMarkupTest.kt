package com.shomer.email.ui

import org.junit.Assert.*
import org.junit.Test

class ReaderMarkupTest {
    @Test fun subjectTextAndSafeFormattingHaveNoSenderAttributes() {
        val html = "<h2>Meeting</h2><p class='extra' style='color:red'><em>notes &amp; plans</em></p>"
        val result = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, true, true, emptyMap())
        assertTrue(result.body.contains("<h2>Meeting</h2>"))
        assertTrue(result.body.contains("<em>notes &amp; plans</em>"))
        assertFalse(result.body.contains("class="))
        assertFalse(result.body.contains("style="))
    }

    @Test fun webLinksAndContactActionsRespectSettingsInBothModes() {
        val html = """<p><a href="https://example.com/notes">Agenda</a> <a href="mailto:person@example.com">Write</a> <a href="tel:+15550101234">Call</a></p>"""
        for (mode in listOf(SafeWebView.RenderMode.TEXT, SafeWebView.RenderMode.HTML)) {
            val noActions = ReaderMarkup.prepare(null, html, mode, false, false, emptyMap())
            assertTrue(noActions.actions.isEmpty())
            assertTrue(noActions.body.contains("Agenda"))
            val contact = ReaderMarkup.prepare(null, html, mode, false, true, emptyMap())
            assertEquals(listOf("mailto:person@example.com","tel:+15550101234"),
                contact.actions.values.map { (it as ReaderMarkup.Action.Link).url })
            val web = ReaderMarkup.prepare(null, html, mode, true, false, emptyMap())
            assertEquals(ReaderMarkup.Action.Link("https://example.com/notes"), web.actions.values.single())
            assertFalse(web.body.contains("https://example.com/notes"))
        }
    }

    @Test fun rasterAndTapsOnlyComeFromStructuredEntriesAndNeverCarryOriginalImageUrls() {
        val html = """<a href="dimg:0">unsupported link</a><img src="https://example.com/image.png">"""
        val result = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, true, true, emptyMap())
        assertEquals(ReaderMarkup.Action.Image("https://example.com/image.png"), result.actions.values.single())
        assertTrue(result.body.contains("[image]"))
        assertFalse(result.body.contains("example.com"))
        assertFalse(result.body.contains("dimg:"))
        val next = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, true, true, emptyMap())
        assertTrue(result.actions.keys.intersect(next.actions.keys).isEmpty())
        val raster = ReaderImages.Raster(byteArrayOf(42), "image/png", 1)
        val approved = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, true, true,
            mapOf("https://example.com/image.png" to raster))
        assertTrue(approved.actions.isEmpty())
        assertTrue(approved.body.contains(ReaderImages.ORIGIN))
        assertEquals(raster, approved.resources.values.single())
    }

    @Test fun textAndImagesRetainsPlainAlternativeAndFindsHtmlImageReferences() {
        val html = """<p>Do not duplicate alternate body</p><img src="https://example.com/picture.png">"""
        val result = ReaderMarkup.prepare("Plain version", html, SafeWebView.RenderMode.TEXT_IMG,
            false, false, emptyMap())
        assertTrue(result.body.contains("Plain version"))
        assertTrue(result.body.contains("[image]"))
        assertFalse(result.body.contains("Do not duplicate"))
        assertEquals(listOf("https://example.com/picture.png"), result.sources.urls)
    }

    @Test fun treeWorkAndOutputAreBounded() {
        val input = "<p>line</p>".repeat(8_000)
        val result = ReaderMarkup.prepare(null, input, SafeWebView.RenderMode.HTML, false, false, emptyMap())
        assertTrue(result.limited)
        assertTrue(result.body.length < input.length)
    }
}
