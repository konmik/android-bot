package com.zoffl.mybot.settings

import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.serialization.appJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ProviderConnectionTest {
    @Test
    fun queuedCancellationPrecedesTheNextLoginAndIsNotRepeated() {
        val output = ByteArrayOutputStream()
        val cancellation = buildJsonObject { put("type", "cancel_auth"); put("requestId", "old") }
        val login = buildJsonObject { put("type", "login"); put("id", "next") }
        ProviderConnection("source", AgentConnection(ByteArrayInputStream(byteArrayOf()), output, null) {}).use { connection ->
            connection.enqueue(cancellation).assertSuccess()
            connection.write(login).assertSuccess()
            connection.write().assertSuccess()
            val frames = output.toString("UTF-8").lineSequence().filter { it.isNotBlank() }
                .map { appJson.parseToJsonElement(it).jsonObject }.toList()
            assertEquals(listOf(cancellation, login), frames)
        }
    }

    @Test
    fun aCancelledWriterLeavesCancellationForTheNextWriter() {
        val output = ByteArrayOutputStream()
        val cancellation = buildJsonObject { put("type", "cancel_auth"); put("requestId", "old") }
        val login = buildJsonObject { put("type", "login"); put("id", "next") }
        ProviderConnection("source", AgentConnection(ByteArrayInputStream(byteArrayOf()), output, null) {}).use { connection ->
            connection.enqueue(cancellation).assertSuccess()
            val cancelled = Job().apply { cancel() }
            assertThrows(CancellationException::class.java) { connection.write(login, cancelled).assertSuccess() }
            connection.write(login).assertSuccess()
            val frames = output.toString("UTF-8").lineSequence().filter { it.isNotBlank() }
                .map { appJson.parseToJsonElement(it).jsonObject }.toList()
            assertEquals(listOf(cancellation, login), frames)
        }
    }
}
