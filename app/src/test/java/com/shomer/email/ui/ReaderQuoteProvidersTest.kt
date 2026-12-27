package com.shomer.email.ui

import com.shomer.email.mail.MailText
import org.junit.Assert.*
import org.junit.Test

/** Synthetic common provider formats only. No messages, account data or network. */
class ReaderQuoteProvidersTest {
    @Test fun gmailAndAppleWrappedAttributionsRetainAllTextAndPhysicalDepth() {
        val text = "Current response\r\n\r\n" +
            "On Fri, Dec 25, 2026 at 9:42 AM David <david@example.test>\r\n" +
            "wrote:\r\n> Most recent\r\n> A second paragraph\r\n>\r\n" +
            "> On Thu, Dec 24, 2026, at 18:13,\r\n> Moshe <moshe@example.test> wrote:\r\n" +
            " > > Next earlier\r\n>> Line two\r\n"
        val plan = checkNotNull(ReaderQuotes.plain(text))
        assertEquals("Current response\r\n\r\n", plan.current)
        assertEquals(listOf("Most recent\r\nA second paragraph\r\n", "Next earlier\r\nLine two\r\n"),
            plan.prior.map { it.body })
        assertTrue(plan.prior[0].header!!.contains("david@example.test"))
        assertTrue(plan.prior[1].header!!.contains("moshe@example.test"))
    }

    @Test fun outlookUnprefixedHeadersAndRepeatedSameLevelHistory() {
        val text = """New response

___________________________
From: David <david@example.test>
Sent: Friday, December 25, 2026
To: Moshe <moshe@example.test>
Subject: Report

Previous response

From: Moshe <moshe@example.test>
Sent: Thursday, December 24, 2026
To: David <david@example.test>
Subject: Re: Report

Older response

On 23 Dec 2026, at 10:21, David <david@example.test> wrote:
Oldest response""".trimIndent()
        val plan = checkNotNull(ReaderQuotes.plain(text))
        assertEquals("New response\n\n", plan.current)
        assertEquals(listOf("Previous response", "Older response", "Oldest response"), plan.prior.map { it.body.trim() })
        assertTrue(plan.prior[0].header!!.startsWith("___________________________"))
        assertTrue(plan.prior[1].header!!.contains("Sent: Thursday"))
        assertTrue(plan.prior[2].header!!.contains("23 Dec 2026"))
    }

    @Test fun roundcubeFlattenedMarkedHistoryWrappedHeadersAndBlankMarkersRetainsUncertainTail() {
        val text = """Current

On Dec 25, 2026, David <david@example.test> wrote:
> First history paragraph
>
> On Dec 24, 2026, Moshe <moshe@example.test>
> wrote:
> Second history paragraph
> Continuation
>
> On Dec 23, 2026, David <david@example.test> wrote:
> Third history paragraph
> On Dec 22, 2026, Moshe <moshe@example.test> wrote:
>> Fourth history paragraph
>>>> Ambiguous marker jump
>>>> Raw tail still readable""".trimIndent()
        val plan = checkNotNull(ReaderQuotes.plain(text))
        assertEquals("Current\n\n", plan.current)
        assertEquals(4, plan.prior.size)
        assertEquals("First history paragraph", plan.prior[0].body.trim())
        assertEquals("Second history paragraph\nContinuation", plan.prior[1].body.trim())
        assertEquals("Third history paragraph", plan.prior[2].body.trim())
        assertTrue(plan.prior.last().uncompacted)
        assertEquals(text.substring(text.indexOf("> On Dec 22")), plan.prior.last().body)
        for (mode in SafeWebView.RenderMode.entries) {
            val first = ReaderMarkup.prepare(text, null, mode, false, false, emptyMap())
            assertFalse(first.body.contains("Raw tail still readable"))
            assertEquals(ReaderMarkup.Action.MoreQuotes(3), first.actions.values.single())
            val last = ReaderMarkup.prepare(text, null, mode, false, false, emptyMap(), quoteLimit = 6)
            assertTrue(last.body.contains("Remaining quoted text (not compacted)"))
            assertTrue(last.body.contains("Raw tail still readable"))
            assertTrue(last.body.contains("&gt;&gt;&gt;&gt;"))
            assertTrue(last.actions.isEmpty())
            val original = ReaderMarkup.prepare(text, null, mode, false, false, emptyMap(), original = true)
            assertEquals("<pre>${ReaderMarkup.escape(text)}</pre>", original.body)
        }
    }

