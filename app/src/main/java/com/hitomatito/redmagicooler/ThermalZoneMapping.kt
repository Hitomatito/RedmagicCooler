package com.hitomatito.redmagicooler

import com.hitomatito.redmagicooler.thermalcore.ThermalCoreBridge
import com.hitomatito.redmagicooler.thermalcore.ZoneProfile as RustZoneProfile
import com.hitomatito.redmagicooler.thermalcore.ZoneReading as RustZoneReading
import com.hitomatito.redmagicooler.thermalcore.ZoneRole as RustZoneRole
import com.hitomatito.redmagicooler.thermalcore.ZoneTemperatures as RustZoneTemperatures
import com.hitomatito.redmagicooler.thermalcore.aggregateZoneRoles as rustAggregateZoneRoles
import com.hitomatito.redmagicooler.thermalcore.classifyZoneRole as rustClassifyZoneRole
import com.hitomatito.redmagicooler.thermalcore.controlZoneRoles as rustControlZoneRoles
import com.hitomatito.redmagicooler.thermalcore.defaultZoneProfile as rustDefaultZoneProfile
import com.hitomatito.redmagicooler.thermalcore.hardwarePeakForRoles as rustHardwarePeakForRoles
import com.hitomatito.redmagicooler.thermalcore.isPlausibleZoneTemp as rustIsPlausibleZoneTemp
import com.hitomatito.redmagicooler.thermalcore.resolveZoneRole as rustResolveZoneRole
import com.hitomatito.redmagicooler.thermalcore.zoneInventoryText as rustZoneInventoryText

// Fachada sobre el clasificador de zonas del crate Rust. La API exterior se
// mantiene (mapas y enums de Kotlin) para no tocar a los consumidores.

internal enum class ThermalZoneRole {
    CPU, GPU, SKIN, BATTERY, CHARGER, MODEM, SOC, OTHER,
}

internal data class ThermalZoneReading(
    val index: Int,
    val type: String,
    val tempC: Float,
)

internal data class ThermalZoneProfile(
    val byIndex: Map<Int, ThermalZoneRole> = emptyMap(),
    val byType: Map<String, ThermalZoneRole> = emptyMap(),
)

private fun RustZoneRole.toKotlin(): ThermalZoneRole = ThermalZoneRole.valueOf(name)
private fun ThermalZoneRole.toRust(): RustZoneRole = RustZoneRole.valueOf(name)

private fun ThermalZoneProfile.toRust(): RustZoneProfile = RustZoneProfile(
    byIndex = byIndex.mapValues { (_, role) -> role.toRust() },
    byType = byType.mapValues { (_, role) -> role.toRust() },
)

internal fun isPlausibleZoneTemp(temp: Float): Boolean = rustIsPlausibleZoneTemp(temp)

internal fun classifyZoneRole(type: String): ThermalZoneRole = rustClassifyZoneRole(type).toKotlin()

internal fun resolveZoneRole(index: Int, type: String, profile: ThermalZoneProfile): ThermalZoneRole =
    rustResolveZoneRole(index, type, profile.toRust()).toKotlin()

internal fun resolveZoneRole(
    reading: ThermalZoneReading,
    profile: ThermalZoneProfile,
): ThermalZoneRole = resolveZoneRole(reading.index, reading.type, profile)

internal fun aggregateZoneRoles(
    readings: List<ThermalZoneReading>,
    profile: ThermalZoneProfile = ThermalZoneProfile(),
): Map<ThermalZoneRole, Float> {
    ThermalCoreBridge.ensureReady()
    val result: RustZoneTemperatures = rustAggregateZoneRoles(
        readings.map { RustZoneReading(it.index, it.type, it.tempC) },
        profile.toRust(),
    )
    return buildMap {
        result.cpu?.let { put(ThermalZoneRole.CPU, it) }
        result.gpu?.let { put(ThermalZoneRole.GPU, it) }
        result.skin?.let { put(ThermalZoneRole.SKIN, it) }
        result.battery?.let { put(ThermalZoneRole.BATTERY, it) }
        result.charger?.let { put(ThermalZoneRole.CHARGER, it) }
        result.modem?.let { put(ThermalZoneRole.MODEM, it) }
        result.soc?.let { put(ThermalZoneRole.SOC, it) }
        result.other?.let { put(ThermalZoneRole.OTHER, it) }
    }
}

internal fun hardwarePeakForRoles(roles: Map<ThermalZoneRole, Float>): Float {
    val asRust = RustZoneTemperatures(
        cpu = roles[ThermalZoneRole.CPU],
        gpu = roles[ThermalZoneRole.GPU],
        skin = roles[ThermalZoneRole.SKIN],
        battery = roles[ThermalZoneRole.BATTERY],
        charger = roles[ThermalZoneRole.CHARGER],
        modem = roles[ThermalZoneRole.MODEM],
        soc = roles[ThermalZoneRole.SOC],
        other = roles[ThermalZoneRole.OTHER],
    )
    return rustHardwarePeakForRoles(asRust)
}

internal val CONTROL_ZONE_ROLES: List<ThermalZoneRole> =
    rustControlZoneRoles().map { it.toKotlin() }

internal fun zoneInventoryText(
    zones: Map<Int, String>,
    profile: ThermalZoneProfile,
): String = rustZoneInventoryText(HashMap(zones), profile.toRust())

internal object ThermalZoneDefaults {
    fun forModel(modelKey: String): ThermalZoneProfile {
        val rust = rustDefaultZoneProfile(modelKey)
        return ThermalZoneProfile(
            byIndex = rust.byIndex.mapValues { (_, role) -> role.toKotlin() },
            byType = rust.byType.mapValues { (_, role) -> role.toKotlin() },
        )
    }
}
