package com.zoffl.mybot.device

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import com.zoffl.mybot.gateway.device.HiddenIntents

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HiddenIntentsTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun preservesTargetCategoriesAndTypedExtras() {
        val intent = HiddenIntents.parse(context, JSONObject("""{
            "action":"example.OPEN","component":"example/.Activity",
            "data":"content://example/item","type":"text/plain",
            "categories":["example.CATEGORY"],
            "extras":{"text":"42","count":42,"large":2147483648,"enabled":true,"ratio":1.5,"empty":null}
        }""")).assertSuccess()

        assertEquals("example.OPEN", intent.action)
        assertEquals(ComponentName("example", "example.Activity"), intent.component)
        assertEquals("content://example/item", intent.dataString)
        assertEquals("text/plain", intent.type)
        assertEquals(setOf("example.CATEGORY"), intent.categories)
        assertEquals("42", intent.getStringExtra("text"))
        assertEquals(42, intent.getIntExtra("count", 0))
        assertEquals(2147483648L, intent.getLongExtra("large", 0))
        assertTrue(intent.getBooleanExtra("enabled", false))
        assertEquals(1.5, intent.getDoubleExtra("ratio", 0.0), 0.0)
        assertTrue(intent.hasExtra("empty"))
        assertNull(intent.getStringExtra("empty"))
    }

    @Test
    fun parsesIntentUriWithoutReplacingItsFields() {
        val intent = HiddenIntents.parse(context, JSONObject("""{
            "uri":"intent://example/item#Intent;scheme=https;action=example.OPEN;S.message=hello;end",
            "action":"ignored"
        }""")).assertSuccess()

        assertEquals("https://example/item", intent.dataString)
        assertEquals("example.OPEN", intent.action)
        assertEquals("hello", intent.getStringExtra("message"))
    }

    @Test
    fun rejectsMalformedCategoriesAndCompoundExtras() {
        for (specification in listOf(
            """{"categories":{}}""",
            """{"extras":[]}""",
            """{"extras":{"value":{}}}""",
            """{"component":"invalid"}""",
        )) {
            assertEquals("invalid_arguments", HiddenIntents.parse(context, JSONObject(specification)).assertFailure().code)
        }
    }

    @Test
    fun emptySpecificationUsesViewAction() {
        val intent = HiddenIntents.parse(context, JSONObject()).assertSuccess()

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertNull(intent.component)
        assertNull(intent.extras)
    }
}
