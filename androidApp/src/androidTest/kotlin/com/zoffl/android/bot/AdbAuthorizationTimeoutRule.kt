package com.zoffl.android.bot

import android.Manifest
import android.app.UiAutomation
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.AdbAuthorizationTimeoutSetting
import org.junit.rules.ExternalResource

class AdbAuthorizationTimeoutRule : ExternalResource() {
    private var original: String? = null

    override fun before() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        original = Settings.Global.getString(context.contentResolver, AdbAuthorizationTimeoutSetting.SETTING)
        set("0")
    }

    override fun after() {
        set(original)
    }

    fun set(value: String?) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        automation.adoptShellPermissionIdentity(Manifest.permission.WRITE_SECURE_SETTINGS)
        try {
            check(Settings.Global.putString(instrumentation.targetContext.contentResolver, AdbAuthorizationTimeoutSetting.SETTING, value))
        } finally {
            automation.dropShellPermissionIdentity()
        }
    }
}
