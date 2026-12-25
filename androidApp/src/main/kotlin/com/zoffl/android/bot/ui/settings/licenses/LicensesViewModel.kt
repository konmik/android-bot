package com.zoffl.android.bot.ui.settings.licenses

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.settings.ComponentLayer
import com.zoffl.android.bot.gateway.settings.LicenseCatalog
import com.zoffl.android.bot.gateway.settings.LicenseCatalogue
import com.zoffl.android.bot.gateway.settings.LicenseFamily
import com.zoffl.android.bot.gateway.settings.LicensedComponent
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class LicensedComponentUi(
    val id: String,
    val name: String,
    val version: String,
    val layer: ComponentLayer,
    val licenseId: String,
    val spdx: String,
    val copyright: String,
    val sourceUrl: String,
    val notice: String?,
    val family: LicenseFamily?,
)

data class LicenseLayerGroup(
    val layer: ComponentLayer,
    val items: List<LicensedComponentUi>,
)

sealed interface LicensesUiState {
    data object Loading : LicensesUiState
    data class Loaded(
        val groups: List<LicenseLayerGroup>,
        val familiesById: Map<String, LicenseFamily>,
    ) : LicensesUiState
    data class Failed(val message: String) : LicensesUiState
}

private fun normalizeNotice(notice: String?): String? =
    notice?.trim()?.takeIf { it.isNotEmpty() }

private fun toComponentUi(
    component: LicensedComponent,
    familiesById: Map<String, LicenseFamily>,
): LicensedComponentUi = LicensedComponentUi(
    id = component.id,
    name = component.name,
    version = component.version,
    layer = component.layer,
    licenseId = component.licenseId,
    spdx = component.spdx,
    copyright = component.copyright,
    sourceUrl = component.sourceUrl,
    notice = normalizeNotice(component.notice),
    family = familiesById[component.licenseId],
)

fun projectLicenseCatalog(catalog: LicenseCatalog): LicensesUiState.Loaded {
    val familiesById = catalog.families.associateBy { it.id }
    val grouped = catalog.components.map { toComponentUi(it, familiesById) }.groupBy { it.layer }
    val groups = ComponentLayer.entries.mapNotNull { layer -> buildLayerGroup(layer, grouped[layer]) }
    return LicensesUiState.Loaded(groups = groups, familiesById = familiesById)
}

private fun buildLayerGroup(layer: ComponentLayer, items: List<LicensedComponentUi>?): LicenseLayerGroup? =
    if (items.isNullOrEmpty()) null else LicenseLayerGroup(layer, items)

class LicensesViewModel(
    private val catalogue: LicenseCatalogue,
    private val clipboard: AndroidClipboard,
) : ViewModel() {
    private val mutableState = MutableStateFlow<LicensesUiState>(LicensesUiState.Loading)
    val state: StateFlow<LicensesUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            val result = catalogue.load()
            currentCoroutineContext().ensureActive()
            val next = when (result) {
                is Result.Success -> projectLicenseCatalog(result.value)
                is Result.Failure -> LicensesUiState.Failed(result.error)
            }
            mutableState.update { next }
        }
    }

    suspend fun copyText(text: String): Result<Unit, String> = clipboard.copy(text)
}