    @Test fun localizedAttributionsAndThunderbirdForwardHeadersStayGrounded() {
        for (heading in listOf(
            "Am 24.12.2026 um 13:15 schrieb David:",
            "Le 24 décembre 2026, David a écrit :",
            "El 24/12/2026, David escribió:",
            "Il 24/12/2026 David ha scritto:",
            "Em 24/12/2026 David escreveu:",
            "Op 24/12/2026 schreef David:",
            "בתאריך 24/12/2026 דוד כתב:"
        )) {
            val text = "Current\n\n$heading\n> History body"
            val plan = checkNotNull(ReaderQuotes.plain(text)) { heading }
            assertEquals(heading, plan.prior.single().header)
            assertEquals("History body", plan.prior.single().body)
        }
        val forward = "FYI\n-------- Forwarded Message --------\n" +
            "Subject: Report\nDate: 24 Dec 2026\nFrom: David <david@example.test>\nTo: Moshe\n\nOlder report"
        val p = checkNotNull(ReaderQuotes.plain(forward))
        assertTrue(p.prior.single().header!!.startsWith("-------- Forwarded Message"))
        assertEquals("Older report", p.prior.single().body)
    }

    @Test fun headerLikeProseAndInlineOutdentAreNeverSilentlyHidden() {
        val prose = "Current\nFrom: labels in an example\nSubject: ordinary text\nNo full historical header."
        assertNull(ReaderQuotes.plain(prose))
        val falseHeader = "Current\nFrom: sample label\nDate: not a date\nSubject: example\nVisible continuation."
        assertNull(ReaderQuotes.plain(falseHeader))
        val falseHtml = "<p>Current</p><div>From: sample label</div><div>Date: not a date</div>" +
            "<div>Subject: example</div><p>Visible continuation.</p>"
        assertNull(ReaderQuotes.html(MailText.parsedBody(falseHtml)))
        val inline = "Current\n> Old\n>> Older\n>>> Oldest\nMy inline answer"
        assertNull(ReaderQuotes.plain(inline))
        val fourSpaceCode = "Current\n    > code fragment\nLiteral continuation"
        assertNull(ReaderQuotes.plain(fourSpaceCode))
    }

