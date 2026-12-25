package com.shomer.email.mail

import org.junit.Assert.*
import org.junit.Test

class ListUnsubscribeTest {
    @Test fun onlyAnExactMailtoAlternativeIsAccepted() {
        assertEquals(ListUnsubscribe.Request("User+tag@Example.test", "Unsubscribe café", "token=abc\nnext"),
            ListUnsubscribe.parse("(first) <https://example.test/remove>,\r\n\t" +
                "<MAILTO:User+tag%40Example.test?subject=Unsubscribe%20caf%C3%A9&body=token%3Dabc%0D%0Anext>"))
        assertEquals(ListUnsubscribe.Request("del%token@example.test", "", ""),
            ListUnsubscribe.parse("<mailto:del%25token@example.test>"))
        assertEquals("first@example.test", ListUnsubscribe.parse(
            "<mailto:first@example.test>, <mailto:second@example.test>")?.recipient)
        assertEquals("safe@example.test", ListUnsubscribe.parse(
            "<mailto:bad@example.test?bcc=other@example.test>, <mailto:safe@example.test>")?.recipient)
        for (header in listOf("<https://example.test/remove>", "mailto:a@example.test",
            "Unsubscribe: <mailto:a@example.test>", "<mailto:a@example.test> trailing",
            "<mailto:a@example.test>,", "<mailto:a@example.test>\n <mailto:b@example.test>",
            "<https://example.test/<mailto:a@example.test>>", "<mailto:a@example.test> (unclosed"))
            assertNull(header, ListUnsubscribe.parse(header))
    }

    @Test fun noHiddenFieldsMultipleRecipientsOrHeaderInjection() {
        val address = "one@example.test"
        for (target in listOf(
            "one@example.test,two@example.test", "one@example.test%2Ctwo@example.test",
            "Joe%20%3Cone@example.test%3E", "one%0D%0A@example.test",
            "one..two@example.test", "one@example..test", "one@-example.test",
            "one@example.test%3B", "one%40two@example.test", "one@example.test#fragment",
            "?to=one@example.test", "$address?to=two@example.test", "$address?cc=two@example.test",
            "$address?BCC=two@example.test", "$address?from=two@example.test",
            "$address?reply-to=two@example.test", "$address?subject=x%0D%0ABcc%3Aevil",
            "$address?subject=%E2%80%AEhidden", "$address?body=hello%00",
            "$address?body=x%0Dy", "$address?body=%FF", "$address?subject=%C0%AF",
            "$address?subject=x&SUBJECT=y", "$address?body=a&body=b",
            "$address?subject=x&", "$address?subject=%", "$address?subject=%G1",
            "$address?subject=" + "x".repeat(513), "$address?body=" + "x".repeat(4097),
            "$address?subject=" + "x".repeat(8192)
        )) assertNull(target.take(100), ListUnsubscribe.parse("<mailto:$target>"))
        assertEquals("a+b & c", ListUnsubscribe.parse(
            "<mailto:$address?body=a+b%20%26%20c>")?.body)
    }

    @Test fun rawHeaderIsPreservedOnlyWhenExactlyOneSafeFieldExists() {
        val header = "<MAILTO:One@Example.test?subject=UnSUB>"
        assertEquals(header, ListUnsubscribe.cachedHeader(arrayOf(header)))
        assertEquals("", ListUnsubscribe.cachedHeader(arrayOf(header, header)))
        assertEquals("", ListUnsubscribe.cachedHeader(null))
        assertEquals("", ListUnsubscribe.cachedHeader(arrayOf("<https://example.test/>")))
        assertEquals("", ListUnsubscribe.cachedHeader(arrayOf("x".repeat(8193))))
    }
}
