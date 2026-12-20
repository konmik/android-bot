package com.zoffl.mybot.runtime

import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.runtime.ChatContent
import com.zoffl.mybot.gateway.runtime.ChatToolCallDetails
import com.zoffl.mybot.gateway.runtime.DecodedWireEvent
import com.zoffl.mybot.gateway.runtime.PhoneTapLocation
import com.zoffl.mybot.gateway.runtime.PhoneToolAction
import com.zoffl.mybot.gateway.runtime.PiSessionEvent
import com.zoffl.mybot.gateway.runtime.ScreenshotSize
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.gateway.runtime.parseScreenshotSize
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.receive
import com.zoffl.mybot.ui.chat.ChatTimelineRow
import com.zoffl.mybot.ui.chat.ToolStepKind
import com.zoffl.mybot.ui.chat.chatTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import com.zoffl.mybot.stateful.chat.data

class ChatToolProtocolTest {
    @Test
    fun parsesCommandToolTargetsAndBuildsGroupedTimelineLabels() {
        val snapshot = decodeSessionEvent(
            """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
                {"id":"a","role":"assistant","content":[
                    {"type":"toolCall","id":"r1","name":"read","arguments":{"path":"/repo/Readme.md"}},
                    {"type":"toolCall","id":"r2","name":"read","arguments":{"path":"C:\\repo\\Notes.md"}},
                    {"type":"toolCall","id":"r3","name":"read","arguments":{"path":" "}},
                    {"type":"toolCall","id":"b1","name":"bash","arguments":{"command":"pwd"}},
                    {"type":"toolCall","id":"b2","name":"bash","arguments":{}},
                    {"type":"toolCall","id":"g1","name":"grep","arguments":{"pattern":"needle"}},
                    {"type":"toolCall","id":"l1","name":"ls","arguments":{"path":"/repo/src"}}
                ]}
            ]}}""",
        ).assertSuccess()

        val state = ChatState.NotStarted().receive(PiSessionEvent.Snapshot((snapshot as DecodedWireEvent.Snapshot).snapshot, snapshot.error))
        val timeline = chatTimeline(state.data.messages)
        val tools = (timeline.turns.single().rows.single().row as ChatTimelineRow.Tools).timeline

        assertEquals(4, tools.groups.size)
        assertEquals("Read files", tools.groups[0].header?.label)
        assertEquals(listOf("Readme.md", "Notes.md", "Read file"), tools.groups[0].steps.map { it.header.label })
        assertEquals("Run commands", tools.groups[1].header?.label)
        assertEquals(listOf("pwd", "Run command"), tools.groups[1].steps.map { it.header.label })
        assertEquals("Search files", tools.groups[2].steps.single().header.label)
        assertEquals("List files", tools.groups[3].steps.single().header.label)
    }

    @Test
    fun parsesPhoneAppsAndActionsAndNormalizesTapCoordinatesFromScreenshotResult() {
        val snapshot = decodeSessionEvent(
            """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
                {"id":"a","role":"assistant","content":[
                    {"type":"toolCall","id":"apps","name":"phone","arguments":{"apps":{"query":"Settings"}}},
                    {"type":"toolCall","id":"shot","name":"phone","arguments":{"screenshot":true}},
                    {"type":"toolCall","id":"act","name":"phone","arguments":{"actions":[
                        {"command":"tap","x":32,"y":64},
                        {"command":"tap","label":"Settings"},
                        {"command":"long-press"},
                        {"command":"swipe"},
                        {"command":"type","value":"hi"},
                        {"command":"editor-action"},
                        {"command":"press","action":"HOME"},
                        {"command":"intent"},
                        {"command":"wait"},
                        {"command":"other"}
                    ],"screenshot":false}}
                ]},
                {"id":"r-shot","role":"toolResult","toolCallId":"shot","toolName":"phone","content":[
                    {"type":"text","text":"{\"results\":[{\"command\":\"screenshot\",\"result\":{\"width\":320,\"height\":640}}]}"},
                    {"type":"image","path":"/sessions/s/attachments/screen.png","mimeType":"image/png"}
                ]}
            ]}}""",
        ).assertSuccess()

        val state = ChatState.NotStarted().receive(PiSessionEvent.Snapshot((snapshot as DecodedWireEvent.Snapshot).snapshot, snapshot.error))
        val timeline = chatTimeline(state.data.messages)
        val groups = (timeline.turns.single().rows.single().row as ChatTimelineRow.Tools).timeline.groups

        assertEquals("Find apps", groups[0].steps.single().header.label)
        assertEquals(ToolStepKind.Command, groups[0].steps.single().header.kind)

        val screenshotStep = groups[1].steps.single()
        assertEquals("Screenshot", screenshotStep.header.label)
        assertEquals(ChatImage("/sessions/s/attachments/screen.png", "image/png"), screenshotStep.header.thumbnail)

        val clicksGroup = groups[2]
        assertEquals("Clicks", clicksGroup.header?.label)
        assertEquals(listOf("Click at 32, 64", "Click"), clicksGroup.steps.map { it.header.label })
        assertEquals(0.1f to 0.1f, clicksGroup.steps[0].preview?.normalizedClickPosition)
        assertNull(clicksGroup.steps[1].preview?.normalizedClickPosition)

        val remainingLabels = groups.drop(3).map { it.steps.single().header.label }
        assertEquals(
            listOf("Long press", "Swipe", "Type text", "Keyboard action", "Press HOME", "Open app", "Wait", "Phone action"),
            remainingLabels,
        )
    }

    @Test
    fun ignoresInvalidOrNonPositiveScreenshotDimensions() {
        assertEquals(
            ScreenshotSize(80f, 160f),
            parseScreenshotSize("""{"results":[{"command":"screenshot","result":{"width":10,"height":20}},{"command":"screenshot","result":{"width":80,"height":160}}]}"""),
        )
        assertNull(parseScreenshotSize(null))
        assertNull(parseScreenshotSize("not json"))
        assertNull(parseScreenshotSize("""{"results":[{"command":"screenshot","result":{"width":80}}]}"""))
        assertNull(parseScreenshotSize("""{"results":[{"command":"screenshot","result":{"width":0,"height":160}}]}"""))
        assertNull(parseScreenshotSize("""{"results":[{"command":"screenshot","result":{"width":80,"height":-1}}]}"""))
    }

    @Test
    fun parsesPhoneActionVariantsIntoTypedDetails() {
        val snapshot = decodeSessionEvent(
            """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
                {"id":"a","role":"assistant","content":[
                    {"type":"toolCall","id":"p","name":"phone","arguments":{"actions":[{"command":"tap","x":8,"y":16},{"command":"press","action":"BACK"}],"screenshot":false}}
                ]}
            ]}}""",
        ).assertSuccess()

        val call = ChatState.NotStarted().receive(PiSessionEvent.Snapshot((snapshot as DecodedWireEvent.Snapshot).snapshot, snapshot.error)).data.messages.single().content.single() as ChatContent.ToolCall
        assertEquals(
            ChatToolCallDetails.Phone(
                actions = listOf(
                    PhoneToolAction.Tap(PhoneTapLocation(8f, 16f, "8", "16")),
                    PhoneToolAction.Press("BACK"),
                ),
                includesScreenshot = false,
            ),
            call.details,
        )
    }
}
