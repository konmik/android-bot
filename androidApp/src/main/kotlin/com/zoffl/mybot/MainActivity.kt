package com.zoffl.mybot

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.features.pi.ChatState
import com.zoffl.mybot.features.pi.PiChatScreen
import com.zoffl.mybot.features.pi.PiChatViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        setContent {
            val model: PiChatViewModel = viewModel()
            val state by model.state.collectAsState()
            PiChatScreen(state, model::send)
        }
    }
}

@Preview
@Composable
fun AppAndroidPreview() {
    PiChatScreen(ChatState(), {})
}
