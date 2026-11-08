package com.zoffl.mybot.device

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.device.HiddenIntents

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
class HiddenLauncherIntentTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun anApplicationWithoutALauncherReturnsAnArgumentFailure() {
        assertEquals("invalid_arguments", HiddenIntents.parse(app, JSONObject().put("package", "missing.app")).assertFailure().code)
    }

    @Test
    fun aPackageLaunchUsesItsLauncherAndPreservesSuppliedExtras() {
        val component = registerLauncher()
        val intent = HiddenIntents.parse(app, JSONObject().put("package", component.packageName)
            .put("extras", JSONObject().put("message", "Open inbox").put("count", 4))).assertSuccess()
        assertEquals(component, intent.component)
        assertEquals(Intent.ACTION_MAIN, intent.action)
        assertEquals(setOf(Intent.CATEGORY_LAUNCHER), intent.categories)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals("Open inbox", intent.getStringExtra("message"))
        assertEquals(4, intent.getIntExtra("count", 0))
    }

    @Test
    fun aPackageLaunchRejectsCompoundExtras() {
        val component = registerLauncher()
        val request = JSONObject().put("package", component.packageName)
            .put("extras", JSONObject().put("value", JSONObject()))
        assertEquals("invalid_arguments", HiddenIntents.parse(app, request).assertFailure().code)
    }

    @Test
    fun explicitSelectorsKeepTheirTargetWithoutRequiringALauncher() {
        for ((field, value) in listOf("action" to "example.OPEN", "data" to "content://example/item", "component" to "missing.app/.Activity")) {
            val intent = HiddenIntents.parse(app, JSONObject().put("package", "missing.app").put(field, value)).assertSuccess()
            assertEquals("missing.app", intent.`package`)
            assertEquals(if (field == "action") value else Intent.ACTION_VIEW, intent.action)
            assertEquals(if (field == "data") value else null, intent.dataString)
            assertEquals(if (field == "component") ComponentName("missing.app", "missing.app.Activity") else null, intent.component)
            assertNull(intent.extras)
        }
    }

    @Test
    fun anUnterminatedIntentUriReturnsAnArgumentFailure() {
        assertEquals("invalid_arguments", HiddenIntents.parse(app,
            JSONObject().put("uri", "intent:#Intent;scheme=https")).assertFailure().code)
    }

    private fun registerLauncher(): ComponentName {
        val component = ComponentName("example.app", "example.app.Launcher")
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(component.packageName)
        shadowOf(app.packageManager).addResolveInfoForIntent(query, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = component.packageName; name = component.className }
        })
        return component
    }
}
