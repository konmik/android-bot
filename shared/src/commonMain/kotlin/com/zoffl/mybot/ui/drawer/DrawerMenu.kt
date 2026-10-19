package com.zoffl.mybot.ui.drawer

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun DrawerMenu(settingsSelected: Boolean, onSettings: () -> Unit) {
    ModalDrawerSheet {
        Text("Pi", Modifier.padding(24.dp), style = MaterialTheme.typography.headlineMedium)
        NavigationDrawerItem(
            label = { Text("Settings") },
            selected = settingsSelected,
            onClick = onSettings,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
    }
}
