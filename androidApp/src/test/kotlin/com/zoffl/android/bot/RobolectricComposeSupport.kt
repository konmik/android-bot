package com.zoffl.android.bot

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import com.zoffl.android.bot.di.componentModule
import com.zoffl.android.bot.di.deviceModule
import com.zoffl.android.bot.di.sharedModule
import com.zoffl.android.bot.di.viewModelModule
import org.junit.rules.RuleChain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows

fun robolectricComposeRules(compose: ComposeContentTestRule): RuleChain = RuleChain.outerRule(
    object : TestWatcher() {
        override fun starting(description: Description) {
            val app = RuntimeEnvironment.getApplication()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                ComponentName(app, ComponentActivity::class.java),
            )
            stopKoin()
            startKoin {
                androidContext(app)
                modules(sharedModule(), deviceModule(), viewModelModule(), componentModule())
            }
        }

        override fun finished(description: Description) {
            stopKoin()
        }
    },
).around(compose)
