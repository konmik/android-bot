package com.zoffl.mybot.search

import com.zoffl.mybot.R
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.appJson
import org.junit.Assert.assertEquals
import org.junit.Test
import com.zoffl.mybot.gateway.search.SearchConfiguration
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.stateful.search.validate
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class SearchConfigurationContractTest {
    private val catalogue = listOf(SearchEngine("free", "Free", false, false),
        SearchEngine("keyed", "Keyed", true, true), SearchEngine("optional", "Optional", true, false))

    @Test
    fun aDefaultMustBelongToTheConfiguredEngines() {
        for (source in listOf("""{"defaultEngine":"free"}""", """{"engines":[],"defaultEngine":"free"}""",
            """{"engines":["keyed"],"defaultEngine":"free"}""")) {
            assertEquals(UiText.Resource(R.string.search_validation_select_default), read(source).validate(catalogue).assertFailure())
        }
    }

    @Test
    fun unknownEnginesAndKeysForUnsupportedEnginesAreRejected() {
        assertEquals(UiText.Resource(R.string.search_validation_unknown_engine), read("""{"engines":["missing"]}""").validate(catalogue).assertFailure())
        for (id in listOf("missing", "free")) {
            assertEquals(UiText.Resource(R.string.search_validation_invalid_key), read("""{"apiKeys":{"$id":"saved-key"}}""").validate(catalogue).assertFailure())
        }
    }

    @Test
    fun blankAndControlCharactersCannotBeStoredAsAnApiKey() {
        for (key in listOf("", " ", "\\t", "prefix\\nkey", "prefix\\u0000key")) {
            assertEquals(key, UiText.Resource(R.string.search_validation_invalid_key), read("""{"apiKeys":{"keyed":"$key"}}""").validate(catalogue).assertFailure())
        }
    }

    @Test
    fun selectedKeyedEnginesRequireTheirOwnKey() {
        for (source in listOf("""{"engines":["keyed"]}""",
            """{"engines":["keyed"],"apiKeys":{"optional":"other-key"}}""")) {
            assertEquals(UiText.Resource(R.string.search_validation_missing_key), read(source).validate(catalogue).assertFailure())
        }
    }

    @Test
    fun optionalAndUnselectedKeysDoNotRequireAConfiguredDefault() {
        for (source in listOf("{}", """{"engines":null}""", """{"engines":[]}""",
            """{"engines":["free"],"defaultEngine":"free"}""", """{"engines":["optional"]}""",
            """{"engines":["keyed"],"apiKeys":{"keyed":"saved-key"},"defaultEngine":"keyed"}""",
            """{"apiKeys":{"optional":"stored-key"}}""")) {
            read(source).validate(catalogue).assertSuccess()
        }
    }

    private fun read(source: String): SearchConfiguration = appJson.parseToJsonElement(source).jsonObject.let { json ->
        SearchConfiguration(
            engines = json["engines"]?.takeUnless { it is JsonNull }?.jsonArray?.map { it.jsonPrimitive.content }?.toSet(),
            apiKeys = json["apiKeys"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty(),
            defaultEngine = json["defaultEngine"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content,
        )
    }
}
