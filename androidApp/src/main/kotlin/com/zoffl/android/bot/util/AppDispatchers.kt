package com.zoffl.android.bot.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

class AppDispatchers {
    val io: CoroutineDispatcher get() = Dispatchers.IO
    val main: CoroutineDispatcher get() = Dispatchers.Main
    val mainImmediate: CoroutineDispatcher get() = Dispatchers.Main.immediate
}
