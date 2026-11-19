package com.zoffl.mybot.ui.chat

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
fun AttachmentPicker(
    routeId: String?,
    cwd: String?,
    enabled: Boolean,
    composer: ChatComposerState,
    viewModel: ChatViewModel,
    lastClearId: String?,
): Unit = key(routeId, cwd) {
    var expanded by remember { mutableStateOf(false) }
    var pickerPending by rememberSaveable { mutableStateOf(false) }
    var cameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    var observedClearId by rememberSaveable { mutableStateOf(lastClearId) }
    val activity = LocalActivity.current

    fun discardPendingRequests() {
        val path = cameraPath
        cameraPath = null
        pickerPending = false
        if (path != null) viewModel.cameraResult(path, taken = false)
    }

    fun discardClearedRequests() {
        val clearId = viewModel.state.value.lastClearId ?: return
        if (clearId == observedClearId) return
        observedClearId = clearId
        discardPendingRequests()
    }

    LaunchedEffect(lastClearId) { discardClearedRequests() }
    DisposableEffect(viewModel, activity) {
        onDispose {
            if (activity?.isChangingConfigurations != true) discardPendingRequests()
        }
    }
    val busy = composer.importingImage
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        discardClearedRequests()
        val pending = pickerPending
        pickerPending = false
        if (pending && uri != null) viewModel.pickedImage(uri)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        discardClearedRequests()
        val path = cameraPath
        cameraPath = null
        if (path != null) viewModel.cameraResult(path, taken)
    }
    Box {
        IconButton(onClick = { expanded = true }, enabled = enabled && !busy && cwd != null, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Default.Add, contentDescription = "Attach image")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("Pick image") }, onClick = {
                expanded = false
                discardClearedRequests()
                pickerPending = true
                try {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } catch (failure: Exception) {
                    pickerPending = false
                    viewModel.imagePickerLaunchFailed(failure.message)
                }
            })
            DropdownMenuItem(text = { Text("Take photo") }, onClick = {
                expanded = false
                discardClearedRequests()
                if (cameraPath != null) return@DropdownMenuItem
                val capture = viewModel.requestCamera() ?: return@DropdownMenuItem
                cameraPath = capture.path
                try {
                    camera.launch(capture.uri)
                } catch (failure: Exception) {
                    cameraPath = null
                    viewModel.cameraLaunchFailed(capture.path, failure.message)
                }
            })
        }
    }
    composer.attachmentError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

@Composable
fun ChatImagePreview(
    image: ChatImage,
    modifier: Modifier = Modifier,
    backgroundColor: Color,
    model: ChatImageViewModel = koinViewModel(key = "image-preview-${image.path}", extras = viewModelArguments { putString("image-path", image.path); putString("mime-type", image.mimeType) }),
) {
    val state by model.state.collectAsState()
    val bitmap = state.bitmap
    Box(modifier.size(width = 320.dp, height = 240.dp), contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap, contentDescription = "Attached image", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        LoadingLayer(state.loading, Modifier.matchParentSize(), backgroundColor = backgroundColor)
    }
}
