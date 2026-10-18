package com.zoffl.mybot.features.pi

import org.json.JSONObject

internal fun promptCommand(id: String, prompt: String): JSONObject = JSONObject()
    .put("id", id)
    .put("type", "prompt")
    .put("message", prompt)
