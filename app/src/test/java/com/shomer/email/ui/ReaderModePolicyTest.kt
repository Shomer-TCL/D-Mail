package com.shomer.email.ui

import org.junit.Assert.*
import org.junit.Test

class ReaderModePolicyTest {
    private val embedded = "cid:chart"
    private val external = "https://example.com/chart.png"
    private val all = listOf(embedded, external, embedded, "https://example.test/blocked.png")

    @Test fun existingPersistedChoicesKeepValuesAndNewAutoIsIndependent() {
        val modes = SafeWebView.RenderMode.entries
        assertEquals(listOf("text", "textimg", "html", "auto"), modes.map { it.preference })
        for (mode in modes) {
            assertEquals(mode, SafeWebView.RenderMode.fromPreference(mode.preference, true))
            assertEquals(SafeWebView.RenderMode.TEXT,
                SafeWebView.RenderMode.fromPreference(mode.preference, false))
        }
        assertEquals(SafeWebView.RenderMode.TEXT_IMG,
            SafeWebView.RenderMode.fromPreference("unexpected", true))
    }

    @Test fun automaticRequestsRespectModeEditionDedupeAndFailedSources() {
        fun plan(mode: SafeWebView.RenderMode, allowed: Boolean = true, attempted: Set<String> = emptySet(),
                 loaded: Set<String> = emptySet(), failed: Set<String> = emptySet()) =
            ReaderImages.automaticSources(mode, allowed, all, attempted, loaded, failed)
        assertTrue(plan(SafeWebView.RenderMode.TEXT).isEmpty())
        assertTrue(plan(SafeWebView.RenderMode.TEXT_IMG).isEmpty())
        assertEquals(listOf(embedded), plan(SafeWebView.RenderMode.HTML))
        assertEquals(listOf(embedded, external), plan(SafeWebView.RenderMode.AUTO))
        assertTrue(plan(SafeWebView.RenderMode.AUTO, false).isEmpty())
        assertTrue(plan(SafeWebView.RenderMode.AUTO, attempted = setOf(embedded),
            failed = setOf(external)).isEmpty())
        assertEquals(listOf(external), plan(SafeWebView.RenderMode.AUTO, loaded = setOf(embedded)))
    }

    @Test fun collapsedOlderQuoteCannotAdmitImagesUntilExpanded() {
        val plain = "Plain alternate."
        val html = """<p>Current</p><blockquote><p>One</p><blockquote><p>Two</p><blockquote><p>Three</p>
            <blockquote><p>Four</p><img src="cid:older"></blockquote></blockquote></blockquote></blockquote>"""
        val initial = ReaderMarkup.prepare(plain, html, SafeWebView.RenderMode.AUTO, false, false, emptyMap())
        assertEquals(4, initial.quoteCount)
        assertTrue(initial.sources.urls.isEmpty())
        val expanded = ReaderMarkup.prepare(plain, html, SafeWebView.RenderMode.AUTO, false, false, emptyMap(), quoteLimit = 6)
        assertEquals(listOf("cid:older"), expanded.sources.urls)
    }
}
