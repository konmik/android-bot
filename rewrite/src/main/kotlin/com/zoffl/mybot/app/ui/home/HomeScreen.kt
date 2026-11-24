package com.zoffl.mybot.app.ui.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zoffl.mybot.app.R
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun HomeScreen(viewModel: HomeViewModel = koinViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                when (val current = state) {
                    HomeState.Loading -> stringResource(R.string.pi_session_loading)
                    is HomeState.Ready -> stringResource(
                        R.string.pi_session_details,
                        current.session.sessionId,
                        current.session.sessionName ?: stringResource(R.string.pi_session_unnamed),
                        current.session.sessionFile ?: stringResource(R.string.pi_session_in_memory),
                    )
                    HomeState.Unavailable -> stringResource(R.string.pi_session_unavailable)
                },
            )
        }
    }
}
