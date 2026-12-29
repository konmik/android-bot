package com.zoffl.android.bot.util

import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppDispatchersTest {
    @After
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun ioDispatcherDoesNotEagerlyCaptureMainDispatcher() {
        val dispatchers = AppDispatchers()
        assertEquals(Dispatchers.IO, dispatchers.io)
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        assertEquals(Dispatchers.Main, dispatchers.main)
        assertEquals(Dispatchers.Main.immediate, dispatchers.mainImmediate)
        var ran = false
        dispatchers.main.dispatch(EmptyCoroutineContext) { ran = true }
        assertFalse(ran)
        main.scheduler.runCurrent()
        assertTrue(ran)
    }
}
