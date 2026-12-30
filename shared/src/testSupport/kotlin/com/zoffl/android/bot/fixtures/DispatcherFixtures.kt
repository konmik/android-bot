package com.zoffl.android.bot.fixtures

import com.zoffl.android.bot.util.AppDispatchers
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

fun mockDispatchers(
    io: CoroutineDispatcher = Dispatchers.Unconfined,
    main: CoroutineDispatcher = io,
    mainImmediate: CoroutineDispatcher = main,
): AppDispatchers = mockk {
    every { this@mockk.io } returns io
    every { this@mockk.main } returns main
    every { this@mockk.mainImmediate } returns mainImmediate
}
