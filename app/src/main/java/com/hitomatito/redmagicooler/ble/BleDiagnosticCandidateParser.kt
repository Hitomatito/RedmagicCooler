package com.hitomatito.redmagicooler.ble

/** Recupera candidatos desde las líneas de anuncios guardadas en un diagnóstico BLE. */
internal object BleDiagnosticCandidateParser {
    data class Candidate(
        val name: String?,
        val model: String?,
        val rssi: Int,
        val manufacturerSubtype: Int?,
        val hasCoolerService: Boolean
    ) {
        val displayName: String
            get() = name?.takeIf(String::isNotBlank) ?: model ?: "Nombre no anunciado"
    }

    private val detailsPattern = Regex(
        """nombre=(.*?), modelo=(.*?), RSSI=(-?\d+) dBm(?:, subtipo fabricante=(\d+))?, servicio cooler=(sí|no)"""
    )

    fun parseFailureSnapshot(contents: String): List<Candidate> = contents.lineSequence()
        .mapNotNull(::parseEntry)
        .toList()

    private fun parseEntry(line: String): Candidate? {
        val marker = "Dispositivo BLE relevante: "
        val messageStart = line.indexOf(marker)
        if (messageStart < 0) return null
        val match = detailsPattern.matchEntire(line.substring(messageStart + marker.length))
            ?: return null
        val name = match.groupValues[1].takeUnless { it == "no anunciado" || it.isBlank() }
        val model = match.groupValues[2].takeUnless { it == "sin identificar" || it.isBlank() }
        val rssi = match.groupValues[3].toIntOrNull() ?: return null
        val subtype = match.groupValues[4].takeIf(String::isNotBlank)?.toIntOrNull()
        return Candidate(
            name = name,
            model = model,
            rssi = rssi,
            manufacturerSubtype = subtype,
            hasCoolerService = match.groupValues[5] == "sí"
        )
    }
}
