package com.zoffl.mybot.ui.chat

import android.net.Uri
import com.zoffl.mybot.ui.viewModelArguments
import org.koin.compose.viewmodel.koinViewModel
import androidx.activity.compose.LocalActivity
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.ui.components.LoadingLayer

@Composable
fun ImageAttachmentMenu(
    routeId: String?,
    cwd: String?,
    state: ChatAttachmentMenuState,
    enabled: Boolean,
    lastChatClearId: String?,
    currentChatClearId: () -> String?,
    onImagePicked: (Uri) -> Unit,
    onCameraResult: (String, Boolean) -> Unit,
    onPrepareCameraCapture: () -> CameraCaptureTarget?,
    onImagePickerLaunchFailed: (String?) -> Unit,
    onCameraLaunchFailed: (String, String?) -> Unit,
): Unit = key(routeId, cwd) {
    var menuExpanded by remember { mutableStateOf(false) }
    var awaitingImagePickerResult by rememberSaveable { mutableStateOf(false) }
    var pendingCameraOutputPath by rememberSaveable { mutableStateOf<String?>(null) }
    var handledChatClearId by rememberSaveable { mutableStateOf(lastChatClearId) }
    val activity = LocalActivity.current

    fun discardPendingAttachmentRequests() {
        val outputPath = pendingCameraOutputPath
        pendingCameraOutputPath = null
        awaitingImagePickerResult = false
        if (outputPath != null) onCameraResult(outputPath, false)
    }

    fun discardRequestsAfterChatClear() {
        val chatClearId = currentChatClearId() ?: return
        if (chatClearId == handledChatClearId) return
        handledChatClearId = chatClearId
        discardPendingAttachmentRequests()
    }

    LaunchedEffect(lastChatClearId) { discardRequestsAfterChatClear() }
    DisposableEffect(onCameraResult, activity) {
        onDispose {
            if (activity?.isChangingConfigurations != true) discardPendingAttachmentRequests()
        }
    }
    val imagePickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        discardRequestsAfterChatClear()
        val wasAwaitingPickerResult = awaitingImagePickerResult
        awaitingImagePickerResult = false
        if (wasAwaitingPickerResult && uri != null) onImagePicked(uri)
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { photoTaken ->
        discardRequestsAfterChatClear()
        val outputPath = pendingCameraOutputPath
        pendingCameraOutputPath = null
        if (outputPath != null) onCameraResult(outputPath, photoTaken)
    }
    Box {
        IconButton(onClick = { menuExpanded = true }, enabled = enabled, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Default.Add, contentDescription = "Attach image")
        }
        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
            DropdownMenuItem(text = { Text("Pick image") }, onClick = {
                menuExpanded = false
                discardRequestsAfterChatClear()
                awaitingImagePickerResult = true
                try {
                    imagePickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (failure: Exception) {
                    awaitingImagePickerResult = false
                    onImagePickerLaunchFailed(failure.message)
                }
            })
            DropdownMenuItem(text = { Text("Take photo") }, onClick = {
                menuExpanded = false
                discardRequestsAfterChatClear()
                if (pendingCameraOutputPath != null) return@DropdownMenuItem
                val captureTarget = onPrepareCameraCapture() ?: return@DropdownMenuItem
                pendingCameraOutputPath = captureTarget.path
                try {
                    cameraLauncher.launch(captureTarget.uri)
                } catch (failure: Exception) {
                    pendingCameraOutputPath = null
                    onCameraLaunchFailed(captureTarget.path, failure.message)
                }
            })
        }
    }
    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

@Composable
fun ChatImagePreview(
    image: ChatImage,
    modifier: Modifier = Modifier,
    backgroundColor: Color,
    model: ChatImageViewModel = koinViewModel(key = "image-preview-${image.path}", extras = viewModelArguments { putString("image-path", image.path); putString("mime-type", image.mimeType) }),
) {
    val imageState by model.state.collectAsState()
    val bitmap = imageState.bitmap
    Box(modifier.size(width = 320.dp, height = 240.dp), contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap, contentDescription = "Attached image", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        imageState.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        LoadingLayer(imageState.isLoadingImage, Modifier.matchParentSize(), backgroundColor = backgroundColor)
    }
}
