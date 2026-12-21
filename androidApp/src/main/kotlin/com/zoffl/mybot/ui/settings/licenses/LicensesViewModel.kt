package com.zoffl.mybot.ui.settings.licenses

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.AndroidClipboard
import com.zoffl.mybot.gateway.settings.LicenseCatalog
import com.zoffl.mybot.gateway.settings.LicenseCatalogue
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface LicensesUiState {
    data object Loading : LicensesUiState
    data class Loaded(val catalog: LicenseCatalog) : LicensesUiState
    data class Failed(val message: String) : LicensesUiState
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
                is Result.Success -> LicensesUiState.Loaded(result.value)
                is Result.Failure -> LicensesUiState.Failed(result.error)
            }
            mutableState.update { next }
        }
    }

    suspend fun copyText(text: String): Result<Unit, String> = clipboard.copy(text)
}
