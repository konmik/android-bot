package com.zoffl.android.bot

import android.app.Application
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.content.res.Configuration
import android.graphics.Matrix
import android.util.TypedValue
import android.view.animation.AnimationUtils
import android.view.animation.Transformation
import androidx.activity.ComponentActivity
import android.view.ContextThemeWrapper
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogWindowProvider
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import android.R as AndroidR

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class DialogAnimationTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun appDialogsInheritSlideAndFadeInBothThemesAndDirections() {
        compose.runOnUiThread { compose.activity.setTheme(R.style.AppTheme) }
        var windowAnimations = 0
        compose.setContent {
            Dialog(onDismissRequest = {}) {
                val window = (LocalView.current.parent as DialogWindowProvider).window
                Text("Dialog animation", Modifier.onPlaced { windowAnimations = window.attributes.windowAnimations })
            }
        }
        compose.runOnIdle { assertEquals(R.style.NavigationWindowAnimation, windowAnimations) }
        for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            for (rtl in listOf(false, true)) {
                val configuration = Configuration(compose.activity.resources.configuration).apply {
                    uiMode = uiMode and Configuration.UI_MODE_NIGHT_MASK.inv() or night
                    setLayoutDirection(if (rtl) Locale("ar") else Locale.ENGLISH)
                }
                val context = ContextThemeWrapper(compose.activity.createConfigurationContext(configuration), R.style.AppTheme)
                val dialogTheme = TypedValue()
                assertTrue(context.theme.resolveAttribute(AndroidR.attr.dialogTheme, dialogTheme, true))
                val dialogContext = ContextThemeWrapper(context, dialogTheme.resourceId)
                val style = TypedValue()
                assertTrue(dialogContext.theme.resolveAttribute(AndroidR.attr.windowAnimationStyle, style, true))
                assertEquals(windowAnimations, style.resourceId)
                val attributes = dialogContext.obtainStyledAttributes(style.resourceId,
                    intArrayOf(AndroidR.attr.windowEnterAnimation, AndroidR.attr.windowExitAnimation))
                try {
                    for (enter in listOf(true, false)) {
                        val animation = AnimationUtils.loadAnimation(dialogContext, attributes.getResourceId(if (enter) 0 else 1, 0))
                        animation.initialize(1000, 1000, 1000, 1000)
                        animation.startTime = 0
                        val transform = Transformation()
                        animation.getTransformation(if (enter) 150L else 32L, transform)
                        assertTrue("Dialog must fade", transform.alpha > 0f && transform.alpha < 1f)
                        val values = FloatArray(9)
                        transform.matrix.getValues(values)
                        assertTrue("Dialog must slide in its layout direction", values[Matrix.MTRANS_X] * (if (rtl) -1 else 1) > 0f)
                        assertEquals(1f, values[Matrix.MSCALE_X], 0.001f)
                        assertEquals(1f, values[Matrix.MSCALE_Y], 0.001f)
                    }
                } finally { attributes.recycle() }
            }
        }
    }
}
