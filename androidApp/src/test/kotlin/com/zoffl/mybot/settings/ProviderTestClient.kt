package com.zoffl.mybot.settings

import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.result.Result
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay

class ProviderTestClient(
    context: suspend () -> Result<ProviderContext, String>,
    waitForIdle: suspend (Long) -> Unit = { delay(it) },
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
