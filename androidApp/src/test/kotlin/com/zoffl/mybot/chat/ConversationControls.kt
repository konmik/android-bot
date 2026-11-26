package com.zoffl.mybot.chat

import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse

suspend fun ConversationSession.control(action: ChatControl): Result<Unit, String> {
    val request = requestControl(action).getOrElse { return Result.Failure(it) }
    return awaitControl(request)
}
