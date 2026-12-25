package com.zoffl.android.bot.schedule

import com.zoffl.android.bot.stateful.schedule.TaskReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TaskReferenceTest {
    @Test
    fun referencesEncodeAllUuidBitsWithoutPadding() {
        val values = mapOf(
            "00000000-0000-0000-0000-000000000000" to "AAAAAAAAAAAAAAAAAAAAAA",
            "00000000-0000-0000-0000-000000000001" to "AAAAAAAAAAAAAAAAAAAAAQ",
            "ffffffff-ffff-ffff-ffff-ffffffffffff" to "_____________________w",
            "00112233-4455-6677-8899-aabbccddeeff" to "ABEiM0RVZneImaq7zN3u_w",
        )
        for ((uuid, reference) in values) {
            assertEquals(reference, TaskReference.encode(uuid))
            assertEquals(uuid, TaskReference.decode(reference))
        }
    }

    @Test
    fun referencesRejectNonCanonicalEncodings() {
        for (value in listOf("", "AAAAAAAAAAAAAAAAAAAAAA=", "AAAAAAAAAAAAAAAAAAAAAB", "AAAAAAAAAAAAAAAAAAAAA/", " AAAAAAAAAAAAAAAAAAAAAA", "00000000-0000-0000-0000-000000000000")) {
            assertNull(value, TaskReference.decode(value))
        }
    }
}
