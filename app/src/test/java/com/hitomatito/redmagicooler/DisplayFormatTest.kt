package com.hitomatito.redmagicooler

import com.hitomatito.redmagicooler.utils.maskMacAddress
import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayFormatTest {

    @Test
    fun `la mac enmascarada solo deja ver el ultimo octeto`() {
        assertEquals("XX:XX:XX:XX:XX:5A", maskMacAddress("3C:22:FB:11:09:5A"))
    }

    @Test
    fun `una mac incompleta o sin formato se devuelve sin cambios`() {
        assertEquals("", maskMacAddress(""))
        assertEquals("sin vincular", maskMacAddress("sin vincular"))
        assertEquals("AA:BB", maskMacAddress("AA:BB"))
        assertEquals("3C-22-FB-11-09-5A", maskMacAddress("3C-22-FB-11-09-5A"))
    }

    @Test
    fun `enmascarar dos veces da lo mismo que enmascarar una`() {
        val once = maskMacAddress("3C:22:FB:11:09:5A")
        assertEquals(once, maskMacAddress(once))
    }
}
