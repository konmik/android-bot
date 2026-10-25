package com.zoffl.mybot.ui.drawer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.monitor.MonitorSnapshot
import app.shared.generated.resources.Res
import app.shared.generated.resources.ic_chat
import org.jetbrains.compose.resources.painterResource

@Composable
internal fun DrawerMenu(
    onSettings: () -> Unit,
    onChat: () -> Unit,
    enabled: Boolean,
    chatEnabled: Boolean,
    loadMonitor: suspend () -> MonitorSnapshot,
    isOpen: Boolean,
    appName: String = "Assistant",
) {
    ModalDrawerSheet(Modifier.fillMaxHeight()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Text(
                appName,
                Modifier.padding(horizontal = 28.dp, vertical = 16.dp),
                style = MaterialTheme.typography.titleSmall,
            )
            NavigationDrawerItem(
                label = { Text("Chat") },
                icon = { Icon(painterResource(Res.drawable.ic_chat), contentDescription = null) },
                selected = true,
                onClick = { if (enabled && chatEnabled) onChat() },
                modifier = Modifier.padding(horizontal = 12.dp).alpha(if (chatEnabled) 1f else 0.38f)
                    .semantics { if (!chatEnabled) disabled() },
            )
            NavigationDrawerItem(
                label = { Text("Settings") },
                icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                selected = false,
                onClick = onSettings,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
        HorizontalDivider(Modifier.padding(horizontal = 28.dp))
        DrawerMemory(loadMonitor, isOpen)
    }
}
