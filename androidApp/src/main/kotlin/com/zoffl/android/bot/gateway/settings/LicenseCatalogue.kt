package com.zoffl.android.bot.gateway.settings

import android.content.Context
import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class ComponentLayer {
    @SerialName("android_app")
    AndroidApp,
    @SerialName("agent_runtime")
    AgentRuntime,
    @SerialName("linux_environment")
    LinuxEnvironment,
}

@Serializable
data class LicenseFamily(
    val id: String,
    val name: String,
    val copyleft: Boolean,
    val text: String,
)

@Serializable
data class LicensedComponent(
    val id: String,
    val name: String,
    val version: String,
    val layer: ComponentLayer,
    val licenseId: String,
    val spdx: String,
    val copyright: String,
    val sourceUrl: String,
    val notice: String? = null,
)

@Serializable
data class LicenseCatalog(
    val families: List<LicenseFamily>,
    val components: List<LicensedComponent>,
)

class LicenseCatalogue(
    private val context: Context,
    private val dispatchers: AppDispatchers,
) {
    suspend fun load(): Result<LicenseCatalog, String> = withContext(dispatchers.io) {
        captureResult({ context.getString(R.string.licenses_error_load) }) {
            context.assets.open("licenses.json").bufferedReader().use { reader ->
                appJson.decodeFromString<LicenseCatalog>(reader.readText())
            }
        }
    }
}
