package com.shomer.email.ui

import org.junit.Assert.*
import org.junit.Test

/** Synthetic MIME bodies: no original messages or fetched resources. */
class ReaderMarkup018Test {
    private val document = """
        <meta name="viewport" content="width=device-width"><title>Not body text</title>
        <style>secret-css-example { color:red; }</style>
        <div>Readable current message</div><p>Second paragraph</p>
        <ul><li>First item</li><li>Second item</li></ul>
        <script>secret-script-example</script>
        <a href="https://example.com/details">Useful link</a>
        <img src="https://example.com/figure.png" onerror="secret-handler">
    """.trimIndent()

    @Test fun malformedDocumentInPlainPartUsesSameSafeRendererForEveryMode() {
        for (mode in SafeWebView.RenderMode.entries) {
            val prepared = ReaderMarkup.prepare(document, null, mode, true, false, emptyMap())
            assertTrue(prepared.body.contains("Readable current message"))
            assertTrue(prepared.body.contains("Second paragraph"))
            assertTrue(prepared.body.contains("First item"))
            assertTrue(prepared.body.contains("Second item"))
            for (hidden in listOf("&lt;meta", "&lt;title", "&lt;style", "Not body text",
                    "secret-css-example", "secret-script-example", "secret-handler",
                    "https://example.com/figure.png", "https://example.com/details"))
                assertFalse("$mode leaked $hidden", prepared.body.contains(hidden))
            assertTrue(prepared.actions.values.contains(ReaderMarkup.Action.Link("https://example.com/details")))
            val expectedImages = if (mode == SafeWebView.RenderMode.TEXT) emptyList()
                else listOf("https://example.com/figure.png")
            assertEquals(expectedImages, prepared.sources.urls)
            assertEquals(expectedImages.map { ReaderMarkup.Action.Image(it) },
                prepared.actions.values.filterIsInstance<ReaderMarkup.Action.Image>())
            assertTrue(prepared.resources.isEmpty())
            if (!mode.formatted) assertTrue(prepared.body.contains("• First item"))
        }
    }

    @Test fun onceEscapedDocumentIsRecoveredWithoutDecodingOrdinaryExamples() {
        val whole = "<!doctype html><html><head><title>Hidden title</title></head><body><p>Hello &amp; goodbye</p></body></html>"
        val escaped = ReaderMarkup.escape(whole)
        for (body in listOf(whole, escaped)) {
            val parsed = ReaderMarkup.prepare(body, null, SafeWebView.RenderMode.TEXT, false, false, emptyMap())
            assertTrue(parsed.body.contains("Hello &amp; goodbye"))
            assertFalse(parsed.body.contains("Hidden title"))
            assertFalse(parsed.body.contains("&lt;html"))
        }
        for (ordinary in listOf(
            "Example: <html><body><p>literal</p></body></html>",
            "```html\n$htmlCode\n```",
            "<meta name=\"example\">",
            "<p>standalone code fragment</p>",
            "&lt;p&gt;escaped code&lt;/p&gt;",
            "<html>literal placeholder",
            "Actual plain text &lt;div&gt; stays literal"
        )) {
            val parsed = ReaderMarkup.prepare(ordinary, null, SafeWebView.RenderMode.TEXT, false, false, emptyMap())
            assertEquals("<pre>${ReaderMarkup.escape(ordinary)}</pre>", parsed.body)
        }
    }

    @Test fun genuinePlainStillWinsButMisclassifiedDocumentUsesRealHtmlAlternative() {
        val alternative = "<p>Authoritative HTML alternative</p><img src=\"https://example.com/alternate.png\">"
        val plain = ReaderMarkup.prepare("Genuine plain text", alternative, SafeWebView.RenderMode.TEXT,
            false, false, emptyMap())
        assertTrue(plain.body.contains("Genuine plain text"))
        assertFalse(plain.body.contains("Authoritative HTML alternative"))
        val repaired = ReaderMarkup.prepare(document, alternative, SafeWebView.RenderMode.TEXT_IMG,
            false, false, emptyMap())
        assertTrue(repaired.body.contains("Authoritative HTML alternative"))
        assertFalse(repaired.body.contains("Readable current message"))
        assertEquals(listOf("https://example.com/alternate.png"), repaired.sources.urls)
    }

    @Test fun linkedImageAndTextActionsAreIndependentAndGated() {
        val html = """<table><tr><td><a href="https://example.com/left"><img src="https://example.com/a.png"></a></td>
            <td><a href="https://example.com/center">Long middle <strong>link label</strong><template>secret hidden label</template></a></td>
            <td><a href="https://example.com/right"><img src="https://example.com/b.png"></a></td></tr></table>"""
        val p = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, true, false, emptyMap())
        val expected = listOf(
            ReaderMarkup.Action.Link("https://example.com/left"), ReaderMarkup.Action.Image("https://example.com/a.png"),
            ReaderMarkup.Action.Link("https://example.com/center"), ReaderMarkup.Action.Link("https://example.com/right"),
            ReaderMarkup.Action.Image("https://example.com/b.png")
        )
        assertEquals(expected, p.actions.values.toList())
        val middle = p.actions.entries.single { it.value == expected[2] }
        assertEquals("Long middle link label", p.actionLabels[middle.key])
        assertFalse(p.body.contains("secret hidden label"))
        assertTrue(p.actionLabels.values.none { it.contains("secret hidden label") })
        for ((id, action) in p.actions) if (action is ReaderMarkup.Action.Image) {
            assertTrue(p.body.contains("<a class=\"dmail-image-action\" href=\"$id\">External image · OK to load</a>"))
        }
        // An image-only destination is still offered by the deliberate typed picker;
        // blocked images must not generate a nested hyperlink around their own action.
        for ((id, action) in p.actions) if (action == expected[0] || action == expected[3])
            assertFalse(p.body.contains("<a href=\"$id\">"))
        assertFalse(p.body.contains("example.com"))
        val text = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.TEXT, false, false, emptyMap())
        assertTrue(text.actions.isEmpty())
        assertTrue(text.sources.urls.isEmpty())
        assertFalse(text.body.contains("External image"))
        assertTrue(text.body.contains("Long middle"))
        val blockedLinks = ReaderMarkup.prepare(null, html, SafeWebView.RenderMode.HTML, false, false, emptyMap())
        assertEquals(2, blockedLinks.actions.size)
        assertTrue(blockedLinks.actions.values.all { it is ReaderMarkup.Action.Image })
    }

    private companion object {
        const val htmlCode = "<html><body><p>literal code</p></body></html>"
    }
}
