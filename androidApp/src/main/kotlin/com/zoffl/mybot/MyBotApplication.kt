package com.zoffl.mybot

import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.map.Mapper
import com.zoffl.mybot.di.deviceRuntimeModule
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.viewModelModule
import com.zoffl.mybot.di.sharedModule
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.util.getOrElse
import java.io.File
import kotlinx.coroutines.Dispatchers
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class MyBotApplication : Application(), SingletonImageLoader.Factory {
    override fun onCreate() {
        super.onCreate()
        startKoin {
            androidContext(this@MyBotApplication)
            modules(sharedModule(), deviceModule(), deviceRuntimeModule(), viewModelModule())
        }
    }

    override fun newImageLoader(context: Context): ImageLoader {
        val images = StoredChatImages(context, Dispatchers.IO)
        return ImageLoader.Builder(context)
            .interceptorCoroutineContext(Dispatchers.IO)
            .components {
                add(Mapper<ChatImage, File> { image, _ ->
                    images.resolveFile(image).getOrElse { return@Mapper null }
                })
            }
            .build()
    }
}
