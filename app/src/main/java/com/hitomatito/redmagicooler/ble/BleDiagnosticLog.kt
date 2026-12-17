package com.hitomatito.redmagicooler.ble

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale

/** Registro local y acotado de eventos de conexión BLE. */
object BleDiagnosticLog {
    private const val MAX_EVENTS = 240
    private const val MAX_SAVED_EVENTS = 160
    private const val MAX_CANDIDATES = 8
    private const val CANDIDATE_COOLDOWN_MS = 5_000L
    private val addressPattern = Regex("(?i)(?:[0-9a-f]{2}:){5}[0-9a-f]{2}")
    private val stateLock = Any()
    private val fileLock = Any()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val history = ArrayDeque<Entry>()
    private val candidates = ArrayDeque<Candidate>()
    private val recentlySeenCandidates = LinkedHashMap<String, Long>()

    @Volatile
    private var appContext: Context? = null

    enum class Level { INFO, WARNING, ERROR }

    data class Entry(
        val timestampMs: Long,
        val level: Level,
        val category: String,
        val message: String
    )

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

    data class SavedFailure(val timestampMs: Long, val content: String)

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    fun record(category: String, message: String, level: Level = Level.INFO) {
        addEntry(Entry(System.currentTimeMillis(), level, sanitize(category), sanitize(message)))
    }

    fun recordFailure(category: String, message: String) {
        val entry = Entry(
            System.currentTimeMillis(),
            Level.ERROR,
            sanitize(category),
            sanitize(message)
        )
        addEntry(entry)
        saveFailureSnapshot(entry)
    }

    fun recordCandidate(
        name: String?,
        model: String?,
        rssi: Int,
        manufacturerSubtype: Int?,
        hasCoolerService: Boolean
    ) {
        val safeName = name?.let(::sanitize)?.takeIf(String::isNotBlank)
        val candidate = Candidate(safeName, model?.let(::sanitize), rssi, manufacturerSubtype, hasCoolerService)
        val key = listOf(safeName.orEmpty(), model.orEmpty(), manufacturerSubtype, hasCoolerService).joinToString("|")
        val now = System.currentTimeMillis()
        val shouldRecord = synchronized(stateLock) {
            val lastSeen = recentlySeenCandidates[key]
            if (lastSeen != null && now - lastSeen < CANDIDATE_COOLDOWN_MS) {
                false
            } else {
                recentlySeenCandidates[key] = now
                while (recentlySeenCandidates.size > 32) {
                    recentlySeenCandidates.remove(recentlySeenCandidates.keys.first())
                }
                candidates.addLast(candidate)
                while (candidates.size > MAX_CANDIDATES) candidates.removeFirst()
                true
            }
        }
        if (!shouldRecord) return

        val details = buildString {
            append("nombre=").append(safeName ?: "no anunciado")
            append(", modelo=").append(candidate.model ?: "sin identificar")
            append(", RSSI=").append(rssi).append(" dBm")
            manufacturerSubtype?.let { append(", subtipo fabricante=").append(it) }
            append(", servicio cooler=").append(if (hasCoolerService) "sí" else "no")
        }
        record("Dispositivo BLE relevante", details)
    }

    fun recentEntries(limit: Int = MAX_EVENTS): List<Entry> = synchronized(stateLock) {
        history.toList().takeLast(limit.coerceAtLeast(0))
    }

    fun recentCandidates(limit: Int = MAX_CANDIDATES): List<Candidate> = synchronized(stateLock) {
        candidates.toList().takeLast(limit.coerceAtLeast(0))
    }

    fun latestFailure(): Entry? = synchronized(stateLock) {
        history.lastOrNull { it.level == Level.ERROR }
    }

    fun readSavedFailure(): SavedFailure? {
        val file = failureFile() ?: return null
        if (!file.isFile) return null
        return runCatching {
            val content = file.readText()
            val timestamp = content.lineSequence()
                .firstOrNull { it.startsWith("# fallo_ms=") }
                ?.substringAfter('=')
                ?.toLongOrNull()
                ?: return null
            SavedFailure(timestamp, content.substringAfter('\n', "").trim())
        }.getOrNull()
    }

    fun savedFailureCandidates(failure: SavedFailure? = readSavedFailure()): List<Candidate> =
        failure?.let { saved ->
            BleDiagnosticCandidateParser.parseFailureSnapshot(saved.content).map { candidate ->
                Candidate(
                    name = candidate.name,
                    model = candidate.model,
                    rssi = candidate.rssi,
                    manufacturerSubtype = candidate.manufacturerSubtype,
                    hasCoolerService = candidate.hasCoolerService
                )
            }
        }.orEmpty()

    private fun addEntry(entry: Entry) {
        synchronized(stateLock) {
            history.addLast(entry)
            while (history.size > MAX_EVENTS) history.removeFirst()
        }
    }

    private fun saveFailureSnapshot(failure: Entry) {
        val file = failureFile() ?: return
        val snapshot = synchronized(stateLock) { history.toList().takeLast(MAX_SAVED_EVENTS) }
        ioScope.launch {
            synchronized(fileLock) {
                val existingTimestamp = file.takeIf(File::isFile)
                    ?.useLines { lines ->
                        lines.firstOrNull { it.startsWith("# fallo_ms=") }
                            ?.substringAfter('=')
                            ?.toLongOrNull()
                    } ?: 0L
                if (existingTimestamp > failure.timestampMs) return@synchronized

                val contents = buildString {
                    append("# fallo_ms=").append(failure.timestampMs).append('\n')
                    append("# Registro BLE reciente al ocurrir el fallo\n")
                    snapshot.forEach { append(formatEntry(it)).append('\n') }
                }
                runCatching {
                    file.parentFile?.mkdirs()
                    val temporary = File(file.parentFile, "ble-last-failure.tmp")
                    temporary.writeText(contents)
                    if (!temporary.renameTo(file)) {
                        file.writeText(contents)
                        temporary.delete()
                    }
                }
            }
        }
    }

    private fun failureFile(): File? = appContext?.let { context ->
        File(File(context.filesDir, "diagnostics"), "ble-last-failure.txt")
    }

    fun redactAddresses(value: String): String =
        value.replace(addressPattern, "[dirección Bluetooth omitida]")

    private fun sanitize(value: String): String = redactAddresses(value)
        .replace('\n', ' ')
        .replace('\r', ' ')
        .take(400)

    fun formatEntry(entry: Entry): String {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
            .format(Date(entry.timestampMs))
        return "$timestamp [${entry.level}] ${entry.category}: ${entry.message}"
    }
}
