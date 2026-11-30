package com.hitomatito.redmagicooler

import android.annotation.SuppressLint
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Dos flujos con dueños distintos:
 * - `thermalData`: señal de control del ventilador. Muestreo adaptativo (5-45 s),
 *   propiedad del proceso; la consume solo CoolerService.
 * - `uiSnapshot`: sensores crudos cada segundo, arrancado y parado por
 *   MainActivity según el ciclo de vida. Nunca se solapan ni comparten flags.
 */
object ThermalMonitorManager {
    private val _thermalData = MutableStateFlow(ThermalMonitor.ThermalData())
    val thermalData: StateFlow<ThermalMonitor.ThermalData> = _thermalData.asStateFlow()

    private val _uiSnapshot = MutableStateFlow(UiThermalSnapshot())
    val uiSnapshot: StateFlow<UiThermalSnapshot> = _uiSnapshot.asStateFlow()

    private val monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @SuppressLint("StaticFieldLeak")
    private var monitor: ThermalMonitor? = null
    private var uiSamplingJob: Job? = null

    @Volatile
    private var noisePreference = 50

    /** Preferencia de ruido del perfil activo (0 = rendimiento, 100 = silencio). */
    fun setNoisePreference(value: Int) {
        noisePreference = value.coerceIn(0, 100)
    }

    /** Idempotente: lo llaman MainActivity y CoolerService. */
    fun initialize(context: Context) {
        if (monitor != null) return
        val appContext = context.applicationContext
        val sharedMonitor = ThermalMonitor(appContext) { noisePreference }
        monitor = sharedMonitor
        sharedMonitor.startMonitoring(monitorScope) { data ->
            _thermalData.value = data
        }
    }

    /** Lee sensores cada segundo solo mientras la app está en pantalla. */
    fun setUiSampling(active: Boolean) {
        if (active) {
            if (uiSamplingJob?.isActive == true) return
            uiSamplingJob = monitorScope.launch {
                while (isActive) {
                    monitor?.let { _uiSnapshot.value = it.readUiSnapshot() }
                    delay(1_000)
                }
            }
        } else {
            uiSamplingJob?.cancel()
            uiSamplingJob = null
        }
    }

    /** Lectura puntual para la notificación; Dueño: CoolerService, cada 5 s. */
    fun currentUiSnapshot(): UiThermalSnapshot? = monitor?.readUiSnapshot()

    /** Última decisión del controlador sin avanzar rampas (la usa la calibración). */
    fun currentFreshData(): ThermalMonitor.ThermalData =
        monitor?.getCurrentThermalData() ?: ThermalMonitor.ThermalData()
}