    @Test fun gmailNestedContainersThunderbirdAndRoundcubeStructuralWrappers() {
        val html = """<div><p>Current report</p>
          <div class="gmail_quote_container"><div class="gmail_quote">
            <div class="gmail_attr">On Dec 25, 2026, David wrote:</div><blockquote>
              <p>First prior</p><div class="gmail_quote">
                <div class="gmail_attr">On Dec 24, 2026, Moshe wrote:</div><blockquote>
                  <p>Second prior</p><div><div class="moz-cite-prefix">Le 23 décembre 2026, David a écrit :</div>
                    <blockquote type="cite"><p>Third prior</p><div><div>On Dec 22, 2026, Moshe wrote:</div>
                      <blockquote><p>Fourth prior</p></blockquote></div>
                    </blockquote></div>
                </blockquote></div>
            </blockquote></div></div></div>""".trimIndent()
        val plan = checkNotNull(ReaderQuotes.html(MailText.parsedBody(html)))
        assertEquals(4, plan.prior.size)
        assertTrue(plan.current.joinToString("") { it.outerHtml() }.contains("Current report"))
        assertTrue(plan.prior[0].header!!.contains("David wrote:"))
        assertTrue(plan.prior[2].header!!.contains("David a écrit"))
        for (i in 0..3) assertFalse(plan.prior[i].uncompacted)
        val first = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, false, false, emptyMap())
        assertFalse(first.body.contains("Fourth prior"))
        val last = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, false, false, emptyMap(), quoteLimit = 6)
        assertTrue(last.body.contains("Fourth prior"))
        assertFalse(last.body.contains("gmail_quote"))
        assertFalse(last.body.contains("moz-cite-prefix"))
    }

    @Test fun outlookSiblingHeaderBlocksAndYahooWrapperWithoutBlockquote() {
        val html = """<p>Current report</p><hr><div id="divRplyFwdMsg">
          <b>From:</b> David &lt;david@example.test&gt;<br><b>Sent:</b> Dec 25, 2026<br>
          <b>To:</b> Moshe<br><b>Subject:</b> Report</div>
          <p>First prior</p><div><b>From:</b> Moshe<br><b>Date:</b> Dec 24, 2026<br><b>Subject:</b> Report</div>
          <p>Second prior</p><div class="yahoo_quoted"><div>From: David</div>
          <div>Date: Dec 23, 2026</div><div>Subject: Report</div><p>Third prior</p></div>"""
        val plan = checkNotNull(ReaderQuotes.html(MailText.parsedBody(html)))
        assertEquals(3, plan.prior.size)
        assertTrue(plan.prior[0].header!!.contains("From: David"))
        assertTrue(plan.prior[1].header!!.contains("Date: Dec 24"))
        assertTrue(plan.prior[2].header!!.contains("Date: Dec 23"))
        assertTrue(plan.prior[2].body.joinToString("") { it.outerHtml() }.contains("Third prior"))
    }

    @Test fun formattedWhitespaceDoesNotBreakGroundedProviderHeaderOrInventMissingDate() {
        val wrapper = """<p>Current</p><div class="yahoo_quoted">
            <div>From: David</div>

            <br>
            <div>Date: Dec 23, 2026</div>
            <div>Subject: Report</div>

            <p>Prior body</p>
            </div>"""
        val valid = checkNotNull(ReaderQuotes.html(MailText.parsedBody(wrapper))).prior.single()
        assertTrue(valid.header!!.contains("Date: Dec 23, 2026"))
        val body = valid.body.joinToString("") { it.outerHtml() }
        assertTrue(body.contains("Prior body"))
        assertFalse(body.contains("From: David"))
        val uncertain = checkNotNull(ReaderQuotes.html(MailText.parsedBody(
            wrapper.replace("Dec 23, 2026", "not a date")))).prior.single()
        // The explicit quote wrapper still preserves its whole historical
        // content, but whitespace must not make body labels proven metadata.
        assertNull(uncertain.header)
        assertTrue(uncertain.body.joinToString("") { it.outerHtml() }.contains("Date: not a date"))
    }

    @Test fun alreadyProvedHtmlSectionsKeepAmbiguousOlderTailAndDoNotAdmitItsImagesEarly() {
        val html = """<p>Current</p><blockquote><p>First</p><blockquote><p>Second</p>
            <blockquote><p>Third</p><blockquote><p>Fourth</p><blockquote><p>Ambiguous older</p></blockquote>
            <p>Inline inside older history</p><img src="https://example.com/tail.png"></blockquote>
            </blockquote></blockquote></blockquote>"""
        val plan = checkNotNull(ReaderQuotes.html(MailText.parsedBody(html)))
        assertEquals(4, plan.prior.size)
        assertTrue(plan.prior.last().uncompacted)
        val initial = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.AUTO, false, false, emptyMap())
        assertTrue(initial.sources.urls.isEmpty())
        assertFalse(initial.body.contains("Inline inside older history"))
        val last = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.AUTO, false, false, emptyMap(), quoteLimit = 6)
        assertTrue(last.body.contains("Inline inside older history"))
        assertTrue(last.body.contains("Ambiguous older"))
        assertTrue(last.body.contains("Remaining quoted text (not compacted)"))
        assertEquals(listOf("https://example.com/tail.png"), last.sources.urls)
        assertFalse(last.body.contains("https://example.com/tail.png"))
    }

    @Test fun escapedChevronHtmlOnlyTextWrappersKeepHistoryButActiveMarkupDoesNotFlatten() {
        val html = "<div>Current</div><div>&gt; Prior</div><div>&gt;&gt; Older</div>"
        val p = checkNotNull(ReaderQuotes.html(MailText.parsedBody(html)))
        assertEquals(2, p.prior.size)
        assertTrue(p.prior.last().body.joinToString("") { it.outerHtml() }.contains("Older"))
        val linked = "<p>Current</p><div>&gt; Prior</div><a href='https://example.com'>Link</a>"
        assertNull(ReaderQuotes.html(MailText.parsedBody(linked)))
        val image = "<p>Current</p><div>&gt; Prior</div><img src='cid:figure'>"
        assertNull(ReaderQuotes.html(MailText.parsedBody(image)))
    }

    @Test fun deepPlainAndHtmlArePaginatedPastOldSixtyFourLimit() {
        val plain = buildString {
            append("Current")
            for (depth in 1..90) append('\n').append(">".repeat(depth)).append(" History $depth")
        }
        val p = checkNotNull(ReaderQuotes.plain(plain))
        assertEquals(90, p.prior.size)
        assertEquals("History 90", p.prior.last().body)
        val html = buildString {
            append("<p>Current</p>")
            for (depth in 1..90) append("<blockquote><p>History $depth</p>")
            repeat(90) { append("</blockquote>") }
        }
        val first = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, false, false, emptyMap())
        assertEquals(90, first.quoteCount)
        assertFalse(first.body.contains("History 90"))
        val last = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, false, false, emptyMap(), quoteLimit = 90)
        assertTrue(last.body.contains("History 90"))
        assertTrue(last.actions.none { it.value is ReaderMarkup.Action.MoreQuotes })
    }
}
