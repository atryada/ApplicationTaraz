package ir.taraz.hamrah

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal data class OperationConfirmation(
    val title: String,
    val warning: String,
    val confirmLabel: String,
    val details: List<Pair<String, String>> = emptyList(),
    val onConfirm: () -> Unit
)

@Composable
internal fun ConfirmationWarning(message: String) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.tertiaryContainer, contentColor = colors.onTertiaryContainer,
        shape = MaterialTheme.shapes.medium) {
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Outlined.Warning, null, Modifier.size(20.dp))
            Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun OperationConfirmationDialog(request: OperationConfirmation?, onDismiss: () -> Unit, enabled: Boolean = true) {
    if (request == null) return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(request.title) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 370.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ConfirmationWarning(request.warning)
                request.details.filter { it.second.isNotBlank() }.forEach { (label, value) ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(label, style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(value, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                onDismiss()
                request.onConfirm()
            }, enabled = enabled) { Text(request.confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("انصراف") } }
    )
}

