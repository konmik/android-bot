package com.zoffl.mybot.runtime

import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.CompactionReason
import com.zoffl.mybot.chat.PiActivity
import com.zoffl.mybot.chat.ThinkingLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class PiActivityTest {
    private fun ChatState.event(json: String) = receive(decodeSessionEvent(json))

    @Test
    fun durableSnapshotsKeepBusySessionsBusyAndReplacePartialReplies() {
        val busy = ChatState().event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"activity":"working","isStreaming":true,"thinkingLevel":"low","messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":[{"type":"text","text":"Partial"}]}]}}""")
        assertEquals(ChatPhase.Responding, busy.phase)
        assertEquals(PiActivity.Working, busy.activity)
        assertEquals(ThinkingLevel.Low, busy.thinkingLevel)
        assertEquals(listOf("Hello", "Partial"), busy.messages.map { it.text })
        val done = busy.event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","isStreaming":false,"messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":"Complete"}]}}""")
        assertEquals(ChatPhase.Ready, done.phase)
        assertEquals(PiActivity.Idle, done.activity)
        assertEquals(listOf("Hello", "Complete"), done.messages.map { it.text })
    }

    @Test
    fun durableSnapshotErrorsAreVisibleWithoutLosingHistory() {
        val state = ChatState().event("""{"type":"snapshot","error":"Provider unavailable","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","isStreaming":false,"messages":[{"role":"user","content":"Hello"}]}}""")
        assertEquals(ChatPhase.Ready, state.phase)
        assertEquals("Provider unavailable", state.error)
        assertEquals("Hello", state.messages.single().text)
        assertEquals(null, state.event("""{"type":"snapshot","data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"off","activity":"working","isStreaming":true}}""").error)
    }

    @Test
    fun workingStopsBeforeTheComposerIsReleased() {
        var state = ChatState(phase = ChatPhase.Responding).event("""{"type":"turn_start"}""")
        assertEquals(PiActivity.Working, state.activity)
        state = state.event("""{"type":"agent_end"}""")
        assertEquals(PiActivity.Idle, state.activity)
        assertEquals(ChatPhase.Responding, state.phase)
        state = state.event("""{"type":"agent_settled"}""")
        assertEquals(ChatPhase.Ready, state.phase)
    }

    @Test
    fun retryEndDoesNotEraseWorkingForTheNewAttempt() {
        var state = ChatState().event("""{"type":"auto_retry_start","attempt":2,"maxAttempts":3,"delayMs":1500}""")
        val retry = state.activity as PiActivity.Retrying
        assertEquals(2, retry.attempt)
        assertEquals(3, retry.maxAttempts)
        assertEquals(1500L, retry.delayMs)
        state = state.event("""{"type":"agent_end"}""")
        assertEquals(retry, state.activity)
        state = state.event("""{"type":"turn_start"}""")
            .event("""{"type":"auto_retry_end","success":true}""")
        assertEquals(PiActivity.Working, state.activity)
    }

    @Test
    fun compactionPersistsAcrossAgentEndAndClearsOnlyItsOwnIndicator() {
        var state = ChatState().event("""{"type":"compaction_start","reason":"overflow"}""")
        assertEquals(PiActivity.Compacting(CompactionReason.Overflow), state.activity)
        state = state.event("""{"type":"agent_end"}""")
        assertEquals(PiActivity.Compacting(CompactionReason.Overflow), state.activity)
        state = state.event("""{"type":"compaction_end","aborted":true}""")
        assertEquals(PiActivity.Idle, state.activity)
        state = state.event("""{"type":"turn_start"}""")
            .event("""{"type":"compaction_end"}""")
        assertEquals(PiActivity.Working, state.activity)
    }

    @Test
    fun promptCompletionAndFailureClearTheActivity() {
        val state = ChatState(phase = ChatPhase.Responding, activity = PiActivity.Working)
        for (json in listOf(
            """{"id":"test-response","type":"response","command":"prompt","success":false,"error":"Rejected"}""",
            """{"id":"test-response","type":"response","command":"prompt","success":true,"data":{"disposition":"handled"}}""",
            """{"type":"agent_settled"}""",
        )) {
            val completed = state.event(json)
            assertEquals(PiActivity.Idle, completed.activity)
            assertEquals(ChatPhase.Ready, completed.phase)
        }
        assertEquals(PiActivity.Idle, state.event("""{"type":"auto_retry_start","attempt":1,"maxAttempts":3,"delayMs":1000}""")
            .event("""{"type":"auto_retry_end","success":false}""").activity)
    }

    @Test
    fun thinkingLevelComesFromPiAndDoesNotInventAnActivity() {
        var state = ChatState().event("""{"id":"test-response","type":"response","command":"get_state","success":true,"data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"activity":"idle","thinkingLevel":"xhigh"}}""")
        assertEquals(ThinkingLevel.Xhigh, state.thinkingLevel)
        assertEquals(PiActivity.Idle, state.activity)
        state = state.event("""{"type":"thinking_level_changed","level":"max"}""")
        assertEquals(ThinkingLevel.Max, state.thinkingLevel)
        state = state.event("""{"type":"turn_start"}""")
            .event("""{"type":"message_update","assistantMessageEvent":{"type":"thinking_delta","delta":"Thinking"}}""")
            .event("""{"type":"tool_execution_start"}""")
        assertEquals(PiActivity.Working, state.activity)
    }

    @Test
    fun summarizationRetriesUseTheirNativeStatusAndDoNotClearANewAttempt() {
        var state = ChatState().event("""{"type":"summarization_retry_scheduled","attempt":1,"maxAttempts":3,"delayMs":1000}""")
        val retry = state.activity as PiActivity.Retrying
        assertEquals(1, retry.attempt)
        assertEquals(3, retry.maxAttempts)
        assertEquals(1000L, retry.delayMs)
        state = state.event("""{"type":"summarization_retry_attempt_start","source":"branchSummary"}""")
            .event("""{"type":"summarization_retry_finished"}""")
        assertEquals(PiActivity.BranchSummary, state.activity)
        state = state.event("""{"type":"summarization_retry_attempt_start","source":"compaction","reason":"threshold"}""")
        assertEquals(PiActivity.Compacting(CompactionReason.Threshold), state.activity)
        state = state.event("""{"type":"compaction_end"}""")
        assertEquals(PiActivity.Idle, state.activity)
    }
}
