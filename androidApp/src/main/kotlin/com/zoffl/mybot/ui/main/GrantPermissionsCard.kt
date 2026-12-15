package com.zoffl.mybot.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.zoffl.mybot.ui.components.SetupCard

@Composable
fun GrantPermissionsCard(onGrant: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    SetupCard(
        title = "Grant Permissions",
        description = "Allow the permissions needed for chats, device control, scheduled tasks, and file access.",
        detail = "Android asks for each permission separately.",
        actionLabel = "Grant",
        onAction = onGrant,
        modifier = modifier,
        enabled = enabled,
    )
}
