package com.zoffl.mybot.ui.chat

import android.net.Uri
import androidx.activity.compose.LocalActivity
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.chat.PreparedCameraCapture
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.launch

@Composable
fun ImageAttachmentMenu(
    cwd: String?,
    enabled: Boolean,
    clearGeneration: Int,
    error: String?,
    onCreateCameraCapture: suspend () -> Result<PreparedCameraCapture, String>,
    onDiscardCameraCapture: suspend (String) -> Unit,
    onImportPickedImage: (Uri) -> Unit,
    onImportCameraCapture: (String) -> Unit,
    onError: (String) -> Unit,
): Unit = key(cwd) {
    var menuExpanded by remember { mutableStateOf(false) }
    var awaitingImagePickerResult by rememberSaveable { mutableStateOf(false) }
    var pickerLaunchGeneration by rememberSaveable { mutableStateOf(-1) }
    var pendingCaptureId by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraLaunchGeneration by rememberSaveable { mutableStateOf(-1) }
    val currentClearGeneration by rememberUpdatedState(clearGeneration)
    val currentOnDiscardCameraCapture by rememberUpdatedState(onDiscardCameraCapture)
    val currentOnImportPickedImage by rememberUpdatedState(onImportPickedImage)
    val currentOnImportCameraCapture by rememberUpdatedState(onImportCameraCapture)
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()

    DisposableEffect(cwd, activity) {
        onDispose {
            if (activity?.isChangingConfigurations != true) {
                pendingCaptureId?.let { id ->
                    pendingCaptureId = null
                    cameraLaunchGeneration = -1
                    scope.launch { currentOnDiscardCameraCapture(id) }
                }
            }
        }
    }

    SideEffect {
        if (awaitingImagePickerResult && pickerLaunchGeneration != clearGeneration) {
            awaitingImagePickerResult = false
            pickerLaunchGeneration = -1
        }
        if (cameraLaunchGeneration != clearGeneration) {
            pendingCaptureId?.let { staleId ->
                pendingCaptureId = null
                cameraLaunchGeneration = -1
                scope.launch { onDiscardCameraCapture(staleId) }
            }
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val wasAwaiting = awaitingImagePickerResult
        val launchGen = pickerLaunchGeneration
        awaitingImagePickerResult = false
        pickerLaunchGeneration = -1
        if (wasAwaiting && uri != null && launchGen == currentClearGeneration) {
            currentOnImportPickedImage(uri)
        }
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { photoTaken ->
        val captureId = pendingCaptureId
        val launchGen = cameraLaunchGeneration
        pendingCaptureId = null
        cameraLaunchGeneration = -1
        if (captureId != null) {
            if (photoTaken && launchGen == currentClearGeneration) currentOnImportCameraCapture(captureId)
            else scope.launch { currentOnDiscardCameraCapture(captureId) }
        }
    }
    Box {
        AppIconButton(onClick = { menuExpanded = true }, enabled = enabled, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Default.Add, contentDescription = "Attach image")
        }
        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
            DropdownMenuItem(text = { Text("Pick image") }, onClick = {
                menuExpanded = false
                if (awaitingImagePickerResult) return@DropdownMenuItem
                awaitingImagePickerResult = true
                pickerLaunchGeneration = clearGeneration
                try {
                    imagePickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (failure: Exception) {
                    awaitingImagePickerResult = false
                    pickerLaunchGeneration = -1
                    onError(failure.message ?: "Could not open the image picker.")
                }
            })
            DropdownMenuItem(text = { Text("Take photo") }, onClick = {
                menuExpanded = false
                if (pendingCaptureId != null) return@DropdownMenuItem
                val launchGen = clearGeneration
                scope.launch {
                    val capture = when (val created = onCreateCameraCapture()) {
                        is Result.Success -> created.value
                        is Result.Failure -> {
                            onError(created.error)
                            return@launch
                        }
                    }
                    pendingCaptureId = capture.id
                    cameraLaunchGeneration = launchGen
                    try {
                        cameraLauncher.launch(capture.uri)
                    } catch (failure: Exception) {
                        pendingCaptureId = null
                        cameraLaunchGeneration = -1
                        onDiscardCameraCapture(capture.id)
                        onError(failure.message ?: "Could not open the camera.")
                    }
                }
            })
        }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}
