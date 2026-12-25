package com.zoffl.android.bot.fixtures

import android.os.Environment
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.rules.ExternalResource

class ExternalStorageAccessRule : ExternalResource() {
    var granted = false

    override fun before() {
        mockkStatic(Environment::class)
        every { Environment.isExternalStorageManager() } answers { granted }
    }

    override fun after() = unmockkStatic(Environment::class)
}
