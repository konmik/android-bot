package com.zoffl.android.bot

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

class IntentProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val received = JSONObject()
                .put("action", intent.action)
                .put("data", intent.dataString)
                .put("type", intent.type)
                .put("categories", JSONArray(intent.categories.orEmpty().sorted()))
            val extras = JSONObject()
            val values = intent.extras
            if (values != null) {
                for (key in values.keySet()) {
                    val value = values.get(key)
                    extras.put(key, JSONObject()
                        .put("type", value?.javaClass?.simpleName ?: "null")
                        .put("value", value ?: JSONObject.NULL))
                }
            }
            received.put("extras", extras)
            sendBroadcast(Intent(intent.getStringExtra("replyAction"))
                .setPackage(intent.getStringExtra("replyPackage"))
                .putExtra("received", received.toString()))
            finish()
        } catch (failure: JSONException) {
            throw IllegalStateException(failure)
        }
    }
}
