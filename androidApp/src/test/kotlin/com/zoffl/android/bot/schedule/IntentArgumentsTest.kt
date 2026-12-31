package com.zoffl.android.bot.schedule

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkClass
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class IntentArgumentsTest {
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

    private fun parseIntent(args: JsonObject): Result<Intent, DeviceError> = runBlocking {
        val raw = buildJsonObject {
            put("id", "req"); put("owner", "owner"); put("command", "schedule")
            put("args", buildJsonObject {
                put("operation", "add"); put("cwd", "/workspace"); put("at", "2026-01-02T00:00:00Z")
                put("action", buildJsonObject { put("type", "intent"); put("intent", args) })
            })
        }.toString()
        when (val decoded = decodeDeviceRequest(raw)) {
            is Result.Failure -> Result.Failure(decoded.error.error)
            is Result.Success -> {
                when (val parsed = (decoded.value.operation as IncomingDeviceOperation.ScheduleAdd).parsed) {
                    is Result.Failure -> Result.Failure(parsed.error)
                    is Result.Success -> {
                        val action = parsed.value.action as TaskAction.AndroidIntent
                        val tasks = HiddenTasks(RuntimeEnvironment.getApplication(), mockk<HiddenShell>(relaxed = true), mockDispatchers(Dispatchers.Unconfined))
                        capturedIntent = null
                        when (val started = tasks.startActivity(action.intent, 0)) {
                            is Result.Failure -> started
                            is Result.Success -> Result.Success(checkNotNull(capturedIntent))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun emptySpecificationCreatesViewIntent() {
        val intent = parseIntent(JsonObject(emptyMap())).assertSuccess()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertNull(intent.data)
        assertNull(intent.type)
        assertNull(intent.`package`)
        assertNull(intent.component)
        assertNull(intent.categories)
        assertNull(intent.extras)
    }

    @Test
    fun preservesActionTargetDataTypeCategoriesAndPrimitiveExtras() {
        val intent = parseIntent(appJson.parseToJsonElement("""{
            "action":"com.example.SEND",
            "data":"content://com.example/items/1",
            "type":"text/plain",
            "package":"com.example",
            "component":"com.example/.Receiver",
            "categories":["android.intent.category.DEFAULT","com.example.CATEGORY"],
            "extras":{"text":"123","enabled":true,"disabled":false,"count":42,"large":2147483648,"ratio":1.25,"empty":null}
        }""").jsonObject).assertSuccess()
        assertEquals("com.example.SEND", intent.action)
        assertEquals("content://com.example/items/1", intent.dataString)
        assertEquals("text/plain", intent.type)
        assertEquals("com.example", intent.`package`)
        assertEquals(ComponentName("com.example", "com.example.Receiver"), intent.component)
        assertEquals(setOf(Intent.CATEGORY_DEFAULT, "com.example.CATEGORY"), intent.categories)
        assertEquals("123", intent.getStringExtra("text"))
        assertTrue(intent.getBooleanExtra("enabled", false))
        assertFalse(intent.getBooleanExtra("disabled", true))
        assertEquals(42, intent.getIntExtra("count", 0))
        assertEquals(2147483648L, intent.getLongExtra("large", 0L))
        assertEquals(1.25, intent.getDoubleExtra("ratio", 0.0), 0.0)
        assertTrue(intent.hasExtra("empty"))
        assertNull(intent.getStringExtra("empty"))
    }

    @Test
    fun webLinksOpenWithTheViewActionAndTheirOriginalAddress() {
        val intent = parseIntent(appJson.parseToJsonElement("""{"data":"https://example.com/item?id=42"}""").jsonObject).assertSuccess()

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://example.com/item?id=42", intent.dataString)
    }

    @Test
    fun mimeTypesCanBeUsedWithoutADataUri() {
        val intent = parseIntent(appJson.parseToJsonElement("""{"type":"image/png"}""").jsonObject).assertSuccess()

        assertEquals("image/png", intent.type)
        assertNull(intent.data)
    }

    @Test
    fun parsesIntentUriWithItsOwnActionTargetAndExtras() {
        val intent = parseIntent(appJson.parseToJsonElement("""{
            "uri":"intent://example.com/item#Intent;scheme=https;action=com.example.OPEN;package=com.example;S.message=hello;end",
            "action":"ignored.action"
        }""").jsonObject).assertSuccess()
        assertEquals("https://example.com/item", intent.dataString)
        assertEquals("com.example.OPEN", intent.action)
        assertEquals("com.example", intent.`package`)
        assertEquals("hello", intent.getStringExtra("message"))
    }

    @Test
    fun rejectsInvalidModesAndNonStringTextFields() {
        val specifications = listOf(
            """{"mode":"unknown"}""",
            """{"mode":true}""",
            """{"mode":null}""",
            """{"uri":12}""",
            """{"action":false}""",
            """{"data":[]}""",
            """{"type":{}}""",
            """{"package":null}""",
            """{"component":"invalid"}""",
            """{"component":3}""",
            """{"extras":{"value":[]}}""",
            """{"extras":{"value":{}}}""",
        )
        for (specification in specifications) {
            parseIntent(appJson.parseToJsonElement(specification).jsonObject).assertFailure()
        }
    }
}
