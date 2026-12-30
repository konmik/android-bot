package com.zoffl.android.bot.stateful.settings

import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderRequestFailure

private fun isCatalogRefreshing(content: ProviderCoordinatorCatalog): Boolean {
    val catalog = content.catalogOrNull() ?: return false
    return catalog.refreshing
}

private fun nextCatalogRevision(active: ProviderCoordinatorState.Active, fetched: ProviderCatalog): Long {
    val bump = isCatalogRefreshing(active.content) or fetched.refreshing
    return if (bump) active.activityRevision + 1L else active.activityRevision
}

fun applyActiveCatalog(
    current: ProviderCoordinatorState,
    fetched: ProviderCatalog,
): ProviderCoordinatorState {
    if (current !is ProviderCoordinatorState.Active) return current
    return current.copy(
        content = ProviderCoordinatorCatalog.Loaded(fetched),
        activityRevision = nextCatalogRevision(current, fetched),
    )
}

fun applyCatalogIfConnected(
    current: ProviderCoordinatorState,
    fetched: ProviderCatalog,
): ProviderCoordinatorState {
    val active = current as? ProviderCoordinatorState.Active ?: return current
    if (!active.connected) return current
    return applyActiveCatalog(active, fetched)
}

fun clearActiveRefreshError(current: ProviderCoordinatorState): ProviderCoordinatorState {
    val active = current as? ProviderCoordinatorState.Active ?: return current
    val catalog = active.content.catalogOrNull() ?: return active
    if (catalog.refreshError == null) return active
    return active.copy(content = ProviderCoordinatorCatalog.Loaded(catalog.copy(refreshError = null)))
}

private fun failedLoadedCatalog(catalog: ProviderCatalog, error: String): ProviderCoordinatorCatalog.Loaded =
    ProviderCoordinatorCatalog.Loaded(
        catalog.copy(refreshing = false, refreshError = error.takeIf(String::isNotBlank)),
    )

fun applyActiveRefreshFailure(
    current: ProviderCoordinatorState,
    error: String,
): ProviderCoordinatorState {
    if (current !is ProviderCoordinatorState.Active) return current
    val content = current.content
    val nextContent = if (content is ProviderCoordinatorCatalog.Loaded) {
        failedLoadedCatalog(content.catalog, error)
    } else {
        ProviderCoordinatorCatalog.Unloaded(error = error)
    }
    return current.copy(content = nextContent)
}

fun applyInitialLoadFailure(
    current: ProviderCoordinatorState,
    error: String,
): ProviderCoordinatorState {
    val active = current as? ProviderCoordinatorState.Active ?: return current
    if (active.content is ProviderCoordinatorCatalog.Loaded) return active
    return active.copy(content = ProviderCoordinatorCatalog.Unloaded(error = error))
}

fun detachActiveCoordinator(
    current: ProviderCoordinatorState,
    message: String,
): ProviderCoordinatorState {
    val active = current as? ProviderCoordinatorState.Active ?: return current
    val catalog = active.content.catalogOrNull()
    val nextContent = if (catalog == null) {
        active.content
    } else {
        ProviderCoordinatorCatalog.Loaded(
            catalog.copy(
                refreshing = false,
                refreshError = if (catalog.refreshing) message else catalog.refreshError,
                connectedDraftId = null,
            ),
        )
    }
    return active.copy(connected = false, content = nextContent)
}

fun withLiveRefreshFlags(
    snapshot: ProviderCoordinatorState,
    catalog: ProviderCatalog,
): ProviderCatalog {
    val active = snapshot as? ProviderCoordinatorState.Active ?: return catalog
    val live = active.content.catalogOrNull() ?: return catalog
    return catalog.copy(refreshing = live.refreshing, refreshError = live.refreshError)
}

private fun isActiveBusy(active: ProviderCoordinatorState.Active): Boolean =
    active.working or isCatalogRefreshing(active.content)

private fun isActiveIdle(active: ProviderCoordinatorState.Active): Boolean =
    (!isActiveBusy(active)) and active.connected

private fun isIdleActiveAtRevision(active: ProviderCoordinatorState.Active, expectedRevision: Long): Boolean =
    (active.activityRevision == expectedRevision) and isActiveIdle(active)

fun isIdleAtRevision(state: ProviderCoordinatorState, expectedRevision: Long): Boolean =
    state is ProviderCoordinatorState.Active && isIdleActiveAtRevision(state, expectedRevision)

private fun hasNoRefreshError(loaded: ProviderCoordinatorCatalog.Loaded): Boolean =
    loaded.catalog.refreshError == null

private fun canApplyDisconnectedRefreshFailure(
    active: ProviderCoordinatorState.Active,
    loaded: ProviderCoordinatorCatalog.Loaded,
): Boolean = (!active.connected) and hasNoRefreshError(loaded)

fun shouldApplyConnectRefreshFailure(current: ProviderCoordinatorState): Boolean {
    val active = current as? ProviderCoordinatorState.Active ?: return false
    return when (val content = active.content) {
        is ProviderCoordinatorCatalog.Loaded -> canApplyDisconnectedRefreshFailure(active, content)
        is ProviderCoordinatorCatalog.Unloaded -> true
    }
}

fun shouldApplyFetchRefreshFailure(
    current: ProviderCoordinatorState,
    failure: ProviderRequestFailure,
): Boolean {
    val active = current as? ProviderCoordinatorState.Active ?: return false
    return active.content is ProviderCoordinatorCatalog.Unloaded ||
        (failure is ProviderRequestFailure.Failed && active.connected)
}
