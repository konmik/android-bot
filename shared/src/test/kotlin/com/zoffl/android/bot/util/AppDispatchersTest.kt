package com.zoffl.android.bot.util

import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppDispatchersTest {
    @Test
    fun appDispatchersExposesCoroutinesDispatchers() {
        val main = UnconfinedTestDispatcher()
        Dispatchers.setMain(main)
        try {
            val dispatchers = AppDispatchers()
            assertEquals(Dispatchers.IO, dispatchers.io)
            assertEquals(Dispatchers.Main, dispatchers.main)
            assertEquals(Dispatchers.Main.immediate, dispatchers.mainImmediate)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
