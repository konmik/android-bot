package com.zoffl.mybot.features.pi

import android.app.Application
import org.json.JSONObject

internal fun bundledDeepSeekKey(app: Application): String =
    app.assets.open("pi-runtime/deepseek.json").bufferedReader().use {
        JSONObject(it.readText()).getString("apiKey")
    }
