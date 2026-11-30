package com.hitomatito.redmagicooler

import com.hitomatito.redmagicooler.thermalcore.ThermalCoreBridge
import com.hitomatito.redmagicooler.thermalcore.ControlState as RustControlState
import com.hitomatito.redmagicooler.thermalcore.SmoothedSignal as RustSmoothedSignal
import com.hitomatito.redmagicooler.thermalcore.TempLevel as RustTempLevel
import com.hitomatito.redmagicooler.thermalcore.ThermalDecision as RustThermalDecision
import com.hitomatito.redmagicooler.thermalcore.ThermalSample as RustThermalSample
import com.hitomatito.redmagicooler.thermalcore.ThermalTuning as RustThermalTuning
import com.hitomatito.redmagicooler.thermalcore.adaptiveInterval as rustAdaptiveInterval
import com.hitomatito.redmagicooler.thermalcore.decide as rustDecide
import com.hitomatito.redmagicooler.thermalcore.isThermalReadingFresh as rustIsThermalReadingFresh
import com.hitomatito.redmagicooler.thermalcore.shouldWriteToCooler as rustShouldWriteToCooler
import com.hitomatito.redmagicooler.thermalcore.smooth as rustSmooth
import com.hitomatito.redmagicooler.thermalcore.smoothHardware as rustSmoothHardware
import com.hitomatito.redmagicooler.thermalcore.socEquivalentTemp as rustSocEquivalentTemp
import com.hitomatito.redmagicooler.thermalcore.statusEquivalentTemp as rustStatusEquivalentTemp
import com.hitomatito.redmagicooler.thermalcore.statusFloorSpeed as rustStatusFloorSpeed
import com.hitomatito.redmagicooler.thermalcore.targetSpeedFor as rustTargetSpeedFor
import com.hitomatito.redmagicooler.thermalcore.tempLevelForSignal as rustTempLevelForSignal
import com.hitomatito.redmagicooler.thermalcore.thermalConstants

// Fachada sobre el núcleo Rust (`thermal-core`). No queda lógica aquí: los tipos
// de dominio se convierten en la frontera y las constantes se leen del crate.

private val constants = thermalConstants()

internal object ThermalLogic {
    val TEMP_SAFE: Int = constants.tempSafe
    val TEMP_WARM: Int = constants.tempWarm
    val TEMP_HOT: Int = constants.tempHot
    val TEMP_CRITICAL: Int = constants.tempCritical
    val SPEED_INCREMENT: Int = constants.speedIncrement
    val EMERGENCY_INCREMENT: Int = constants.emergencyIncrement
    val INCREASE_DELAY_MS: Long = constants.increaseDelayMs
    val EMERGENCY_INCREASE_DELAY_MS: Long = constants.emergencyIncreaseDelayMs
    val DECREASE_DELAY_MS: Long = constants.decreaseDelayMs
    val CRITICAL_SUSTAINED_MS: Long = constants.criticalSustainedMs
    val CRITICAL_EXIT_TEMP: Float = constants.criticalExitTemp
    val CRITICAL_EXIT_MS: Long = constants.criticalExitMs
    val THERMAL_STATUS_MODERATE: Int = constants.thermalStatusModerate
    val THERMAL_STATUS_SEVERE: Int = constants.thermalStatusSevere
    val SOC_EQUIV_MIN_C: Float = constants.socEquivMinC
    val SOC_EQUIV_SPAN_C: Float = constants.socEquivSpanC
    val SOC_EQUIV_FLOOR_C: Float = constants.socEquivFloorC
    val SOC_EQUIV_RANGE_C: Float = constants.socEquivRangeC
    val SOC_EQUIV_MAX_C: Float = constants.socEquivMaxC
    val SCREEN_OFF_SOC_FACTOR: Float = constants.screenOffSocFactor
    val CHARGING_BIAS_C: Float = constants.chargingBiasC
    val NOISE_PERFORMANCE_THRESHOLD: Int = constants.noisePerformanceThreshold
    val NOISE_QUIET_THRESHOLD: Int = constants.noiseQuietThreshold
    val NOISE_FACTOR_MIN: Float = constants.noiseFactorMin
    val NOISE_FACTOR_RANGE: Float = constants.noiseFactorRange
    val QUIET_INCREMENT: Int = constants.quietIncrement
    val PERFORMANCE_INCREMENT: Int = constants.performanceIncrement
    val QUIET_INCREASE_DELAY_MS: Long = constants.quietIncreaseDelayMs
    val PERFORMANCE_INCREASE_DELAY_MS: Long = constants.performanceIncreaseDelayMs
    val QUIET_DECREASE_DELAY_MS: Long = constants.quietDecreaseDelayMs
    val PERFORMANCE_DECREASE_DELAY_MS: Long = constants.performanceDecreaseDelayMs
    val THERMAL_FRESH_MAX_AGE_MS: Long = constants.thermalFreshMaxAgeMs
}

