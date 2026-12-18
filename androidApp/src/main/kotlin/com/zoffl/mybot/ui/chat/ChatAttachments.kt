package com.zoffl.mybot.ui.chat

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.chat.PreparedCameraCapture
import com.zoffl.mybot.ui.components.AppIconButton
import kotlinx.coroutines.launch

@Composable
fun ImageAttachmentMenu(
    cwd: String?,
    enabled: Boolean,
    error: String?,
    onStartImagePicker: () -> Boolean,
    onImagePickerResult: (Uri?) -> Unit,
    onImagePickerFailure: (String) -> Unit,
    onBeginCameraCapture: suspend () -> PreparedCameraCapture?,
    onCameraCaptureResult: (Boolean) -> Unit,
    onCameraLaunchFailure: (String, String) -> Unit,
): Unit = key(cwd) {
    var menuExpanded by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val imagePickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        onImagePickerResult(uri)
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { photoTaken ->
        onCameraCaptureResult(photoTaken)
    }
    Box {
        AppIconButton(onClick = { menuExpanded = true }, enabled = enabled, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Default.Add, contentDescription = "Attach image")
        }
        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
            DropdownMenuItem(text = { Text("Pick image") }, onClick = {
                menuExpanded = false
                if (!onStartImagePicker()) return@DropdownMenuItem
                try {
                    imagePickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (failure: Exception) {
                    onImagePickerFailure(failure.message ?: "Could not open the image picker.")
                }
            })
            DropdownMenuItem(text = { Text("Take photo") }, onClick = {
                menuExpanded = false
                scope.launch {
                    val capture = onBeginCameraCapture() ?: return@launch
                    try {
                        cameraLauncher.launch(capture.uri)
                    } catch (failure: Exception) {
                        onCameraLaunchFailure(capture.id, failure.message ?: "Could not open the camera.")
                    }
                }
            })
        }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}
