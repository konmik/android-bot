package com.zoffl.mybot.ui.chat

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.chat.ChatImagePresentation
import com.zoffl.mybot.gateway.chat.ChatImageRequest
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.ui.components.LoadingLayer
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun ChatImagePreview(
    image: ChatImage,
    modifier: Modifier = Modifier,
    backgroundColor: Color,
    images: Map<ChatImageRequest, ChatImagePresentation>,
    onImageVisible: (ChatImageRequest) -> Unit,
) {
    val request = ChatImageRequest(image)
    LaunchedEffect(request, onImageVisible) { onImageVisible(request) }
    val rendered = rememberRenderedChatImage(images[request])
    Box(modifier.size(width = 320.dp, height = 240.dp), contentAlignment = Alignment.Center) {
        if (rendered is Result.Success) {
            Image(rendered.value, contentDescription = "Attached image", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        }
        if (rendered is Result.Failure) Text(rendered.error, color = MaterialTheme.colorScheme.error)
        LoadingLayer(rendered == null, Modifier.matchParentSize(), backgroundColor = backgroundColor)
    }
}

@Composable
fun rememberRenderedChatImage(presentation: ChatImagePresentation?): Result<ImageBitmap, String>? = when (presentation) {
    null, ChatImagePresentation.Loading -> null
    is ChatImagePresentation.Failed -> Result.Failure(presentation.message)
    is ChatImagePresentation.Ready -> key(presentation) {
        produceState<Result<ImageBitmap, String>?>(null) {
            value = withContext(Dispatchers.Default) {
                captureResult("Could not load image.") {
                    val bytes = Base64.decode(presentation.pngBase64, Base64.NO_WRAP)
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: return@withContext Result.Failure("Could not load image.")
                    bitmap.asImageBitmap()
                }
            }
        }.value
    }
}
