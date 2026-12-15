package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderHostGateway
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import java.io.Closeable
import kotlinx.coroutines.CoroutineDispatcher

class ProviderTestClient(
    context: suspend () -> Result<ProviderContext, String>,
    deviceControl: AndroidDeviceControl,
    ioDispatcher: CoroutineDispatcher,
    host: AgentHostGateway,
) : Closeable {
    val visibility = AppVisibility()
    val gateway = ProviderSessionCoordinator(
        deviceControl,
        ioDispatcher,
        ProviderHostGateway(host, ioDispatcher),
        mockk<ProjectChats> { coEvery { providerContext() } coAnswers { context() } },
        ProjectLock(),
        visibility,
    )
    val authentication = ProviderAuthentication(gateway, ioDispatcher)
    private val client = ProviderModelsClient(gateway, ioDispatcher)
    val state = client.state
    suspend fun load() = client.load()
    suspend fun query(query: ProviderQuery) = client.query(query)
    suspend fun refresh() = client.refresh()
    suspend fun setDefault(model: ModelRef) = client.setDefault(model)
    suspend fun signIn(provider: String, method: String) = authentication.signIn(provider, method)
    fun respond(value: String) = authentication.respond(value)
    fun setUiVisible(visible: Boolean) = visibility.setVisible(visible)
    override fun close() = client.close()
}
