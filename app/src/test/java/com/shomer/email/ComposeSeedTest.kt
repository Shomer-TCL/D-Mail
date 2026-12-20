package com.shomer.email

import android.content.Intent
import android.os.Parcel
import com.shomer.email.ui.ComposeActivity
import com.shomer.email.ui.ComposeSeed
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = TestDMailApp::class)
class ComposeSeedTest {
    private fun draft() = Intent(RuntimeEnvironment.getApplication(), ComposeActivity::class.java)
        .putExtra(ComposeActivity.EXTRA_ACCOUNT_ID, "reply-account")
        .putExtra(ComposeActivity.EXTRA_TO, "person@example.test")
        .putExtra(ComposeActivity.EXTRA_CC, "copy@example.test")
        .putExtra(ComposeActivity.EXTRA_SUBJECT, "Re: Test")
        .putExtra(ComposeActivity.EXTRA_IN_REPLY_TO, "<id@example.test>")
        .putExtra(ComposeActivity.EXTRA_REFERENCES, "<older@example.test> <id@example.test>")

    @Test fun lineHeavyReplyFitsEntireParcelAndKeepsRoutingAndThreadingExact() {
        val intent = draft()
        val body = ComposeSeed.putBody(intent, "\n\n", "\n".repeat(256 * 1024), quote = true)!!
        assertTrue(body.truncated)
        assertTrue(body.text.startsWith("\n\n> \n> "))
        val parcel = Parcel.obtain()
        try {
            intent.writeToParcel(parcel, 0)
            assertTrue(parcel.dataSize() <= ComposeSeed.MAX_INTENT_BYTES)
            parcel.setDataPosition(0)
            val received = Intent.CREATOR.createFromParcel(parcel)
            assertEquals("reply-account", received.getStringExtra(ComposeActivity.EXTRA_ACCOUNT_ID))
            assertEquals("person@example.test", received.getStringExtra(ComposeActivity.EXTRA_TO))
            assertEquals("copy@example.test", received.getStringExtra(ComposeActivity.EXTRA_CC))
            assertEquals("Re: Test", received.getStringExtra(ComposeActivity.EXTRA_SUBJECT))
            assertEquals("<id@example.test>", received.getStringExtra(ComposeActivity.EXTRA_IN_REPLY_TO))
            assertEquals("<older@example.test> <id@example.test>", received.getStringExtra(ComposeActivity.EXTRA_REFERENCES))
            assertEquals(body.text, received.getStringExtra(ComposeActivity.EXTRA_BODY))
        } finally {
            parcel.recycle()
        }
    }

    @Test fun formattingPreservesSmallQuotesAndNeverSplitsAnEmoji() {
        assertEquals(ComposeSeed.Body("\n\n> A\n> B\n> C\n> ", false),
            ComposeSeed.formatBody("\n\n", "A\r\nB\rC\n", quote = true, budget = 100))
        assertEquals(ComposeSeed.Body("header\n\na", true),
            ComposeSeed.formatBody("header\n\n", "a😀b", quote = false, budget = 10))
        assertEquals(ComposeSeed.Body("> a", true),
            ComposeSeed.formatBody("", "a😀b", quote = true, budget = 4))
        assertEquals(ComposeSeed.Body("> 😀", false),
            ComposeSeed.formatBody("", "😀", quote = true, budget = 4))
    }

    @Test fun oversizedEnvelopeNeverReceivesBody() {
        val large = draft().putExtra(ComposeActivity.EXTRA_TO, "a".repeat(60 * 1024))
        assertNull(ComposeSeed.putBody(large, "", "text", quote = false))
        assertFalse(large.hasExtra(ComposeActivity.EXTRA_BODY))
    }
}
