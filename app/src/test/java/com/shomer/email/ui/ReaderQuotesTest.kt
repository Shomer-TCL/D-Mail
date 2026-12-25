package com.shomer.email.ui

import com.shomer.email.mail.MailText
import org.junit.Assert.*
import org.junit.Test

class ReaderQuotesTest {
    private val plain = "Current paragraph\r\n\r\n" +
        "On Monday, First wrote:\r\n> Newest prior\r\n> >\r\n" +
        "> On Sunday, Second wrote:\r\n>> Older second\r\n" +
        ">> On Saturday, Third wrote:\r\n> > > Older third\r\n" +
        ">>> On Friday, Fourth wrote:\r\n>  >  >  > Older fourth\r\n" +
        ">>>> > >  >\r\n" +
        ">>>> On Thursday, Fifth wrote:\r\n>>>>> Older fifth\r\n"

    @Test fun ordinaryChainPreservesCurrentAndFlattensEachAttributedPart() {
        val p = ReaderQuotes.plain(plain)!!
        assertEquals("Current paragraph\r\n\r\n", p.current)
        assertEquals(5, p.prior.size)
        assertEquals("On Monday, First wrote:", p.prior.first().header)
        assertEquals("Newest prior\r\n", p.prior.first().body)
        assertEquals("Older fourth\r\n", p.prior[3].body)
        assertEquals("Older fifth\r\n", p.prior.last().body)
    }

    @Test fun paginationAllModesAndOriginalBodyRemainAvailable() {
        for (mode in SafeWebView.RenderMode.entries) {
            val first = ReaderMarkup.prepare(plain, null, mode, false, false, emptyMap())
            assertEquals(5, first.quoteCount)
            assertTrue(first.body.contains("Current paragraph\r\n\r\n"))
            assertTrue(first.body.contains("Older third"))
            assertFalse(first.body.contains("Older fourth"))
            assertEquals(ReaderMarkup.Action.MoreQuotes(3), first.actions.values.single())
            val next = ReaderMarkup.prepare(plain, null, mode, false, false, emptyMap(), quoteLimit = 6)
            assertTrue(next.body.contains("Older fifth"))
            assertTrue(next.actions.isEmpty())
            assertFalse(next.body.contains("&gt;&gt;"))
            val original = ReaderMarkup.prepare(plain, null, mode, false, false, emptyMap(), original = true)
            assertEquals("<pre>${ReaderMarkup.escape(plain)}</pre>", original.body)
            assertEquals(0, original.quoteCount)
        }
    }

    @Test fun ambiguousInlineAndMalformedChainsKeepOriginal() {
        for (message in listOf(
            "Current\n> Prior\nActually my inline response\n> Prior again",
            "Current\n> Prior\n>>> Ambiguous depth",
            "Current\n> Prior\n>> Older\n> Inline reply",
            "Current\nOn an unusual heading wrote:\n> Prior\n> On Nobody wrote:\n> Not nested",
            "Current\n---------- Forwarded message ---------\nSome unsupported header\nForward body",
            "Current\n> One\n" + ">".repeat(70) + " Deep"
        )) {
            assertNull(message, ReaderQuotes.plain(message))
            val result = ReaderMarkup.prepare(message, null, SafeWebView.RenderMode.TEXT, false, false, emptyMap())
            assertEquals("<pre>${ReaderMarkup.escape(message)}</pre>", result.body)
        }
    }

    @Test fun forwardedMessageNeverInventsSenderOrDate() {
        val p = ReaderQuotes.plain("FYI\n\n---------- Forwarded message ---------\n" +
            "From: Example Sender <sender@example.test>\nDate: Tuesday\nSubject: Example\nTo: Recipient\n\n" +
            "Forwarded content\n> Earlier excerpt")!!
        assertEquals("FYI\n\n", p.current)
        assertTrue(p.prior.first().header!!.startsWith("---------- Forwarded message"))
        assertTrue(p.prior.first().header!!.contains("Date: Tuesday"))
        assertEquals("Forwarded content\n", p.prior.first().body)
        assertNull(p.prior.last().header)
        assertEquals("Earlier excerpt", p.prior.last().body)
    }

    @Test fun htmlTrailingQuoteChainUsesExistingRendererAndActionGates() {
        val html = """<p>Current <b>body</b></p>
            <div class="gmail_quote"><div>On Monday, <a href="mailto:a@example.test">First</a> wrote:</div>
            <blockquote><p>Recent</p><blockquote><p>Second</p><blockquote><p>Third</p>
            <blockquote><p>Fourth <a href="https://example.test/older">link</a><img src="https://example.com/p.png"><img src="https://example.test/blocked.png"></p>
            </blockquote></blockquote></blockquote></blockquote></div>"""
        val plan = ReaderQuotes.html(MailText.parsedBody(html))!!
        assertEquals(4, plan.prior.size)
        assertEquals("On Monday, First wrote:", plan.prior.first().header)
        for (mode in SafeWebView.RenderMode.entries) {
            val first = ReaderMarkup.prepare(null, html, mode, false, false, emptyMap())
            assertEquals(4, first.quoteCount)
            assertFalse(first.body.contains("Fourth"))
            assertFalse(first.body.contains("example.test"))
            assertFalse(first.body.contains("example.com"))
            assertTrue(first.sources.urls.isEmpty())
            assertEquals(ReaderMarkup.Action.MoreQuotes(3), first.actions.values.single())
            val next = ReaderMarkup.prepare(null, html, mode, false, false, emptyMap(), quoteLimit = 6)
            assertTrue(next.body.contains("Fourth"))
            assertFalse(next.body.contains("example.test"))
            assertFalse(next.body.contains("example.com"))
            assertFalse(next.actions.values.any { it is ReaderMarkup.Action.Link })
            // .test is deliberately rejected by HttpFetcher.target; canonical example.com is only
            // an opaque fixture reference here (the renderer never contacts its host).
            val expected = if (mode == SafeWebView.RenderMode.TEXT) emptyList() else listOf("https://example.com/p.png")
            assertEquals(expected, next.sources.urls)
            assertEquals(expected.map { ReaderMarkup.Action.Image(it) }, next.actions.values.filterIsInstance<ReaderMarkup.Action.Image>())
            assertEquals(mode != SafeWebView.RenderMode.TEXT, next.sources.limited)
        }
    }

    @Test fun htmlInlineReplyAndNonTrailingQuoteFallBack() {
        for (html in listOf(
            "<p>Current</p><blockquote>Old</blockquote><p>My reply below</p>",
            "<p>Current</p><blockquote>Old<blockquote>Older</blockquote>Inline answer</blockquote>",
            "<p>Current</p><div><blockquote>Old</blockquote><div>Unknown content</div></div>"
        )) {
            assertNull(ReaderQuotes.html(MailText.parsedBody(html)))
            val compact = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, false, false, emptyMap())
            val original = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, false, false, emptyMap(), original = true)
            assertEquals(original.body, compact.body)
            assertEquals(0, compact.quoteCount)
        }
    }

    @Test fun parserBoundsAndCancellationAreExplicit() {
        assertNull(ReaderQuotes.plain("Current\n" + "> line\n".repeat(12_001)))
        assertNull(ReaderQuotes.html(MailText.parsedBody("<p>Current</p><blockquote>" + "<p>old</p>".repeat(5_001) + "</blockquote>")))
        try {
            ReaderQuotes.plain(plain) { throw IllegalStateException("cancelled") }
            fail("Cancellation swallowed")
        } catch (expected: IllegalStateException) {
            assertEquals("cancelled", expected.message)
        }
    }
}
