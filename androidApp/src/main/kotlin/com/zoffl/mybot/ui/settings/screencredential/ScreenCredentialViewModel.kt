package com.zoffl.mybot.ui.settings.screencredential

import androidx.lifecycle.ViewModel
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ScreenCredentialDraft
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow

class ScreenCredentialViewModel(private val credentials: ScreenCredentials) : ViewModel() {
    val state: StateFlow<CredentialStatus> = credentials.state

    suspend fun save(draft: ScreenCredentialDraft): Result<String, String> = try {
        val result = captureResult(SAVE_ERROR) { credentials.save(draft) }.flatMap { saved ->
            when (saved) {
                is Result.Success -> Result.Success("Screen credential saved.")
                is Result.Failure -> Result.Failure(SAVE_ERROR)
            }
        }
        currentCoroutineContext().ensureActive()
        result
    } finally {
        draft.close()
    }

    suspend fun remove(): Result<String, String> {
        val result = captureResult(REMOVE_ERROR) { credentials.remove() }.flatMap { removed ->
            when (removed) {
                is Result.Success -> Result.Success("Screen credential removed.")
                is Result.Failure -> Result.Failure(REMOVE_ERROR)
            }
        }
        currentCoroutineContext().ensureActive()
        return result
    }

    companion object {
        private const val SAVE_ERROR = "Could not save. Use a PIN with 4 to 64 digits or a password with supported keyboard characters."
        private const val REMOVE_ERROR = "Could not remove the screen credential."
    }
}
