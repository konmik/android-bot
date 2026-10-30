package com.zoffl.mybot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.ui.components.LoadingLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LoadingLayerTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun opaqueProgressFadesCompletelyAndRetainsTheCoveredContent() {
        var loading by mutableStateOf(false)
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(surface = Color.White)) {
                Box(Modifier.size(200.dp).background(Color.Red)) {
                    var count by remember { mutableIntStateOf(0) }
                    Column {
                        Button(onClick = { count++ }) { Text("Increment") }
                        Text("Count $count")
                    }
                    LoadingLayer(loading, Modifier.matchParentSize())
                }
            }
        }
        compose.onNodeWithText("Increment").performClick()
        compose.onNodeWithText("Count 1").assertTextEquals("Count 1")
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { loading = true }
        compose.mainClock.advanceTimeByFrame()
        compose.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(1)
        assertEquals(Color.White, compose.onRoot().captureToImage().toPixelMap()[1, 1])
        compose.onNodeWithText("Increment").performTouchInput { click() }
        compose.onNodeWithText("Count 1").assertTextEquals("Count 1")
        compose.runOnIdle { loading = false }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(80)
        val fading = compose.onRoot().captureToImage().toPixelMap()[1, 1]
        assertTrue(fading.green > 0f && fading.green < 1f)
        compose.mainClock.advanceTimeBy(200)
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        assertEquals(Color.Red, compose.onRoot().captureToImage().toPixelMap()[1, 1])
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("Increment").performClick()
        compose.onNodeWithText("Count 2").assertTextEquals("Count 2")
    }
}
