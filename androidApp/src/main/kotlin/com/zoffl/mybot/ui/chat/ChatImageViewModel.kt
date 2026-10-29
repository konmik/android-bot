package com.zoffl.mybot.ui.chat

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.chat.ChatImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

internal data class ChatImageState(val bitmap: Bitmap? = null)

internal data class ChatImageLaunch(val image: ChatImage, val fullSize: Boolean = false)

internal class ChatImageViewModel(load: suspend () -> Bitmap) : ViewModel() {
    constructor(images: com.zoffl.mybot.chat.ChatImagePreviews, image: ChatImage, fullSize: Boolean = false) : this({
        if (fullSize) images.fullSize(image) else images.preview(image)
    })

    val state = flow {
        try {
            emit(ChatImageState(load()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emit(ChatImageState())
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), ChatImageState())
}
