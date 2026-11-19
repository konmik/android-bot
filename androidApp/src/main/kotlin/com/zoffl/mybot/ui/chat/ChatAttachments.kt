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
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun ChatUiState.ImageAttachmentMenu(
    onImagePicked: (Uri, String?) -> Unit,
    onCameraResult: (String, Boolean, String?) -> Unit,
    onPrepareCameraCapture: () -> CameraCaptureTarget?,
    onRestoreCameraCapture: (String, String?) -> Unit,
    onImagePickerLaunchFailed: (String?) -> Unit,
    onCameraLaunchFailed: (String, String?) -> Unit,
): Unit = key(context.routeId, history.cwd) {
    val state = composer.attachmentMenu
    var menuExpanded by remember { mutableStateOf(false) }
    var awaitingImagePickerResult by rememberSaveable { mutableStateOf(false) }
    var pickerLaunchClearId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingCameraOutputPath by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraLaunchClearId by rememberSaveable { mutableStateOf<String?>(null) }

    SideEffect {
        pendingCameraOutputPath?.let { onRestoreCameraCapture(it, cameraLaunchClearId) }
        val clearId = state.clearId
        if (clearId != null && pickerLaunchClearId != clearId) {
            awaitingImagePickerResult = false
            pickerLaunchClearId = null
        }
        if (clearId != null && cameraLaunchClearId != clearId) {
            pendingCameraOutputPath = null
            cameraLaunchClearId = null
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val wasAwaitingPickerResult = awaitingImagePickerResult
        val clearId = pickerLaunchClearId
        awaitingImagePickerResult = false
        pickerLaunchClearId = null
        if (wasAwaitingPickerResult && uri != null) onImagePicked(uri, clearId)
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { photoTaken ->
        val outputPath = pendingCameraOutputPath
        val clearId = cameraLaunchClearId
        pendingCameraOutputPath = null
        cameraLaunchClearId = null
        if (outputPath != null) onCameraResult(outputPath, photoTaken, clearId)
    }
    Box {
        IconButton(onClick = { menuExpanded = true }, enabled = canAttachImage(), modifier = Modifier.size(36.dp)) {
            Icon(Icons.Default.Add, contentDescription = "Attach image")
        }
        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
            DropdownMenuItem(text = { Text("Pick image") }, onClick = {
                menuExpanded = false
                if (awaitingImagePickerResult) return@DropdownMenuItem
                awaitingImagePickerResult = true
                pickerLaunchClearId = state.clearId
                try {
                    imagePickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (failure: Exception) {
                    awaitingImagePickerResult = false
                    pickerLaunchClearId = null
                    onImagePickerLaunchFailed(failure.message)
                }
            })
            DropdownMenuItem(text = { Text("Take photo") }, onClick = {
                menuExpanded = false
                if (pendingCameraOutputPath != null) return@DropdownMenuItem
                val captureTarget = onPrepareCameraCapture() ?: return@DropdownMenuItem
                pendingCameraOutputPath = captureTarget.path
                cameraLaunchClearId = captureTarget.clearId
                try {
                    cameraLauncher.launch(captureTarget.uri)
                } catch (failure: Exception) {
                    pendingCameraOutputPath = null
                    cameraLaunchClearId = null
                    onCameraLaunchFailed(captureTarget.path, failure.message)
                }
            })
        }
    }
    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}
