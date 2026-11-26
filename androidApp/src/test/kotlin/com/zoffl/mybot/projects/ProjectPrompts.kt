package com.zoffl.mybot.projects

import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map

suspend fun ProjectSession.send(prompt: ChatPrompt): Result<Unit, String> =
    sendDraft(checkNotNull(retainDraft(prompt))).map { }

suspend fun ProjectSession.steer(prompt: ChatPrompt): Result<Unit, String> =
    steerDraft(checkNotNull(retainDraft(prompt))).map { }
