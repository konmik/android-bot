package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderOperation
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map

class ProviderCatalogCommands(private val worker: ProviderWorker) {
    suspend fun getCatalog(): Result<ProviderCatalog, String> = worker.execute(ProviderOperation.GetCatalog)

    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> = worker.execute(ProviderOperation.Query(query))

    suspend fun refresh(): Result<Unit, String> = worker.execute(ProviderOperation.Refresh).map { }

    suspend fun setDefault(model: ModelRef): Result<Unit, String> = worker.execute(ProviderOperation.SetDefault(model)).map { }

    suspend fun setModelEffort(model: ModelRef, level: String): Result<Unit, String> =
        worker.execute(ProviderOperation.SetEffort(model, level)).map { }

    suspend fun signIn(provider: String, method: String, interaction: AuthenticationInteraction, draftId: String? = null): Result<Unit, String> =
        worker.execute(ProviderOperation.Login(provider, method, draftId), interaction).map { }

    suspend fun saveProvider(draftId: String): Result<Unit, String> = worker.execute(ProviderOperation.SaveProvider(draftId)).map { }

    suspend fun discardProvider(draftId: String): Result<Unit, String> = worker.execute(ProviderOperation.DiscardProvider(draftId)).map { }
}
