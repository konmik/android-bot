package com.zoffl.android.bot.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

fun ioDispatcher(): CoroutineDispatcher = Dispatchers.IO

class AppDispatchers {
    val io: CoroutineDispatcher = Dispatchers.IO
    val main: CoroutineDispatcher = Dispatchers.Main
    val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate
}
