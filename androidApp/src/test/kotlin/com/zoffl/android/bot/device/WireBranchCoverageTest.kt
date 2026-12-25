package com.zoffl.android.bot.device

import com.zoffl.android.bot.gateway.device.BatchStep
import com.zoffl.android.bot.gateway.device.ControlStep
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DeviceTaskItem
import com.zoffl.android.bot.gateway.device.DeviceWireError
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.IntentExtraValue
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.device.WireIntentSpec
import com.zoffl.android.bot.gateway.device.controlStepCommand
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.gateway.device.encodeDeviceResponse
import com.zoffl.android.bot.gateway.device.extractJsonArrayElements
import com.zoffl.android.bot.gateway.device.extractTopLevelJsonField
import com.zoffl.android.bot.gateway.device.fromWireIntentSpec
import com.zoffl.android.bot.gateway.device.scanJsonCompoundEnd
import com.zoffl.android.bot.gateway.device.scanJsonObjectEnd
import com.zoffl.android.bot.gateway.device.scanJsonStringEnd
import com.zoffl.android.bot.gateway.device.skipJsonWhitespace
import com.zoffl.android.bot.gateway.device.tagIntentExtrasJson
import com.zoffl.android.bot.gateway.device.toWireIntentSpec
import com.zoffl.android.bot.gateway.device.topLevelJsonKeys
import com.zoffl.android.bot.gateway.device.validateHiddenLaunchEnvelope
import com.zoffl.android.bot.gateway.device.validateHiddenLaunchReply
import com.zoffl.android.bot.gateway.device.validateScreenUnlockEnvelope
import com.zoffl.android.bot.gateway.schedule.ScheduleAccess
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskRun
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WireBranchCoverageTest {
    @Test
    fun hiddenLaunchReplyRejectsNonNumericStringFields() {
        for ((source, message) in listOf(
            """{"displayId":"abc","taskId":"2","generation":"3"}""" to "Android did not return a hidden display.",
            """{"displayId":" 1 ","taskId":" 2 ","generation":" 3 "}""" to "Android did not return a hidden display.",
            """{"displayId":"1","taskId":"xyz","generation":"3"}""" to "Android did not return an app task.",
            """{"displayId":"1","taskId":"2","generation":"bad"}""" to "Android did not return a hidden display generation.",
            "not-json" to "Android did not return a hidden display.",
        )) {
            assertEquals(
                source,
                DeviceError("hidden_launch_failed", message),
                validateHiddenLaunchReply(source).assertFailure(),
            )
        }
    }

    @Test
    fun hiddenLaunchEnvelopeValidatesNumericTextAndMissingResults() {
        assertEquals(
            9L,
            validateHiddenLaunchEnvelope("""{"result":{"displayId":2,"taskId":5,"generation":9}}""").assertSuccess(),
        )
        assertEquals(
            9L,
            validateHiddenLaunchEnvelope("""{"result":{"displayId":"2","taskId":"5","generation":"9"}}""").assertSuccess(),
        )
        for ((source, message) in listOf(
            "{}" to "Android did not return a hidden display.",
            """{"result":null}""" to "Android did not return a hidden display.",
            """{"result":{"displayId":"bad","taskId":"bad","generation":"bad"}}""" to "Android did not return a hidden display.",
            """{"result":{"displayId":1,"taskId":"bad","generation":"bad"}}""" to "Android did not return an app task.",
            """{"result":{"displayId":1,"taskId":2,"generation":"bad"}}""" to "Android did not return a hidden display generation.",
            """{"result":{"displayId":0,"taskId":2,"generation":3}}""" to "Android did not create a hidden display.",
            "not-json" to "Android did not return a hidden display.",
        )) {
            assertEquals(
                source,
                DeviceError("hidden_launch_failed", message),
                validateHiddenLaunchEnvelope(source).assertFailure(),
            )
        }
    }

    @Test
    fun screenUnlockEnvelopeAcceptsConfirmedValuesAndRejectsMissingOrFalse() {
        for (source in listOf(
            """{"result":{"unlocked":true}}""",
            """{"result":{"unlocked":"true"}}""",
        )) {
            validateScreenUnlockEnvelope(source).assertSuccess()
        }
        for (source in listOf(
            "{}",
            """{"result":null}""",
            """{"result":{"unlocked":false}}""",
            """{"result":{"unlocked":"false"}}""",
            """{"result":{"unlocked":"TRUE"}}""",
            "not-json",
        )) {
            assertEquals(
                source,
                DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."),
                validateScreenUnlockEnvelope(source).assertFailure(),
            )
        }
    }

    @Test
    fun wireIntentSpecRoundTripsAllExtraTypesAndOmitsEmptyCollections() {
        val spec = IntentLaunchSpec(
            action = "example.ACTION",
            data = "https://example.com/item",
            type = "text/plain",
            packageName = "example.pkg",
            categories = listOf("example.CATEGORY"),
            extras = mapOf(
                "nil" to IntentExtraValue.NullValue,
                "text" to IntentExtraValue.Text("hi\"there"),
                "flagTrue" to IntentExtraValue.Flag(true),
                "flagFalse" to IntentExtraValue.Flag(false),
                "count" to IntentExtraValue.IntValue(-42),
                "big" to IntentExtraValue.LongValue(3_000_000_000L),
                "ratio" to IntentExtraValue.DoubleValue(2.5),
            ),
        )
        val wire = toWireIntentSpec(spec, mode = "activity")
        val encoded = appJson.encodeToString(WireIntentSpec.serializer(), wire)
        val tagged = tagIntentExtrasJson(encoded)
        val decoded = appJson.decodeFromString(WireIntentSpec.serializer(), tagged)

        assertEquals(spec, fromWireIntentSpec(decoded).assertSuccess())

        val minimal = toWireIntentSpec(IntentLaunchSpec(action = "example.EMPTY"))
        assertNull(minimal.categories)
        assertNull(minimal.extras)
        assertNull(minimal.mode)
        assertEquals(IntentLaunchSpec(action = "example.EMPTY"), fromWireIntentSpec(minimal).assertSuccess())
    }

    @Test
    fun tagIntentExtrasJsonHandlesWhitespaceCompoundValuesAndMalformedInputs() {
        assertEquals("""{"action":"a"}""", tagIntentExtrasJson("""{"action":"a"}"""))
        assertEquals("""{"key":"extras"}""", tagIntentExtrasJson("""{"key":"extras"}"""))
        assertEquals("""["extras"]""", tagIntentExtrasJson("""["extras"]"""))
        assertEquals("""{"extras":[1,2]}""", tagIntentExtrasJson("""{"extras":[1,2]}"""))
        assertEquals("""{"extras":null}""", tagIntentExtrasJson("""{"extras":null}"""))

        val tagged = tagIntentExtrasJson(
            """{ "extras" : { "s" : "a\"b" , "n" : null , "t" : true , "f" : false , "i" : -7 , "l" : 2147483648 , "d" : 1.5e2 , "obj" : {"k":1} , "arr" : [1,2] } }""",
        )
        assertTrue(tagged.contains("""{"type":"string","value":"a\"b"}"""))
        assertTrue(tagged.contains("""{"type":"null"}"""))
        assertTrue(tagged.contains("""{"type":"bool","value":true}"""))
        assertTrue(tagged.contains("""{"type":"bool","value":false}"""))
        assertTrue(tagged.contains("""{"type":"int","value":-7}"""))
        assertTrue(tagged.contains("""{"type":"long","value":2147483648}"""))
        assertTrue(tagged.contains("""{"type":"double","value":1.5e2}"""))
        assertTrue(tagged.contains("\"obj\":{\"k\":1}"))
        assertTrue(tagged.contains("\"arr\":[1,2]"))

        for (malformed in listOf(
            "{\"extras\":{},\"broken\":\"unterminated",
            "{\"extras\":{\"k\":\"v\"",
            """{"extras":{"a":1 "b":2}}""",
            """{"extras":{1:2}}""",
            """{"extras":{"a" 1}}""",
            """{"extras":{"a":undefined}}""",
            """{"extras":{"a":Infinity}}""",
            """{"extras":{"a":NaN}}""",
            """{"extras":{"a":}}""",
        )) {
            assertEquals(malformed, malformed, tagIntentExtrasJson(malformed))
        }
    }

    @Test
    fun jsonScannersHandleEscapesWhitespaceAndTruncatedInputs() {
        assertEquals(4, skipJsonWhitespace(" \t\r\n", 0))
        assertEquals(0, skipJsonWhitespace("", 0))
        assertEquals(2, skipJsonWhitespace("  abc", 0))

        val escaped = "\"a\\\"b\\\\c\""
        assertEquals(escaped.length, scanJsonStringEnd(escaped, 0))
        assertEquals(-1, scanJsonStringEnd("\"unterminated", 0))
        assertEquals(-1, scanJsonStringEnd("\"trailing\\", 0))

        val nested = """{"a":{"b":"}"},"c":[1]}"""
        assertEquals(nested.length, scanJsonObjectEnd(nested, 0))
        assertEquals(-1, scanJsonObjectEnd("", 0))
        assertEquals(-1, scanJsonObjectEnd("{}", 2))
        assertEquals(-1, scanJsonObjectEnd("[1,2]", 0))
        assertEquals(-1, scanJsonObjectEnd("""{"a":1""", 0))

        assertEquals(-1, scanJsonCompoundEnd("""{"a":"unterminated""", 0))
        assertEquals(-1, scanJsonCompoundEnd("[1,[2,3]", 0))
    }

    @Test
    fun topLevelJsonKeysAndFieldExtractionRejectMalformedObjects() {
        assertEquals(
            setOf("a", "b\"c", "d"),
            topLevelJsonKeys(""" { "a" : 1 , "b\"c" : [1, 2] , "d" : {"x":true} } """),
        )
        assertEquals("42", extractTopLevelJsonField("""{"a\"b":42,"c":"hi"}""", "a\"b"))
        assertNull(extractTopLevelJsonField("""{"a":1}""", "missing"))
        assertNull(extractTopLevelJsonField("[]", "a"))
        assertNull(extractTopLevelJsonField("""{"a":1 "b":2}""", "b"))

        for (malformed in listOf(
            "",
            "[]",
            "{",
            """{"a":1 "b":2}""",
            """{1:2}""",
            """{"a":1,}""",
            """{"unterminated""",
            """{"bad\x":1}""",
            """{"a" 1}""",
            """{"a":}""",
            """{"a":""",
            """{"a":"unterminated""",
            """{"a":123""",
        )) {
            assertNull(malformed, topLevelJsonKeys(malformed))
        }
    }

    @Test
    fun extractJsonArrayElementsHandlesNestedValuesAndMalformedArrays() {
        assertEquals(emptyList<String>(), extractJsonArrayElements("[]"))
        assertEquals(
            listOf("""{"a":[1,2]}""", "\"hi, there\"", "true", "null", "-3.5"),
            extractJsonArrayElements("""[ {"a":[1,2]}, "hi, there", true, null, -3.5 ]"""),
        )
        for (malformed in listOf(
            "",
            "{}",
            "[1 2]",
            "[,]",
            "[1,]",
            "[1, ",
            "[\"unterminated]",
            "[1,2",
        )) {
            assertNull(malformed, extractJsonArrayElements(malformed))
        }
    }

    @Test
    fun decodeDeviceRequestValidatesHeadersArgsAndTimeouts() {
        val badJson = decodeDeviceRequest("not-json").assertFailure()
        assertEquals("", badJson.id)
        assertEquals("invalid_request", badJson.error.code)

        for (raw in listOf(
            """{"id":"r1","owner":"o1","command":"status","args":[1,2]}""",
            """{"id":"r1","owner":"o1","command":"status","args":"bad"}""",
            """{"id":"r1","owner":"o1","command":"status","args":null}""",
        )) {
            assertEquals(
                DeviceWireError("", DeviceError("invalid_request", "Invalid request.")),
                decodeDeviceRequest(raw).assertFailure(),
            )
        }

        assertEquals(
            DeviceWireError("r1", DeviceError("invalid_request", "timeoutMs must be an integer.")),
            decodeDeviceRequest("""{"id":"r1","owner":"o1","command":"status","timeoutMs":"500"}""").assertFailure(),
        )
        assertEquals(
            DeviceWireError("", DeviceError("invalid_request", "Invalid request identity.")),
            decodeDeviceRequest("""{"id":"","owner":"o1","command":"status"}""").assertFailure(),
        )
        assertEquals(
            DeviceWireError("r1", DeviceError("invalid_request", "timeoutMs must be between 1 and 120000.")),
            decodeDeviceRequest("""{"id":"r1","owner":"o1","command":"status","timeoutMs":0}""").assertFailure(),
        )
        assertEquals(
            DeviceWireError("r1", DeviceError("invalid_request", "Unknown device command.")),
            decodeDeviceRequest("""{"id":"r1","owner":"o1","command":"unknown"}""").assertFailure(),
        )
    }

    @Test
    fun decodeDeviceRequestValidatesAppsSearchConfigAndNotificationArguments() {
        assertEquals(
            IncomingDeviceOperation.Apps("calc", 200),
            decodeDeviceRequest("""{"id":"a1","owner":"o1","command":"apps","args":{"query":"calc","limit":200}}""").assertSuccess().operation,
        )
        assertEquals(
            IncomingDeviceOperation.Apps(null, 1),
            decodeDeviceRequest("""{"id":"a2","owner":"o1","command":"apps","args":{"limit":1}}""").assertSuccess().operation,
        )
        for (args in listOf("""{"limit":"10"}""", """{"limit":0}""", """{"limit":-1}""", """{"limit":201}""")) {
            assertEquals(
                DeviceError("invalid_arguments", "Invalid limit"),
                decodeDeviceRequest("""{"id":"a3","owner":"o1","command":"apps","args":$args}""").assertFailure().error,
            )
        }

        val deferred = decodeDeviceRequest(
            """{"id":"a4","owner":"o1","command":"apps","args":{"limit":201}}""",
            deferAuthorizedErrors = true,
        ).assertSuccess().operation
        assertEquals(IncomingDeviceOperation.InvalidAuthorized(DeviceError("invalid_arguments", "Invalid limit")), deferred)

        assertEquals(
            IncomingDeviceOperation.SearchConfig,
            decodeDeviceRequest("""{"id":"s1","owner":"o1","command":"search-config"}""").assertSuccess().operation,
        )
        assertEquals(
            DeviceError("invalid_arguments", "Search settings do not accept arguments."),
            decodeDeviceRequest("""{"id":"s2","owner":"o1","command":"search-config","args":{"extra":1}}""").assertFailure().error,
        )

        assertEquals(
            IncomingDeviceOperation.Notification("Hi", "Body", "agent"),
            decodeDeviceRequest("""{"id":"n1","owner":"o1","command":"notification","args":{"title":"Hi","body":"Body","bot":"agent"}}""").assertSuccess().operation,
        )
        assertEquals(
            DeviceError("invalid_argument", "bot must be a nonempty string."),
            decodeDeviceRequest("""{"id":"n2","owner":"o1","command":"notification","args":{"title":"Hi","body":"Body","bot":"   "}}""").assertFailure().error,
        )
    }

    @Test
    fun decodeDeviceRequestValidatesScheduleActionsAndScheduledIntentPolicy() {
        fun decodeScheduleAdd(actionJson: String): Result<IncomingDeviceOperation.ScheduleAddArgs, DeviceError> {
            val raw = """{"id":"sc1","owner":"o1","command":"schedule","args":{"operation":"add","cwd":"/work","at":"2030-01-01T00:00:00Z","action":$actionJson}}"""
            val op = decodeDeviceRequest(raw).assertSuccess().operation as IncomingDeviceOperation.ScheduleAdd
            return op.parsed
        }

        for ((actionJson, expected) in listOf(
            """{"type":123}""" to DeviceError("invalid_arguments", "Invalid schedule action."),
            """{"type":"pi","prompt":123}""" to DeviceError("invalid_arguments", "Invalid schedule action."),
            """{}""" to DeviceError("invalid_arguments", "Invalid schedule action."),
            """{"type":"unknown"}""" to DeviceError("invalid_arguments", "Invalid schedule action."),
            """{"type":"intent"}""" to DeviceError("invalid_arguments", "intent is required."),
            """{"type":"intent","intent":[]}""" to DeviceError("invalid_arguments", "intent is required."),
            """{"type":"intent","intent":{"action":"a","hidden":"true"}}""" to DeviceError("invalid_arguments", "Invalid hidden"),
            """{"type":"intent","intent":{"action":"a","hidden":false}}""" to DeviceError("policy_denied", "This conversation can only control an app on a virtual display."),
            """{"type":"intent","intent":{"action":"a","mode":"broadcast"}}""" to DeviceError("policy_denied", "Scheduled intents must launch an activity on a virtual display."),
            """{"type":"intent","intent":{"action":"a","mode":"service"}}""" to DeviceError("policy_denied", "Scheduled intents must launch an activity on a virtual display."),
            """{"type":"intent","intent":{"action":"a","mode":"bogus"}}""" to DeviceError("invalid_arguments", "Intent mode must be activity, broadcast, or service."),
            """{"type":"intent","intent":{"action":"a","text":"Click"}}""" to DeviceError("disabled", "Selectors are disabled. Use screenshot coordinates."),
        )) {
            assertEquals(actionJson, expected, decodeScheduleAdd(actionJson).assertFailure())
        }

        val parsed = decodeScheduleAdd(
            """{"type":"intent","intent":{"action":"example.OPEN","mode":"activity","hidden":true,"extras":{"count":3}}}""",
        ).assertSuccess()
        assertEquals(
            TaskAction.AndroidIntent(IntentLaunchSpec(action = "example.OPEN", extras = mapOf("count" to IntentExtraValue.IntValue(3)))),
            parsed.action,
        )
    }

    @Test
    fun decodeDeviceRequestValidatesBatchStructureLimitsAndSubCommands() {
        for ((argsJson, expected) in listOf(
            """{}""" to DeviceError("invalid_arguments", "batch requires an actions array."),
            """{"actions":{}}""" to DeviceError("invalid_arguments", "batch requires an actions array."),
            """{"actions":[]}""" to DeviceError("invalid_arguments", "A batch requires between 1 and 22 actions."),
            """{"actions":[123]}""" to DeviceError("invalid_arguments", "Each batch action must be an object."),
            """{"actions":[{}]}""" to DeviceError("invalid_arguments", "Each batch action requires a command."),
            """{"actions":[{"command":"screenshot","args":[1]}]}""" to DeviceError("invalid_arguments", "Action args must be an object."),
            """{"actions":[{"command":"bogus","timeoutMs":500}]}""" to DeviceError("unknown_command", "Unknown device command bogus"),
            """{"actions":[{"command":"screenshot","timeoutMs":600},{"command":"screenshot","timeoutMs":600}]}""" to DeviceError("invalid_arguments", "Batch action timeouts exceed the batch timeout."),
        )) {
            val raw = """{"id":"b1","owner":"o1","command":"batch","timeoutMs":1000,"args":$argsJson}"""
            assertEquals(argsJson, expected, decodeDeviceRequest(raw).assertFailure().error)
        }

        val twentyTwo = (1..22).joinToString(",") { """{"command":"screenshot","timeoutMs":1000}""" }
        val okBatch = decodeDeviceRequest(
            """{"id":"b2","owner":"o1","command":"batch","timeoutMs":30000,"args":{"actions":[$twentyTwo]}}""",
        ).assertSuccess().operation as IncomingDeviceOperation.Batch
        assertEquals(22, okBatch.steps.size)
        assertEquals(BatchStep(ControlStep.Screenshot, null, 1000L), okBatch.steps.first())

        val twentyThree = (1..23).joinToString(",") { """{"command":"screenshot","timeoutMs":1000}""" }
        assertEquals(
            DeviceError("invalid_arguments", "A batch requires between 1 and 22 actions."),
            decodeDeviceRequest(
                """{"id":"b3","owner":"o1","command":"batch","timeoutMs":30000,"args":{"actions":[$twentyThree]}}""",
            ).assertFailure().error,
        )
    }

    @Test
    fun decodeDeviceRequestValidatesSwipeCoordinatesDurationsAndStepCommands() {
        val validSwipe = decodeDeviceRequest(
            """{"id":"sw1","owner":"o1","command":"swipe","args":{"x1":1,"y1":2,"x2":3,"y2":4,"screenshotId":"s1","durationMs":5000,"hidden":true}}""",
        ).assertSuccess().operation
        assertEquals(
            IncomingDeviceOperation.Control(ControlStep.Swipe(1f, 2f, 3f, 4f, "s1", 5000), true),
            validSwipe,
        )

        for ((argsJson, expected) in listOf(
            """{"x1":"1","y1":2,"x2":3,"y2":4}""" to DeviceError("invalid_arguments", "Invalid x1"),
            """{"x1":1,"y1":2,"x2":3,"y2":4,"durationMs":"100"}""" to DeviceError("invalid_arguments", "Invalid durationMs"),
            """{"x1":true,"y1":2,"x2":3,"y2":4}""" to DeviceError("invalid_arguments", "Invalid swipe arguments."),
            """{"y1":2,"x2":3,"y2":4}""" to DeviceError("invalid_arguments", "Invalid coordinate x1"),
            """{"x1":1,"y1":-1,"x2":3,"y2":4}""" to DeviceError("invalid_arguments", "Invalid coordinate y1"),
            """{"x1":1,"y1":2,"x2":-0.5,"y2":4}""" to DeviceError("invalid_arguments", "Invalid coordinate x2"),
            """{"x1":1,"y1":2,"x2":3}""" to DeviceError("invalid_arguments", "Invalid coordinate y2"),
            """{"x1":1,"y1":2,"x2":3,"y2":4,"durationMs":0}""" to DeviceError("invalid_arguments", "Invalid durationMs"),
            """{"x1":1,"y1":2,"x2":3,"y2":4,"durationMs":5001}""" to DeviceError("invalid_arguments", "Invalid durationMs"),
        )) {
            assertEquals(
                argsJson,
                expected,
                decodeDeviceRequest("""{"id":"sw2","owner":"o1","command":"swipe","args":$argsJson}""").assertFailure().error,
            )
        }

        val overflowError = decodeDeviceRequest(
            """{"id":"t1","owner":"o1","command":"tap","args":{"x":1e39,"y":10}}""",
        ).assertFailure().error
        assertEquals("invalid_arguments", overflowError.code)

        assertEquals("intent", controlStepCommand(ControlStep.LaunchIntent(IntentLaunchSpec(action = "a"))))
        assertEquals("screenshot", controlStepCommand(ControlStep.Screenshot))
        assertEquals("tap", controlStepCommand(ControlStep.Tap(1f, 2f, null, null)))
        assertEquals("long-press", controlStepCommand(ControlStep.LongPress(1f, 2f, null, null)))
        assertEquals("swipe", controlStepCommand(ControlStep.Swipe(1f, 2f, 3f, 4f, null, null)))
        assertEquals("type", controlStepCommand(ControlStep.TypeText("hi")))
        assertEquals("editor-action", controlStepCommand(ControlStep.EditorAction))
        assertEquals("press", controlStepCommand(ControlStep.Press("back")))
        assertEquals("wait", controlStepCommand(ControlStep.Wait(500)))
    }

    @Test
    fun encodeDeviceResponseIncludesScheduleAccessErrorDetailsAndIntentExtras() {
        val errorJson = encodeDeviceResponse(
            "err-1",
            Result.Failure(
                DeviceError(
                    code = "permission_denied",
                    message = "Allow exact alarms.",
                    access = ScheduleAccess(
                        exactAlarmsAllowed = false,
                        notificationsAllowed = true,
                        settingsAction = "android.settings.REQUEST_SCHEDULE_EXACT_ALARM",
                        settingsData = "package:com.zoffl.android.bot",
                    ),
                ),
            ),
        )
        val errorBody = extractTopLevelJsonField(errorJson, "error")!!
        val details = extractTopLevelJsonField(errorBody, "details")!!
        assertEquals("false", extractTopLevelJsonField(details, "exactAlarmsAllowed"))
        assertEquals("true", extractTopLevelJsonField(details, "notificationsAllowed"))
        val settingsIntent = extractTopLevelJsonField(details, "settingsIntent")!!
        assertEquals("\"android.settings.REQUEST_SCHEDULE_EXACT_ALARM\"", extractTopLevelJsonField(settingsIntent, "action"))
        assertEquals("\"package:com.zoffl.android.bot\"", extractTopLevelJsonField(settingsIntent, "data"))

        val task = DeviceTaskItem(
            id = "task-1",
            name = "Morning",
            schedule = TaskSchedule.Cron("0 9 * * *", "UTC"),
            action = TaskAction.AndroidIntent(
                IntentLaunchSpec(
                    action = "example.OPEN",
                    extras = mapOf(
                        "nil" to IntentExtraValue.NullValue,
                        "flag" to IntentExtraValue.Flag(true),
                        "num" to IntentExtraValue.IntValue(7),
                        "big" to IntentExtraValue.LongValue(5_000_000_000L),
                        "dbl" to IntentExtraValue.DoubleValue(1.25),
                    ),
                ),
            ),
            cwd = "/work",
            timeoutSeconds = 60,
            status = "scheduled",
            nextRunAt = "2030-01-01T09:00:00Z",
            lastRun = TaskRun("run-1", "2029-12-31T09:00:00Z", "2029-12-31T09:00:01Z", "succeeded", "2029-12-31T09:00:02Z", "ok", null),
            priorRuns = emptyList(),
        )
        val addedJson = encodeDeviceResponse("add-1", Result.Success(DeviceResult.ScheduleAdded(task)))
        assertEquals("true", extractTopLevelJsonField(addedJson, "ok"))
        assertTrue(addedJson.contains("\"flag\":true"))
        assertTrue(addedJson.contains("\"num\":7"))
        assertTrue(addedJson.contains("\"big\":5000000000"))
        assertTrue(addedJson.contains("\"dbl\":1.25"))
    }
}
