package com.hitomatito.redmagicooler.model

/** Configuración de alertas del Heat Sink 8 Pro, según su protocolo oficial. */
data class CoolerTemperatureWarning(
    val masterEnabled: Boolean,
    val highEnabled: Boolean,
    val lowEnabled: Boolean,
    val acknowledged: Boolean,
    val eventId: Int,
    val highThresholdCelsius: Int,
    val lowThresholdCelsius: Int,
)

/** Codec puro del payload leído/escrito en la característica 0x101F del 8 Pro. */
object CoolerTemperatureWarningCodec {
    fun decode(payload: ByteArray): CoolerTemperatureWarning? {
        if (payload.size < 4) return null
        val flags = payload[0].toInt() and 0xFF
        return CoolerTemperatureWarning(
            masterEnabled = flags and 0x01 != 0,
            highEnabled = flags and 0x02 != 0,
            lowEnabled = flags and 0x04 != 0,
            acknowledged = flags and 0x08 != 0,
            eventId = payload[1].toInt() and 0xFF,
            highThresholdCelsius = payload[2].toInt() and 0xFF,
            lowThresholdCelsius = payload[3].toInt() and 0xFF,
        )
    }

    fun encodeConfiguration(config: CoolerTemperatureWarning): ByteArray {
        var flags = if (config.masterEnabled) 0x01 else 0
        if (config.highEnabled) flags = flags or 0x02
        if (config.lowEnabled) flags = flags or 0x04
        return byteArrayOf(
            flags.toByte(),
            config.eventId.coerceIn(0, 255).toByte(),
            config.highThresholdCelsius.coerceIn(0, 255).toByte(),
            config.lowThresholdCelsius.coerceIn(0, 255).toByte(),
        )
    }

    fun encodeAcknowledgement(config: CoolerTemperatureWarning): ByteArray =
        encodeConfiguration(config).also { it[0] = (it[0].toInt() or 0x08).toByte() }
}

/** Codec del interruptor de overclocking del Heat Sink 8 Pro (characteristic 0x1017). */
object CoolerOverclockingCodec {
    fun decode(payload: ByteArray): Boolean? = payload.firstOrNull()?.let { it.toInt() != 0 }

    fun command(enabled: Boolean): Byte = if (enabled) 0x01 else 0x00
}

/** Decodifica la velocidad raw reportada por los canales de fan soportados. */
object CoolerFanSpeedCodec {
    fun decodeRaw(payload: ByteArray): Int? = payload.firstOrNull()?.toInt()?.and(0xFF)

    fun percentage(raw: Int): Int = CoolerBleConstants.rawToPercentage(raw)

    /** El canal 0x101C oficial reporta RPM de 16 bits en big-endian. */
    fun decodeRpm(payload: ByteArray): Int? =
        if (payload.size < 2) null else ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
}

/** Codec del interruptor de enfriamiento sobre la característica oficial 0x1011. */
object CoolerCoolingSwitchCodec {
    fun decode(payload: ByteArray): Boolean? = when (payload.firstOrNull()?.toInt()?.and(0xFF)) {
        2 -> true
        3 -> false
        else -> null
    }

    fun command(enabled: Boolean): Byte = if (enabled) 0x02 else 0x03
}

/** Un frame 0x1015 del Heat Sink 8 Pro: modo más hasta tres bytes de datos. */
data class Cooler8ProStatusFrame(val mode: Int, val values: ByteArray)

data class CoolerTemperatureWarningEvent(val type: Int, val eventId: Int, val temperature: Int)

object Cooler8ProStatusCodec {
    fun decode(frame: ByteArray): Cooler8ProStatusFrame? {
        if (frame.size < 2) return null
        val values = frame.copyOfRange(1, minOf(frame.size, 4))
        return Cooler8ProStatusFrame(frame[0].toInt() and 0xFF, values)
    }

    /** El firmware/app oficial resta seis al byte de temperatura antes de mostrarlo. */
    fun temperatureCelsius(raw: Byte): Int = raw.toInt() - 6

    fun warningEvent(values: ByteArray): CoolerTemperatureWarningEvent? =
        if (values.size < 3) null else CoolerTemperatureWarningEvent(
            type = values[0].toInt() and 0xFF,
            eventId = values[1].toInt() and 0xFF,
            temperature = values[2].toInt() and 0xFF,
        )
}

/** Escala y límite de velocidad informados por el Heat Sink 8 Pro. */
object Cooler8ProFanSpeedCodec {
    private const val MIN_RAW = 40
    private const val MAX_RAW = 100
    private const val MAX_LIMIT_PROGRESS = MAX_RAW - MIN_RAW

    fun decodeLimit(payload: ByteArray): Int? = payload.firstOrNull()?.toInt()?.and(0xFF)
        ?.takeIf { it in 0..MAX_LIMIT_PROGRESS }

    fun rawForPercentage(percent: Int, maxLevel: Int?): Int {
        val maxRaw = MIN_RAW + (maxLevel ?: MAX_LIMIT_PROGRESS).coerceIn(0..MAX_LIMIT_PROGRESS)
        val clampedPercent = percent.coerceIn(0, 100)
        val targetRaw = MIN_RAW + ((MAX_RAW - MIN_RAW) * clampedPercent + 50) / 100
        return targetRaw.coerceAtMost(maxRaw)
    }

    fun percentage(raw: Int): Int =
        ((raw.coerceIn(MIN_RAW, MAX_RAW) - MIN_RAW) * 100) / (MAX_RAW - MIN_RAW)
}
