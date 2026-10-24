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
    fun failedControlSnackbarOpensAndroidDebuggingFromChat() {
        var opened = 0
        compose.setContent {
            App(
                ChatState(phase = ChatPhase.Ready, requiresDeviceControlAccess = true), {},
                onDeviceControlSettings = { opened++ },
            )
        }
        compose.onNodeWithText("Device control needs an Android debugging connection.").assertDoesNotExist()
        compose.onNodeWithText("Open chat").performClick()
        compose.onNodeWithText("Device control needs an Android debugging connection.").assertIsDisplayed()
        compose.onNodeWithText("Android debugging").performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test
    fun settingsShowsLiveConnectionStateAndOpensAndroidDebugging() {
        val connected = mutableStateOf(false)
        var opened = 0
        compose.setContent {
            App(
                ChatState(phase = ChatPhase.Ready), {},
                deviceControlConnected = connected.value,
                onDeviceControlSettings = { opened++ },
            )
        }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Disconnected").assertIsDisplayed()
        compose.onNodeWithText("Device control").performClick()
        compose.onNodeWithText("Android debugging disconnected.").assertIsDisplayed()
        compose.onNodeWithText("Android debugging").performClick()
        compose.runOnIdle {
            assertEquals(1, opened)
            connected.value = true
        }
        compose.onNodeWithText("Android debugging connected.").assertIsDisplayed()
        compose.onNodeWithText("Android debugging").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connected").assertIsDisplayed()
    }
}
