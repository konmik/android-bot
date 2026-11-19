package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.chat.ChatImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.utils.restartableLoadOperation
import com.zoffl.mybot.gateway.chat.CachedChatImagePreviews

data class ChatImageState(val bitmap: ImageBitmap? = null, val isLoadingImage: Boolean = true, val error: String? = null)
class ChatImageViewModel(private val images: CachedChatImagePreviews, savedState: SavedStateHandle) : ViewModel() {
    private val image = ChatImage(savedState.get<String>("image-path")!!, savedState.get<String>("mime-type")!!)
    private val fullSize = savedState.get<Boolean>("full-size") == true
    private suspend fun loadBitmap() = if (fullSize) images.fullSize(image) else images.preview(image)

    private val mutableState = MutableStateFlow(ChatImageState())
    val state = mutableState.asStateFlow()
    private val startImageLoad = viewModelScope.restartableLoadOperation(
        load = { loadBitmap().map { bitmap -> bitmap.copy(Bitmap.Config.ARGB_8888, false)!!.asImageBitmap() } },
        exceptionToFailure = { "Could not load image." },
        onResult = { result ->
            mutableState.value = when (result) {
                is Result.Success -> ChatImageState(result.value, isLoadingImage = false)
                is Result.Failure -> ChatImageState(isLoadingImage = false, error = "Could not load image.")
            }
        },
    )

    init { startImageLoad() }
}
