package com.zoffl.mybot.ui.chat

import android.graphics.ImageDecoder
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatImages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal actual fun ToolScreenshot(image: ChatImage, click: Pair<Float, Float>?, modifier: Modifier) {
    val context = LocalContext.current
    val images = remember(context) { ChatImages(context.applicationContext) }
    val bitmap by produceState<ImageBitmap?>(null, image.path) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(images.file(image))) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }.asImageBitmap()
            }.getOrNull()
        }
    }
    val decoded = bitmap
    val markerColor = MaterialTheme.colorScheme.primary
    Box(modifier.height(560.dp), contentAlignment = Alignment.Center) {
        if (decoded == null) {
            Text("Loading screenshot", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Image(decoded, contentDescription = "Device screenshot", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            if (click != null) {
                Canvas(Modifier.fillMaxSize().semantics { contentDescription = "Click location" }) {
                    val scale = minOf(size.width / decoded.width, size.height / decoded.height)
                    val width = decoded.width * scale
                    val height = decoded.height * scale
                    val center = Offset((size.width - width) / 2 + click.first * width, (size.height - height) / 2 + click.second * height)
                    drawCircle(markerColor.copy(alpha = 0.22f), 12.dp.toPx(), center)
                    drawCircle(markerColor, 12.dp.toPx(), center, style = Stroke(2.dp.toPx()))
                    drawCircle(markerColor, 3.dp.toPx(), center)
                }
            }
        }
    }
}
