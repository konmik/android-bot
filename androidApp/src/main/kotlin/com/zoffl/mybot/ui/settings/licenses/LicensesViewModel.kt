package com.zoffl.mybot.ui.settings.licenses

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.AndroidClipboard
import com.zoffl.mybot.gateway.settings.ComponentLayer
import com.zoffl.mybot.gateway.settings.LicenseCatalog
import com.zoffl.mybot.gateway.settings.LicenseCatalogue
import com.zoffl.mybot.gateway.settings.LicenseFamily
import com.zoffl.mybot.gateway.settings.LicensedComponent
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class LicenseFamilyUi(
    val id: String,
    val name: String,
    val text: String,
)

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
    val family: LicenseFamilyUi?,
)

data class LicenseLayerGroup(
    val layer: ComponentLayer,
    val items: List<LicensedComponentUi>,
)

sealed interface LicensesUiState {
    data object Loading : LicensesUiState
    data class Loaded(
        val groups: List<LicenseLayerGroup>,
        val familiesById: Map<String, LicenseFamilyUi>,
    ) : LicensesUiState
    data class Failed(val message: String) : LicensesUiState
}

private fun normalizeNotice(notice: String?): String? =
    notice?.trim()?.takeIf { it.isNotEmpty() }

private fun toFamilyUi(family: LicenseFamily): LicenseFamilyUi =
    LicenseFamilyUi(id = family.id, name = family.name, text = family.text)

private fun toComponentUi(
    component: LicensedComponent,
    familiesById: Map<String, LicenseFamilyUi>,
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
    val familiesById = catalog.families.associate { it.id to toFamilyUi(it) }
    val grouped = catalog.components.map { toComponentUi(it, familiesById) }.groupBy { it.layer }
    val groups = ComponentLayer.entries.mapNotNull { layer ->
        grouped[layer]?.takeIf { it.isNotEmpty() }?.let { LicenseLayerGroup(layer, it) }
    }
    return LicensesUiState.Loaded(groups = groups, familiesById = familiesById)
}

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
