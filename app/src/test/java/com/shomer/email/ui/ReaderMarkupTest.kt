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
        assertTrue(result.body.contains("External image · OK to load"))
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

    @Test fun textAndImagesUsesCanonicalHtmlInOrderAndTextOnlyKeepsGenuinePlain() {
        val html = """<p>Opening</p><img src="cid:figure"><p>Middle</p><img src="https://example.com/picture.png"><p>Ending</p>"""
        val result = ReaderMarkup.prepare("Plain version", html, SafeWebView.RenderMode.TEXT_IMG,
            false, false, emptyMap())
        val body = result.body
        assertFalse(body.contains("Plain version"))
        assertTrue(body.indexOf("Opening") < body.indexOf("Embedded image"))
        assertTrue(body.indexOf("Embedded image") < body.indexOf("Middle"))
        assertTrue(body.indexOf("Middle") < body.indexOf("External image"))
        assertTrue(body.indexOf("External image") < body.indexOf("Ending"))
        assertEquals(listOf("cid:figure", "https://example.com/picture.png"), result.sources.urls)
        val text = ReaderMarkup.prepare("Plain version", html, SafeWebView.RenderMode.TEXT, false, false, emptyMap())
        assertEquals("<pre>Plain version</pre>", text.body)
        assertTrue(text.sources.urls.isEmpty())
    }

    @Test fun imageOnlyAlternativeCannotSilentlyReplaceMeaningfulPlainText() {
        val result = ReaderMarkup.prepare("Report is complete", "<img src='cid:chart'>",
            SafeWebView.RenderMode.HTML, false, false, emptyMap())
        assertTrue(result.body.contains("Report is complete"))
        assertTrue(result.body.contains("Embedded image"))
        assertEquals(listOf("cid:chart"), result.sources.urls)
    }

    @Test fun repeatedReferencesKeepEveryInlinePositionButOnlyOneTypedActionAndRaster() {
        val html = "<img src='cid:x'><p>Between</p><img src='cid:x'>"
        val result = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.TEXT_IMG, false, false, emptyMap())
        assertEquals(listOf("cid:x"), result.sources.urls)
        assertEquals(1, result.actions.size)
        assertEquals(2, Regex("Embedded image").findAll(result.body).count())
        val raster = ReaderImages.Raster(byteArrayOf(42), "image/png", 1)
        val loaded = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, false, false, mapOf("cid:x" to raster))
        assertEquals(1, loaded.resources.size)
        assertEquals(2, Regex("<img ").findAll(loaded.body).count())
        assertTrue(loaded.actions.isEmpty())
    }

    @Test fun inlineLoadingRetryAndPermanentFailureAreDistinctAndNoActionForPermanentFailure() {
        val html = "<img src='cid:a'><img src='cid:b'><img src='cid:c'>"
        val presentation = ReaderMarkup.ImagePresentation(loadingSources = setOf("cid:a"),
            failures = mapOf("cid:b" to ReaderImages.Failure.RETRYABLE, "cid:c" to ReaderImages.Failure.UNSUPPORTED))
        val result = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, false, false,
            emptyMap(), imagePresentation = presentation)
        assertTrue(result.body.contains("Loading image"))
        assertTrue(result.body.contains("Image not loaded · Retry"))
        assertTrue(result.body.contains("Image unavailable"))
        assertEquals(listOf(ReaderMarkup.Action.Image("cid:b")), result.actions.values.toList())
        assertEquals(listOf("cid:a", "cid:b", "cid:c"), result.sources.urls)
    }

    @Test fun eligibleAutomaticImagesShowNeutralLoadingInsteadOfRequestingOk() {
        val html = "<img src='cid:chart'><img src='https://example.com/figure.png'>"
        val presentation = ReaderMarkup.ImagePresentation(automaticEnabled = true)
        val embedded = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, false, false, emptyMap(),
            imagePresentation = presentation)
        assertTrue(embedded.body.contains("Loading image"))
        assertEquals(listOf(ReaderMarkup.Action.Image("https://example.com/figure.png")), embedded.actions.values.toList())
        val all = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.AUTO, false, false, emptyMap(),
            imagePresentation = presentation)
        assertEquals(2, Regex("Loading image").findAll(all.body).count())
        assertTrue(all.actions.isEmpty())
        assertEquals(2, all.sources.urls.size)
    }

    @Test fun treeWorkAndOutputAreBounded() {
        val input = "<p>line</p>".repeat(8_000)
        val result = ReaderMarkup.prepare(null, input, SafeWebView.RenderMode.HTML, false, false, emptyMap())
        assertTrue(result.limited)
        assertTrue(result.body.length < input.length)
    }
    @Test fun textOnlyCompactsOnlyExcessiveBlankLinesWithoutRewritingContent() {
        val original = "Start\r\n  indented continuation\r\n" +
            "\r\n \t\r\n\r\n\r\nNext paragraph\r\n"
        val prepared = ReaderMarkup.prepare(original, null, SafeWebView.RenderMode.TEXT,
            false, false, emptyMap())
        assertEquals("<pre>Start\r\n  indented continuation\r\n\r\nNext paragraph\r\n</pre>", prepared.body)
        val ordinary = "A\nB\n\nC\n"
        assertEquals("<pre>$ordinary</pre>", ReaderMarkup.prepare(ordinary, null,
            SafeWebView.RenderMode.TEXT, false, false, emptyMap()).body)
        assertFalse(prepared.limited)
    }

    @Test fun htmlTextFlowIgnoresSourceIndentAndNestedEmptyBlocksButKeepsParagraphsAndPre() {
        val source = """
            <div>
              <div><p>Opening <b>sentence</b> here.</p></div>
              <div><p>&nbsp;</p><br><br><br><p> </p></div>
              <div><p>Next paragraph<br>Intentional next line</p></div>
              <pre>  code line
                more code</pre>
              <p>End marker</p>
            </div>
        """.trimIndent()
        val result = ReaderMarkup.prepare(null, source, SafeWebView.RenderMode.TEXT, false, false, emptyMap())
        assertEquals("<pre>Opening sentence here.\n\nNext paragraph\nIntentional next line\n\n  code line\n    more code\n\nEnd marker</pre>",
            result.body)
        val rich = ReaderMarkup.prepare(null, source, SafeWebView.RenderMode.HTML, false, false, emptyMap())
        assertTrue(rich.body.contains("<b>sentence</b>"))
        assertTrue(rich.body.contains("<br><br><br>"))
    }

    @Test fun htmlTextFlowRetainsInlineLinkTextAndQuoteSeparators() {
        val source = "<p>Current <a href='https://example.com/one'>action</a> after.</p>" +
            "<blockquote><p>Old paragraph<br>Old line</p></blockquote>"
        val result = ReaderMarkup.prepare(null, source, SafeWebView.RenderMode.TEXT, true, false,
            emptyMap(), original = true)
        assertEquals(ReaderMarkup.Action.Link("https://example.com/one"), result.actions.values.single())
        assertTrue(result.body.contains("Current <a href="))
        assertTrue(result.body.contains(">action</a> after.\n\nOld paragraph\nOld line"))
        assertFalse(result.body.contains("https://example.com/one"))
    }

}
