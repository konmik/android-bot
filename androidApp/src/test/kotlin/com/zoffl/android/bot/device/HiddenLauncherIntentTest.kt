package com.zoffl.android.bot.device

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.ControlStep
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkClass
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
class HiddenLauncherIntentTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var capturedIntent: Intent? = null

    @Before
    fun mockTaskService() {
        capturedIntent = null
        val managerType = Class.forName("android.app.IActivityTaskManager")
        val service = mockkClass(managerType.kotlin)
        for (method in managerType.methods.filter { it.name in setOf("getTasks", "startActivityAsUser") }) {
            every { method.invoke(service, *method.parameterTypes.map { any(it.kotlin) }.toTypedArray()) } answers {
                when (method.name) {
                    "getTasks" -> emptyList<Any>()
                    "startActivityAsUser" -> {
                        capturedIntent = invocation.args[3] as Intent
                        0
                    }
                    else -> null
                }
            }
        }
        val holder = Class.forName("android.app.ActivityTaskManager")
        mockkStatic(holder.kotlin)
        every { holder.getMethod("getService").invoke(null) } returns service
    }

    @After
    fun releaseTaskServiceMock() {
        unmockkStatic(Class.forName("android.app.ActivityTaskManager").kotlin)
    }

    private fun parse(args: JsonObject): Result<Intent, DeviceError> = runBlocking {
        val raw = buildJsonObject {
            put("id", "req"); put("owner", "owner"); put("command", "intent"); put("args", args)
        }.toString()
        when (val decoded = decodeDeviceRequest(raw)) {
            is Result.Failure -> Result.Failure(decoded.error.error)
            is Result.Success -> {
                val step = (decoded.value.operation as IncomingDeviceOperation.Control).step as ControlStep.LaunchIntent
                val tasks = HiddenTasks(app, mockk<HiddenShell>(relaxed = true), mockDispatchers(Dispatchers.Unconfined))
                capturedIntent = null
                when (val started = tasks.startActivity(step.spec, 0)) {
                    is Result.Failure -> started
                    is Result.Success -> Result.Success(checkNotNull(capturedIntent))
                }
            }
        }
    }

    @Test
    fun anApplicationWithoutALauncherReturnsAnArgumentFailure() {
        assertEquals("intent_failed", parse(buildJsonObject { put("package", "missing.app") }).assertFailure().code)
    }

    @Test
    fun aPackageLaunchUsesItsLauncherAndPreservesSuppliedExtras() {
        val component = registerLauncher()
        val intent = parse(buildJsonObject {
            put("package", component.packageName)
            put("extras", buildJsonObject { put("message", "Open inbox"); put("count", 4) })
        }).assertSuccess()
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
        val request = buildJsonObject {
            put("package", component.packageName)
            put("extras", buildJsonObject { put("value", buildJsonObject {}) })
        }
        assertEquals("invalid_arguments", parse(request).assertFailure().code)
    }

    @Test
    fun explicitSelectorsKeepTheirTargetWithoutRequiringALauncher() {
        for ((field, value) in listOf("action" to "example.OPEN", "data" to "content://example/item", "component" to "missing.app/.Activity")) {
            val intent = parse(buildJsonObject { put("package", "missing.app"); put(field, value) }).assertSuccess()
            assertEquals("missing.app", intent.`package`)
            assertEquals(if (field == "action") value else Intent.ACTION_VIEW, intent.action)
            assertEquals(if (field == "data") value else null, intent.dataString)
            assertEquals(if (field == "component") ComponentName("missing.app", "missing.app.Activity") else null, intent.component)
            assertNull(intent.extras)
        }
    }

    @Test
    fun anUnterminatedIntentUriReturnsAnArgumentFailure() {
        assertEquals("invalid_arguments", parse(buildJsonObject { put("uri", "intent:#Intent;scheme=https") }).assertFailure().code)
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
