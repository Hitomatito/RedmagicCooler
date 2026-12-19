package com.hitomatito.redmagicooler

import com.hitomatito.redmagicooler.model.CoolerTemperatureWarning
import com.hitomatito.redmagicooler.model.CoolerTemperatureWarningCodec
import com.hitomatito.redmagicooler.model.CoolerOverclockingCodec
import com.hitomatito.redmagicooler.model.CoolerFanSpeedCodec
import com.hitomatito.redmagicooler.model.CoolerCoolingSwitchCodec
import com.hitomatito.redmagicooler.model.Cooler8ProStatusCodec
import com.hitomatito.redmagicooler.model.CoolerTemperatureWarningEvent
import com.hitomatito.redmagicooler.model.Cooler8ProFanSpeedCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CoolerTemperatureWarningCodecTest {
    @Test
    fun `overclock del Heat Sink 8 Pro usa byte oficial y decodifica estado`() {
        assertEquals(1, CoolerOverclockingCodec.command(true).toInt())
        assertEquals(0, CoolerOverclockingCodec.command(false).toInt())
        assertEquals(true, CoolerOverclockingCodec.decode(byteArrayOf(1)))
        assertEquals(false, CoolerOverclockingCodec.decode(byteArrayOf(0)))
        assertEquals(null, CoolerOverclockingCodec.decode(byteArrayOf()))
    }

    @Test
    fun `velocidad reportada admite canal 8 Pro y rechaza payload vacio`() {
        assertEquals(80, CoolerFanSpeedCodec.decodeRaw(byteArrayOf(80)))
        assertEquals(100, CoolerFanSpeedCodec.percentage(80))
        assertNull(CoolerFanSpeedCodec.decodeRaw(byteArrayOf()))
    }

    @Test
    fun `interruptor de enfriamiento codifica comandos oficiales y estado`() {
        assertEquals(2, CoolerCoolingSwitchCodec.command(true).toInt())
        assertEquals(3, CoolerCoolingSwitchCodec.command(false).toInt())
        assertEquals(true, CoolerCoolingSwitchCodec.decode(byteArrayOf(2)))
        assertEquals(false, CoolerCoolingSwitchCodec.decode(byteArrayOf(3)))
        assertNull(CoolerCoolingSwitchCodec.decode(byteArrayOf(0)))
    }

    @Test
    fun `canal RPM y frames multiplexados 8 Pro se decodifican`() {
        assertEquals(1200, CoolerFanSpeedCodec.decodeRpm(byteArrayOf(0x04, 0xB0.toByte())))
        assertNull(CoolerFanSpeedCodec.decodeRpm(byteArrayOf(0x04)))
        val frame = Cooler8ProStatusCodec.decode(byteArrayOf(8, 0x04, 0xB0.toByte()))
        assertEquals(8, frame?.mode)
        assertArrayEquals(byteArrayOf(0x04, 0xB0.toByte()), frame?.values)
        assertNull(Cooler8ProStatusCodec.decode(byteArrayOf(8)))
        assertEquals(42, Cooler8ProStatusCodec.temperatureCelsius(48))
        val incompleteWarning = Cooler8ProStatusCodec.decode(byteArrayOf(10, 1, 7))
        assertNull(incompleteWarning?.let { Cooler8ProStatusCodec.warningEvent(it.values) })
        assertEquals(
            CoolerTemperatureWarningEvent(1, 7, 63),
            Cooler8ProStatusCodec.warningEvent(byteArrayOf(1, 7, 63)),
        )
        assertNull(Cooler8ProStatusCodec.warningEvent(byteArrayOf(1, 7)))
    }

    @Test
    fun `Heat Sink 8 Pro respeta niveles discretos y limite del cooler`() {
        assertEquals(40, Cooler8ProFanSpeedCodec.rawForPercentage(0, 60))
        assertEquals(70, Cooler8ProFanSpeedCodec.rawForPercentage(50, 60))
        assertEquals(52, Cooler8ProFanSpeedCodec.rawForPercentage(100, 12))
        assertEquals(60, Cooler8ProFanSpeedCodec.decodeLimit(byteArrayOf(60)))
        assertNull(Cooler8ProFanSpeedCodec.decodeLimit(byteArrayOf(61)))
        assertEquals(100, Cooler8ProFanSpeedCodec.rawForPercentage(100, null))
        assertEquals(100, Cooler8ProFanSpeedCodec.percentage(100))
    }

    @Test
    fun `decodifica flags evento y umbrales`() {
        assertEquals(
            CoolerTemperatureWarning(true, true, false, true, 17, 60, 5),
            CoolerTemperatureWarningCodec.decode(byteArrayOf(0x0B, 17, 60, 5)),
        )
    }

    @Test
    fun `payload incompleto se rechaza`() {
        assertNull(CoolerTemperatureWarningCodec.decode(byteArrayOf(0x0F, 1, 2)))
    }

    @Test
    fun `codifica ACK conservando flags evento y umbrales`() {
        val config = CoolerTemperatureWarning(true, true, false, false, 17, 60, 5)
        assertArrayEquals(
            byteArrayOf(0x0B, 17, 60, 5),
            CoolerTemperatureWarningCodec.encodeAcknowledgement(config),
        )
    }

    @Test
    fun `codifica cambios de configuración sin activar ACK`() {
        val config = CoolerTemperatureWarning(true, true, false, false, 0, 60, 5)
        assertArrayEquals(
            byteArrayOf(0x03, 0, 60, 5),
            CoolerTemperatureWarningCodec.encodeConfiguration(config),
        )
        assertArrayEquals(
            byteArrayOf(0x07, 0, 60, 5),
            CoolerTemperatureWarningCodec.encodeConfiguration(config.copy(lowEnabled = true)),
        )
    }
}
