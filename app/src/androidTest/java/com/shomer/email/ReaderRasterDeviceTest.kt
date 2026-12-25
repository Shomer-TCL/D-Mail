package com.shomer.email

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.shomer.email.mail.HttpFetcher
import com.shomer.email.ui.ReadPrivacyPolicy
import com.shomer.email.ui.ReaderImages
import com.shomer.email.ui.ReaderMarkup
import com.shomer.email.ui.SafeWebView
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Native decoder proof using only solid colors and simple geometric fixtures. */
@RunWith(AndroidJUnit4::class)
class ReaderRasterDeviceTest {
    private fun fixture(width: Int, height: Int, alpha: Boolean): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.setHasAlpha(alpha)
            bitmap.eraseColor(if (alpha) Color.TRANSPARENT else Color.rgb(30, 90, 130))
            val paint = Paint().apply { color = Color.rgb(210, 80, 40) }
            Canvas(bitmap).drawRect(0f, 0f, width / 2f, height / 2f, paint)
            val out = ByteArrayOutputStream()
            assertTrue(bitmap.compress(if (alpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 90, out))
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun eightNormalLargeSourcesAreDownsampledAndRenderedAsApprovedStaticResources() {
        if (!FlavorConfig.IMAGES) {
            assertFalse(ReadPrivacyPolicy.mayRenderImages(true))
            assertTrue(ReadPrivacyPolicy.contentSecurityPolicy(true).contains("img-src 'none'"))
            // Gate is checked before any URL, connection or byte fetch.
            assertTrue(runCatching { HttpFetcher.getImage("https://example.test/shape.png", 10) }
                .exceptionOrNull() is IllegalArgumentException)
            return
        }
        var images = emptyMap<String, ReaderImages.Raster>()
        val fixtureUrls = (1..8).map { "cid:shape-$it" }
        for ((index, src) in fixtureUrls.withIndex()) {
            val width = if (index % 2 == 0) 1200 else 1600
            val height = if (index % 2 == 0) 800 else 1200
            val data = fixture(width, height, alpha = index % 2 != 0)
            assertTrue("Fixture exceeds old source pixel cap", width.toLong() * height > ReaderImages.MAX_IMAGE_PIXELS)
            val admission = ReaderImages.admit(images, src, 8, explicitTap = false) { allowance ->
                ReaderImages.decode(data, allowance.bytes, allowance.pixels)
            }
            assertNull("Synthetic normal raster must load", admission.failure)
            val raster = checkNotNull(admission.images[src])
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raster.bytes, 0, raster.bytes.size, bounds)
            assertTrue(bounds.outWidth in 1..480 && bounds.outHeight in 1..1024)
            assertEquals(bounds.outWidth.toLong() * bounds.outHeight, raster.pixels)
            assertTrue(raster.pixels <= 150_000 && raster.bytes.size <= 256 * 1024)
            images = admission.images
        }
        val budget = ReaderImages.Budget(images.values)
        assertEquals(8, budget.count)
        assertTrue(budget.bytes <= ReaderImages.MAX_TOTAL_BYTES && budget.pixels <= ReaderImages.MAX_TOTAL_PIXELS)
        val markup = fixtureUrls.joinToString("") { "<img src=\"$it\">" }
        val prepared = ReaderMarkup.prepare(null, markup, SafeWebView.RenderMode.HTML, false, false, images)
        assertEquals(8, prepared.resources.size)
        assertTrue(prepared.resources.keys.all { it.startsWith(ReaderImages.ORIGIN) })
        assertFalse(prepared.body.contains("cid:"))
    }

    @Test fun encodedBudgetRetriesAtSmallerSampleAndInvalidBytesStayUnsupported() {
        if (!FlavorConfig.IMAGES) return
        val data = fixture(1600, 900, alpha = false)
        val normal = ReaderImages.decode(data, 256 * 1024, 150_000) as ReaderImages.Decode.Ready
        val small = ReaderImages.decode(data, 1024, 150_000) as ReaderImages.Decode.Ready
        assertTrue(small.raster.bytes.size <= 1024)
        assertTrue(small.raster.pixels <= normal.raster.pixels)
        assertEquals(ReaderImages.Decode.Refused(ReaderImages.Failure.UNSUPPORTED),
            ReaderImages.decode(byteArrayOf(1, 2, 3), 1024, 150_000))
        assertEquals(ReaderImages.Decode.Refused(ReaderImages.Failure.TOO_LARGE),
            ReaderImages.decode(ByteArray(2 * 1024 * 1024 + 1), 1024, 150_000))
    }
}
