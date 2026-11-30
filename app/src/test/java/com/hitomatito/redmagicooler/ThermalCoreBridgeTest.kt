package com.hitomatito.redmagicooler

import com.hitomatito.redmagicooler.thermalcore.ThermalCoreBridge
import com.hitomatito.redmagicooler.thermalcore.isThermalReadingFresh
import com.hitomatito.redmagicooler.thermalcore.targetSpeedFor
import com.hitomatito.redmagicooler.thermalcore.thermalConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Prueba el puente real: las funciones ejecutan el .so Rust, no el Kotlin portado. */
class ThermalCoreBridgeTest {

    @Test
    fun `el nucleo Rust responde a traves de UniFFI`() {
        ThermalCoreBridge.ensureReady()

        assertEquals(20, targetSpeedFor(40f))
        assertEquals(100, targetSpeedFor(60f))
        assertTrue(isThermalReadingFresh(35.7f, 100_000L, 145_000L))
        assertEquals(40, thermalConstants().tempSafe)
    }
}
