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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.chat.PreparedCameraCapture
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun ImageAttachmentMenu(
    cwd: String?,
    enabled: Boolean,
    error: String?,
    getClearGeneration: () -> Int,
    getAwaitingImagePicker: () -> Boolean,
    onAwaitingImagePickerChange: (Boolean) -> Unit,
    getPendingCaptureId: () -> String?,
    onPendingCaptureIdChange: (String?) -> Unit,
    onCreateCameraCapture: suspend () -> Result<PreparedCameraCapture, String>,
    onImportPickedImage: (Uri) -> Unit,
    onImportCameraCapture: (String) -> Unit,
    onError: (String) -> Unit,
): Unit = key(cwd) {
    var menuExpanded by remember { mutableStateOf(false) }
    var preparingCamera by remember { mutableStateOf(false) }
    val currentOnAwaitingImagePickerChange by rememberUpdatedState(onAwaitingImagePickerChange)
    val currentOnPendingCaptureIdChange by rememberUpdatedState(onPendingCaptureIdChange)
    val currentOnImportPickedImage by rememberUpdatedState(onImportPickedImage)
    val currentOnImportCameraCapture by rememberUpdatedState(onImportCameraCapture)
    val scope = rememberCoroutineScope()

    val imagePickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val wasAwaiting = getAwaitingImagePicker()
        currentOnAwaitingImagePickerChange(false)
        if (wasAwaiting && uri != null) currentOnImportPickedImage(uri)
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { photoTaken ->
        val captureId = getPendingCaptureId()
        currentOnPendingCaptureIdChange(null)
        if (captureId != null && photoTaken) currentOnImportCameraCapture(captureId)
    }
    Box {
        AppIconButton(onClick = { menuExpanded = true }, enabled = enabled, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Default.Add, contentDescription = "Attach image")
        }
        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
            DropdownMenuItem(text = { Text("Pick image") }, onClick = {
                menuExpanded = false
                if (getAwaitingImagePicker() || preparingCamera || getPendingCaptureId() != null) return@DropdownMenuItem
                onAwaitingImagePickerChange(true)
                try {
                    imagePickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (failure: Exception) {
                    onAwaitingImagePickerChange(false)
                    onError(failure.message ?: "Could not open the image picker.")
                }
            })
            DropdownMenuItem(text = { Text("Take photo") }, onClick = {
                menuExpanded = false
                if (getAwaitingImagePicker() || preparingCamera || getPendingCaptureId() != null) return@DropdownMenuItem
                val launchGen = getClearGeneration()
                preparingCamera = true
                scope.launch {
                    try {
                        val capture = when (val created = onCreateCameraCapture()) {
                            is Result.Success -> created.value
                            is Result.Failure -> {
                                onError(created.error)
                                return@launch
                            }
                        }
                        if (getClearGeneration() != launchGen) return@launch
                        onPendingCaptureIdChange(capture.id)
                        cameraLauncher.launch(capture.uri)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        onPendingCaptureIdChange(null)
                        onError(failure.message ?: "Could not open the camera.")
                    } finally {
                        preparingCamera = false
                    }
                }
            })
        }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}
