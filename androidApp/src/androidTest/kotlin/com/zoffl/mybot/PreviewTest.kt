package com.zoffl.mybot

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import org.junit.Rule
import org.junit.Test

class PreviewTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun chatPreviewResolvesItsOwnDependencies() {
        compose.setContent {
            CompositionLocalProvider(LocalActivity provides null) { AppAndroidPreview() }
        }
        compose.onNodeWithContentDescription("Dictate").assertIsDisplayed()
    }
}
