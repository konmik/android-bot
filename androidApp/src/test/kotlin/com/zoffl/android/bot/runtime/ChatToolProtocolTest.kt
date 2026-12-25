package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatToolCallDetails
import com.zoffl.android.bot.gateway.runtime.DecodedWireEvent
import com.zoffl.android.bot.gateway.runtime.PhoneTapLocation
import com.zoffl.android.bot.gateway.runtime.PhoneToolAction
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.gateway.runtime.ScreenshotSize
import com.zoffl.android.bot.gateway.runtime.decodeSessionEvent
import com.zoffl.android.bot.gateway.runtime.parseScreenshotSize
import com.zoffl.android.bot.gateway.runtime.parseToolCallDetails
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.chat.receive
import com.zoffl.android.bot.ui.chat.ChatTimelineRow
import com.zoffl.android.bot.ui.chat.ToolStepKind
import com.zoffl.android.bot.ui.chat.chatTimeline
import com.zoffl.android.bot.util.UiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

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
        assertEquals(UiText.Resource(R.string.tool_group_read), tools.groups[0].header?.label)
        assertEquals(
            listOf(UiText.Literal("Readme.md"), UiText.Literal("Notes.md"), UiText.Resource(R.string.tool_command_read)),
            tools.groups[0].steps.map { it.header.label },
        )
        assertEquals(UiText.Resource(R.string.tool_group_run), tools.groups[1].header?.label)
        assertEquals(
            listOf(UiText.Literal("pwd"), UiText.Resource(R.string.tool_command_run)),
            tools.groups[1].steps.map { it.header.label },
        )
        assertEquals(UiText.Resource(R.string.tool_command_search), tools.groups[2].steps.single().header.label)
        assertEquals(UiText.Resource(R.string.tool_command_list), tools.groups[3].steps.single().header.label)
    }

    @Test
    fun parsesControlAppsAndActionsAndNormalizesTapCoordinatesFromScreenshotResult() {
        val batchCommand = "/opt/com.zoffl.android.bot/.agents/skills/device-control/scripts/control.mjs batch " +
            "'[{\"command\":\"tap\",\"x\":32,\"y\":64},{\"command\":\"tap\"},{\"command\":\"long-press\"},{\"command\":\"swipe\"},{\"command\":\"type\",\"value\":\"hi\"},{\"command\":\"editor-action\"},{\"command\":\"press\",\"action\":\"HOME\"},{\"command\":\"intent\"},{\"command\":\"wait\"},{\"command\":\"other\"}]' --no-screenshot"
        val escapedBatch = batchCommand.replace("\\", "\\\\").replace("\"", "\\\"")
        val snapshot = decodeSessionEvent(
            """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
                {"id":"a","role":"assistant","content":[
                    {"type":"toolCall","id":"apps","name":"bash","arguments":{"command":"node /opt/com.zoffl.android.bot/.agents/skills/device-control/scripts/control.mjs apps --query Settings"}},
                    {"type":"toolCall","id":"shot","name":"bash","arguments":{"command":"/opt/com.zoffl.android.bot/.agents/skills/device-control/scripts/control.mjs screenshot"}},
                    {"type":"toolCall","id":"act","name":"bash","arguments":{"command":"$escapedBatch"}}
                ]},
                {"id":"r-shot","role":"toolResult","toolCallId":"shot","toolName":"bash","content":[
                    {"type":"text","text":"{\"ok\":true,\"result\":{\"path\":\"/device-control/screenshots/screen.png\",\"width\":320,\"height\":640}}"},
                    {"type":"image","path":"/sessions/s/attachments/screen.png","mimeType":"image/png"}
                ]}
            ]}}""",
        ).assertSuccess()

        val state = ChatState.NotStarted().receive(PiSessionEvent.Snapshot((snapshot as DecodedWireEvent.Snapshot).snapshot, snapshot.error))
        val timeline = chatTimeline(state.data.messages)
        val groups = (timeline.turns.single().rows.single().row as ChatTimelineRow.Tools).timeline.groups

        assertEquals(UiText.Resource(R.string.tool_phone_find_apps), groups[0].steps.single().header.label)
        assertEquals(ToolStepKind.Command, groups[0].steps.single().header.kind)

        val screenshotStep = groups[1].steps.single()
        assertEquals(UiText.Resource(R.string.tool_phone_screenshot), screenshotStep.header.label)
        assertEquals(ChatImage("/sessions/s/attachments/screen.png", "image/png"), screenshotStep.header.thumbnail)
        assertNull(screenshotStep.clickPreview)

        val clicksGroup = groups[2]
        assertEquals(UiText.Resource(R.string.tool_group_clicks), clicksGroup.header?.label)
        assertEquals(
            listOf(UiText.Resource(R.string.tool_phone_click_at, listOf("32", "64")), UiText.Resource(R.string.tool_phone_click)),
            clicksGroup.steps.map { it.header.label },
        )
        assertEquals(0.1f to 0.1f, clicksGroup.steps[0].clickPreview?.normalizedClickPosition)
        assertNull(clicksGroup.steps[1].clickPreview?.normalizedClickPosition)

        val remainingLabels = groups.drop(3).map { it.steps.single().header.label }
        assertEquals(
            listOf(
                UiText.Resource(R.string.tool_phone_long_press),
                UiText.Resource(R.string.tool_phone_swipe),
                UiText.Resource(R.string.tool_phone_type),
                UiText.Resource(R.string.tool_phone_keyboard_action),
                UiText.Resource(R.string.tool_phone_press, listOf("HOME")),
                UiText.Resource(R.string.tool_phone_open_app),
                UiText.Resource(R.string.tool_phone_wait),
                UiText.Resource(R.string.tool_phone_action),
            ),
            remainingLabels,
        )
    }

    @Test
    fun parsesDirectBatchAndPrefixedScreenshotDimensionsAndIgnoresInvalidValues() {
        assertEquals(
            ScreenshotSize(720f, 1616f),
            parseScreenshotSize("""{"ok":true,"result":{"path":"/device-control/screenshots/1.png","width":720,"height":1616}}"""),
        )
        assertEquals(
            ScreenshotSize(80f, 160f),
            parseScreenshotSize("""{"ok":true,"result":{"results":[{"command":"screenshot","result":{"width":10,"height":20}},{"command":"screenshot","result":{"width":80,"height":160}}]}}"""),
        )
        assertEquals(
            ScreenshotSize(320f, 640f),
            parseScreenshotSize("warning line\n{\"ok\":true,\"result\":{\"width\":320,\"height\":640}}\n"),
        )
        assertNull(parseScreenshotSize(null))
        assertNull(parseScreenshotSize("not json"))
        assertNull(parseScreenshotSize("prefix\nnot json"))
        assertNull(parseScreenshotSize("""{"ok":true,"result":{"results":[{"command":"screenshot","result":{"width":80}}]}}"""))
        assertNull(parseScreenshotSize("""{"ok":true,"result":{"width":0,"height":160}}"""))
        assertNull(parseScreenshotSize("""{"ok":true,"result":{"width":80,"height":-1}}"""))
    }

    @Test
    fun parsesSingleControlSubcommandsAndBatchFlagsIntoTypedDetails() {
        val snapshot = decodeSessionEvent(
            """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
                {"id":"a","role":"assistant","content":[
                    {"type":"toolCall","id":"p","name":"bash","arguments":{"command":"control.mjs batch --no-screenshot --timeout-ms 5000 '[{\"command\":\"tap\",\"x\":8,\"y\":16},{\"command\":\"press\",\"action\":\"BACK\"}]'"}}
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

        assertEquals(
            ChatToolCallDetails.Phone(listOf(PhoneToolAction.Tap(PhoneTapLocation(8f, 16f, "8", "16"))), includesScreenshot = false),
            parseToolCallDetails("bash", """{"command":"control.mjs tap 8 16"}"""),
        )
        assertEquals(
            ChatToolCallDetails.Phone(listOf(PhoneToolAction.LongPress), includesScreenshot = false),
            parseToolCallDetails("bash", """{"command":"control.mjs long-press 8 16 --duration-ms 700"}"""),
        )
        assertEquals(
            ChatToolCallDetails.Phone(listOf(PhoneToolAction.Swipe), includesScreenshot = false),
            parseToolCallDetails("bash", """{"command":"control.mjs swipe 1 2 3 4"}"""),
        )
        assertEquals(
            ChatToolCallDetails.Phone(listOf(PhoneToolAction.Type), includesScreenshot = false),
            parseToolCallDetails("bash", """{"command":"control.mjs type --value hello"}"""),
        )
        assertEquals(
            ChatToolCallDetails.Phone(listOf(PhoneToolAction.EditorAction), includesScreenshot = false),
            parseToolCallDetails("bash", """{"command":"control.mjs editor-action"}"""),
        )
        assertEquals(
            ChatToolCallDetails.Phone(listOf(PhoneToolAction.Press("back")), includesScreenshot = false),
            parseToolCallDetails("bash", """{"command":"control.mjs press --timeout-ms back"}"""),
        )
        assertEquals(
            ChatToolCallDetails.Phone(listOf(PhoneToolAction.OpenApp), includesScreenshot = false),
            parseToolCallDetails("bash", """{"command":"/usr/bin/node /opt/com.zoffl.android.bot/control.mjs intent --package com.android.settings --main-screen"}"""),
        )
        assertEquals(
            ChatToolCallDetails.Phone(listOf(PhoneToolAction.Wait), includesScreenshot = false),
            parseToolCallDetails("bash", """{"command":"control.mjs wait idle --quiet-ms 500"}"""),
        )
        assertEquals(
            ChatToolCallDetails.Command("control.mjs status"),
            parseToolCallDetails("bash", """{"command":"control.mjs status"}"""),
        )
        assertEquals(
            ChatToolCallDetails.Command("control.mjs release"),
            parseToolCallDetails("bash", """{"command":"control.mjs release"}"""),
        )
    }
}
