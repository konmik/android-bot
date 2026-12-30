package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

class ProviderHostTestClient(
    context: suspend () -> Result<ProviderContext, String>,
    deviceControl: AndroidDeviceControl,
    ioDispatcher: CoroutineDispatcher,
    host: AgentHostGateway,
) {
    val visibility = AppVisibility(mockDispatchers())
    private val providerHost = ProviderHostGateway(host, mockDispatchers(ioDispatcher))
    val gateway = ProviderSessionCoordinator(
        deviceControl,
        mockDispatchers(ioDispatcher),
        providerHost,
        mockk<ProjectChats> { coEvery { providerContext() } coAnswers { context() } },
        ProjectLock(mockDispatchers()),
        visibility,
    )
    val authentication = ProviderAuthentication(
        gateway,
        providerHost,
        mockDispatchers(io = ioDispatcher, main = Dispatchers.Unconfined, mainImmediate = Dispatchers.Unconfined),
    )
    private val client = ProviderModelsClient(
        gateway,
        mockDispatchers(io = ioDispatcher, main = Dispatchers.Unconfined, mainImmediate = Dispatchers.Unconfined),
    )
    val state = client.state
    suspend fun load() = client.load()
    suspend fun query(query: ProviderQuery) = client.query(query)
    suspend fun refresh() = client.refresh()
    suspend fun setDefault(model: ModelRef) = client.setDefault(model)
    suspend fun signIn(provider: String, method: String) = authentication.signIn(provider, method)
    fun respond(value: String) = authentication.respond(value)
    fun setUiVisible(visible: Boolean) = visibility.setVisible(visible)
    suspend fun close() = client.close()
}
