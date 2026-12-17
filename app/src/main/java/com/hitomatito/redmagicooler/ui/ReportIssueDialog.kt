package com.hitomatito.redmagicooler.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
fun ReportIssueDialog(
    suggestedModel: String,
    detectedModel: String,
    selectedModel: String,
    phoneLabel: String,
    isPreparing: Boolean,
    onDismiss: () -> Unit,
    onCreateReport: (model: String, description: String) -> Unit
) {
    var model by remember(suggestedModel) { mutableStateOf(suggestedModel.take(80)) }
    var description by remember { mutableStateOf("") }
    val scrollState = rememberScrollState()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Reportar un problema") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    text = "Revisa el modelo sugerido (puedes dejarlo vacío si no lo conoces) y describe qué ocurrió. Guardaremos un archivo con el contexto del teléfono y los eventos BLE recientes, y abriremos el formulario de GitHub.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "Contexto detectado",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Modelo BLE: $detectedModel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "Modelo seleccionado: $selectedModel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "Teléfono: $phoneLabel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it.take(80) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Modelo del cooler") },
                    placeholder = { Text("Ej.: Heat Sink 5 Pro") },
                    supportingText = { Text("Corrígelo si no coincide; déjalo vacío si aún no lo identificas.") },
                    singleLine = true
                )

                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it.take(1500) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("¿Qué ocurrió?") },
                    placeholder = { Text("Indica qué intentabas hacer y qué pasó en la app.") },
                    supportingText = { Text("${description.length}/1500") },
                    minLines = 3,
                    maxLines = 6
                )

                Text(
                    text = "El informe omite la dirección MAC y las lecturas térmicas. Puede incluir el nombre BLE anunciado por el cooler para ayudar a identificarlo. Elige Descargas al guardar para encontrar el archivo y adjuntarlo en GitHub.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                enabled = description.isNotBlank() && !isPreparing,
                onClick = { onCreateReport(model, description.trim()) }
            ) {
                if (isPreparing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                } else {
                    Text("Guardar y abrir GitHub")
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !isPreparing, onClick = onDismiss) {
                Text("Cancelar")
            }
        }
    )
}