internal data class ThermalTuning(val noisePreference: Int = 50) {
    internal fun toRust(): RustThermalTuning = RustThermalTuning(noisePreference)
}

internal data class ControlState(
    val lastRecommendedSpeed: Int = 0,
    val lastSpeedChangeTimeMs: Long = 0L,
    val hardwareRiskSinceMs: Long = 0L,
    val criticalActive: Boolean = false,
    val criticalClearSinceMs: Long = 0L,
    val smoothedControlTemp: Float = 0f,
    val hasSmoothedValue: Boolean = false,
    val lastSampleTimeMs: Long = 0L,
    val smoothedHardwareTemp: Float = 0f,
    val hasHardwareValue: Boolean = false,
    val lastHardwareSampleTimeMs: Long = 0L,
) {
    internal fun toRust(): RustControlState = RustControlState(
        lastRecommendedSpeed, lastSpeedChangeTimeMs, hardwareRiskSinceMs, criticalActive,
        criticalClearSinceMs, smoothedControlTemp, hasSmoothedValue, lastSampleTimeMs,
        smoothedHardwareTemp, hasHardwareValue, lastHardwareSampleTimeMs,
    )

    internal companion object {
        fun fromRust(value: RustControlState) = ControlState(
            lastRecommendedSpeed = value.lastRecommendedSpeed,
            lastSpeedChangeTimeMs = value.lastSpeedChangeTimeMs,
            hardwareRiskSinceMs = value.hardwareRiskSinceMs,
            criticalActive = value.criticalActive,
            criticalClearSinceMs = value.criticalClearSinceMs,
            smoothedControlTemp = value.smoothedControlTemp,
            hasSmoothedValue = value.hasSmoothedValue,
            lastSampleTimeMs = value.lastSampleTimeMs,
            smoothedHardwareTemp = value.smoothedHardwareTemp,
            hasHardwareValue = value.hasHardwareValue,
            lastHardwareSampleTimeMs = value.lastHardwareSampleTimeMs,
        )
    }
}

internal data class ThermalSample(
    val batteryTemp: Float = 0f,
    val cpuTemp: Float = 0f,
    val gpuTemp: Float = 0f,
    val skinTemp: Float = 0f,
    val hardwarePeakTemp: Float = 0f,
    val thermalStatus: Int = 0,
    val charging: Boolean = false,
    val screenInteractive: Boolean = true,
    val otherZonesText: String = "",
) {
    internal fun toRust(): RustThermalSample = RustThermalSample(
        batteryTemp, cpuTemp, gpuTemp, skinTemp, hardwarePeakTemp, thermalStatus,
        charging, screenInteractive, otherZonesText,
    )
}

internal data class SmoothedSignal(
    val value: Float,
    val trendPerSecond: Float,
    val predicted: Float,
) {
    internal companion object {
        fun fromRust(signal: RustSmoothedSignal) =
            SmoothedSignal(signal.value, signal.trendPerSecond, signal.predicted)
    }
}

