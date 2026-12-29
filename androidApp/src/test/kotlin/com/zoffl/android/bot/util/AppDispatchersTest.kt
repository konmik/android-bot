package com.zoffl.android.bot.util

import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import org.junit.Test

class AppDispatchersTest {
    @Test
    fun ioDispatcherReturnsCoroutinesIo() {
        assertEquals(Dispatchers.IO, ioDispatcher())
    }
}
