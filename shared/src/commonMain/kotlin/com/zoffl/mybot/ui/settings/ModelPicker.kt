package com.zoffl.mybot.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.settings.AvailableModel
import com.zoffl.mybot.settings.ModelRef

@Composable
internal fun ModelPicker(models: List<AvailableModel>, selected: ModelRef?, onSelect: (ModelRef) -> Unit, onDismiss: () -> Unit) {
    var search by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose model") },
        text = {
            Column {
                selected?.let { Text("Current model ${it.modelId} / ${it.provider}") }
                OutlinedTextField(search, { search = it }, label = { Text("Search models") }, singleLine = true)
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(models.filter { "${it.name} ${it.provider} ${it.modelId}".contains(search, true) }, key = { "${it.provider}/${it.modelId}" }) { model ->
                        TextButton(onClick = { onSelect(model.ref) }, modifier = Modifier.fillMaxWidth()) {
                            Text("${model.name}\n${model.provider} / ${model.modelId}")
                        }
                    }
                    if (models.isEmpty()) item { Text("Authenticate a provider to choose a model.") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
