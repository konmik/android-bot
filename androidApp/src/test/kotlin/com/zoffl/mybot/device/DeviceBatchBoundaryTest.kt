package com.zoffl.mybot.device

import io.mockk.every
import io.mockk.coEvery
import io.mockk.mockk
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceBatchBoundaryTest {
    @Test
    fun malformedBatchesAreRejectedBeforeAnyActionRunsAndTheOwnerCanRetry() = runTest {
        val control = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val effects = mutableListOf<String>()
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any<String>()) } returns Unit
            coEvery { execute(any(), any(), any()) } coAnswers {
                val command = secondArg<String>()
                val args = thirdArg<JsonObject>()
                effects.add(command)
                return@coAnswers Result.Success(buildJsonObject { put("performed", true) })
            }
        }
        control.attach(backend)
        val owner = control.register(DisplayPolicy.PhysicalAllowed)
        try {
            val malformedActions = listOf("null", "1", "\"screenshot\"", "{}",
                """{"command":null}""", """{"command":1}""", """{"command":true}""",
                """{"command":{}}""", """{"command":"batch"}""",
                """{"command":"screenshot","args":null}""",
                """{"command":"screenshot","args":[]}""",
                """{"command":"screenshot","args":"invalid"}""") +
                listOf("null", "[]", "{}", "\"10\"", "true", "1.5", "9223372036854775808", "0", "-1", "120001")
                    .map { """{"command":"screenshot","timeoutMs":$it}""" }
            val batches = listOf("{}", """{"actions":null}""", """{"actions":{}}""", """{"actions":[]}""",
                """{"actions":[${List(33) { """{"command":"screenshot"}""" }.joinToString(",")}]}""") +
                malformedActions.map { """{"actions":[{"command":"screenshot"},$it]}""" }
            for (source in batches) {
                val failure = control.execute(DeviceRequest("invalid", owner, "batch", Json.parseToJsonElement(source).jsonObject))
                    .assertFailure()
                assertEquals(source, "invalid_arguments", failure.code)
                assertTrue(source, effects.isEmpty())
            }
            control.execute(DeviceRequest("retry", owner, "screenshot")).assertSuccess()
            assertEquals(listOf("screenshot"), effects)
        } finally {
            control.unregister(owner)
            control.detach(backend)
        }
    }

    @Test
    fun absentArgsAndTimeoutBoundariesProduceOrderedBatchResults() = runTest {
        val control = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val effects = mutableListOf<JsonObject>()
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any<String>()) } returns Unit
            coEvery { execute(any(), any(), any()) } coAnswers {
                val command = secondArg<String>()
                val args = thirdArg<JsonObject>()
                effects.add(args)
                return@coAnswers Result.Success(buildJsonObject { put("index", effects.size) })
            }
        }
        control.attach(backend)
        val owner = control.register(DisplayPolicy.PhysicalAllowed)
        try {
            val args = Json.parseToJsonElement("""{"actions":[{"command":"screenshot","timeoutMs":1},{"command":"screenshot","args":{"marker":"second"},"timeoutMs":120000},{"command":"screenshot"}]}""").jsonObject
            val result = control.execute(DeviceRequest("valid", owner, "batch", args)).assertSuccess()
            assertEquals(listOf(buildJsonObject {}, buildJsonObject { put("marker", "second") }, buildJsonObject {}), effects)
            assertEquals(Json.parseToJsonElement("""{"results":[{"command":"screenshot","result":{"index":1}},{"command":"screenshot","result":{"index":2}},{"command":"screenshot","result":{"index":3}}]}"""), result)
        } finally {
            control.unregister(owner)
            control.detach(backend)
        }
    }

    @Test
    fun anActionTimeoutCancelsTheBackendSkipsRemainingActionsAndAllowsRetry() = runTest {
        val control = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        var cancelled = false
        val effects = mutableListOf<String>()
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any<String>()) } returns Unit
            coEvery { execute(any(), any(), any()) } coAnswers {
                val command = secondArg<String>()
                val args = thirdArg<JsonObject>()
                effects.add(command)
                if (effects.size == 1) try { delay(8) } finally { cancelled = true }
                return@coAnswers Result.Success(buildJsonObject {})
            }
        }
        control.attach(backend)
        val owner = control.register(DisplayPolicy.PhysicalAllowed)
        try {
            val args = Json.parseToJsonElement("""{"actions":[{"command":"screenshot","timeoutMs":7},{"command":"screenshot"}]}""").jsonObject
            try {
                control.execute(DeviceRequest("timeout", owner, "batch", args)).assertSuccess()
                throw AssertionError("The action must honor its seven millisecond timeout")
            } catch (_: TimeoutCancellationException) { }
            assertEquals(7L, testScheduler.currentTime)
            assertTrue(cancelled)
            assertEquals(listOf("screenshot"), effects)
            control.execute(DeviceRequest("retry", owner, "screenshot")).assertSuccess()
            assertEquals(listOf("screenshot", "screenshot"), effects)
        } finally {
            control.unregister(owner)
            control.detach(backend)
        }
    }
}
