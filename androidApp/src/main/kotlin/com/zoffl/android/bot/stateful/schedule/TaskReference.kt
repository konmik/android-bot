package com.zoffl.android.bot.stateful.schedule

import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

object TaskReference {
    private val referencePattern = Regex("[A-Za-z0-9_-]{22}")

    fun encode(id: String): String {
        val uuid = UUID.fromString(id)
        val bytes = ByteBuffer.allocate(16).putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array()
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun decode(reference: String): String? {
        if (!referencePattern.matches(reference)) return null
        val bytes = Base64.getUrlDecoder().decode(reference)
        val buffer = ByteBuffer.wrap(bytes)
        val id = UUID(buffer.long, buffer.long).toString()
        return if (encode(id) == reference) id else null
    }
}
