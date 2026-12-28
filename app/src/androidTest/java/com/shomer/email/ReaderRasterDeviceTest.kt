package com.shomer.email

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.content.ContentUris
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import com.shomer.email.attach.AttachmentCache
import com.shomer.email.mail.ImageSource
import com.shomer.email.ui.ReaderOriginalImage
import java.io.ByteArrayInputStream
import java.io.File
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

    @Test fun diskPreviewDownsamplesPanoramaBeyondLegacyWidthAndSourceBytes() {
        if (!FlavorConfig.IMAGES) return
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("wide-raster-", ".jpg", ctx.cacheDir)
        try {
            // Small pixel allocation despite the wide dimension. Padding after
            // valid JPEG data exercises the production file decoder above 2 MiB.
            file.writeBytes(fixture(10_000, 16, alpha = false))
            file.appendBytes(ByteArray(2 * 1024 * 1024 + 1))
            val result = ReaderImages.decode(file, 256 * 1024, 150_000)
            assertTrue(result is ReaderImages.Decode.Ready)
            val raster = (result as ReaderImages.Decode.Ready).raster
            assertTrue(raster.pixels <= 150_000L)
            assertTrue(raster.bytes.size <= 256 * 1024)
        } finally { file.delete() }
    }

    @Test fun moreThanEightImageReferencesRemainAvailableWithoutRetainingAllRasters() {
        if (!FlavorConfig.IMAGES) return
        val urls = (1..12).map { "cid:extra-$it" }
        val markup = urls.joinToString("") { "<img src=\"$it\">" }
        val prepared = ReaderMarkup.prepare(null, markup, SafeWebView.RenderMode.HTML, false, false, emptyMap())
        assertEquals(urls, prepared.sources.urls)
        assertTrue(prepared.resources.isEmpty())
        assertEquals(8, ReaderImages.automaticSources(SafeWebView.RenderMode.HTML, true,
            urls, emptySet(), emptySet(), emptySet()).size)
        val auto = ReaderMarkup.prepare(null, markup, SafeWebView.RenderMode.HTML, false, false, emptyMap(),
            imagePresentation = ReaderMarkup.ImagePresentation(automaticEnabled = true))
        val actionable = auto.actions.values.filterIsInstance<ReaderMarkup.Action.Image>().map { it.source }
        assertTrue(actionable.containsAll(urls.drop(8)))
        val attempted = urls.take(8).toSet()
        assertTrue(ReaderImages.automaticSources(SafeWebView.RenderMode.HTML, true,
            urls, attempted, emptySet(), emptySet()).isEmpty())
    }

    @Test fun explicitOriginalSaveKeepsFullSyntheticFileAndDoesNotPublishWhenOwnershipLost() {
        if (!ReaderOriginalImage.maySave()) {
            assertTrue(runCatching { HttpFetcher.originalTo("https://example.test/shape.png", File("unused")) }
                .exceptionOrNull() is IllegalArgumentException)
            return
        }
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val data = fixture(1200, 800, alpha = false)
        val number = (System.nanoTime() % 1_000_000_000).toInt().let { if (it < 0) -it else it }.coerceAtLeast(1)
        val filename = ReaderOriginalImage.name(number, "image/jpeg")
        val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        fun matches(): List<android.net.Uri> {
            val found = mutableListOf<android.net.Uri>()
            ctx.contentResolver.query(downloads, arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME}=?", arrayOf(filename), null)?.use { cursor ->
                while (cursor.moveToNext()) found.add(ContentUris.withAppendedId(downloads, cursor.getLong(0)))
            }
            return found
        }
        assertTrue(matches().isEmpty())
        val lease = AttachmentCache.lease(ctx.cacheDir, "synthetic-raster-save")
        var staged: File? = null
        try {
            val saved = AttachmentCache.withTemporary(lease) { temp ->
                staged = temp
                val copied = temp.outputStream().use { output ->
                    ImageSource.copy(ByteArrayInputStream(data), output, AttachmentCache.MAX_BYTES)
                }
                assertEquals(data.size.toLong(), copied)
                val info = checkNotNull(ReaderOriginalImage.inspect(temp, "image/jpeg"))
                assertEquals(1200, info.width)
                assertEquals(800, info.height)
                assertEquals("image/jpeg", info.mime)
                val refused = ReaderOriginalImage.publish(ctx, temp, "image/jpeg", number,
                    commitWhileOwned = { false }, checkActive = {})
                assertEquals(ReaderOriginalImage.Result.LocalFailure, refused)
                assertTrue("No cancelled Downloads entry", matches().isEmpty())
                ReaderOriginalImage.publish(ctx, temp, "image/jpeg", number,
                    commitWhileOwned = { publish -> publish() }, checkActive = {})
            }
            assertTrue(saved is ReaderOriginalImage.Result.Saved)
            assertFalse(checkNotNull(staged).exists())
            val published = matches().single()
            val actual = checkNotNull(ctx.contentResolver.openInputStream(published)?.use { it.readBytes() })
            assertArrayEquals(data, actual)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(actual, 0, actual.size, bounds)
            assertEquals(1200, bounds.outWidth)
            assertEquals(800, bounds.outHeight)
        } finally {
            matches().forEach { ctx.contentResolver.delete(it, null, null) }
        }
    }
}
