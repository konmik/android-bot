package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.settings.ProviderIdleTimeout

import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry

import io.mockk.*
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.AuthenticationInteraction
import com.zoffl.mybot.stateful.settings.ProviderCatalogCommands
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
import com.zoffl.mybot.gateway.settings.ProviderHostGateway
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderWorker
import java.io.Closeable

class ProviderTestClient(
    context: suspend () -> Result<ProviderContext, String>,
    waitForIdle: suspend (Long) -> Unit = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers {
                val it = firstArg<Long>()
                delay(it)
                Unit
            } },
    deviceControl: AndroidDeviceControl,
    ioDispatcher: CoroutineDispatcher,
    host: ProviderHostGateway,
) : Closeable {
    private val catalogs = ProviderCatalogRepository()
    val worker = ProviderWorker(catalogs, deviceControl, ioDispatcher, host, mockk<ProviderIdleTimeout> { coEvery { await() } coAnswers { val wait: suspend (Long) -> Unit = waitForIdle; wait(900_000) } },
        mockk<ProjectChats> { coEvery { providerContext() } coAnswers { context() } },
        ProjectSessionRegistry(mockk(), ioDispatcher, mockk()))
    private val commands = ProviderCatalogCommands(worker)
    private val client = ProviderModelsClient(catalogs, worker, commands, ioDispatcher)
    val state = client.state
    suspend fun load() = client.load()
    suspend fun query(query: ProviderQuery) = client.query(query)
    suspend fun refresh() = client.refresh()
    suspend fun setDefault(model: ModelRef) = client.setDefault(model)
    suspend fun signIn(provider: String, method: String, interaction: AuthenticationInteraction) = client.signIn(provider, method, interaction)
    fun setUiVisible(visible: Boolean) = client.setUiVisible(visible)
    override fun close() = client.close()
}
