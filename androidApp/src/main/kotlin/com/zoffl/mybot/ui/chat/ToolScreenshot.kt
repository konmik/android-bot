package com.zoffl.mybot.ui.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.chat.ChatImagePresentation
import com.zoffl.mybot.gateway.chat.ChatImageRequest
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.ui.components.LoadingLayer
import com.zoffl.mybot.util.Result

@Composable
fun ToolScreenshot(
    image: ChatImage,
    normalizedClickPosition: Pair<Float, Float>?,
    modifier: Modifier,
    images: Map<ChatImageRequest, ChatImagePresentation>,
    onImageVisible: (ChatImageRequest) -> Unit,
) {
    val request = ChatImageRequest(image, fullSize = true)
    LaunchedEffect(request, onImageVisible) { onImageVisible(request) }
    val rendered = rememberRenderedChatImage(images[request])
    val markerColor = MaterialTheme.colorScheme.primary
    Box(modifier.height(560.dp), contentAlignment = Alignment.Center) {
        if (rendered is Result.Success) {
            val bitmap = rendered.value
            Image(bitmap, contentDescription = "Device screenshot", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            if (normalizedClickPosition != null) {
                Canvas(Modifier.fillMaxSize().semantics { contentDescription = "Click location" }) {
                    val scale = minOf(size.width / bitmap.width, size.height / bitmap.height)
                    val width = bitmap.width * scale
                    val height = bitmap.height * scale
                    val center = Offset((size.width - width) / 2 + normalizedClickPosition.first * width, (size.height - height) / 2 + normalizedClickPosition.second * height)
                    drawCircle(markerColor.copy(alpha = 0.22f), 12.dp.toPx(), center)
                    drawCircle(markerColor, 12.dp.toPx(), center, style = Stroke(2.dp.toPx()))
                    drawCircle(markerColor, 3.dp.toPx(), center)
                }
            }
        }
        if (rendered is Result.Failure) Text(rendered.error, color = MaterialTheme.colorScheme.error)
        LoadingLayer(rendered == null, Modifier.matchParentSize(), backgroundColor = MaterialTheme.colorScheme.surface)
    }
}
