package com.zoffl.mybot.di

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

class IoDispatcher : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) = Dispatchers.IO.dispatch(context, block)

    override fun limitedParallelism(parallelism: Int, name: String?): CoroutineDispatcher = Dispatchers.IO.limitedParallelism(parallelism, name)
}
