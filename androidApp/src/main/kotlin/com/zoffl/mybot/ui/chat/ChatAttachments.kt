package com.zoffl.mybot.ui.chat

import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.core.net.toUri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatImages
import org.koin.compose.koinInject
import com.zoffl.mybot.chat.ChatImagePreviews
import com.zoffl.mybot.ui.components.LoadingLayer

@Composable
fun AttachmentPicker(sessionId: String?, enabled: Boolean, viewModel: ChatViewModel,
    images: ChatImages = koinInject()) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    val ui by viewModel.state.collectAsState()
    val busy = ui.composer.importingImage
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        viewModel.pickedImage(uri, images)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        viewModel.cameraResult(taken, images)
    }
    LaunchedEffect(ui.composer.attachmentRequest) {
        val request = ui.composer.attachmentRequest ?: return@LaunchedEffect
        viewModel.consumeAttachmentRequest(request)
        try {
            when (request) {
                AttachmentRequest.Picker -> picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                is AttachmentRequest.Camera -> camera.launch(request.uri.toUri())
            }
        } catch (failure: Exception) {
            when (request) {
                AttachmentRequest.Picker -> viewModel.imagePickerLaunchFailed(failure.message)
                is AttachmentRequest.Camera -> viewModel.cameraLaunchFailed(failure.message)
            }
        }
    }
    Box {
        IconButton(onClick = { expanded = true }, enabled = enabled && !busy && sessionId != null, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Default.Add, contentDescription = "Attach image")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("Pick image") }, onClick = {
                expanded = false
                viewModel.requestImagePicker(sessionId)
            })
            DropdownMenuItem(text = { Text("Take photo") }, onClick = {
                expanded = false
                viewModel.requestCamera(context, sessionId)
            })
        }
    }
    ui.composer.attachmentError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

@Composable
fun ChatImagePreview(
    image: ChatImage,
    modifier: Modifier = Modifier,
    backgroundColor: Color,
    images: ChatImagePreviews = koinInject(),
    model: ChatImageViewModel = koinViewModel(key = "image-preview-${image.path}", parameters = { parametersOf(ChatImageLaunch(image), images) }),
) {
    val state by model.state.collectAsState()
    val bitmap = state.bitmap
    Box(modifier.size(width = 320.dp, height = 240.dp), contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap, contentDescription = "Attached image", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        LoadingLayer(state.loading, Modifier.matchParentSize(), backgroundColor = backgroundColor)
    }
}
