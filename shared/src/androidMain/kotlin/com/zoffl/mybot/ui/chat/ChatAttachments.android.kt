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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
actual fun AttachmentPicker(sessionId: String?, enabled: Boolean, onImage: (ChatImage) -> Unit, onBusy: (Boolean) -> Unit) {
    val context = LocalContext.current
    val images = remember(context) { ChatImages(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val receiveImage by rememberUpdatedState(onImage)
    val currentSession by rememberUpdatedState(sessionId)
    val reportBusy by rememberUpdatedState(onBusy)
    var expanded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var cameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraSession by rememberSaveable { mutableStateOf<String?>(null) }
    var pickerSession by rememberSaveable { mutableStateOf<String?>(null) }
    fun importImage(uri: Uri, targetSession: String, intermediate: File? = null) {
        busy = true
        reportBusy(true)
        error = null
        scope.launch {
            try {
                val image = images.import(targetSession, uri)
                if (currentSession == targetSession) receiveImage(image)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                error = failure.message ?: "Could not attach the image."
            } finally {
                intermediate?.delete()
                busy = false
                reportBusy(false)
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val target = pickerSession
        pickerSession = null
        if (uri != null && target != null) importImage(uri, target)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        val file = cameraPath?.let(::File)
        val target = cameraSession
        cameraPath = null
        cameraSession = null
        if (taken && file != null && target != null) importImage(Uri.fromFile(file), target, file)
        else file?.delete()
    }
    Box {
        IconButton(onClick = { expanded = true }, enabled = enabled && !busy && sessionId != null, modifier = Modifier.size(36.dp)) {
            if (busy) CircularProgressIndicator(Modifier.size(18.dp))
            else Icon(Icons.Default.Add, contentDescription = "Attach image")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("Pick image") }, onClick = {
                expanded = false
                pickerSession = sessionId
                try {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (failure: Exception) {
                    error = failure.message ?: "Could not open the image picker."
                }
            })
            DropdownMenuItem(text = { Text("Take photo") }, onClick = {
                expanded = false
                var file: File? = null
                try {
                    file = File.createTempFile("camera-", ".jpg", context.cacheDir)
                    cameraPath = file.absolutePath
                    cameraSession = sessionId
                    camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.images", file))
                } catch (failure: Exception) {
                    file?.delete()
                    cameraPath = null
                    cameraSession = null
                    error = failure.message ?: "Could not open the camera."
                }
            })
        }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

@Composable
actual fun ChatImagePreview(image: ChatImage, modifier: Modifier) {
    val context = LocalContext.current
    val images = remember(context) { ChatImages(context.applicationContext) }
    val preview by produceState<ImageBitmap?>(null, image.path) {
        value = runCatching { images.preview(image).asImageBitmap() }.getOrNull()
    }
    val bitmap = preview
    Box(modifier.size(width = 320.dp, height = 240.dp), contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap, contentDescription = "Attached image", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else Text("Image", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
