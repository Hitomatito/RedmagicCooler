package com.hitomatito.redmagicooler.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BleDiagnosticCandidateParserTest {

    @Test
    fun `recupera el modelo detectado desde el registro de un fallo`() {
        val candidates = BleDiagnosticCandidateParser.parseFailureSnapshot(
            """
            # Registro BLE reciente al ocurrir el fallo
            2026-12-17 17:15:27.295 [INFO] Dispositivo BLE relevante: nombre=RM Magcooler 5pro, modelo=Heat Sink 5 Pro, RSSI=-54 dBm, subtipo fabricante=5, servicio cooler=sí
            2026-12-17 17:15:47.548 [INFO] Dispositivo BLE relevante: nombre=RM Magcooler 5pro, modelo=Heat Sink 5 Pro, RSSI=-56 dBm, subtipo fabricante=5, servicio cooler=sí
            """.trimIndent()
        )

        assertEquals(2, candidates.size)
        assertEquals("Heat Sink 5 Pro", candidates.last().model)
        assertEquals("RM Magcooler 5pro", candidates.last().displayName)
        assertEquals(-56, candidates.last().rssi)
        assertEquals(5, candidates.last().manufacturerSubtype)
        assertEquals(true, candidates.last().hasCoolerService)
    }

    @Test
    fun `conserva el nombre anunciado cuando el modelo no se identifica`() {
        val candidate = BleDiagnosticCandidateParser.parseFailureSnapshot(
            "2026-12-17 17:15:27.295 [INFO] Dispositivo BLE relevante: nombre=Cooler desconocido, modelo=sin identificar, RSSI=-54 dBm, servicio cooler=sí"
        ).single()

        assertNull(candidate.model)
        assertEquals("Cooler desconocido", candidate.displayName)
        assertNull(candidate.manufacturerSubtype)
    }

    @Test
    fun `ignora lineas que no son anuncios de cooler bien formados`() {
        val candidates = BleDiagnosticCandidateParser.parseFailureSnapshot(
            """
            2026-12-17 17:15:27.140 [INFO] Escaneo iniciado: modo=interactivo
            2026-12-17 17:15:27.295 [INFO] Dispositivo BLE relevante: formato incompleto
            """.trimIndent()
        )

        assertEquals(emptyList<BleDiagnosticCandidateParser.Candidate>(), candidates)
    }
}
