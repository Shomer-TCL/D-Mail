package com.shomer.email.mail

import org.junit.Assert.*
import org.junit.Test

class MailtoLinkTest {
    @Test fun decodesUtf8ButNotPlusAndPreservesVisibleFields() {
        val got = MailtoLink.parse(
            "MAILTO:news+box%40example.test?to=reply%40example.test&cc=team%40example.test&" +
                "subject=%D7%A9%D7%9C%D7%95%D7%9D%20%2B%20Hi&body=first%0D%0Asecond%20line%20%26%20more"
        )
        assertEquals(MailtoLink.Draft("news+box@example.test, reply@example.test", "team@example.test",
            "שלום + Hi", "first\nsecond line & more"), got)
    }

    @Test fun pathAndQueryRecipientsAreDeduplicatedAndVisible() {
        val got = MailtoLink.parse("mailto:one@example.test,two@example.test?cc=ONE@example.test,three@example.test")
        assertEquals("one@example.test, two@example.test", got?.to)
        assertEquals("three@example.test", got?.cc)
        assertEquals("tag+literal@example.test", MailtoLink.parse("mailto:?to=tag+literal@example.test")?.to)
    }

    @Test fun directlyLinkifiedAddressKeepsALiteralPercent() {
        val address = "zone%name@example.test"
        assertEquals(address, MailtoLink.parse(MailtoLink.fromBareAddress(address))?.to)
    }

    @Test fun rejectsHiddenInjectedMalformedAndOversizedTargets() {
        for (tail in listOf(
            "?bcc=third@example.test", "?from=other@example.test", "?subject=x%0D%0ABcc%3A%20z@example.test",
            "%0Aa@example.test", "?subject=%FF", "?subject=%Q1", "?subject=first&subject=second",
            "?body=hi%00", "?body=x%0Dy", "#fragment", "?body=" + "a".repeat(4097)
        )) assertNull(tail.take(100), MailtoLink.parse("mailto:first@example.test" + tail))
        assertNull(MailtoLink.parse("mailto:?cc=cc@example.test"))
        assertNull(MailtoLink.parse("mailto:bad"))
    }
}
