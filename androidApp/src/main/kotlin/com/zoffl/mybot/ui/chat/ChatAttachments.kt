package com.zoffl.mybot.ui.chat

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatImages
import java.io.File
import org.koin.compose.koinInject

@Composable
internal fun AttachmentPicker(sessionId: String?, enabled: Boolean, viewModel: ChatViewModel) {
    val context = LocalContext.current
    val images = koinInject<ChatImages>()
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    val busy = viewModel.composer.importingImage
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val target = viewModel.takePickerSession()
        if (uri != null && target != null) viewModel.importImage(scope, target) { images.import(target, uri) }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        val capture = viewModel.takeCameraCapture()
        val file = capture?.path?.let(::File)
        val target = capture?.sessionId
        if (taken && target != null && file != null) {
            viewModel.importImage(scope, target, file) { images.import(target, Uri.fromFile(file)) }
        } else file?.delete()
    }
    Box {
        IconButton(onClick = { expanded = true }, enabled = enabled && !busy && sessionId != null, modifier = Modifier.size(36.dp)) {
            if (busy) CircularProgressIndicator(Modifier.size(18.dp))
            else Icon(Icons.Default.Add, contentDescription = "Attach image")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("Pick image") }, onClick = {
                expanded = false
                viewModel.beginPicker(sessionId)
                try {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (failure: Exception) {
                    viewModel.takePickerSession()
                    viewModel.showAttachmentError(failure.message ?: "Could not open the image picker.")
                }
            })
            DropdownMenuItem(text = { Text("Take photo") }, onClick = {
                expanded = false
                var file: File? = null
                try {
                    file = File.createTempFile("camera-", ".jpg", context.cacheDir)
                    viewModel.beginCamera(file.absolutePath, sessionId)
                    camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.images", file))
                } catch (failure: Exception) {
                    file?.delete()
                    viewModel.takeCameraCapture()
                    viewModel.showAttachmentError(failure.message ?: "Could not open the camera.")
                }
            })
        }
    }
    viewModel.composer.attachmentError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

@Composable
fun ChatImagePreview(image: ChatImage, modifier: Modifier = Modifier) {
    val images = koinInject<ChatImages>()
    val preview by produceState<ImageBitmap?>(null, image.path) {
        value = runCatching { images.preview(image).asImageBitmap() }.getOrNull()
    }
    val bitmap = preview
    Box(modifier.size(width = 320.dp, height = 240.dp), contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap, contentDescription = "Attached image", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else Text("Image", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
