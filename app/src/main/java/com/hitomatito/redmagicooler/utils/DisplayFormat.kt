package com.hitomatito.redmagicooler.utils

/**
 * Enmascara una dirección MAC para mostrarla sin exponer el identificador completo.
 * Solo se conserva el último octeto, suficiente para reconocer el dispositivo propio.
 * Si la entrada no tiene el formato esperado se devuelve tal cual (perfiles sin vincular).
 */
internal fun maskMacAddress(mac: String): String {
    val parts = mac.split(":")
    if (parts.size != 6 || parts.any { it.length != 2 }) return mac
    return "XX:XX:XX:XX:XX:${parts[5]}"
}
