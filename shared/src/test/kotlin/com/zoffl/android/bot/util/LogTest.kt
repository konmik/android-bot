package com.zoffl.android.bot.util

import android.util.Log
import com.zoffl.android.bot.shared.BuildConfig
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test

class LogTest {
    @Test
    fun logsWithCallerClassNameOnlyWhenDebug() {
        mockkStatic(Log::class)
        try {
            every { Log.i(any<String>(), any<String>()) } returns 0
            var evaluated = 0

            log {
                evaluated++
                "Automatic tag message."
            }

            if (BuildConfig.DEBUG) {
                assertEquals(1, evaluated)
                verify(exactly = 1) { Log.i("LogTest", "Automatic tag message.") }
            } else {
                assertEquals(0, evaluated)
                verify(exactly = 0) { Log.i(any<String>(), any<String>()) }
            }
        } finally {
            unmockkStatic(Log::class)
        }
    }

    @Test
    fun logsWithExplicitTagAndThrowableOnlyWhenDebug() {
        mockkStatic(Log::class)
        try {
            every { Log.i(any<String>(), any<String>(), any<Throwable>()) } returns 0
            val error = IllegalStateException("Boom")
            var evaluated = 0

            log("TestTag", error) {
                evaluated++
                "Something failed."
            }

            if (BuildConfig.DEBUG) {
                assertEquals(1, evaluated)
                verify(exactly = 1) { Log.i("TestTag", "Something failed.", error) }
            } else {
                assertEquals(0, evaluated)
                verify(exactly = 0) { Log.i(any<String>(), any<String>(), any<Throwable>()) }
            }
        } finally {
            unmockkStatic(Log::class)
        }
    }
}
