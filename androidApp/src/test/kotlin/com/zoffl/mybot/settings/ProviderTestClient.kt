package com.zoffl.mybot.settings

import io.mockk.*
import com.zoffl.mybot.stateful.device.DeviceControl
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.AuthenticationInteraction
import com.zoffl.mybot.stateful.settings.ProviderCatalogCommands
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
import com.zoffl.mybot.stateful.settings.ProviderConnectionFactory
import com.zoffl.mybot.stateful.settings.ProviderEventReader
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSession
import com.zoffl.mybot.stateful.settings.ProviderWorker
import com.zoffl.mybot.stateful.settings.readProviderEvents

class ProviderTestClient(
    context: suspend () -> Result<ProviderContext, String>,
    waitForIdle: suspend (Long) -> Unit = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers {
                val it = firstArg<Long>()
                delay(it)
                Unit
            } },
    deviceControl: DeviceControl,
    eventReader: ProviderEventReader = ProviderEventReader(::readProviderEvents),
    ioDispatcher: CoroutineDispatcher,
    openConnection: ProviderConnectionFactory,
) : ProviderSession, AutoCloseable {
    private val catalogs = ProviderCatalogRepository()
    val worker = ProviderWorker(catalogs, deviceControl, ioDispatcher, openConnection, eventReader, waitForIdle)
    private val commands = ProviderCatalogCommands(context, worker)
    private val client = ProviderModelsClient(catalogs, worker, commands, ioDispatcher)
    override val state = client.state
    override suspend fun load() = client.load()
    override suspend fun query(query: ProviderQuery) = client.query(query)
    override suspend fun refresh() = client.refresh()
    override suspend fun setDefault(model: ModelRef) = client.setDefault(model)
    override suspend fun signIn(provider: String, method: String, interaction: AuthenticationInteraction) = client.signIn(provider, method, interaction)
    fun setUiVisible(visible: Boolean) = client.setUiVisible(visible)
    override fun close() = client.close()
}
