package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.settings.ProviderIdleTimeout

import com.zoffl.mybot.stateful.projects.ProjectChats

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
import com.zoffl.mybot.gateway.runtime.AgentEnvironment
import com.zoffl.mybot.gateway.settings.ProviderEventReader
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderWorker

class ProviderTestClient(
    context: suspend () -> Result<ProviderContext, String>,
    waitForIdle: suspend (Long) -> Unit = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers {
                val it = firstArg<Long>()
                delay(it)
                Unit
            } },
    deviceControl: AndroidDeviceControl,
    eventReader: ProviderEventReader = ProviderEventReader(),
    ioDispatcher: CoroutineDispatcher,
    openConnection: AgentEnvironment,
) : AutoCloseable {
    private val catalogs = ProviderCatalogRepository()
    val worker = ProviderWorker(catalogs, deviceControl, ioDispatcher, openConnection, eventReader, mockk<ProviderIdleTimeout> { coEvery { await() } coAnswers { val wait: suspend (Long) -> Unit = waitForIdle; wait(900_000) } })
    private val commands = ProviderCatalogCommands(mockk<ProjectChats> { coEvery { providerContext() } coAnswers { context() } }, worker)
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
