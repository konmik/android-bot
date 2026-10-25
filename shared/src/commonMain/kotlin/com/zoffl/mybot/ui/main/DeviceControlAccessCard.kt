package com.zoffl.mybot.ui.main

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.ui.settings.components.SettingsGroup

@Composable
internal fun DeviceControlAccessCard(appName: String, onSetUp: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val cardColor = if (dark) Color(0xFF332C45) else Color(0xFFEEE6F6)
    Box(modifier.fillMaxWidth()) {
        SettingsGroup {
            Surface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(4.dp), color = cardColor, contentColor = colors.onSurface) {
                Column(Modifier.padding(20.dp)) {
                    Icon(Icons.Outlined.Info, contentDescription = null, modifier = Modifier.size(24.dp), tint = colors.primary)
                    Spacer(Modifier.height(8.dp))
                    Text("Let $appName control your phone",
                        style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, lineHeight = 26.sp))
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Pair with Android debugging to let $appName tap, type, and open apps for you.",
                        style = MaterialTheme.typography.bodyMedium.copy(letterSpacing = 0.sp), color = colors.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text("Device control stays on this phone",
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
                        color = colors.onSurfaceVariant)
                }
            }
            Surface(
                onClick = onSetUp,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(4.dp),
                color = cardColor,
                contentColor = colors.primary,
            ) {
                Box(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 20.dp, vertical = 20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Set up device control",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Normal, letterSpacing = 0.1.sp))
                }
            }
        }
    }
}
