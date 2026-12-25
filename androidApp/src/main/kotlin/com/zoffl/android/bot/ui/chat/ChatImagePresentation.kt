package com.zoffl.android.bot.ui.chat

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.size.Precision
import coil3.size.Scale
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.ui.components.LoadingPill

val LocalChatImageLoader = staticCompositionLocalOf<ImageLoader?> { null }

private fun interface ImageOverlay {
    @Composable
    fun Content(imageWidth: Int, imageHeight: Int)
}

@Composable
fun ChatImagePreview(
    image: ChatImage,
    modifier: Modifier = Modifier,
    backgroundColor: Color,
) {
    ChatImageRenderer(
        image = image,
        modifier = modifier.size(width = 320.dp, height = 240.dp),
        contentDescription = stringResource(R.string.chat_attached_image),
        maxDimension = 512,
    )
}

@Composable
fun ChatImageThumbnail(
    image: ChatImage,
    modifier: Modifier,
    maxDimension: Int,
) {
    val painter = rememberChatImagePainter(image, maxDimension)
    val state by painter.state.collectAsState()
    Box(modifier, contentAlignment = Alignment.Center) {
        when (state) {
            is AsyncImagePainter.State.Success -> {
                Image(painter, contentDescription = stringResource(R.string.chat_attached_image), modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
            is AsyncImagePainter.State.Error -> Text(stringResource(R.string.chat_image_load_error), color = MaterialTheme.colorScheme.error)
            else -> Unit
        }
    }
}

@Composable
fun ToolScreenshot(
    image: ChatImage,
    normalizedClickPosition: Pair<Float, Float>?,
    modifier: Modifier,
) {
    val markerColor = MaterialTheme.colorScheme.primary
    val clickLocationDescription = stringResource(R.string.chat_click_location)
    ChatImageRenderer(
        image = image,
        modifier = modifier.height(560.dp),
        contentDescription = stringResource(R.string.chat_device_screenshot),
        maxDimension = 1536,
        overlay = ImageOverlay { imageWidth, imageHeight ->
            if (normalizedClickPosition != null) {
                Canvas(Modifier.fillMaxSize().semantics { contentDescription = clickLocationDescription }) {
                    val scale = minOf(size.width / imageWidth, size.height / imageHeight)
                    val width = imageWidth * scale
                    val height = imageHeight * scale
                    val center = Offset(
                        (size.width - width) / 2 + normalizedClickPosition.first * width,
                        (size.height - height) / 2 + normalizedClickPosition.second * height,
                    )
                    drawCircle(markerColor.copy(alpha = 0.22f), 12.dp.toPx(), center)
                    drawCircle(markerColor, 12.dp.toPx(), center, style = Stroke(2.dp.toPx()))
                    drawCircle(markerColor, 3.dp.toPx(), center)
                }
            }
        },
    )
}

@Composable
private fun ChatImageRenderer(
    image: ChatImage,
    modifier: Modifier,
    contentDescription: String,
    maxDimension: Int,
    overlay: ImageOverlay? = null,
) {
    val painter = rememberChatImagePainter(image, maxDimension)
    val state by painter.state.collectAsState()
    Box(modifier, contentAlignment = Alignment.Center) {
        when (val current = state) {
            is AsyncImagePainter.State.Success -> {
                Image(painter, contentDescription = contentDescription, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                val loaded = current.result.image
                overlay?.Content(loaded.width, loaded.height)
            }
            is AsyncImagePainter.State.Error -> Text(stringResource(R.string.chat_image_load_error), color = MaterialTheme.colorScheme.error)
            else -> Unit
        }
        val loading = state is AsyncImagePainter.State.Loading || state == AsyncImagePainter.State.Empty
        LoadingPill(
            loading,
            containerColor = MaterialTheme.colorScheme.background,
            testTag = "loading-layer",
            modifier = Modifier.align(Alignment.Center),
        )
    }
}

@Composable
private fun rememberChatImagePainter(image: ChatImage, maxDimension: Int): AsyncImagePainter {
    val context = LocalContext.current
    val imageLoader = LocalChatImageLoader.current ?: SingletonImageLoader.get(context)
    val request = remember(context, image, maxDimension) {
        chatImageRequest(context, image, maxDimension)
    }
    return rememberAsyncImagePainter(model = request, imageLoader = imageLoader, contentScale = ContentScale.Fit)
}

fun chatImageRequest(context: Context, image: ChatImage, fullSize: Boolean = false): ImageRequest =
    chatImageRequest(context, image, if (fullSize) 1536 else 512)

fun chatImageRequest(context: Context, image: ChatImage, maxDimension: Int): ImageRequest =
    ImageRequest.Builder(context)
        .data(image)
        .size(maxDimension)
        .scale(Scale.FIT)
        .precision(Precision.INEXACT)
        .memoryCacheKeyExtra("maxDimension", maxDimension.toString())
        .build()
