package com.zoffl.mybot.app.ui.chat

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
data class ChatDestination(val project: String) : NavKey
