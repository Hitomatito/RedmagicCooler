package com.hitomatito.redmagicooler.data

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import com.hitomatito.redmagicooler.CoolerDeviceType
import com.hitomatito.redmagicooler.ble.BleDiagnosticLog
import com.hitomatito.redmagicooler.ble.CoolerBleManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Construye el archivo técnico y el formulario prellenado para una issue BLE. */
object BleIssueReport {
    data class DetectedModel(val name: String, val source: String?) {
        val label: String
            get() = source?.let { "$name ($it)" } ?: name
    }

    data class Draft(
        val fileName: String,
        val contents: String,
        val issueUrl: String
    )

    fun suggestedModel(selectedType: CoolerDeviceType?): String {
        val connected = CoolerBleManager.connectedDevice?.deviceType?.deviceName
        val recentCandidate = BleDiagnosticLog.recentCandidates().lastOrNull()
        val savedCandidate = BleDiagnosticLog.savedFailureCandidates().lastOrNull()
        return connected
            ?: recentCandidate?.model
            ?: selectedType?.deviceName
            ?: savedCandidate?.model
            ?: recentCandidate?.name
            ?: savedCandidate?.name
            ?: ""
    }

    fun detectedModel(): DetectedModel {
        val recentCandidate = BleDiagnosticLog.recentCandidates().lastOrNull()
        val savedCandidate = BleDiagnosticLog.savedFailureCandidates().lastOrNull()
        return detectModel(recentCandidate, savedCandidate)
    }

    fun build(
        context: Context,
        reportedModel: String,
        description: String,
        selectedType: CoolerDeviceType?,
        isAutomaticMode: Boolean
    ): Draft {
        val app = context.applicationContext
        val time = System.currentTimeMillis()
        val fileStamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date(time))
        val fileName = "redmagic-cooler-diagnostico-$fileStamp.txt"
        val recentCandidate = BleDiagnosticLog.recentCandidates().lastOrNull()
        val savedFailure = BleDiagnosticLog.readSavedFailure()
        val savedCandidate = BleDiagnosticLog.savedFailureCandidates(savedFailure).lastOrNull()
        val detectedModel = detectModel(recentCandidate, savedCandidate)
        val selectedModel = selectedType?.deviceName
            ?: "Sin modelo seleccionado"
        val modelLabel = BleDiagnosticLog.redactAddresses(reportedModel.trim())
            .take(80)
            .ifBlank { "No identificado" }
        val safeDescription = BleDiagnosticLog.redactAddresses(description.trim()).take(1500)
        val phoneLabel = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val androidLabel = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        val version = appVersion(app)
        val bluetoothStatus = bluetoothStatus(app)
        val permissionStatus = permissionStatus(app)
        val connectionState = CoolerBleManager.state.value.name
        val candidates = BleDiagnosticLog.recentCandidates()
        val entries = BleDiagnosticLog.recentEntries()
        val currentFailureTime = BleDiagnosticLog.latestFailure()?.timestampMs ?: 0L
        val previousFailure = savedFailure?.takeIf { it.timestampMs > currentFailureTime }

        val contents = buildString {
            appendLine("Informe de diagnóstico BLE de Redmagic Cooler")
            appendLine("Generado: ${formatTimestamp(time)}")
            appendLine("")
            appendLine("Descripción del usuario")
            appendLine(safeDescription)
            appendLine("")
            appendLine("Dispositivo")
            appendLine("Modelo indicado por el usuario: $modelLabel")
            appendLine("Modelo detectado por BLE: ${detectedModel.name}")
            detectedModel.source?.let { appendLine("Origen del modelo BLE: $it") }
            appendLine("Modelo seleccionado en la app: $selectedModel")
            appendLine("Teléfono: $phoneLabel")
            appendLine("Android: $androidLabel")
            appendLine("Aplicación: $version")
            appendLine("Estado de conexión: $connectionState")
            appendLine("Bluetooth: $bluetoothStatus")
            appendLine("Permisos BLE: $permissionStatus")
            appendLine("Modo automático: ${if (isAutomaticMode) "activo" else "inactivo"}")
            appendLine("")
            appendLine("Dispositivos RedMagic/Nubia observados durante el escaneo")
            if (candidates.isEmpty()) {
                appendLine("No se observó un anuncio BLE identificable del cooler en esta sesión.")
            } else {
                candidates.forEach { candidate ->
                    append("- ").append(candidate.displayName)
                    append("; modelo detectado=").append(candidate.model ?: "desconocido")
                    append("; RSSI=").append(candidate.rssi).append(" dBm")
                    candidate.manufacturerSubtype?.let { append("; subtipo fabricante=").append(it) }
                    append("; servicio cooler anunciado=")
                        .append(if (candidate.hasCoolerService) "sí" else "no")
                    appendLine()
                }
            }
            appendLine("")
            appendLine("Eventos BLE recientes de esta sesión")
            if (entries.isEmpty()) {
                appendLine("No hay eventos BLE en memoria para esta sesión.")
            } else {
                entries.forEach { appendLine(BleDiagnosticLog.formatEntry(it)) }
            }
            if (previousFailure != null) {
                appendLine("")
                appendLine("Último fallo guardado antes de esta sesión")
                appendLine(previousFailure.content)
            }
            appendLine("")
            appendLine("Privacidad")
            appendLine("Este informe no incluye direcciones MAC ni lecturas térmicas. Los nombres BLE de anuncios relevantes pueden aparecer para ayudar a identificar el cooler.")
        }

