package com.zoffl.mybot.ui.chat

import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.chat.ChatImage
import org.koin.compose.koinInject
import com.zoffl.mybot.chat.ChatImagePreviews
import com.zoffl.mybot.ui.components.LoadingLayer

@Composable
fun ToolScreenshot(
    image: ChatImage,
    click: Pair<Float, Float>?,
    modifier: Modifier,
    images: ChatImagePreviews = koinInject(),
    model: ChatImageViewModel = koinViewModel(key = "tool-screenshot-${image.path}", parameters = { parametersOf(ChatImageLaunch(image, fullSize = true), images) }),
) {
    val state by model.state.collectAsState()
    val decoded = state.bitmap
    val markerColor = MaterialTheme.colorScheme.primary
    Box(modifier.height(560.dp), contentAlignment = Alignment.Center) {
        if (decoded != null) {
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
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        LoadingLayer(state.loading, Modifier.matchParentSize(), backgroundColor = MaterialTheme.colorScheme.surface)
    }
}
