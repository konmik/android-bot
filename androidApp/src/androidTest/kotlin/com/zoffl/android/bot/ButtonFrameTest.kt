package com.zoffl.android.bot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.ui.components.AppIconButton
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ButtonFrameTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun allButtonWrappersRenderVisibleFrameAndLighterDisabledFrame() {
        val frameScheme = lightColorScheme(
            background = Color.White,
            surface = Color.White,
            primary = Color.White,
            onPrimary = Color.White,
            onSurface = Color.White,
            outline = Color.Black,
        )
        compose.setContent {
            MaterialTheme(colorScheme = frameScheme) {
                Column(
                    modifier = Modifier.background(Color.White).padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FrameSample("app-outlined-button-enabled") { AppOutlinedButton(onClick = {}, enabled = true) {} }
                        FrameSample("app-outlined-button-disabled") { AppOutlinedButton(onClick = {}, enabled = false) {} }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FrameSample("app-icon-button-enabled") { AppIconButton(onClick = {}, enabled = true) {} }
                        FrameSample("app-icon-button-disabled") { AppIconButton(onClick = {}, enabled = false) {} }
                    }
                }
            }
        }
        for (prefix in listOf("app-outlined-button", "app-icon-button")) {
            val enabledEdges = measurePerimeterContrast(compose.onNodeWithTag("$prefix-enabled").captureToImage().toPixelMap(), "$prefix-enabled")
            val disabledEdges = measurePerimeterContrast(compose.onNodeWithTag("$prefix-disabled").captureToImage().toPixelMap(), "$prefix-disabled")
            enabledEdges.forEachIndexed { index, contrast ->
                assertTrue("$prefix enabled edge $index must draw a visible frame (contrast=$contrast)", contrast > 0.05f)
            }
            disabledEdges.forEachIndexed { index, contrast ->
                assertTrue("$prefix disabled edge $index must draw a visible frame (contrast=$contrast)", contrast > 0.02f)
                assertTrue(
                    "$prefix disabled edge $index must be lighter than enabled (disabled=$contrast, enabled=${enabledEdges[index]})",
                    contrast < enabledEdges[index],
                )
            }
        }
    }

    @Test
    fun allButtonWrappersInvokeOnClickOnlyWhenEnabled() {
        var outlinedButtonClicks = 0
        var iconButtonClicks = 0
        var disabledOutlinedButtonClicks = 0
        var disabledIconButtonClicks = 0
        compose.setContent {
            MaterialTheme {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppOutlinedButton(onClick = { outlinedButtonClicks++ }, enabled = true) { Text("Enabled outlined") }
                    AppOutlinedButton(onClick = { disabledOutlinedButtonClicks++ }, enabled = false) { Text("Disabled outlined") }
                    AppIconButton(onClick = { iconButtonClicks++ }, enabled = true) {
                        Icon(Icons.Default.Add, contentDescription = "Enabled icon")
                    }
                    AppIconButton(onClick = { disabledIconButtonClicks++ }, enabled = false) {
                        Icon(Icons.Default.Add, contentDescription = "Disabled icon")
                    }
                }
            }
        }
        compose.onNodeWithText("Enabled outlined").performClick()
        compose.onNodeWithText("Disabled outlined").performClick()
        compose.onNodeWithContentDescription("Enabled icon").performClick()
        compose.onNodeWithContentDescription("Disabled icon").performClick()
        compose.runOnIdle {
            assertEquals(1, outlinedButtonClicks)
            assertEquals(0, disabledOutlinedButtonClicks)
            assertEquals(1, iconButtonClicks)
            assertEquals(0, disabledIconButtonClicks)
        }
    }

    @Composable
    private fun FrameSample(tag: String, content: @Composable () -> Unit) {
        Box(
            modifier = Modifier
                .background(Color.White)
                .padding(8.dp)
                .testTag(tag),
        ) {
            content()
        }
    }

    private fun measurePerimeterContrast(pixels: PixelMap, label: String): List<Float> {
        val midX = pixels.width / 2
        val midY = pixels.height / 2
        assertTrue("$label outer corner must match white background", contrastFromWhite(pixels[0, 0]) < 0.01f)
        assertTrue("$label center interior must match white background", contrastFromWhite(pixels[midX, midY]) < 0.01f)
        val top = (0 until midY).maxOf { y -> contrastFromWhite(pixels[midX, y]) }
        val bottom = (midY until pixels.height).maxOf { y -> contrastFromWhite(pixels[midX, y]) }
        val left = (0 until midX).maxOf { x -> contrastFromWhite(pixels[x, midY]) }
        val right = (midX until pixels.width).maxOf { x -> contrastFromWhite(pixels[x, midY]) }
        return listOf(top, bottom, left, right)
    }

    private fun contrastFromWhite(color: Color): Float = 1f - (color.red + color.green + color.blue) / 3f
}
