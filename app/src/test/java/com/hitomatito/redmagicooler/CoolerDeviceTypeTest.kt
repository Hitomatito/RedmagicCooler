package com.hitomatito.redmagicooler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoolerDeviceTypeTest {
    @Test
    fun `Heat Sink 8 Pro usa subtype oficial ocho`() {
        assertTrue(8 in CoolerDeviceType.JACKET_8_PRO.manufacturerSubTypes)
    }

    @Test
    fun `Heat Sink 8 Pro se reconoce por nombre oficial`() {
        assertTrue(CoolerDeviceType.JACKET_8_PRO.matchesBleName("RM Charge Clip 8 Pro"))
        assertFalse(CoolerDeviceType.JACKET_8_PRO.matchesBleName("RedMagic Heat Sink 6 Pro"))
        assertEquals(
            CoolerDeviceType.JACKET_8_PRO,
            CoolerDeviceType.resolveType(8, "RM Charge Clip 8 Pro"),
        )
    }

    @Test
    fun `el nombre desambigua subtypes oficiales compartidos`() {
        assertEquals(
            CoolerDeviceType.JACKET_6,
            CoolerDeviceType.resolveType(4, "RM Charge Clip 6"),
        )
        assertEquals(
            CoolerDeviceType.JACKET_6_PRO,
            CoolerDeviceType.resolveType(5, "RM Charge Clip 6 Pro"),
        )
        assertEquals(
            CoolerDeviceType.JACKET_6_PRO_PLUS,
            CoolerDeviceType.resolveType(6, "RM Charge Clip 6 Pro+"),
        )
    }

    @Test
    fun `acepta aliases BLE observados en filtros de la app oficial`() {
        assertTrue(CoolerDeviceType.JACKET_3.matchesBleName("红魔磁吸背夹"))
        assertTrue(CoolerDeviceType.JACKET_5_LITE.matchesBleName("红魔散热器5"))
        assertTrue(CoolerDeviceType.JACKET_6_PRO.matchesBleName("PA1246"))
        assertTrue(CoolerDeviceType.JACKET_6.matchesBleName("RM Magcooler 6"))
        assertFalse(CoolerDeviceType.JACKET_6.matchesBleName("RM Magcooler 6pro"))
        assertTrue(CoolerDeviceType.JACKET_6_PRO.matchesBleName("RM Magcooler 6pro"))
        assertTrue(CoolerDeviceType.JACKET_8_PRO.matchesBleName("RM Magcooler 8pro"))
    }

    @Test
    fun `comando auto distingue modelos con protocolo de activacion`() {
        listOf(
            CoolerDeviceType.JACKET_6_PRO,
            CoolerDeviceType.JACKET_6_PRO_PLUS,
            CoolerDeviceType.JACKET_8_PRO,
        ).forEach { type ->
            assertEquals(1, type.autoModeCommand(enabled = true).toInt())
            assertEquals(0, type.autoModeCommand(enabled = false).toInt())
        }
        assertEquals(0, CoolerDeviceType.JACKET_5.autoModeCommand(enabled = true).toInt())
        assertEquals(0, CoolerDeviceType.JACKET_5_LITE.autoModeCommand(enabled = true).toInt())
    }

    @Test
    fun `overclock solo queda habilitado en managers con soporte oficial`() {
        listOf(
            CoolerDeviceType.JACKET_3,
            CoolerDeviceType.JACKET_4,
            CoolerDeviceType.JACKET_5,
            CoolerDeviceType.JACKET_5_LITE,
            CoolerDeviceType.JACKET_6,
            CoolerDeviceType.JACKET_6_PRO,
            CoolerDeviceType.JACKET_6_PRO_PLUS,
            CoolerDeviceType.JACKET_8_PRO,
        ).forEach { assertTrue(it.name, it.supportsOverclocking) }
        assertFalse(CoolerDeviceType.JACKET_1.supportsOverclocking)
        assertFalse(CoolerDeviceType.JACKET_2.supportsOverclocking)
    }
}
