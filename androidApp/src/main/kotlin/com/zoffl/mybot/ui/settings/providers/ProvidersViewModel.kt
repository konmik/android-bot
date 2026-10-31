package com.zoffl.mybot.ui.settings.providers

import androidx.lifecycle.ViewModel
import com.zoffl.mybot.settings.ProviderSession

class ProvidersViewModel(session: ProviderSession) : ViewModel() {
    val state = session.state
}
