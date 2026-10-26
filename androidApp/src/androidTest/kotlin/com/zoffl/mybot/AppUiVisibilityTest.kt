package com.zoffl.mybot

import android.app.Activity
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUiVisibilityTest {
    @Test
    fun applicationTracksActivitiesBeforeAnySessionServiceStarts() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MyBotApplication
        val intent = Intent(app, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ActivityScenario.launch<ComponentActivity>(intent).use { activity ->
            assertTrue(app.uiVisibility.visible.value)
            activity.moveToState(Lifecycle.State.CREATED)
            assertFalse(app.uiVisibility.visible.value)
        }
        assertFalse(app.uiVisibility.visible.value)
        ActivityScenario.launch<ComponentActivity>(intent).use {
            assertTrue(app.uiVisibility.visible.value)
        }
        assertFalse(app.uiVisibility.visible.value)
    }

    @Test
    fun startedActivitiesKeepTheAppVisibleDuringHandoff() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val visibility = AppUiVisibility()
            val main = Activity()
            val setup = Activity()
            assertFalse(visibility.visible.value)
            visibility.onActivityStarted(main)
            assertTrue(visibility.visible.value)
            visibility.onActivityStarted(setup)
            visibility.onActivityStopped(main)
            assertTrue(visibility.visible.value)
            visibility.onActivityStopped(setup)
            assertFalse(visibility.visible.value)
        }
    }

    @Test
    fun duplicateCallbacksAndDestroyedActivitiesDoNotLeaveTheAppVisible() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val visibility = AppUiVisibility()
            val activity = Activity()
            visibility.onActivityStarted(activity)
            visibility.onActivityStarted(activity)
            visibility.onActivityStopped(activity)
            assertFalse(visibility.visible.value)
            visibility.onActivityStarted(activity)
            visibility.onActivityDestroyed(activity)
            assertFalse(visibility.visible.value)
            visibility.onActivityStopped(activity)
            assertFalse(visibility.visible.value)
        }
    }

    @Test
    fun activityRecreationStartsANewVisibilityInterval() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val visibility = AppUiVisibility()
            val previous = Activity()
            visibility.onActivityStarted(previous)
            visibility.onActivityStopped(previous)
            visibility.onActivityDestroyed(previous)
            assertFalse(visibility.visible.value)
            val replacement = Activity()
            visibility.onActivityStarted(replacement)
            assertTrue(visibility.visible.value)
            visibility.onActivityDestroyed(previous)
            assertTrue(visibility.visible.value)
            visibility.onActivityStopped(replacement)
            assertFalse(visibility.visible.value)
        }
    }
}
