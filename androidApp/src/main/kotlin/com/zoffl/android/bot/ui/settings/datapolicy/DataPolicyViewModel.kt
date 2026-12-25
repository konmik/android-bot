package com.zoffl.android.bot.ui.settings.datapolicy

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.settings.DataPolicyDocument
import com.zoffl.android.bot.gateway.settings.DataPolicySource
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface DataPolicyUiState {
    data object Loading : DataPolicyUiState
    data class Loaded(val document: DataPolicyDocument) : DataPolicyUiState
    data class Failed(val message: String) : DataPolicyUiState
}

class DataPolicyViewModel(
    private val source: DataPolicySource,
    private val clipboard: AndroidClipboard,
) : ViewModel() {
    private val mutableState = MutableStateFlow<DataPolicyUiState>(DataPolicyUiState.Loading)
    val state: StateFlow<DataPolicyUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            val result = source.load()
            currentCoroutineContext().ensureActive()
            val next = when (result) {
                is Result.Success -> DataPolicyUiState.Loaded(result.value)
                is Result.Failure -> DataPolicyUiState.Failed(result.error)
            }
            mutableState.update { next }
        }
    }

    suspend fun copyToClipboard(text: String): Result<Unit, String> = clipboard.copy(text)
}