internal data class ThermalDecision(
    val speed: Int,
    val maxTemp: Float,
    val tempLevel: ThermalMonitor.TempLevel,
    val hardwarePeakTemp: Float,
    val isRiskConfirmed: Boolean,
    val controlSource: String,
    val adaptiveIntervalMs: Long,
    val state: ControlState,
)

private fun RustTempLevel.toKotlin(): ThermalMonitor.TempLevel = when (this) {
    RustTempLevel.SAFE -> ThermalMonitor.TempLevel.SAFE
    RustTempLevel.WARM -> ThermalMonitor.TempLevel.WARM
    RustTempLevel.HOT -> ThermalMonitor.TempLevel.HOT
    RustTempLevel.CRITICAL -> ThermalMonitor.TempLevel.CRITICAL
}

private fun ThermalMonitor.TempLevel.toRust(): RustTempLevel = when (this) {
    ThermalMonitor.TempLevel.SAFE -> RustTempLevel.SAFE
    ThermalMonitor.TempLevel.WARM -> RustTempLevel.WARM
    ThermalMonitor.TempLevel.HOT -> RustTempLevel.HOT
    ThermalMonitor.TempLevel.CRITICAL -> RustTempLevel.CRITICAL
}

internal fun tempLevelForSignal(value: Float): ThermalMonitor.TempLevel =
    rustTempLevelForSignal(value).toKotlin()

internal fun targetSpeedFor(temp: Float): Int = rustTargetSpeedFor(temp)

internal fun socEquivalentTemp(soc: Float): Float = rustSocEquivalentTemp(soc)

internal fun statusEquivalentTemp(status: Int): Float = rustStatusEquivalentTemp(status)

internal fun statusFloorSpeed(status: Int): Int = rustStatusFloorSpeed(status)

internal fun adaptiveInterval(
    level: ThermalMonitor.TempLevel,
    hardwarePeakTemp: Float = 0f,
): Long = rustAdaptiveInterval(level.toRust(), hardwarePeakTemp)

internal fun smooth(
    state: ControlState,
    sample: ThermalSample,
    nowMs: Long,
): SmoothedSignal = SmoothedSignal.fromRust(rustSmooth(state.toRust(), sample.toRust(), nowMs))

internal fun smoothHardware(
    state: ControlState,
    sample: ThermalSample,
    nowMs: Long,
): SmoothedSignal = SmoothedSignal.fromRust(rustSmoothHardware(state.toRust(), sample.toRust(), nowMs))

internal fun decide(
    state: ControlState,
    sample: ThermalSample,
    nowMs: Long,
    advance: Boolean,
    tuning: ThermalTuning = ThermalTuning(),
): ThermalDecision {
    ThermalCoreBridge.ensureReady()
    val result: RustThermalDecision = rustDecide(state.toRust(), sample.toRust(), nowMs, advance, tuning.toRust())
    return ThermalDecision(
        speed = result.speed,
        maxTemp = result.maxTemp,
        tempLevel = result.tempLevel.toKotlin(),
        hardwarePeakTemp = result.hardwarePeakTemp,
        isRiskConfirmed = result.isRiskConfirmed,
        controlSource = result.controlSource,
        adaptiveIntervalMs = result.adaptiveIntervalMs,
        state = ControlState.fromRust(result.state),
    )
}

internal fun shouldWriteToCooler(recommended: Int, current: Int, lastCommanded: Int): Boolean =
    rustShouldWriteToCooler(recommended, current, lastCommanded)

internal fun isThermalReadingFresh(
    maxTemp: Float,
    sampleAtElapsedMs: Long,
    nowElapsedMs: Long,
): Boolean = rustIsThermalReadingFresh(maxTemp, sampleAtElapsedMs, nowElapsedMs)
