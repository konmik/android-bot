package com.zoffl.mybot.ui.chat

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatImages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext

internal data class ChatImageState(val bitmap: Bitmap? = null)

internal class ChatImageViewModel(load: suspend () -> Bitmap) : ViewModel() {
    constructor(images: ChatImages, image: ChatImage, fullSize: Boolean = false) : this({
        if (fullSize) withContext(Dispatchers.IO) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(images.file(image))) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else images.preview(image)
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
