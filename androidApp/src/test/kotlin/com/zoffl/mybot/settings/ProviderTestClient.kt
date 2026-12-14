package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderGateway
import com.zoffl.mybot.gateway.settings.ProviderHostGateway
import com.zoffl.mybot.gateway.settings.ProviderIdleTimeout
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderCatalogCommands
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import java.io.Closeable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay

class ProviderTestClient(
    context: suspend () -> Result<ProviderContext, String>,
    waitForIdle: suspend (Long) -> Unit = mockk<suspend (Long) -> Unit> {
        coEvery { this@mockk.invoke(any()) } coAnswers {
            delay(firstArg<Long>())
            Unit
        }
    },
    deviceControl: AndroidDeviceControl,
    ioDispatcher: CoroutineDispatcher,
    host: ProviderHostGateway,
) : Closeable {
    val visibility = AppVisibility()
    private val catalogs = ProviderCatalogRepository()
    val gateway = ProviderGateway(
        deviceControl,
        ioDispatcher,
        host,
        mockk<ProviderIdleTimeout> { coEvery { await() } coAnswers { waitForIdle(900_000) } },
        mockk<ProjectChats> { coEvery { providerContext() } coAnswers { context() } },
        ProjectLock(),
        visibility,
    )
    val authentication = ProviderAuthentication(gateway, ioDispatcher)
    private val commands = ProviderCatalogCommands(gateway, catalogs)
    private val client = ProviderModelsClient(catalogs, gateway, commands, ioDispatcher)
    val state = client.state
    suspend fun load() = client.load()
    suspend fun query(query: ProviderQuery) = client.query(query)
    suspend fun refresh() = client.refresh()
    suspend fun setDefault(model: ModelRef) = client.setDefault(model)
    suspend fun signIn(provider: String, method: String) = authentication.signIn(provider, method)
    fun respond(promptId: String, value: String) = authentication.respond(promptId, value)
    fun setUiVisible(visible: Boolean) = visibility.setVisible(visible)
    override fun close() = client.close()
}
