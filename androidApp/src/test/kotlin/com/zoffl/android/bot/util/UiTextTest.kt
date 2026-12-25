package com.zoffl.android.bot.util

import android.app.Application
import com.zoffl.android.bot.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class UiTextTest {
    @Test
    fun resolvesLiteralsAndResourcesWithAndWithoutArguments() {
        val app = RuntimeEnvironment.getApplication()
        assertEquals("Literal text", UiText.Literal("Literal text").resolve(app))
        assertEquals("Chat", UiText.Resource(R.string.chat_title_default).resolve(app))
        assertEquals("Model / Provider", UiText.Resource(R.string.common_pair_slash, listOf("Model", "Provider")).resolve(app))
    }
}
