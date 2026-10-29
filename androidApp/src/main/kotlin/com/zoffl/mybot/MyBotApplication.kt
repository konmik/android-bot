package com.zoffl.mybot

import android.app.Activity
import android.app.Application
import android.os.Bundle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.di.appModule
import com.zoffl.mybot.di.deviceRuntimeModule
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.viewModelModule
import com.zoffl.mybot.di.sharedModule
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class MyBotApplication(val uiVisibility: AppUiVisibility) : Application() {
    override fun onCreate() {
        super.onCreate()
        startKoin {
            androidContext(this@MyBotApplication)
            modules(sharedModule(), deviceModule(), appModule, deviceRuntimeModule, viewModelModule)
        }
        registerActivityLifecycleCallbacks(uiVisibility)
    }
}

class AppUiVisibility : Application.ActivityLifecycleCallbacks {
    private val started = mutableSetOf<Activity>()
    private val mutableVisible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = mutableVisible.asStateFlow()

    override fun onActivityStarted(activity: Activity) {
        started.add(activity)
        mutableVisible.value = started.isNotEmpty()
    }

    override fun onActivityStopped(activity: Activity) {
        started.remove(activity)
        mutableVisible.value = started.isNotEmpty()
    }

    override fun onActivityDestroyed(activity: Activity) {
        started.remove(activity)
        mutableVisible.value = started.isNotEmpty()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
}
