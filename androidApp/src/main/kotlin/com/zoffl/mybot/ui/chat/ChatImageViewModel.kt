package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.map
import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.chat.ChatImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.utils.restartableLoadOperation
import com.zoffl.mybot.gateway.chat.ChatImagePreviews

data class ChatImageState(val bitmap: ImageBitmap? = null, val loading: Boolean = true, val error: String? = null)

data class ChatImageLaunch(val image: ChatImage, val fullSize: Boolean = false)

class ChatImageViewModel(load: suspend () -> Result<Bitmap, String>) : ViewModel() {
    constructor(images: ChatImagePreviews, image: ChatImage, fullSize: Boolean = false) : this({
        if (fullSize) images.fullSize(image) else images.preview(image)
    })

    private val mutableState = MutableStateFlow(ChatImageState())
    val state = mutableState.asStateFlow()
    private val loadImage = viewModelScope.restartableLoadOperation(
        load = { load().map { bitmap -> bitmap.copy(Bitmap.Config.ARGB_8888, false)!!.asImageBitmap() } },
        exceptionToFailure = { "Could not load image." },
        onResult = { result ->
            mutableState.value = when (result) {
                is Result.Success -> ChatImageState(result.value, loading = false)
                is Result.Failure -> ChatImageState(loading = false, error = "Could not load image.")
            }
        },
    )

    init { loadImage() }
}
