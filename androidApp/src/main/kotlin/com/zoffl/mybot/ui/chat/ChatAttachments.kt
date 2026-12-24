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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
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
    preparingCamera: Boolean,
    onPreparingCameraChange: (Boolean) -> Unit,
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
    val pickerFallback = stringResource(R.string.chat_error_open_image_picker)
    val cameraFallback = stringResource(R.string.chat_error_open_camera)
    Box {
        AppIconButton(onClick = { menuExpanded = true }, enabled = enabled, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Default.Add, contentDescription = stringResource(R.string.chat_attach_image))
        }
        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.chat_pick_image)) }, onClick = {
                menuExpanded = false
                if (isAttachmentBusy(getAwaitingImagePicker, preparingCamera, getPendingCaptureId)) return@DropdownMenuItem
                launchImagePicker(
                    onAwaitingImagePickerChange = onAwaitingImagePickerChange,
                    launchPicker = {
                        imagePickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    fallbackError = pickerFallback,
                    onError = onError,
                )
            })
            DropdownMenuItem(text = { Text(stringResource(R.string.chat_take_photo)) }, onClick = {
                menuExpanded = false
                if (isAttachmentBusy(getAwaitingImagePicker, preparingCamera, getPendingCaptureId)) return@DropdownMenuItem
                val launchGen = getClearGeneration()
                onPreparingCameraChange(true)
                scope.launch {
                    runCameraCapture(
                        launchGen = launchGen,
                        getClearGeneration = getClearGeneration,
                        onCreateCameraCapture = onCreateCameraCapture,
                        onPendingCaptureIdChange = onPendingCaptureIdChange,
                        launchCamera = { uri -> cameraLauncher.launch(uri) },
                        fallbackError = cameraFallback,
                        onError = onError,
                        onFinished = { onPreparingCameraChange(false) },
                    )
                }
            })
        }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

private fun isAttachmentBusy(
    getAwaitingImagePicker: () -> Boolean,
    preparingCamera: Boolean,
    getPendingCaptureId: () -> String?,
): Boolean {
    if (getAwaitingImagePicker()) return true
    return isCameraBusy(preparingCamera, getPendingCaptureId)
}

private fun isCameraBusy(preparingCamera: Boolean, getPendingCaptureId: () -> String?): Boolean {
    if (preparingCamera) return true
    return hasPendingCapture(getPendingCaptureId())
}

private fun hasPendingCapture(pendingCaptureId: String?): Boolean = pendingCaptureId != null

private fun launchImagePicker(
    onAwaitingImagePickerChange: (Boolean) -> Unit,
    launchPicker: () -> Unit,
    fallbackError: String,
    onError: (String) -> Unit,
) {
    onAwaitingImagePickerChange(true)
    try {
        launchPicker()
    } catch (failure: Exception) {
        onAwaitingImagePickerChange(false)
        onError(chatFailureMessage(failure, fallbackError))
    }
}

private suspend fun runCameraCapture(
    launchGen: Int,
    getClearGeneration: () -> Int,
    onCreateCameraCapture: suspend () -> Result<PreparedCameraCapture, String>,
    onPendingCaptureIdChange: (String?) -> Unit,
    launchCamera: (Uri) -> Unit,
    fallbackError: String,
    onError: (String) -> Unit,
    onFinished: () -> Unit,
) {
    try {
        handleCreatedCameraCapture(
            created = onCreateCameraCapture(),
            launchGen = launchGen,
            getClearGeneration = getClearGeneration,
            onPendingCaptureIdChange = onPendingCaptureIdChange,
            launchCamera = launchCamera,
            onError = onError,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        onPendingCaptureIdChange(null)
        onError(chatFailureMessage(failure, fallbackError))
    } finally {
        onFinished()
    }
}

private fun handleCreatedCameraCapture(
    created: Result<PreparedCameraCapture, String>,
    launchGen: Int,
    getClearGeneration: () -> Int,
    onPendingCaptureIdChange: (String?) -> Unit,
    launchCamera: (Uri) -> Unit,
    onError: (String) -> Unit,
) {
    if (created is Result.Failure) {
        onError(created.error)
        return
    }
    launchPreparedCapture(
        capture = (created as Result.Success).value,
        launchGen = launchGen,
        getClearGeneration = getClearGeneration,
        onPendingCaptureIdChange = onPendingCaptureIdChange,
        launchCamera = launchCamera,
    )
}

private fun launchPreparedCapture(
    capture: PreparedCameraCapture,
    launchGen: Int,
    getClearGeneration: () -> Int,
    onPendingCaptureIdChange: (String?) -> Unit,
    launchCamera: (Uri) -> Unit,
) {
    if (getClearGeneration() != launchGen) return
    onPendingCaptureIdChange(capture.id)
    launchCamera(capture.uri)
}

fun chatFailureMessage(failure: Exception, fallback: String): String =
    failure.message ?: fallback