        val issueTitle = "[Conexión BLE] $modelLabel"
        val issueBody = buildString {
            appendLine("## Problema")
            appendLine(safeDescription)
            appendLine()
            appendLine("## Cooler")
            appendLine("- Modelo indicado: $modelLabel")
            appendLine("- Modelo detectado automáticamente: ${detectedModel.name}")
            detectedModel.source?.let { appendLine("- Origen del modelo BLE: $it") }
            appendLine("- Modelo seleccionado en la app: $selectedModel")
            appendLine()
            appendLine("## Entorno")
            appendLine("- Teléfono: $phoneLabel")
            appendLine("- Android: $androidLabel")
            appendLine("- Aplicación: $version")
            appendLine("- Estado BLE al crear el informe: $connectionState")
            appendLine("- Bluetooth: $bluetoothStatus")
            appendLine("- Permisos BLE: $permissionStatus")
            appendLine("- Modo automático: ${if (isAutomaticMode) "activo" else "inactivo"}")
            appendLine()
            appendLine("## Diagnóstico")
            appendLine("La aplicación guardó el archivo `$fileName` con los eventos BLE recientes.")
            appendLine("Adjunta ese archivo antes de enviar la issue. Omite las direcciones MAC.")
        }
        val issueUrl = Uri.parse("https://github.com/Hitomatito/RedmagicCooler/issues/new")
            .buildUpon()
            .appendQueryParameter("title", issueTitle)
            .appendQueryParameter("body", issueBody)
            .build()
            .toString()

        return Draft(
            fileName = fileName,
            contents = contents,
            issueUrl = issueUrl
        )
    }

    private fun appVersion(context: Context): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        "${info.versionName ?: "desconocida"} ($code)"
    }.getOrDefault("desconocida")

    private fun detectModel(
        recentCandidate: BleDiagnosticLog.Candidate?,
        savedCandidate: BleDiagnosticLog.Candidate?
    ): DetectedModel {
        val connected = CoolerBleManager.connectedDevice?.deviceType?.deviceName
        if (connected != null) return DetectedModel(connected, "conexión actual")
        if (recentCandidate != null) {
            return DetectedModel(recentCandidate.model ?: recentCandidate.name ?: "No identificado por la app", "escaneo actual")
        }
        if (savedCandidate != null) {
            return DetectedModel(savedCandidate.model ?: savedCandidate.name ?: "No identificado por la app", "último fallo guardado")
        }
        return DetectedModel("No identificado por BLE", null)
    }

    private fun bluetoothStatus(context: Context): String = runCatching {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter ?: return "No disponible"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return "No disponible por falta del permiso de conexión"
        }
        if (adapter.isEnabled) "Activado" else "Desactivado"
    }.getOrElse { "No disponible (${it.javaClass.simpleName})" }

    private fun permissionStatus(context: Context): String {
        val names = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN to "escaneo",
                Manifest.permission.BLUETOOTH_CONNECT to "conexión"
            )
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION to "ubicación")
        }
        return names.joinToString(", ") { (permission, label) ->
            val granted = ContextCompat.checkSelfPermission(context, permission) ==
                PackageManager.PERMISSION_GRANTED
            "$label ${if (granted) "concedido" else "denegado"}"
        }
    }

    private fun formatTimestamp(timestampMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date(timestampMs))
}
