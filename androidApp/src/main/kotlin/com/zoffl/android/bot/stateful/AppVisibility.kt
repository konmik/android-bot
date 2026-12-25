package com.zoffl.android.bot.stateful

import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

data class AppVisibilityState(val visible: Boolean = false, val revision: Long = 0L)

class AppVisibility(dispatchers: AppDispatchers) {
    private val stateful: Stateful<AppVisibilityState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = AppVisibilityState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<AppVisibilityState> = stateful.state

    fun setVisible(visible: Boolean) {
        stateful.update {
            if (this.visible == visible) this
            else copy(visible = visible, revision = revision + 1L)
        }
    }
}
