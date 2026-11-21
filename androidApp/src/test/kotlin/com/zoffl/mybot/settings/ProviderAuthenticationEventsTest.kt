package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
import com.zoffl.mybot.gateway.settings.ProviderEvent
import com.zoffl.mybot.gateway.settings.decodeProviderEvent
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.util.appJson
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.receive

class ProviderAuthenticationEventsTest {
    @Test
    fun progressPrefersItsMessageAndFallsBackToInstructions() {
        val initial = ProviderAuthState(running = true, message = "Waiting")
        val explicit = initial.receive(notification("""{"message":"Open your browser","instructions":"Ignored instructions"}"""))
        assertEquals("Open your browser", explicit.message)
        val instructions = explicit.receive(notification("""{"instructions":"Enter the displayed code"}"""))
        assertEquals("Enter the displayed code", instructions.message)
        assertNull(instructions.receive(notification("{}")).message)
    }

    @Test
    fun authenticationLinksFollowTheProtocolPriorityAndRetainTheLastUsableUrl() {
        val initial = ProviderAuthState(running = true, url = "https://previous.example")
        val explicit = initial.receive(notification("""{"url":"https://direct.example","verificationUri":"https://verification.example","links":[{"url":"https://link.example"}]}"""))
        assertEquals("https://direct.example", explicit.url)
        val verification = explicit.receive(notification("""{"verificationUri":"https://verification.example","links":[{"url":"https://link.example"}]}"""))
        assertEquals("https://verification.example", verification.url)
        val linked = verification.receive(notification("""{"links":[{"url":"https://first.example"},{"url":"https://second.example"}]}"""))
        assertEquals("https://first.example", linked.url)
        for (payload in listOf("{}", """{"links":[]}""", """{"links":[{}]}""")) {
            assertEquals("https://first.example", linked.receive(notification(payload)).url)
        }
    }

    @Test
    fun deviceCodesAndRecognizedEventTypesReplaceThePreviousValues() {
        val initial = ProviderAuthState(running = true, eventType = "auth_url", userCode = "OLD-CODE")
        val device = initial.receive(notification("""{"type":"device_code","userCode":"NEW-CODE"}"""))
        assertEquals("device_code", device.eventType)
        assertEquals("NEW-CODE", device.userCode)
        val browser = device.receive(notification("""{"type":"auth_url"}"""))
        assertEquals("auth_url", browser.eventType)
        assertEquals("NEW-CODE", browser.userCode)
        assertEquals(browser, browser.receive(notification("""{"type":"future_progress"}""")))
        assertEquals(browser, browser.receive(notification("{}")))
    }

    @Test
    fun closingAPromptOnlyClearsTheMatchingPrompt() {
        val initial = ProviderAuthState(running = true, prompt = AuthPrompt("current", "secret", "API key"))
        val other = ProviderAuthUpdate.PromptClosed("previous")
        assertSame(initial, initial.receive(other))
        val matching = ProviderAuthUpdate.PromptClosed("current")
        assertNull(initial.receive(matching).prompt)
        val withoutPrompt = ProviderAuthState(running = true)
        assertSame(withoutPrompt, withoutPrompt.receive(matching))
    }

    @Test
    fun unknownEventsAndNotificationsAfterCompletionLeaveAuthenticationUnchanged() {
        val completed = ProviderAuthState(message = "Finished", url = "https://previous.example", userCode = "OLD-CODE")
        assertSame(completed, completed.receive(notification("""{"message":"Late progress","url":"https://late.example","userCode":"LATE"}""")))
        val unknown = buildJsonObject { put("type", "future_event") }
        assertNull(decodeProviderEvent(unknown).assertSuccess())
        assertNull(decodeProviderEvent(buildJsonObject {}).assertSuccess())
    }

    private fun notification(payload: String): ProviderAuthUpdate {
        val event = decodeProviderEvent(buildJsonObject {
            put("type", "auth_event")
            put("requestId", "login")
            put("event", appJson.parseToJsonElement(payload))
        }).assertSuccess() as ProviderEvent.Authentication
        return event.update.assertSuccess()
    }
}
