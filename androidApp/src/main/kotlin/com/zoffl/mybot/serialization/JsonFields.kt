package com.zoffl.mybot.serialization

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

fun JsonObject.primitive(name: String): JsonPrimitive? = get(name)?.jsonPrimitive
