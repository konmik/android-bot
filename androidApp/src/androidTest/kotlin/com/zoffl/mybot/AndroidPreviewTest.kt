package com.zoffl.mybot

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import org.junit.Rule
import org.junit.Test

class AndroidPreviewTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun chatPreviewRendersAnEditableDraftWithSendingDisabled() {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalInspectionMode provides true) { AppAndroidPreview() }
            }
        }
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Preview draft")
        compose.onNodeWithText("Preview draft").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
    }
}
