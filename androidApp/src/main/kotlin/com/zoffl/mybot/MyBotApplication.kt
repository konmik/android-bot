package com.zoffl.mybot

import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import com.zoffl.mybot.di.componentModule
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.sharedModule
import com.zoffl.mybot.di.viewModelModule
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.getOrElse
import okio.Path.Companion.toOkioPath
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class MyBotApplication : Application(), SingletonImageLoader.Factory {
    private lateinit var chatImages: StoredChatImages
    private lateinit var dispatchers: AppDispatchers

    override fun onCreate() {
        super.onCreate()
        val started = startKoin {
            androidContext(this@MyBotApplication)
            modules(sharedModule(), deviceModule(), viewModelModule(), componentModule())
        }
        chatImages = started.koin.get()
        dispatchers = started.koin.get()
    }

    override fun newImageLoader(context: Context): ImageLoader = ImageLoader.Builder(context)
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
