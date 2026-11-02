package com.zoffl.mybot.settings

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
import com.zoffl.mybot.stateful.settings.ProviderEventReader
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderWorker
import com.zoffl.mybot.stateful.settings.readProviderEvents

class ProviderTestClient(
    context: suspend () -> Result<ProviderContext, String>,
    waitForIdle: suspend (Long) -> Unit = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers {
                val it = firstArg<Long>()
                delay(it)
                Unit
            } },
    deviceControl: AndroidDeviceControl,
    eventReader: ProviderEventReader = ::readProviderEvents,
    ioDispatcher: CoroutineDispatcher,
    openConnection: AgentEnvironment,
) : AutoCloseable {
    private val catalogs = ProviderCatalogRepository()
    val worker = ProviderWorker(catalogs, deviceControl, ioDispatcher, openConnection, eventReader, waitForIdle)
    private val commands = ProviderCatalogCommands(context, worker)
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
