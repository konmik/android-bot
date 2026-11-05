package com.zoffl.mybot.ui.settings

import kotlinx.serialization.Serializable

@Serializable
sealed interface ProviderRoute : SettingsRoute {
    @Serializable
    data class AuthMethods(val id: String = "auth-methods") : ProviderRoute
    @Serializable
    data class Selection(val method: String) : ProviderRoute
    @Serializable
    data class Editor(val provider: String, val method: String) : ProviderRoute
    @Serializable
    data class ProviderMethods(val provider: String) : ProviderRoute
    @Serializable
    data class Authentication(val provider: String, val method: String, val useAsDefault: Boolean? = null) : ProviderRoute
    @Serializable
    data class Setup(val provider: String, val method: String) : ProviderRoute
}
