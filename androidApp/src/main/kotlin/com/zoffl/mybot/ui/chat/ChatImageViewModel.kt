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

data class ChatImageState(val bitmap: ImageBitmap? = null)

data class ChatImageLaunch(val image: ChatImage, val fullSize: Boolean = false)

class ChatImageViewModel(load: suspend () -> Result<Bitmap, String>) : ViewModel() {
    constructor(images: ChatImagePreviews, image: ChatImage, fullSize: Boolean = false) : this({
        if (fullSize) images.fullSize(image) else images.preview(image)
    })

    val state = flow {
        try {
            when (val loaded = load()) {
                is Result.Success -> emit(ChatImageState(loaded.value.copy(Bitmap.Config.ARGB_8888, false)!!.asImageBitmap()))
                is Result.Failure -> emit(ChatImageState())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emit(ChatImageState())
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), ChatImageState())
}
