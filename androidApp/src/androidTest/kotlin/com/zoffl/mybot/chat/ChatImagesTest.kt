package com.zoffl.mybot.chat

import coil3.SingletonImageLoader
import coil3.decode.DataSource
import coil3.request.ErrorResult
import coil3.request.SuccessResult
import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.ui.chat.chatImageRequest
import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.chat.ChatAttachmentStore

class ChatImagesTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun transparentAvifAndIconImportsPreserveTheirOriginalBytes() = runBlocking {
        val fixtures = listOf(
            Triple("avif", "image/avif", "AAAAIGZ0eXBhdmlmAAAAAGF2aWZtaWYxbWlhZk1BMUIAAAGGbWV0YQAAAAAAAAAhaGRscgAAAAAAAAAAcGljdAAAAAAAAAAAAAAAAAAAAAAOcGl0bQAAAAAAAQAAACxpbG9jAAAAAEQAAAIAAQAAAAEAAAHDAAAAKAACAAAAAQAAAa4AAAAVAAAAQmlpbmYAAAAAAAIAAAAaaW5mZQIAAAAAAQAAYXYwMUNvbG9yAAAAABppbmZlAgAAAAACAABhdjAxQWxwaGEAAAAAGmlyZWYAAAAAAAAADmF1eGwAAgABAAEAAADDaXBycAAAAJ1pcGNvAAAAFGlzcGUAAAAAAAAAEAAAABAAAAAQcGl4aQAAAAADCAgIAAAADGF2MUOBAAwAAAAAE2NvbHJuY2x4AAEADQAGgAAAAA5waXhpAAAAAAEIAAAADGF2MUOBABwAAAAAOGF1eEMAAAAAdXJuOm1wZWc6bXBlZ0I6Y2ljcDpzeXN0ZW1zOmF1eGlsaWFyeTphbHBoYQAAAAAeaXBtYQAAAAAAAAACAAEEAQKDBAACBAEFhgcAAABFbWRhdBIACgUYDP/YVDIKFAAMMQABfuuP8BIACgkYDP/aICGg0IAyGRTHh4ZlAgggnlAAAAA63EF+Ykjlby/+M6A="),
            Triple("img", "image/x-ico", "AAABAAEAEBAAAAAAIABdAAAAFgAAAIlQTkcNChoKAAAADUlIRFIAAAAQAAAAEAgGAAAAH/P/YQAAACRJREFUeJxj5BKRY6AEMFGke9QAMGBioBAwjRrAMBoGDJSHAQA4UwBcoIkqsAAAAABJRU5ErkJggg=="),
        )
        val images = StoredChatImages(context, ioDispatcher = Dispatchers.IO)
        val attachments = ChatAttachmentStore(context)
        val session = "image-test-${System.nanoTime()}"
        for ((extension, mime, encoded) in fixtures) {
            val source = File.createTempFile("transparent-", ".$extension", context.cacheDir)
            try {
                val original = Base64.decode(encoded, Base64.DEFAULT)
                source.writeBytes(original)
                val image = images.import(session, Uri.fromFile(source)).assertSuccess()
                assertEquals(mime, image.mimeType)
                assertTrue(image.path.endsWith(".$extension"))
                assertArrayEquals(original, attachments.file(image).assertSuccess().readBytes())
            } finally { source.delete() }
        }
    }

    @Test
    fun oversizedStillImagesFailWithoutSavingAnAttachment() = runBlocking {
        val session = "image-test-${System.nanoTime()}"
        val images = StoredChatImages(context, ioDispatcher = Dispatchers.IO)
        for ((extension, format) in listOf("png" to Bitmap.CompressFormat.PNG, "webp" to Bitmap.CompressFormat.WEBP_LOSSLESS)) {
            val source = File.createTempFile("oversized-", ".$extension", context.cacheDir)
            val bitmap = Bitmap.createBitmap(4097, 4096, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.RED)
                source.outputStream().use { assertTrue(bitmap.compress(format, 100, it)) }
            } finally {
                bitmap.recycle()
            }
            try {
                images.import(session, Uri.fromFile(source)).assertFailure()
                val directory = File(context.filesDir, "linux/data/sessions/$session/attachments")
                assertTrue(directory.listFiles().isNullOrEmpty())
            } finally {
                source.delete()
            }
        }
    }

    @Test
    fun imagePresentationsHaveBoundedDimensionsWithoutUpscaling() = runBlocking {
        val session = "image-test-${System.nanoTime()}"
        val attachments = ChatAttachmentStore(context)
        for ((width, height) in listOf(2000 to 1000, 20 to 10)) {
            val source = File.createTempFile("display-", ".png", context.cacheDir)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.RED)
                source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
            try {
                val image = attachments.save(session, source, "png", "image/png").assertSuccess()
                for ((fullSize, maxDimension) in listOf(true to 1536, false to 512)) {
                    val decoded = loadImage(image, fullSize).image
                    assertEquals(minOf(width, maxDimension), decoded.width)
                    assertEquals(minOf(width, maxDimension) / 2, decoded.height)
                }
            } finally {
                source.delete()
            }
        }
    }

    @Test
    fun opaquePngBecomesJpegWithAspectRatioAndNoUpscaling() = runBlocking {
        val session = "image-test-${System.nanoTime()}"
        val images = StoredChatImages(context, ioDispatcher = Dispatchers.IO)
        val attachments = ChatAttachmentStore(context)
        for ((width, height) in listOf(2000 to 1000, 20 to 10)) {
            val source = File.createTempFile("opaque-", ".png", context.cacheDir)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.RED)
            source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            try {
                val image = images.import(session, Uri.fromFile(source)).assertSuccess()
                assertEquals("image/jpeg", image.mimeType)
                val decoded = BitmapFactory.decodeFile(attachments.file(image).assertSuccess().path)
                assertEquals(minOf(width, 1536), decoded.width)
                assertEquals(minOf(width, 1536) / 2, decoded.height)
                decoded.recycle()
            } finally {
                source.delete()
            }
        }
    }

    @Test
    fun transparentPngAndAnimatedGifKeepTheirOriginalBytes() = runBlocking {
        val session = "image-test-${System.nanoTime()}"
        val images = StoredChatImages(context, ioDispatcher = Dispatchers.IO)
        val attachments = ChatAttachmentStore(context)
        val png = File.createTempFile("alpha-", ".png", context.cacheDir)
        val bitmap = Bitmap.createBitmap(1600, 10, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        bitmap.setPixel(1599, 9, Color.TRANSPARENT)
        png.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val gif = File.createTempFile("animated-", ".gif", context.cacheDir)
        gif.writeBytes(Base64.decode("R0lGODlhAgACAIEAAP8AAAAAAAAAAAAAACH/C05FVFNDQVBFMi4wAwEAAAAh+QQACgAAACwAAAAAAgACAAAIBgABCAQQEAAh+QQBCgABACwAAAAAAgACAIEAAP8AAAAAAAAAAAAIBgABCAQQEAA7", Base64.DEFAULT))
        val apng = File.createTempFile("animated-", ".png", context.cacheDir)
        apng.writeBytes(Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAACGFjVEwAAAACAAAAAPONk3AAAAAaZmNUTAAAAAAAAAAEAAAABAAAAAAAAAAAAAEACgAAV3ID4QAAABFJREFUeJxj/M+AAExIbDwcADPRAQcw5+FMAAAAGmZjVEwAAAABAAAABAAAAAQAAAAAAAAAAAABAAoAAMwB6TUAAAAXZmRBVAAAAAJ4nGNkYPjPAANMcBZeDgAx0wEHYUI4+QAAAABJRU5ErkJggg==", Base64.DEFAULT))
        val webp = File.createTempFile("animated-", ".webp", context.cacheDir)
        webp.writeBytes(Base64.decode("UklGRsQAAABXRUJQVlA4WAoAAAACAAAAAwAAAwAAQU5JTQYAAAAAAAAAAABBTk1GSgAAAAAAAAAAAAMAAAMAAGQAAAJWUDggMgAAADABAJ0BKgQABAABQCYloAADcAD+8ut///mwP/bz/wR6Af//0uD//pcH//S4P/SkAAAAQU5NRkYAAAAAAAAAAAADAAADAABkAAAAVlA4IC4AAAA0AQCdASoEAAQAAAAmJaAAA3AA/vtV4///S4P/+lwf/9Lg/9Lg//rV5Vesq6AA", Base64.DEFAULT))
        try {
            for ((source, mime) in listOf(png to "image/png", gif to "image/gif", apng to "image/png", webp to "image/webp")) {
                val image = images.import(session, Uri.fromFile(source)).assertSuccess()
                assertEquals(mime, image.mimeType)
                assertArrayEquals(source.readBytes(), attachments.file(image).assertSuccess().readBytes())
            }
        } finally {
            png.delete()
            gif.delete()
            apng.delete()
            webp.delete()
        }
    }

    @Test
    fun finalImageSurvivesAnotherFailedImportAndPreviewUsesMemory() = runBlocking {
        val images = StoredChatImages(context, ioDispatcher = Dispatchers.IO)
        val attachments = ChatAttachmentStore(context)
        val session = "image-test-${System.nanoTime()}"
        val source = File.createTempFile("cache-", ".png", context.cacheDir)
        val bitmap = Bitmap.createBitmap(8, 4, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        try {
            val image = images.import(session, Uri.fromFile(source)).assertSuccess()
            assertEquals(image, images.import(session, Uri.fromFile(source)).assertSuccess())
            val finalFile = attachments.file(image).assertSuccess()
            val preview = loadImage(image)
            val cached = loadImage(image)
            assertEquals(DataSource.MEMORY_CACHE, cached.dataSource)
            assertSame(preview.image, cached.image)
            val invalid = chatImageRequest(context, image.copy(path = "/invalid-image-reference"))
            assertTrue(SingletonImageLoader.get(context).execute(invalid) is ErrorResult)
            source.writeText("invalid image")
            images.import(session, Uri.fromFile(source)).assertFailure()
            assertTrue(finalFile.isFile)
            assertEquals(8, BitmapFactory.decodeFile(finalFile.path).width)
        } finally {
            source.delete()
        }
    }

    private suspend fun loadImage(image: ChatImage, fullSize: Boolean = false): SuccessResult {
        val result = SingletonImageLoader.get(context).execute(chatImageRequest(context, image, fullSize))
        if (result is ErrorResult) throw AssertionError("Could not load the fixture image.", result.throwable)
        return result as SuccessResult
    }
}
