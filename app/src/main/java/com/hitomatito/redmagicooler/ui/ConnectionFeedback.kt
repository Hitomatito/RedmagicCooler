package com.hitomatito.redmagicooler.ui

/** Tipo y recuperación sugerida para un problema de conexión. */
enum class FeedbackTone {
    ERROR,
    INFO,
}

enum class ConnectionRecoveryAction {
    ENABLE_BLUETOOTH,
    OPEN_SETTINGS,
    RETRY,
}

data class ConnectionFeedback(
    val title: String,
    val message: String,
    val tone: FeedbackTone = FeedbackTone.ERROR,
    val actionLabel: String? = null,
    val action: ConnectionRecoveryAction? = null,
)

internal fun connectionFeedbackForBleFailure(
    reason: String,
    automaticMode: Boolean,
): ConnectionFeedback {
    if (automaticMode) {
        return ConnectionFeedback(
            title = "Reconectando cooler",
            message = "La conexión se interrumpió. El modo automático seguirá intentando restablecerla.",
            tone = FeedbackTone.INFO,
        )
    }

    val normalized = reason.lowercase()
    return when {
        "bluetooth desactivado" in normalized -> ConnectionFeedback(
            title = "Bluetooth desactivado",
            message = "Activa Bluetooth para buscar y controlar el cooler.",
            actionLabel = "Activar Bluetooth",
            action = ConnectionRecoveryAction.ENABLE_BLUETOOTH,
        )

        "permisos ble" in normalized || "permiso" in normalized -> ConnectionFeedback(
            title = "Falta un permiso de Bluetooth",
            message = "Concede a Redmagic Cooler el permiso necesario para encontrar el dispositivo.",
            actionLabel = "Revisar permisos",
            action = ConnectionRecoveryAction.OPEN_SETTINGS,
        )

        "error de escaneo" in normalized || "no se pudo iniciar el escaneo" in normalized -> ConnectionFeedback(
            title = "No se pudo completar la búsqueda",
            message = "Comprueba que Bluetooth esté activo y vuelve a intentarlo.",
            actionLabel = "Reintentar",
            action = ConnectionRecoveryAction.RETRY,
        )

        "no se encontró el dispositivo" in normalized || "no se encontro el dispositivo" in normalized -> ConnectionFeedback(
            title = "No se encontró el cooler",
            message = "Comprueba que esté encendido y cerca del teléfono, y vuelve a intentarlo.",
            actionLabel = "Reintentar",
            action = ConnectionRecoveryAction.RETRY,
        )

        "no expuso el servicio" in normalized -> ConnectionFeedback(
            title = "No se pudo identificar el cooler",
            message = "Mantén el cooler encendido y vuelve a intentar la conexión.",
            actionLabel = "Reintentar",
            action = ConnectionRecoveryAction.RETRY,
        )

        "frecuentemente" in normalized -> ConnectionFeedback(
            title = "Conexión inestable",
            message = "Comprueba que el cooler tenga energía y vuelve a conectarlo.",
            actionLabel = "Reintentar",
            action = ConnectionRecoveryAction.RETRY,
        )

        else -> ConnectionFeedback(
            title = "No se pudo conectar",
            message = "Comprueba que el cooler esté encendido y vuelve a intentarlo.",
            actionLabel = "Reintentar",
            action = ConnectionRecoveryAction.RETRY,
        )
    }
}

internal fun connectionFeedbackForScanTimeout(deviceName: String): ConnectionFeedback =
    ConnectionFeedback(
        title = "No se encontró $deviceName",
        message = "Enciende el cooler, acércalo al teléfono y vuelve a buscarlo.",
        actionLabel = "Reintentar",
        action = ConnectionRecoveryAction.RETRY,
    )
