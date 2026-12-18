package com.hitomatito.redmagicooler

import android.bluetooth.le.ScanRecord
import com.hitomatito.redmagicooler.model.CoolerBleConstants

/**
 * Tipos de dispositivos cooler RedMagic/Nubia soportados.
 *
 * Detección basada en el protocolo real de la app oficial (cn.nubia.externdevice):
 * los coolers publicitan el service UUID `00004a41-0000-1000-8000-00805f9b34fb` y/o
 * manufacturer data con company ID 2250 (0x08CA) y bytes [mainType=5][subType=modelo].
 * Ver CoolerBleConstants y CoolerBleDetector.
 */
enum class CoolerDeviceType(
    val deviceName: String,
    val manufacturerSubTypes: List<Int>,
    val generation: Int,
    val description: String,
    val imageRes: Int,
    val accentArgb: Long
) {
    JACKET_1(
        deviceName = "Enfriador Doble Núcleo",
        manufacturerSubTypes = listOf(1),
        generation = 1,
        description = "Primera generación de enfriadores RedMagic",
        imageRes = R.drawable.cooler_dual_core,
        accentArgb = 0xFF26A69A
    ),

    JACKET_2(
        deviceName = "Enfriador Turbo",
        manufacturerSubTypes = listOf(2),
        generation = 2,
        description = "Segunda generación con mejoras de rendimiento",
        imageRes = R.drawable.cooler_turbo,
        accentArgb = 0xFFFF7043
    ),

    JACKET_3(
        deviceName = "Magcooler",
        manufacturerSubTypes = listOf(3),
        generation = 3,
        description = "Tercera generación con diseño optimizado",
        imageRes = R.drawable.cooler_magcooler,
        accentArgb = 0xFF7E57C2
    ),

    JACKET_4(
        deviceName = "Heat Sink 4 Pro",
        manufacturerSubTypes = listOf(4),
        generation = 4,
        description = "Cuarta generación profesional",
        imageRes = R.drawable.cooler_heat_sink_4_pro,
        accentArgb = 0xFF42A5F5
    ),

    // Jacket5 y Jacket5 Lite publicitan el mismo subType (5): se distinguen por nombre
    JACKET_5(
        deviceName = "Heat Sink 5 Pro",
        manufacturerSubTypes = listOf(5),
        generation = 5,
        description = "Quinta generación con control RGB avanzado",
        imageRes = R.drawable.cooler_heat_sink_5_pro,
        accentArgb = 0xFFEC407A
    ),

    JACKET_5_LITE(
        deviceName = "Heat Sink 5",
        manufacturerSubTypes = listOf(5),
        generation = 5,
        description = "Quinta generación, versión estándar",
        imageRes = R.drawable.cooler_heat_sink_5,
        accentArgb = 0xFFAB47BC
    ),

    // La app oficial publicita (5,4)|(5,6) para Jacket6
    JACKET_6(
        deviceName = "Heat Sink 6",
        manufacturerSubTypes = listOf(4, 6),
        generation = 6,
        description = "Sexta generación con eficiencia mejorada",
        imageRes = R.drawable.cooler_heat_sink_6,
        accentArgb = 0xFF29B6F6
    ),

    // Jacket6 Pro y Jacket6 Pro+ publicitan (5,5)|(5,6): se distinguen por nombre
    JACKET_6_PRO(
        deviceName = "Heat Sink 6 Pro",
        manufacturerSubTypes = listOf(5, 6),
        generation = 6,
        description = "Versión profesional de sexta generación",
        imageRes = R.drawable.cooler_heat_sink_6_pro,
        accentArgb = 0xFF5C6BC0
    ),

    JACKET_6_PRO_PLUS(
        deviceName = "Heat Sink 6 Pro+",
        manufacturerSubTypes = listOf(5, 6),
        generation = 6,
        description = "Versión profesional plus de sexta generación",
        imageRes = R.drawable.cooler_heat_sink_6_pro_plus,
        accentArgb = 0xFFFFA726
    ),

    // El manager oficial Jacket8Pro acepta manufacturer data [5, 8].
    JACKET_8_PRO(
        deviceName = "Heat Sink 8 Pro",
        manufacturerSubTypes = listOf(8),
        generation = 8,
        description = "Cooler magnético RedMagic de octava generación",
        imageRes = R.drawable.cooler_heat_sink_8_pro,
        accentArgb = 0xFF26C6DA
    );

    companion object {
        /**
         * Identifica el tipo de cooler a partir del scan record BLE.
         * Es el método de detección principal (protocolo de la app oficial):
         * requiere el service de advertising 00004a41 y/o manufacturer 2250 con mainType 5.
         * @return tipo detectado o null si el dispositivo no parece un cooler RedMagic
         */
        fun fromScanRecord(scanRecord: ScanRecord?): CoolerDeviceType? {
            if (scanRecord == null) return null
            val hasAdService = scanRecord.serviceUuids?.any { parcel ->
                parcel.uuid == CoolerBleConstants.ADVERTISING_SERVICE_UUID
            } == true
            val manufacturer = scanRecord.getManufacturerSpecificData(CoolerBleConstants.MANUFACTURER_COMPANY_ID)
            if (!hasAdService && manufacturer == null) return null

            val subType = manufacturer
                ?.takeIf { it.size >= 2 && (it[0].toInt() and 0xFF) == CoolerBleConstants.MANUFACTURER_MAIN_TYPE_FAN }
                ?.let { it[1].toInt() and 0xFF }

            return resolveType(subType, scanRecord.deviceName)
        }

        /** Resuelve nombres y manufacturer subtypes sin depender del framework BLE. */
        internal fun resolveType(subType: Int?, bleName: String?): CoolerDeviceType? {
            val byManufacturer = subType?.let { s ->
                entries.filter { s in it.manufacturerSubTypes }
            } ?: emptyList()
            val byName = bleName?.let { n -> entries.filter { it.matchesBleName(n) } } ?: emptyList()
            val byBoth = byManufacturer.intersect(byName.toSet())
            return when {
                byBoth.size == 1 -> byBoth.single()
                byBoth.size > 1 -> preferBySubType(subType, byBoth)
                byManufacturer.size == 1 -> byManufacturer.single()
                byManufacturer.size > 1 -> preferBySubType(subType, byManufacturer)
                byName.size == 1 -> byName.single()
                byName.size > 1 -> byName.sortedBy { it.generation }.first()
                else -> null
            }
        }

        /**
         * Desempate dentro de un mismo subType cuando el nombre BLE no decide:
         * mantiene la generación más baja, pero prefiere Jacket5 Lite para subType 5
         * sin evidencia de "Pro", coherente con el comentario de detección.
         */
        private fun preferBySubType(
            subType: Int?,
            candidates: Collection<CoolerDeviceType>
        ): CoolerDeviceType? {
            if (candidates.size <= 1) return candidates.firstOrNull()
            if (subType == 5 && JACKET_5_LITE in candidates) return JACKET_5_LITE
            return candidates.sortedBy { it.generation }.first()
        }
    }

    /**
     * Verifica si este tipo de dispositivo es compatible con el nombre BLE detectado.
     * Sirve para desambiguar cuando varios modelos comparten subType (p.ej. Jacket5/Lite).
     */
    fun matchesBleName(bleName: String?): Boolean {
        if (bleName == null) return false

        val officialAliasMatch = when (this) {
            JACKET_1 -> bleName.contains("RedMagic Dual-core Cooler", ignoreCase = true) ||
                bleName == "红魔双核散热背夹"
            JACKET_2 -> bleName.contains("RedMagic Turbo Cooler", ignoreCase = true) ||
                bleName == "红魔涡扇背夹"
            JACKET_3 -> bleName.contains("Redmagic Magcooler", ignoreCase = true) ||
                bleName == "红魔磁吸背夹"
            JACKET_4 -> bleName.contains("RM Magcooler 4pro", ignoreCase = true)
            JACKET_5 -> bleName.contains("RM Magcooler 5pro", ignoreCase = true)
            JACKET_5_LITE -> bleName.contains("红魔散热器5")
            JACKET_6 -> (bleName.contains("RM Magcooler 6", ignoreCase = true) &&
                !bleName.contains("6pro", ignoreCase = true)) ||
                (bleName.contains("红魔散热器6") && !bleName.contains("红魔散热器6pro"))
            JACKET_6_PRO -> bleName.contains("RM Magcooler 6pro", ignoreCase = true) ||
                bleName.contains("PA1246", ignoreCase = true) || bleName.contains("红魔散热器6pro")
            JACKET_6_PRO_PLUS -> bleName.contains("REDMAGIC Cooler 6 pro+", ignoreCase = true)
            JACKET_8_PRO -> bleName.contains("RM Magcooler 8pro", ignoreCase = true) ||
                bleName.contains("rm_charge_clip8_pro", ignoreCase = true)
        }
        if (officialAliasMatch) return true

        val isRedMagicDevice = bleName.contains("Magcooler", ignoreCase = true) ||
                               bleName.contains("RM ", ignoreCase = true) ||
                               bleName.contains("RedMagic", ignoreCase = true) ||
                               bleName.contains("Red Magic", ignoreCase = true) ||
                               bleName.contains("Nubia", ignoreCase = true) ||
                               bleName.contains("rm_charge_clip8_pro", ignoreCase = true)

        if (!isRedMagicDevice) {
            return false
        }

        val n = bleName.lowercase()
        fun hasAny(vararg parts: String) = parts.any { n.contains(it.lowercase()) }

        return when (this) {
            JACKET_1 -> hasAny("dual", "doble", "jacket 1", "jacket1")
            JACKET_2 -> hasAny("turbo", "jacket 2", "jacket2")
            JACKET_3 -> hasAny("magcooler 3", "magcooler3", "jacket 3", "jacket3")
            JACKET_4 -> n.contains("4")
            JACKET_5 -> n.contains("5") && hasAny("pro") && !hasAny("plus", "pro+", "pro plus")
            JACKET_5_LITE -> n.contains("5") && !hasAny("pro")
            JACKET_6 -> n.contains("6") && !hasAny("pro")
            JACKET_6_PRO -> n.contains("6") && hasAny("pro") && !hasAny("plus", "pro+", "pro plus")
            JACKET_6_PRO_PLUS -> n.contains("6") && hasAny("plus", "pro+", "pro plus")
            JACKET_8_PRO -> (n.contains("8") && hasAny("pro", "pro+")) ||
                n.contains("rm_charge_clip8_pro", ignoreCase = true)
        }
    }

    /** Byte BLE observado en la app oficial para alternar el auto de cada generación. */
    fun autoModeCommand(enabled: Boolean): Byte = when (this) {
        JACKET_6_PRO, JACKET_6_PRO_PLUS, JACKET_8_PRO -> if (enabled) 0x01 else 0x00
        else -> 0x00
    }

    /** La app oficial implementa 0x1017 en los managers Jacket3, Jacket6 Pro y Jacket8 Pro. */
    val supportsOverclocking: Boolean
        get() = when (this) {
            JACKET_1, JACKET_2 -> false
            else -> true
        }

}
