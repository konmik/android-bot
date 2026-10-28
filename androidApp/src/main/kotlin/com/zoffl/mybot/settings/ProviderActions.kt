package com.zoffl.mybot.settings

fun interface ProviderLogin {
    suspend operator fun invoke(provider: String, method: String): ProviderCatalog
}

fun interface AuthResponse {
    operator fun invoke(promptId: String, value: String)
}
