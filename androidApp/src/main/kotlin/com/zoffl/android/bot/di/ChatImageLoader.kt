package com.zoffl.android.bot.di

import android.content.Context
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.chat.StoredChatImages
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.getOrElse
import okio.Path.Companion.toOkioPath

class ChatImageLoader(
    private val context: Context,
    private val chatImages: StoredChatImages,
    private val dispatchers: AppDispatchers,
) {
    private val loader by lazy {
        ImageLoader.Builder(context)
            .fetcherCoroutineContext(dispatchers.io)
            .decoderCoroutineContext(dispatchers.io)
            .components {
                add(Keyer<ChatImage> { image, _ -> "${image.path}:${image.mimeType}" })
                add(Fetcher.Factory<ChatImage> { image, options, _ ->
                    Fetcher {
                        val file = chatImages.resolveFile(image).getOrElse { return@Fetcher null }
                        SourceFetchResult(ImageSource(file.toOkioPath(), options.fileSystem), image.mimeType, DataSource.DISK)
                    }
                })
            }
            .build()
    }

    fun imageLoader(): ImageLoader = loader
}
