package com.zoffl.android.bot

import android.app.AlarmManager
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.rules.ExternalResource

class ExactAlarmAccessRule : ExternalResource() {
    override fun before() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "appops set ${context.packageName} SCHEDULE_EXACT_ALARM allow",
        )).bufferedReader().use { it.readText() }
        assertTrue(context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms())
    }
}
