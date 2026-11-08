package com.zoffl.mybot.serialization

import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.primitive

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class JsonFieldsTest {
    @Test
    fun absentFieldsRemainDistinctFromExplicitJsonNull() {
        val value = appJson.parseToJsonElement("""{"present":null}""").jsonObject
        assertNull(value.primitive("absent"))
        assertSame(JsonNull, value.primitive("present"))
        assertEquals("null", value.primitive("present")?.content)
        assertNull(value.primitive("present")?.contentOrNull)
    }

    @Test
    fun scalarFieldsPreserveTheirProtocolRepresentations() {
        val value = appJson.parseToJsonElement("""{"text":"hello","enabled":true,"count":42}""").jsonObject
        assertEquals("hello", value.primitive("text")?.content)
        assertEquals(true, value.primitive("enabled")?.boolean)
        assertEquals("42", value.primitive("count")?.content)
    }

    @Test
    fun numericFieldsRetainCheckedConversionsAndLongPrecision() {
        val value = appJson.parseToJsonElement("""{"number":42,"numericText":"43","invalid":"abc","large":2147483648}""").jsonObject
        assertEquals(42, value.primitive("number")?.intOrNull)
        assertEquals(43, value.primitive("numericText")?.intOrNull)
        assertNull(value.primitive("invalid")?.intOrNull)
        assertNull(value.primitive("large")?.intOrNull)
        assertEquals(2147483648L, value.primitive("large")?.long)
    }

    @Test
    fun objectsAndArraysAreRejectedAsScalarFields() {
        val value = appJson.parseToJsonElement("""{"object":{},"array":[]}""").jsonObject
        for (field in listOf("object", "array")) {
            assertThrows(IllegalArgumentException::class.java) { assertNull(value.primitive(field)) }
        }
    }
}
