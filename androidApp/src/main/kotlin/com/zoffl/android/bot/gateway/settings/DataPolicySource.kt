package com.zoffl.android.bot.gateway.settings

import android.content.Context
import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class DataPolicyCategory {
    @SerialName("local")
    Local,
    @SerialName("external")
    External,
    @SerialName("security")
    Security,
    @SerialName("contact")
    Contact,
}

@Serializable
data class DataPolicyEntry(
    val label: String,
    val text: String,
)

@Serializable
data class DataPolicySection(
    val id: String,
    val category: DataPolicyCategory,
    val badge: String,
    val title: String,
    val items: List<DataPolicyEntry>,
)

@Serializable
data class DataPolicyDocument(
    val developer: String,
    val contact: String,
    val effectiveDate: String,
    val shortVersion: List<String>,
    val sections: List<DataPolicySection>,
)

private fun expandBrandPlaceholders(text: String): String = text
    .replace("{{APP_NAME}}", BuildConfig.APP_NAME)
    .replace("{{PACKAGE_NAME}}", BuildConfig.APPLICATION_ID)

private fun expandDocument(document: DataPolicyDocument): DataPolicyDocument = document.copy(
    shortVersion = document.shortVersion.map(::expandBrandPlaceholders),
    sections = document.sections.map { section ->
        section.copy(items = section.items.map { it.copy(text = expandBrandPlaceholders(it.text)) })
    },
)

class DataPolicySource(
    private val context: Context,
    private val dispatchers: AppDispatchers,
) {
    suspend fun load(): Result<DataPolicyDocument, String> = withContext(dispatchers.io) {
        captureResult({ context.getString(R.string.data_policy_error_load) }) {
            context.assets.open("data_policy.json").bufferedReader().use { reader ->
                expandDocument(appJson.decodeFromString<DataPolicyDocument>(reader.readText()))
            }
        }
    }
}
