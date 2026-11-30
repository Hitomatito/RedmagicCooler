package com.hitomatito.redmagicooler.thermalcore

/**
 * Único punto de entrada al núcleo Rust. La librería generada solo comprueba los
 * checksums dentro de `uniffiEnsureInitialized()`, así que hay que llamarlo antes
 * de cualquier función generada (en JVM y en Android).
 */
object ThermalCoreBridge {
    init {
        uniffiEnsureInitialized()
    }

    /** Fuerza la inicialización sin hacer una llamada de negocio. */
    fun ensureReady() {
        // La inicialización real ocurre en el bloque init del object.
    }
}
