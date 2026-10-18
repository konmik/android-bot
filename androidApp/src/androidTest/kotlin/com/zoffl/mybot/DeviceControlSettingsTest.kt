package com.zoffl.mybot

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.App
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class DeviceControlSettingsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun failedControlSnackbarOpensAccessibilitySettingsFromChat() {
        var opened = 0
        compose.setContent {
            App(
                ChatState(phase = ChatPhase.Ready, requiresDeviceControlAccess = true), {}, { "" }, {},
                onDeviceControlSettings = { opened++ },
            )
        }
        compose.onNodeWithText("Device control needs accessibility access.").assertDoesNotExist()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Device control needs accessibility access.").assertIsDisplayed()
        compose.onNodeWithText("Accessibility settings").performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test
    fun settingsShowsLiveConnectionStateAndOpensAccessibilitySettings() {
        val connected = mutableStateOf(false)
        var opened = 0
        compose.setContent {
            App(
                ChatState(phase = ChatPhase.Ready), {}, { "" }, {},
                deviceControlConnected = connected.value,
                onDeviceControlSettings = { opened++ },
            )
        }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Accessibility service disconnected.").assertIsDisplayed()
        compose.onNodeWithText("Accessibility settings").performClick()
        compose.runOnIdle {
            assertEquals(1, opened)
            connected.value = true
        }
        compose.onNodeWithText("Accessibility service connected.").assertIsDisplayed()
        compose.onNodeWithText("Accessibility settings").assertIsDisplayed()
    }
}
