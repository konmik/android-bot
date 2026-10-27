package com.zoffl.mybot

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
        compose.setContent { AppAndroidPreview() }
        compose.onNodeWithContentDescription("Dictate").assertIsDisplayed()
    }
}
