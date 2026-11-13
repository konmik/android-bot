package com.zoffl.mybot.stateful.schedule

import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

object TaskReference {
    fun encode(id: String): String {
        val uuid = UUID.fromString(id)
        val bytes = ByteBuffer.allocate(16).putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array()
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun decode(reference: String): String? {
        if (reference.length != 22 || reference.any { it !in 'A'..'Z' && it !in 'a'..'z' && it !in '0'..'9' && it != '-' && it != '_' }) return null
        val bytes = Base64.getUrlDecoder().decode(reference)
        val buffer = ByteBuffer.wrap(bytes)
        val id = UUID(buffer.long, buffer.long).toString()
        return id.takeIf { encode(it) == reference }
    }
}
