package com.hitomatito.redmagicooler

/**
 * Instantánea ligera para la UI: valores de sensor tal cual, sin fusión ni suavizado.
 * Se lee cada segundo mientras la app está en pantalla y se descarta al salir.
 * `maxTemp`/`recommendedSpeed` del flujo de control son otra cosa (una señal para
 * el ventilador), por eso no se mezclan aquí.
 */
data class UiThermalSnapshot(
    val skinTempC: Float = 0f,
    val batteryTempC: Float = 0f,
    val cpuTempC: Float = 0f,
    val gpuTempC: Float = 0f,
    val thermalStatus: Int = 0,
    val sampleAtElapsedMs: Long = 0L,
)
