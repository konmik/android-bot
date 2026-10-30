package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.result.Result
import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.chat.ChatImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import com.zoffl.mybot.chat.ChatImagePreviews

data class ChatImageState(val bitmap: ImageBitmap? = null, val loading: Boolean = true, val error: String? = null)

data class ChatImageLaunch(val image: ChatImage, val fullSize: Boolean = false)

class ChatImageViewModel(load: suspend () -> Result<Bitmap, String>) : ViewModel() {
    constructor(images: ChatImagePreviews, image: ChatImage, fullSize: Boolean = false) : this({
        if (fullSize) images.fullSize(image) else images.preview(image)
    })

    val state = flow {
        try {
            when (val loaded = load()) {
                is Result.Success -> emit(ChatImageState(loaded.value.copy(Bitmap.Config.ARGB_8888, false)!!.asImageBitmap(), loading = false))
                is Result.Failure -> emit(ChatImageState(loading = false, error = "Could not load image."))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emit(ChatImageState(loading = false, error = "Could not load image."))
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), ChatImageState())
}
