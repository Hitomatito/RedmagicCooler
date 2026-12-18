package com.hitomatito.redmagicooler.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionFeedbackTest {

    @Test
    fun `los errores tecnicos de escaneo se convierten en una instruccion clara`() {
        val feedback = connectionFeedbackForBleFailure("Error de escaneo (2)", automaticMode = false)

        assertEquals("No se pudo completar la búsqueda", feedback.title)
        assertEquals("Reintentar", feedback.actionLabel)
        assertEquals(ConnectionRecoveryAction.RETRY, feedback.action)
    }

    @Test
    fun `bluetooth apagado ofrece activarlo`() {
        val feedback = connectionFeedbackForBleFailure("Bluetooth desactivado", automaticMode = false)

        assertEquals(ConnectionRecoveryAction.ENABLE_BLUETOOTH, feedback.action)
        assertEquals("Activar Bluetooth", feedback.actionLabel)
    }

    @Test
    fun `el modo automatico explica que reconecta sin exponer el codigo BLE`() {
        val feedback = connectionFeedbackForBleFailure("Error descubriendo servicios (133)", automaticMode = true)

        assertEquals(FeedbackTone.INFO, feedback.tone)
        assertEquals("Reconectando cooler", feedback.title)
        assertNull(feedback.action)
        org.junit.Assert.assertFalse(feedback.message.contains("133"))
    }

    @Test
    fun `el timeout de busqueda incluye el modelo y una accion`() {
        val feedback = connectionFeedbackForScanTimeout("Heat Sink 5 Pro")

        assertEquals("No se encontró Heat Sink 5 Pro", feedback.title)
        assertEquals(ConnectionRecoveryAction.RETRY, feedback.action)
    }
}
