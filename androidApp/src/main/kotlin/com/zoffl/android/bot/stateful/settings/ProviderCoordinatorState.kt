package com.zoffl.android.bot.stateful.settings

import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.stateful.AppVisibilityState

data class CachedProviderQuery(val context: ProviderContext, val query: ProviderQuery, val catalog: ProviderCatalog)

data class CoordinatorInternals(
    val available: Boolean = true,
    val activeOwner: String? = null,
    val inFlightRequests: Set<String> = emptySet(),
    val inFlightRefreshes: Map<String, Long> = emptyMap(),
    val content: ProviderCoordinatorCatalog = ProviderCoordinatorCatalog.Unloaded(),
    val catalogVersion: Long = 0L,
    val queries: List<CachedProviderQuery> = emptyList(),
    val connectionEpoch: Long = 0L,
    val activityRevision: Long = 0L,
)

data class IdleDisconnectKey(val epoch: Long, val activityRevision: Long, val visibilityRevision: Long)

private fun hasActiveRefreshForVersion(internals: CoordinatorInternals): Boolean =
    internals.inFlightRefreshes.values.any { it == internals.catalogVersion }

private fun projectedContent(internals: CoordinatorInternals): ProviderCoordinatorCatalog {
    val content = internals.content
    if (content !is ProviderCoordinatorCatalog.Loaded || !hasActiveRefreshForVersion(internals)) return content
    return if (content.catalog.refreshing) content
    else ProviderCoordinatorCatalog.Loaded(content.catalog.copy(refreshing = true))
}

fun toPublicState(internals: CoordinatorInternals): ProviderCoordinatorState =
    if (!internals.available) ProviderCoordinatorState.Closed
    else ProviderCoordinatorState.Active(internals.activeOwner != null, internals.inFlightRequests.isNotEmpty(), projectedContent(internals))

fun computeIdleDisconnectKey(internals: CoordinatorInternals, visibility: AppVisibilityState): IdleDisconnectKey? =
    if (isIdleDisconnectEligible(internals, visibility)) {
        IdleDisconnectKey(internals.connectionEpoch, internals.activityRevision, visibility.revision)
    } else null

private fun isIdleDisconnectEligible(internals: CoordinatorInternals, visibility: AppVisibilityState): Boolean =
    internals.available && internals.activeOwner != null && !visibility.visible && isCatalogWorkIdle(internals)

private fun isCatalogWorkIdle(internals: CoordinatorInternals): Boolean =
    internals.inFlightRequests.isEmpty() && internals.inFlightRefreshes.isEmpty() && internals.content.catalogOrNull()?.refreshing != true

fun catalogContentChanged(previous: ProviderCatalog?, next: ProviderCatalog?): Boolean =
    previous?.copy(refreshing = false, refreshError = null) != next?.copy(refreshing = false, refreshError = null)

fun applyCatalogUpdate(current: CoordinatorInternals, fetched: ProviderCatalog, incrementVersion: Boolean): CoordinatorInternals {
    val previousCatalog = current.content.catalogOrNull()
    val nextRev = if (previousCatalog?.refreshing == true || fetched.refreshing) current.activityRevision + 1 else current.activityRevision
    val clearedQueries = if (catalogContentChanged(previousCatalog, fetched)) emptyList() else current.queries
    val nextVersion = if (incrementVersion) current.catalogVersion + 1 else current.catalogVersion
    return current.copy(content = ProviderCoordinatorCatalog.Loaded(fetched), catalogVersion = nextVersion, queries = clearedQueries, activityRevision = nextRev)
}

fun clearLoadedRefreshError(current: CoordinatorInternals): CoordinatorInternals {
    if (!current.available) return current
    val catalog = current.content.catalogOrNull() ?: return current
    return if (catalog.refreshError == null) current
    else current.copy(content = ProviderCoordinatorCatalog.Loaded(catalog.copy(refreshError = null)))
}

fun applyRefreshFailure(current: CoordinatorInternals, error: String): CoordinatorInternals = when (val c = current.content) {
    is ProviderCoordinatorCatalog.Loaded -> current.copy(
        content = ProviderCoordinatorCatalog.Loaded(c.catalog.copy(refreshing = false, refreshError = error.takeIf(String::isNotBlank))),
    )
    is ProviderCoordinatorCatalog.Unloaded -> current.copy(content = ProviderCoordinatorCatalog.Unloaded(error = error))
}

fun isConnectionActive(snapshot: CoordinatorInternals, epoch: Long): Boolean =
    snapshot.available && snapshot.activeOwner != null && snapshot.connectionEpoch == epoch

fun isActivatedOwner(snapshot: CoordinatorInternals, owner: String): Boolean =
    snapshot.available && snapshot.activeOwner == owner

fun withLiveRefreshFlags(snapshot: CoordinatorInternals, catalog: ProviderCatalog): ProviderCatalog {
    val live = snapshot.content.catalogOrNull() ?: return catalog
    return catalog.copy(refreshing = live.refreshing, refreshError = live.refreshError)
}

fun findCachedQuery(
    snapshot: CoordinatorInternals,
    context: ProviderContext,
    query: ProviderQuery,
): CachedProviderQuery? = snapshot.queries.firstOrNull { it.context == context && it.query == query }

fun promoteCachedQuery(
    current: CoordinatorInternals,
    context: ProviderContext,
    query: ProviderQuery,
): CoordinatorInternals {
    if (!current.available) return current
    val cached = findCachedQuery(current, context, query) ?: return current
    return current.copy(queries = current.queries.filterNot { it == cached } + cached)
}

fun isMatchingActiveCatalog(current: CoordinatorInternals, epoch: Long, startVersion: Long): Boolean =
    isConnectionActive(current, epoch) && current.catalogVersion == startVersion

fun isMatchingCatalogVersion(current: CoordinatorInternals, version: Long): Boolean =
    current.available && current.catalogVersion == version

fun shouldApplyConnectRefreshFailure(current: CoordinatorInternals, version: Long): Boolean =
    isMatchingCatalogVersion(current, version) && hasDisconnectedCleanCatalog(current)

private fun hasDisconnectedCleanCatalog(current: CoordinatorInternals): Boolean =
    current.activeOwner == null && current.content.catalogOrNull()?.refreshError == null

fun shouldApplyFetchRefreshFailure(
    current: CoordinatorInternals,
    startVersion: Long,
    epoch: Long,
    connected: Boolean,
): Boolean = isMatchingCatalogVersion(current, startVersion) && canRecordFetchRefreshFailure(current, epoch, connected)

private fun canRecordFetchRefreshFailure(current: CoordinatorInternals, epoch: Long, connected: Boolean): Boolean =
    (connected && isConnectionActive(current, epoch)) || current.content is ProviderCoordinatorCatalog.Unloaded
