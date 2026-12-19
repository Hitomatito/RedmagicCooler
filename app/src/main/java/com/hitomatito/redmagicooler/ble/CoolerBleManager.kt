package com.hitomatito.redmagicooler.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context

import android.util.Log
import androidx.core.content.edit
import com.hitomatito.redmagicooler.utils.BleConnectionHelper
import com.hitomatito.redmagicooler.CoolerDevice
import com.hitomatito.redmagicooler.CoolerDeviceType
import com.hitomatito.redmagicooler.BlePermissionManager
import com.hitomatito.redmagicooler.model.CoolerBleConstants
import com.hitomatito.redmagicooler.model.LightEffect
import com.hitomatito.redmagicooler.model.RGBConfig
import com.hitomatito.redmagicooler.model.CoolerTemperatureWarning
import com.hitomatito.redmagicooler.model.CoolerTemperatureWarningCodec
import com.hitomatito.redmagicooler.model.CoolerOverclockingCodec
import com.hitomatito.redmagicooler.model.CoolerFanSpeedCodec
import com.hitomatito.redmagicooler.model.CoolerCoolingSwitchCodec
import com.hitomatito.redmagicooler.model.Cooler8ProStatusCodec
import com.hitomatito.redmagicooler.model.CoolerTemperatureWarningEvent
import com.hitomatito.redmagicooler.model.Cooler8ProFanSpeedCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Motor BLE único para la comunicación con coolers RedMagic/Nubia.
 *
 * Propietario único de la conexión GATT: MainActivity y CoolerService actúan
 * como clientes (observan estado y emiten comandos). Esto elimina los dos GATT
 * paralelos del diseño anterior y la necesidad de desconectarse mutuamente.
 *
 * Protocolo (extraído de la app oficial cn.nubia.externdevice):
 * - Advertising: service 00004a41-... y/o manufacturer data (compañía 2250 / 0x08CA),
 *   bytes [mainType=5][subType=generación]
 * - Escaneo Android: se usa SCAN_MODE_LOW_LATENCY (interactivo) o LOW_POWER (segundo plano)
 * - Tras conectar: discoverServices → escritura CCCD (00002902) en 00001015 (temperatura)
 *   y 00001012 (fan speed) → notificaciones enrutadas por characteristic.uuid
 */
object CoolerBleManager {

    private const val TAG = "CoolerBleManager"
    private const val SCAN_TIMEOUT_MS = 20000L
    private const val MAX_RECONNECT_ATTEMPTS = 5
    /** Guardia de baja frecuencia cuando el modo automático sigue activo. */
    private const val PERSISTENT_RECONNECT_INTERVAL_MS = 60_000L
    private const val CONNECTION_DIAGNOSTIC_TIMEOUT_MS = 30_000L
    private const val DISCOVERY_TIMEOUT_MS = 10000L
    private const val DISCOVERY_RETRY_TIMEOUT_MS = 10000L
    private const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
    private const val PREFS_DEAD_OBJECT = "cooler_ble_prefs"
    private const val KEY_DEAD_OBJECT_COUNT = "dead_object_count"
    private const val KEY_DEAD_OBJECT_DATE = "dead_object_date"
    private const val MAX_DEAD_OBJECT_PER_DAY = 10

    enum class ConnectionState {
        DISCONNECTED,
        SCANNING,
        CONNECTING,
        CONNECTED
    }

    sealed interface BleEvent {
        data class Connected(val device: CoolerDevice) : BleEvent
        data class Disconnected(val status: Int, val willReconnect: Boolean) : BleEvent
        data class FanSpeedChanged(val raw: Int, val percent: Int) : BleEvent
        data class TemperatureRaw(val raw: Int) : BleEvent
        data class ConnectionFailed(val reason: String) : BleEvent
        data class DiscoveryRetry(val attempt: Int, val max: Int) : BleEvent
        data class CharacteristicWriteFailed(val uuid: UUID, val status: Int) : BleEvent
    }

    private val _state = MutableStateFlow(ConnectionState.DISCONNECTED)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    // -1 = desconocido todavía
    private val _fanSpeedPercent = MutableStateFlow(-1)
    val fanSpeedPercent: StateFlow<Int> = _fanSpeedPercent.asStateFlow()
    private val _coolingEnabled = MutableStateFlow<Boolean?>(null)
    val coolingEnabled: StateFlow<Boolean?> = _coolingEnabled.asStateFlow()
    private val _fanRpm = MutableStateFlow<Int?>(null)
    val fanRpm: StateFlow<Int?> = _fanRpm.asStateFlow()
    private val _coolerTemperatureCelsius = MutableStateFlow<Int?>(null)
    val coolerTemperatureCelsius: StateFlow<Int?> = _coolerTemperatureCelsius.asStateFlow()
    private val _fanPowerPercent = MutableStateFlow<Int?>(null)
    val fanPowerPercent: StateFlow<Int?> = _fanPowerPercent.asStateFlow()
    private val _fanLimitLevel = MutableStateFlow<Int?>(null)
    val fanLimitLevel: StateFlow<Int?> = _fanLimitLevel.asStateFlow()
    private val _outputLoadStatus = MutableStateFlow<Int?>(null)
    val outputLoadStatus: StateFlow<Int?> = _outputLoadStatus.asStateFlow()
    private val _temperatureWarningEvent = MutableStateFlow<CoolerTemperatureWarningEvent?>(null)
    val temperatureWarningEvent: StateFlow<CoolerTemperatureWarningEvent?> = _temperatureWarningEvent.asStateFlow()

    private val _temperatureWarning = MutableStateFlow<CoolerTemperatureWarning?>(null)
    val temperatureWarning: StateFlow<CoolerTemperatureWarning?> = _temperatureWarning.asStateFlow()
    private val _overclockingEnabled = MutableStateFlow<Boolean?>(null)
    val overclockingEnabled: StateFlow<Boolean?> = _overclockingEnabled.asStateFlow()

    private val _events = MutableSharedFlow<BleEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<BleEvent> = _events.asSharedFlow()

    @Volatile
    private var appContext: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var scanTimeoutJob: Job? = null
    private var connectionDiagnosticTimeoutJob: Job? = null
    private var discoveryTimeoutJob: Job? = null
    private val scanStatsLock = Any()
    private var scanResultCount = 0

    @Volatile
    private var bluetoothGatt: BluetoothGatt? = null
    @Volatile
    private var connectedCoolerDevice: CoolerDevice? = null
    @Volatile
    private var isScanning = false
    @Volatile
    private var isConnected = false
    private var bluetoothLeScanner: android.bluetooth.le.BluetoothLeScanner? = null

    @Volatile
    private var fanCharacteristic: BluetoothGattCharacteristic? = null
    private var coolingSwitchCharacteristic: BluetoothGattCharacteristic? = null
    private var reportedFanSpeedCharacteristic: BluetoothGattCharacteristic? = null
    private var legacyFanRpmCharacteristic: BluetoothGattCharacteristic? = null
    private var fanPowerCharacteristic: BluetoothGattCharacteristic? = null
    private var legacyFanPowerCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile
    private var lightCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile
    private var autoModeCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile
    private var temperatureCharacteristic: BluetoothGattCharacteristic? = null
    private var coolerTemperatureCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile
    private var temperatureWarningCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile
    private var overclockingCharacteristic: BluetoothGattCharacteristic? = null

    // ------------------------------------------------ cola de operaciones GATT
    // Un solo op en vuelo: Android descarta escrituras si se lanzan en ráfaga
    // (síntoma visto en vivo: writeCharacteristic=false tras CCCD/read).
    private sealed interface GattOp {
        val label: String
        fun execute(gatt: BluetoothGatt): Boolean
        fun completedByWrite(c: BluetoothGattCharacteristic): Boolean = false
        fun completedByDescriptorWrite(d: BluetoothGattDescriptor): Boolean = false
        fun completedByValue(c: BluetoothGattCharacteristic): Boolean = false
    }

    private data class WriteCharacteristicOp(
        val characteristic: BluetoothGattCharacteristic,
        val value: ByteArray,
        override val label: String
    ) : GattOp {
        override fun completedByWrite(c: BluetoothGattCharacteristic): Boolean = c === characteristic

        @SuppressLint("MissingPermission")
        @Suppress("DEPRECATION")
        override fun execute(gatt: BluetoothGatt): Boolean {
            characteristic.value = value
            return gatt.writeCharacteristic(characteristic)
        }
    }

    private data class WriteDescriptorOp(
        val descriptor: BluetoothGattDescriptor,
        val value: ByteArray,
        override val label: String
    ) : GattOp {
        override fun completedByDescriptorWrite(d: BluetoothGattDescriptor): Boolean = d === descriptor

        @SuppressLint("MissingPermission")
        @Suppress("DEPRECATION")
        override fun execute(gatt: BluetoothGatt): Boolean {
            descriptor.value = value
            return gatt.writeDescriptor(descriptor)
        }
    }

    private data class ReadCharacteristicOp(
        val characteristic: BluetoothGattCharacteristic,
        override val label: String
    ) : GattOp {
        // El valor de una lectura puede llegar como respuesta al read o como
        // notificación temprana del periférico: cualquiera satisface la operación.
        override fun completedByValue(c: BluetoothGattCharacteristic): Boolean = c === characteristic

        @SuppressLint("MissingPermission")
        override fun execute(gatt: BluetoothGatt): Boolean =
            gatt.readCharacteristic(characteristic)
    }

    private val opQueue = ArrayDeque<GattOp>()
    private var opInProgress = false
    private var opTimeoutJob: Job? = null
    private val opQueueLock = Any()
    private const val OP_TIMEOUT_MS = 3000L

    @Volatile
    private var scanTargetMac: String? = null
    @Volatile
    private var scanTargetType: CoolerDeviceType? = null
    @Volatile
    private var discoveryRetryCount = 0
    private val maxDiscoveryRetries = 2
    @Volatile
    private var reconnectAttempts = 0
    @Volatile
    private var reconnectBackoffMs = 2000L
    @Volatile
    private var scanIsReconnectAttempt = false
    private var reconnectJob: Job? = null
    // Solo el servicio en modo auto activa la reconexión persistente; en manual
    // el usuario reconecta a mano y el motor no consume batería en segundo plano.
    @Volatile
    private var persistentReconnectEnabled = false
    private var persistentReconnectJob: Job? = null
    @Volatile
    private var suppressReconnectOnce = false

    val connectedDevice: CoolerDevice? get() = connectedCoolerDevice
    @Volatile private var discoveryTimedOutFlag = false
    // El watchdog de discovery ya emitió Disconnected y programó la reconexión;
    // el callback de onConnectionStateChange no debe repetirla (status 22 incluido).
    @Volatile private var discoveryTimeoutReconnectPending = false

    /** Inicialización idempotente; llamar desde Application/MainActivity/CoolerService. */
    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
            BleDiagnosticLog.init(context)
            BleDiagnosticLog.record("Motor BLE", "Registro de diagnóstico inicializado")
        }
    }

    // ------------------------------------------------ escaneo y conexión

    /**
     * Inicia el escaneo BLE (sin filtros de sistema; la detección se hace en el callback).
     * @param lowLatency true para UI interactiva (LOW_LATENCY), false para segundo plano (LOW_POWER)
     */
    @SuppressLint("MissingPermission")
    fun startScan(
        lowLatency: Boolean = true,
        targetMac: String? = null,
        targetType: CoolerDeviceType? = null,
        resetAttempts: Boolean = true,
        isReconnectAttempt: Boolean = false
    ): Boolean {
        val context = appContext
            ?: run {
                Log.e(TAG, "init() no llamado: falta contexto")
                BleDiagnosticLog.recordFailure("Escaneo", "No se pudo iniciar: falta inicializar el motor BLE")
                return false
            }
        if (isScanning) {
            Log.w(TAG, "Escaneo ya en curso")
            // Un reconnect externo puede llegar mientras la UI está escaneando:
            // tomar el destino de la reconexión para que el timeout no reintente
            // contra la MAC del escaneo manual (o de forma genérica).
            if (isReconnectAttempt) {
                scanIsReconnectAttempt = true
                scanTargetMac = targetMac
                scanTargetType = targetType
            }
            return false
        }
        if (!BlePermissionManager.hasCriticalBlePermissions(context)) {
            Log.e(TAG, "Permisos BLE críticos faltantes")
            BleDiagnosticLog.recordFailure("Escaneo", "Faltan permisos BLE requeridos")
            _events.tryEmit(BleEvent.ConnectionFailed("Permisos BLE críticos faltantes"))
            return false
        }
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.e(TAG, "Bluetooth desactivado o no disponible")
            BleDiagnosticLog.recordFailure("Escaneo", "Bluetooth está desactivado o no disponible")
            // Sin evento la cadena de reintentos moriría en silencio. El guardia
            // del modo auto reintentará cuando Bluetooth vuelva a estar activo.
            _events.tryEmit(BleEvent.ConnectionFailed("Bluetooth desactivado"))
            return false
        }
        val scanner = adapter.bluetoothLeScanner ?: run {
            Log.e(TAG, "BluetoothLeScanner no disponible")
            BleDiagnosticLog.recordFailure("Escaneo", "Android no proporcionó BluetoothLeScanner")
            return false
        }

        bluetoothLeScanner = scanner
        if (resetAttempts) {
            reconnectAttempts = 0
            reconnectBackoffMs = 2000L
        }
        scanTargetMac = targetMac
        scanTargetType = targetType
        scanIsReconnectAttempt = isReconnectAttempt
        synchronized(scanStatsLock) { scanResultCount = 0 }
        BleDiagnosticLog.record(
            "Escaneo iniciado",
            "modo=${if (lowLatency) "interactivo" else "bajo consumo"}, " +
                "modelo objetivo=${targetType?.deviceName ?: "cualquiera compatible"}, " +
                "reintento=$isReconnectAttempt"
        )

        val settings = ScanSettings.Builder()
            .setScanMode(if (lowLatency) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_LOW_POWER)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()

        _state.value = ConnectionState.SCANNING
        isScanning = true

        try {
            scanner.startScan(null, settings, scanCallback)
        } catch (e: Exception) {
            Log.e(TAG, "Error iniciando escaneo: ${e.message}", e)
            recordScanSummary("inicio rechazado por Android")
            BleDiagnosticLog.recordFailure(
                "Escaneo",
                "Android rechazó el inicio del escaneo (${e.javaClass.simpleName})"
            )
            isScanning = false
            _state.value = ConnectionState.DISCONNECTED
            return false
        }

        scanTimeoutJob?.cancel()
        scanTimeoutJob = scope.launch {
            delay(SCAN_TIMEOUT_MS)
            if (isScanning && !isConnected) {
                Log.d(TAG, "Timeout de escaneo ($SCAN_TIMEOUT_MS ms), deteniendo")
                stopScan("tiempo agotado")
                BleDiagnosticLog.recordFailure(
                    "Escaneo agotado",
                    "No se encontró un cooler compatible en ${SCAN_TIMEOUT_MS / 1000} segundos"
                )
                // Solo encadena reconexiones: un escaneo manual del usuario,
                // incluso con MAC destino, no debe reconectar por su cuenta.
                if (scanIsReconnectAttempt) {
                    // scheduleReconnect decide por contador (o emite ConnectionFailed al agotarse)
                    scheduleReconnect()
                }
            }
        }
        return true
    }

    fun stopScan(reason: String = "detenido") {
        if (!isScanning) return
        try {
            @SuppressLint("MissingPermission")
            bluetoothLeScanner?.let { scanner ->
                BleConnectionHelper.safeStopScan(scanner, scanCallback, TAG)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error deteniendo escaneo: ${e.message}")
        } finally {
            isScanning = false
            recordScanSummary(reason)
            scanTimeoutJob?.cancel()
            scanTimeoutJob = null
            if (_state.value == ConnectionState.SCANNING) {
                _state.value = ConnectionState.DISCONNECTED
            }
        }
    }

    /** Conecta con un dispositivo concreto (resultado de escaneo). */
    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice, deviceType: CoolerDeviceType, rssi: Int = -1) {
        val context = appContext ?: run {
            BleDiagnosticLog.recordFailure("Conexión GATT", "No se pudo conectar: falta inicializar el motor BLE")
            return
        }
        connectGatt(
            device = device,
            deviceType = deviceType,
            rssi = rssi,
            context = context
        )
    }

    /** Conecta directamente por MAC (p. ej. tras relanzar el servicio). La MAC resuelve el tipo de dirección BLE. */
    @SuppressLint("MissingPermission")
    fun connectByMac(macAddress: String, deviceType: CoolerDeviceType) {
        val context = appContext ?: run {
            BleDiagnosticLog.recordFailure("Conexión GATT", "No se pudo reconectar: falta inicializar el motor BLE")
            return
        }
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bluetoothManager?.adapter ?: run {
            BleDiagnosticLog.recordFailure("Conexión GATT", "Android no proporcionó un adaptador Bluetooth")
            return
        }
        val device = try {
            adapter.getRemoteDevice(macAddress)
        } catch (e: Exception) {
            Log.e(TAG, "BLE [${deviceType.deviceName}]: dirección del dispositivo no válida", e)
            BleDiagnosticLog.recordFailure(
                "Conexión GATT",
                "La dirección guardada no es válida (${e.javaClass.simpleName})"
            )
            return
        }
        // Conexión recién iniciada por el usuario o el servicio: presupuesto de
        // reintentos limpio. Las cadenas de reconexión del motor pasan por
        // startScan(resetAttempts=false) y siguen acotadas por MAX_RECONNECT_ATTEMPTS.
        reconnectAttempts = 0
        reconnectBackoffMs = 2000L
        connectGatt(device = device, deviceType = deviceType, rssi = -1, context = context)
    }

    @SuppressLint("MissingPermission")
    private fun connectGatt(
        device: BluetoothDevice,
        deviceType: CoolerDeviceType,
        rssi: Int,
        context: Context
    ) {
        stopScan()
        closeGattInternal()

        BleDiagnosticLog.record(
            "Conexión GATT iniciada",
            "modelo=${deviceType.deviceName}, RSSI=${rssi.takeIf { it != -1 }?.let { "$it dBm" } ?: "no disponible"}"
        )

        _state.value = ConnectionState.CONNECTING
        connectedCoolerDevice = CoolerDevice(
            bluetoothDevice = device,
            deviceType = deviceType,
            rssi = rssi
        )
        // Recordar el destino también al conectar por MAC: sin esto, una desconexión
        // posterior solo haría un escaneo genérico y se rendiría tras él.
        scanTargetMac = try {
            device.address
        } catch (e: SecurityException) {
            BleDiagnosticLog.recordFailure(
                "Permisos Bluetooth",
                "Android denegó la lectura de la dirección durante la conexión"
            )
            connectedCoolerDevice = null
            _state.value = ConnectionState.DISCONNECTED
            _events.tryEmit(BleEvent.ConnectionFailed("Permiso de Bluetooth revocado"))
            return
        }
        scanTargetType = deviceType
        scanIsReconnectAttempt = false
        discoveryRetryCount = 0
        discoveryTimedOutFlag = false
        discoveryTimeoutReconnectPending = false
        connectionDiagnosticTimeoutJob?.cancel()
        connectionDiagnosticTimeoutJob = null

        bluetoothGatt = try {
            @Suppress("DEPRECATION")
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            Log.e(TAG, "Error connectGatt: ${e.message}", e)
            BleDiagnosticLog.recordFailure(
                "Conexión GATT",
                "No se pudo iniciar connectGatt (${e.javaClass.simpleName})"
            )
            connectedCoolerDevice = null
            _state.value = ConnectionState.DISCONNECTED
            _events.tryEmit(BleEvent.ConnectionFailed("No se pudo iniciar la conexión"))
            null
        }
        if (bluetoothGatt == null && connectedCoolerDevice != null) {
            BleDiagnosticLog.recordFailure("Conexión GATT", "Android devolvió una conexión nula")
            connectedCoolerDevice = null
            _state.value = ConnectionState.DISCONNECTED
            _events.tryEmit(BleEvent.ConnectionFailed("No se pudo iniciar la conexión"))
        }
        bluetoothGatt?.let { gatt ->
            connectionDiagnosticTimeoutJob = scope.launch {
                delay(CONNECTION_DIAGNOSTIC_TIMEOUT_MS)
                if (bluetoothGatt === gatt && _state.value == ConnectionState.CONNECTING) {
                    BleDiagnosticLog.recordFailure(
                        "Conexión GATT sin respuesta",
                        "Android no confirmó conexión ni desconexión en ${CONNECTION_DIAGNOSTIC_TIMEOUT_MS / 1000} segundos; " +
                            "modelo=${deviceType.deviceName}"
                    )
                }
            }
        }
    }

    /** Desconexión intencional. Cancela reintentos. */
    fun disconnect() {
        persistentReconnectJob?.cancel()
        persistentReconnectJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempts = MAX_RECONNECT_ATTEMPTS // bloquea reintentos
        scanIsReconnectAttempt = false
        discoveryTimeoutReconnectPending = false
        closeGattInternal()
        stopScan()
        _state.value = ConnectionState.DISCONNECTED
    }

    private fun closeGattInternal() {
        connectionDiagnosticTimeoutJob?.cancel()
        connectionDiagnosticTimeoutJob = null
        val gatt = bluetoothGatt
        bluetoothGatt = null
        val device = connectedCoolerDevice
        connectedCoolerDevice = null
        isConnected = false
        drainOpQueue()
        clearCharacteristics()
        try {
            gatt?.let { BleConnectionHelper.safeCloseGatt(it, TAG) }
        } catch (e: Exception) {
            Log.w(TAG, "BLE [${device?.deviceType?.deviceName ?: "modelo no identificado"}]: error cerrando GATT: ${e.message}", e)
        }
        if (device != null) {
            Log.d(TAG, "GATT cerrado (${device.address})")
        }
    }

    private fun clearCharacteristics() {
        fanCharacteristic = null
        coolingSwitchCharacteristic = null
        reportedFanSpeedCharacteristic = null
        legacyFanRpmCharacteristic = null
        fanPowerCharacteristic = null
        legacyFanPowerCharacteristic = null
        lightCharacteristic = null
        autoModeCharacteristic = null
        temperatureCharacteristic = null
        coolerTemperatureCharacteristic = null
        temperatureWarningCharacteristic = null
        overclockingCharacteristic = null
        _temperatureWarning.value = null
        _overclockingEnabled.value = null
        _coolingEnabled.value = null
        _fanRpm.value = null
        _coolerTemperatureCelsius.value = null
        _fanPowerPercent.value = null
        _fanLimitLevel.value = null
        _outputLoadStatus.value = null
        _temperatureWarningEvent.value = null
        _fanSpeedPercent.value = -1
        discoveryTimeoutJob?.cancel()
        discoveryTimeoutJob = null
    }

    /**
     * Activa el guardia de reconexión de baja frecuencia solo mientras el modo
     * automático está activo. Tras agotar los 5 intentos o encontrar Bluetooth
     * apagado, el guardia vuelve a intentar cada minuto sin consumo apreciable.
     */
    fun setPersistentReconnect(
        enabled: Boolean,
        macAddress: String? = null,
        deviceType: CoolerDeviceType? = null,
    ) {
        persistentReconnectEnabled = enabled
        if (enabled && macAddress != null && deviceType != null) {
            scanTargetMac = macAddress
            scanTargetType = deviceType
        }
        if (enabled) {
            if (persistentReconnectJob?.isActive != true) armPersistentRetry()
        } else {
            persistentReconnectJob?.cancel()
            persistentReconnectJob = null
        }
    }

    private fun armPersistentRetry() {
        persistentReconnectJob?.cancel()
        persistentReconnectJob = scope.launch {
            while (isActive && persistentReconnectEnabled) {
                delay(PERSISTENT_RECONNECT_INTERVAL_MS)
                if (!persistentReconnectEnabled || isHealthy() ||
                    _state.value != ConnectionState.DISCONNECTED
                ) {
                    continue
                }
                val mac = scanTargetMac
                val type = scanTargetType
                if (mac != null && type != null) {
                    Log.d(TAG, "Reintento persistente (auto) hacia $mac")
                    requestReconnect(mac, type)
                }
            }
        }
    }

    /** Reconexión solicitada externamente (p.ej. al restaurar estado tras recrear el servicio). */
    fun requestReconnect(macAddress: String, deviceType: CoolerDeviceType) {
        if (isHealthy() && connectedCoolerDevice?.address?.equals(macAddress, ignoreCase = true) == true) {
            Log.d(TAG, "Reconexión omitida: ya conectado a $macAddress")
            return
        }
        Log.d(TAG, "Reconexión solicitada para $macAddress (${deviceType.deviceName})")
        BleDiagnosticLog.record(
            "Reconexión solicitada",
            "modelo=${deviceType.deviceName}"
        )
        reconnectJob?.cancel()
        reconnectAttempts = 0
        reconnectBackoffMs = 2000L
        startScan(
            lowLatency = false,
            targetMac = macAddress,
            targetType = deviceType,
            isReconnectAttempt = true
        )
    }

    // ------------------------------------------------ escritura de comandos

    /** Escribe la velocidad (0-100 %). Devuelve true si se encoló la escritura. */
    fun setFanSpeed(percent: Int): Boolean {
        val characteristic = fanCharacteristic ?: run {
            logMissingCharacteristic("cambiar velocidad del ventilador", CoolerBleConstants.FAN_SPEED_CHARACTERISTIC_UUID.toString())
            return false
        }
        val raw = rawFanSpeedFor(percent)
        return enqueueOp(
            WriteCharacteristicOp(characteristic, byteArrayOf(raw.toByte()), "fan speed $percent%")
        )
    }

    /** Velocidad equivalente tras aplicar el límite y los niveles informados por el 8 Pro. */
    fun normalizedFanSpeedPercent(percent: Int): Int =
        fanSpeedPercentage(rawFanSpeedFor(percent))

    fun fanSpeedRawValue(percent: Int): Int = rawFanSpeedFor(percent)

    private fun fanSpeedPercentage(raw: Int): Int =
        if (connectedCoolerDevice?.deviceType == CoolerDeviceType.JACKET_8_PRO) {
            Cooler8ProFanSpeedCodec.percentage(raw)
        } else {
            CoolerBleConstants.rawToPercentage(raw)
        }

    private fun rawFanSpeedFor(percent: Int): Int =
        if (connectedCoolerDevice?.deviceType == CoolerDeviceType.JACKET_8_PRO) {
            Cooler8ProFanSpeedCodec.rawForPercentage(percent, _fanLimitLevel.value)
        } else {
            CoolerBleConstants.percentageToRaw(percent)
        }

    /** Identifica el modelo sin registrar direcciones MAC en los diagnósticos. */
    private fun diagnosticModel(): String =
        connectedCoolerDevice?.deviceType?.deviceName
            ?: scanTargetType?.deviceName
            ?: "modelo no identificado"

    private fun logMissingCharacteristic(operation: String, uuid: String) {
        Log.w(
            TAG,
            "BLE [${diagnosticModel()}]: no se pudo $operation; falta la característica $uuid " +
                "(GATT=${if (bluetoothGatt == null) "desconectado" else "conectado"})",
        )
        BleDiagnosticLog.record(
            "Característica GATT ausente",
            "No se pudo $operation; UUID=$uuid; GATT=${if (bluetoothGatt == null) "desconectado" else "conectado"}",
            BleDiagnosticLog.Level.WARNING
        )
    }

    private fun logInvalidPayload(characteristic: BluetoothGattCharacteristic, data: ByteArray) {
        Log.w(
            TAG,
            "BLE [${diagnosticModel()}]: payload no válido en ${characteristic.uuid} (${data.size} bytes)",
        )
        BleDiagnosticLog.record(
            "Payload BLE no válido",
            "característica=${characteristic.uuid}, bytes recibidos=${data.size}",
            BleDiagnosticLog.Level.WARNING
        )
    }

    private fun recordScanSummary(reason: String) {
        val results = synchronized(scanStatsLock) {
            scanResultCount.also { scanResultCount = 0 }
        }
        BleDiagnosticLog.record(
            "Escaneo BLE finalizado",
            "motivo=$reason; resultados de escaneo recibidos=$results"
        )
    }

    /** Lee el estado del interruptor de enfriamiento común a los coolers. */
    fun readCoolingSwitch(): Boolean {
        val characteristic = coolingSwitchCharacteristic ?: run {
            logMissingCharacteristic("leer el interruptor de enfriamiento", "00001011-0000-1000-8000-00805f9b34fb")
            return false
        }
        return enqueueOp(ReadCharacteristicOp(characteristic, "leer interruptor de enfriamiento"))
    }

    /** Cambia el interruptor de enfriamiento con los bytes oficiales 0x02/0x03. */
    fun setCoolingEnabled(enabled: Boolean): Boolean {
        val characteristic = coolingSwitchCharacteristic ?: run {
            logMissingCharacteristic("cambiar el interruptor de enfriamiento", "00001011-0000-1000-8000-00805f9b34fb")
            return false
        }
        val enqueued = enqueueOp(
            WriteCharacteristicOp(
                characteristic,
                byteArrayOf(CoolerCoolingSwitchCodec.command(enabled)),
                "interruptor de enfriamiento ${if (enabled) "on" else "off"}",
            ),
        )
        if (enqueued) _coolingEnabled.value = enabled
        return enqueued
    }

    /** Escribe un comando RGB [efecto][R][G][B]. Devuelve true si se encoló. */
    fun setRGBLight(effect: LightEffect, red: Int = 0, green: Int = 0, blue: Int = 0): Boolean {
        val characteristic = lightCharacteristic ?: run {
            logMissingCharacteristic("cambiar RGB", CoolerBleConstants.LIGHT_CONTROL_UUID.toString())
            return false
        }
        val command = byteArrayOf(
            effect.code,
            red.toByte(),
            green.toByte(),
            blue.toByte()
        )
        return enqueueOp(
            WriteCharacteristicOp(characteristic, command, "RGB ${effect.name}")
        )
    }

    /**
     * Escribe el comando de modo automático (0x00 según la app oficial).
     * Devuelve true si se encoló.
     */
    fun setAutoMode(command: Byte = CoolerBleConstants.AUTO_MODE_COMMAND): Boolean {
        val characteristic = autoModeCharacteristic ?: run {
            logMissingCharacteristic("cambiar el modo automático", CoolerBleConstants.AUTO_MODE_CONTROL_UUID.toString())
            return false
        }
        return enqueueOp(
            WriteCharacteristicOp(characteristic, byteArrayOf(command), "auto mode 0x%02x".format(command))
        )
    }

    /** Lee la configuración de alertas exclusiva del Heat Sink 8 Pro por 0x101F. */
    fun readTemperatureWarning(): Boolean {
        if (connectedCoolerDevice?.deviceType != CoolerDeviceType.JACKET_8_PRO) return false
        val characteristic = temperatureWarningCharacteristic ?: run {
            logMissingCharacteristic("leer protección térmica del Heat Sink 8 Pro", "0000101f-0000-1000-8000-00805f9b34fb")
            return false
        }
        return enqueueOp(ReadCharacteristicOp(characteristic, "leer alertas temperatura 8 Pro"))
    }

    /** Escribe la configuración de protección del Heat Sink 8 Pro por 0x101F. */
    fun writeTemperatureWarning(config: CoolerTemperatureWarning): Boolean {
        if (connectedCoolerDevice?.deviceType != CoolerDeviceType.JACKET_8_PRO) return false
        val characteristic = temperatureWarningCharacteristic ?: run {
            logMissingCharacteristic("configurar protección térmica del Heat Sink 8 Pro", "0000101f-0000-1000-8000-00805f9b34fb")
            return false
        }
        val enqueued = enqueueOp(
            WriteCharacteristicOp(
                characteristic,
                CoolerTemperatureWarningCodec.encodeConfiguration(config),
                "configurar alertas temperatura 8 Pro",
            ),
        )
        if (enqueued) _temperatureWarning.value = config
        return enqueued
    }

    /** Lee el modo de overclock del Heat Sink 8 Pro mediante 0x1017. */
    fun readOverclockingMode(): Boolean {
        if (connectedCoolerDevice?.deviceType?.supportsOverclocking != true) return false
        val characteristic = overclockingCharacteristic ?: run {
            logMissingCharacteristic("leer overclock", "00001017-0000-1000-8000-00805f9b34fb")
            return false
        }
        return enqueueOp(ReadCharacteristicOp(characteristic, "leer overclock 8 Pro"))
    }

    /** Escribe el modo de overclock según los bytes oficiales 0x01/0x00. */
    fun setOverclockingMode(enabled: Boolean): Boolean {
        if (connectedCoolerDevice?.deviceType?.supportsOverclocking != true) return false
        val characteristic = overclockingCharacteristic ?: run {
            logMissingCharacteristic("cambiar overclock", "00001017-0000-1000-8000-00805f9b34fb")
            return false
        }
        val enqueued = enqueueOp(
            WriteCharacteristicOp(
                characteristic,
                byteArrayOf(CoolerOverclockingCodec.command(enabled)),
                "overclock 8 Pro ${if (enabled) "on" else "off"}",
            ),
        )
        if (enqueued) _overclockingEnabled.value = enabled
        return enqueued
    }

    /** Encola una operación en la cola FIFO del GATT. Devuelve false si no hay conexión. */
    private fun enqueueOp(op: GattOp): Boolean {
        val gatt = bluetoothGatt ?: run {
            Log.w(TAG, "BLE [${diagnosticModel()}]: operación no encolada sin conexión GATT (${op.label})")
            BleDiagnosticLog.recordFailure(
                "Operación GATT",
                "${op.label} no se pudo encolar porque no hay conexión GATT"
            )
            return false
        }
        if (appContext?.let { BlePermissionManager.hasBluetoothConnectPermission(it) } != true) {
            Log.w(TAG, "BLE [${diagnosticModel()}]: falta BLUETOOTH_CONNECT para ${op.label}")
            BleDiagnosticLog.recordFailure(
                "Permisos Bluetooth",
                "Falta BLUETOOTH_CONNECT para ${op.label}"
            )
            return false
        }
        synchronized(opQueueLock) {
            opQueue.addLast(op)
            Log.d(TAG, "Op encolada: ${op.label} (pendientes=${opQueue.size})")
        }
        pumpOpQueue()
        return true
    }

    private fun pumpOpQueue() {
        val gatt = bluetoothGatt ?: return
        val op: GattOp? = synchronized(opQueueLock) {
            if (opInProgress) return
            val next = opQueue.firstOrNull()
            if (next != null) {
                opInProgress = true
            }
            next
        }
        if (op == null) return

        val ok = try {
            op.execute(gatt)
        } catch (e: android.os.DeadObjectException) {
            Log.e(TAG, "BLE [${diagnosticModel()}]: DeadObjectException en ${op.label}", e)
            // La op actual se descarta; el estado se limpia en handleDeadObjectException()
            handleDeadObjectException()
            false
        } catch (e: SecurityException) {
            Log.e(TAG, "BLE [${diagnosticModel()}]: SecurityException en ${op.label}: ${e.message}", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "BLE [${diagnosticModel()}]: error en op GATT ${op.label}: ${e.message}", e)
            false
        }

        if (!ok) {
            Log.w(TAG, "BLE [${diagnosticModel()}]: op GATT descartada o fallida: ${op.label} (avanzando cola)")
            BleDiagnosticLog.recordFailure(
                "Operación GATT",
                "${op.label} no pudo iniciarse o fue descartada"
            )
            if (op is WriteCharacteristicOp) {
                _events.tryEmit(
                    BleEvent.CharacteristicWriteFailed(op.characteristic.uuid, BluetoothGatt.GATT_FAILURE)
                )
            }
            completeOp { it === op }
        } else {
            // Respaldo: si el callback no llega, avanzar igualmente
            opTimeoutJob?.cancel()
            opTimeoutJob = scope.launch {
                delay(OP_TIMEOUT_MS)
                if (opInProgress) {
                    Log.w(TAG, "BLE [${diagnosticModel()}]: timeout de op GATT (${op.label}); se fuerza avance")
                    BleDiagnosticLog.recordFailure(
                        "Timeout de operación GATT",
                        "${op.label} no recibió callback en ${OP_TIMEOUT_MS / 1000} segundos"
                    )
                    if (op is WriteCharacteristicOp) {
                        _events.tryEmit(
                            BleEvent.CharacteristicWriteFailed(op.characteristic.uuid, BluetoothGatt.GATT_FAILURE)
                        )
                        val timedOutCurrentOp = synchronized(opQueueLock) {
                            opInProgress && opQueue.firstOrNull() === op
                        }
                        if (timedOutCurrentOp && bluetoothGatt === gatt) {
                            // Un callback tardío de esta instancia no se puede distinguir
                            // de otra escritura sobre la misma característica. Reciclar el
                            // GATT evita que complete por error la siguiente operación.
                            closeGattInternal()
                            _state.value = ConnectionState.DISCONNECTED
                            scheduleReconnect()
                        }
                    } else {
                        completeOp { it === op }
                    }
                }
            }
        }
    }

    /**
     * Avanza la cola solo si el callback corresponde a la operación en vuelo.
     * Un callback tardío (después de que el timeout de OP_TIMEOUT_MS ya avanzó la
     * cola) no debe hacer pop de la siguiente operación: eso despacharía dos GATT
     * simultáneos y rompería el invariant "una op a la vez" del enlace degradado.
     */
    private fun completeOp(completedBy: (GattOp) -> Boolean) {
        val advanced = synchronized(opQueueLock) {
            val head = opQueue.firstOrNull()
            if (opInProgress && head != null && completedBy(head)) {
                opQueue.removeFirst()
                opInProgress = false
                true
            } else {
                false
            }
        }
        if (advanced) {
            opTimeoutJob?.cancel()
            pumpOpQueue()
        } else {
            Log.d(TAG, "Callback GATT de una op no en vuelo (tardío o duplicado): ignorado")
        }
    }

    private fun drainOpQueue() {
        synchronized(opQueueLock) {
            opQueue.clear()
            opInProgress = false
        }
        opTimeoutJob?.cancel()
    }

    /** Aplica una configuración RGB pendiente una vez conectado (uso interno de CoolerService). */
    fun applyPendingRGB(config: RGBConfig) {
        scope.launch {
            delay(1000)
            setRGBLight(config.effect, config.red, config.green, config.blue)
        }
    }

    /** Lee la velocidad actual del ventilador. La respuesta llega como evento FanSpeedChanged. */
    fun readFanSpeed(): Boolean {
        val characteristic = fanCharacteristic ?: run {
            logMissingCharacteristic("leer velocidad del ventilador", CoolerBleConstants.FAN_SPEED_CHARACTERISTIC_UUID.toString())
            return false
        }
        return enqueueOp(ReadCharacteristicOp(characteristic, "leer fan speed"))
    }

    // ------------------------------------------------ callbacks GATT

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                android.bluetooth.BluetoothProfile.STATE_CONNECTING -> {
                    BleDiagnosticLog.record(
                        "Enlace GATT",
                        "Android inició el establecimiento de la conexión"
                    )
                }
                android.bluetooth.BluetoothProfile.STATE_CONNECTED -> {
                    connectionDiagnosticTimeoutJob?.cancel()
                    connectionDiagnosticTimeoutJob = null
                    reconnectJob?.cancel()
                    reconnectJob = null
                    discoveryTimeoutReconnectPending = false
                    isConnected = true
                    reconnectAttempts = 0
                    reconnectBackoffMs = 2000L
                    _state.value = ConnectionState.CONNECTED
                    Log.d(TAG, "Conectado a ${connectedCoolerDevice?.address}")
                    BleDiagnosticLog.record(
                        "Enlace GATT establecido",
                        "Android confirmó la conexión; se inicia el descubrimiento de servicios"
                    )
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        Log.w(TAG, "BLE [${diagnosticModel()}]: callback CONNECTED con status=$status")
                        BleDiagnosticLog.record(
                            "Enlace GATT",
                            "Android informó conexión con status=$status",
                            BleDiagnosticLog.Level.WARNING
                        )
                    }
                    try {
                        @SuppressLint("MissingPermission")
                        if (appContext?.let { BlePermissionManager.hasBluetoothConnectPermission(it) } == true) {
                            // Sin bonding: el cooler funciona sin emparejamiento (como la app oficial)
                            val started = gatt.discoverServices()
                            if (!started) {
                                Log.w(TAG, "BLE [${diagnosticModel()}]: Android rechazó iniciar discovery de servicios")
                                BleDiagnosticLog.recordFailure(
                                    "Descubrimiento de servicios",
                                    "Android rechazó la solicitud discoverServices"
                                )
                            }
                        } else {
                            BleDiagnosticLog.recordFailure(
                                "Permisos Bluetooth",
                                "No se inició el descubrimiento de servicios porque falta el permiso de conexión"
                            )
                        }
                    } catch (e: SecurityException) {
                        Log.e(TAG, "BLE [${diagnosticModel()}]: SecurityException iniciando discovery: ${e.message}", e)
                        BleDiagnosticLog.recordFailure(
                            "Descubrimiento de servicios",
                            "Android denegó discoverServices por permiso (${e.javaClass.simpleName})"
                        )
                    }
                    scheduleDiscoveryTimeout(gatt)
                }
                android.bluetooth.BluetoothProfile.STATE_DISCONNECTED -> {
                    connectionDiagnosticTimeoutJob?.cancel()
                    connectionDiagnosticTimeoutJob = null
                    val wasIntentional = status == BluetoothGatt.GATT_SUCCESS
                    // El watchdog ya cerró el GATT, avisó y programó la reconexión.
                    // Repetirlo aquí agotaba el backoff el doble de rápido y emitía un
                    // segundo Disconnected con willReconnect=false (p. ej. status 22).
                    val watchdogHandled = discoveryTimeoutReconnectPending
                    discoveryTimeoutReconnectPending = false
                    if (!watchdogHandled) {
                        if (wasIntentional) {
                            Log.d(TAG, "Desconexión intencional (status=$status)")
                            BleDiagnosticLog.record("Enlace GATT cerrado", "Desconexión intencional confirmada")
                        } else {
                            Log.w(TAG, "BLE [${diagnosticModel()}]: desconexión inesperada (status=$status, watchdog=$watchdogHandled)")
                            BleDiagnosticLog.recordFailure(
                                "Desconexión GATT",
                                "El enlace se desconectó con status=$status"
                            )
                        }
                    }
                    clearCharacteristics()
                    isConnected = false
                    _state.value = ConnectionState.DISCONNECTED
                    bluetoothGatt = null
                    connectedCoolerDevice = null
                    if (!watchdogHandled) {
                        _events.tryEmit(BleEvent.Disconnected(status, willReconnect = !wasIntentional))
                        if (suppressReconnectOnce) {
                            suppressReconnectOnce = false
                            Log.d(TAG, "Reconexión suprimida: límite diario de DeadObject")
                        } else if (!wasIntentional) {
                            scheduleReconnect()
                        }
                    }
                }
                android.bluetooth.BluetoothProfile.STATE_DISCONNECTING -> {
                    BleDiagnosticLog.record(
                        "Enlace GATT",
                        "Android inició la desconexión; status=$status",
                        BleDiagnosticLog.Level.WARNING
                    )
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            discoveryTimeoutJob?.cancel()
            discoveryTimeoutJob = null
            if (discoveryTimedOutFlag) {
                Log.w(TAG, "onServicesDiscovered ignorado - discovery con timeout ya gestionado")
                BleDiagnosticLog.record(
                    "Descubrimiento de servicios",
                    "Se ignoró un callback tardío después del timeout"
                )
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "BLE [${diagnosticModel()}]: discovery de servicios falló (status=$status)")
                BleDiagnosticLog.recordFailure(
                    "Descubrimiento de servicios",
                    "Android devolvió status=$status"
                )
                _events.tryEmit(BleEvent.ConnectionFailed("Error descubriendo servicios ($status)"))
                // Sin reintento el modo auto queda desconectado para siempre hasta
                // que el usuario lo apague y lo vuelva a encender.
                closeGattInternal()
                _state.value = ConnectionState.DISCONNECTED
                scheduleReconnect()
                return
            }
            val services = gatt.services ?: emptyList()
            if (services.isEmpty() && discoveryRetryCount < maxDiscoveryRetries) {
                discoveryRetryCount++
                scheduleDiscoveryTimeout(gatt)
                BleDiagnosticLog.record(
                    "Descubrimiento de servicios",
                    "La respuesta llegó vacía; reintento $discoveryRetryCount/$maxDiscoveryRetries",
                    BleDiagnosticLog.Level.WARNING
                )
                _events.tryEmit(BleEvent.DiscoveryRetry(discoveryRetryCount, maxDiscoveryRetries))
                scope.launch {
                    delay(1500L)
                    if (!isConnected) return@launch
                    try {
                        @SuppressLint("MissingPermission")
                        if (appContext?.let { BlePermissionManager.hasBluetoothConnectPermission(it) } == true) {
                            val started = gatt.discoverServices()
                            BleDiagnosticLog.record(
                                "Reintento de descubrimiento",
                                "Android ${if (started) "aceptó" else "rechazó"} discoverServices",
                                if (started) BleDiagnosticLog.Level.INFO else BleDiagnosticLog.Level.WARNING
                            )
                            if (!started) {
                                Log.w(TAG, "BLE [${diagnosticModel()}]: Android rechazó reintentar discovery")
                                BleDiagnosticLog.recordFailure(
                                    "Descubrimiento de servicios",
                                    "Android rechazó un reintento discoverServices"
                                )
                                if (discoveryRetryCount >= maxDiscoveryRetries) {
                                    discoveryTimeoutJob?.cancel()
                                    discoveryTimeoutJob = null
                                    closeGattInternal()
                                    _state.value = ConnectionState.DISCONNECTED
                                    _events.tryEmit(BleEvent.ConnectionFailed("Error descubriendo servicios"))
                                    scheduleReconnect()
                                } else {
                                    scheduleDiscoveryTimeout(gatt)
                                }
                            }
                        } else {
                            BleDiagnosticLog.recordFailure(
                                "Permisos Bluetooth",
                                "Se canceló el reintento de descubrimiento por falta del permiso de conexión"
                            )
                            scheduleDiscoveryTimeout(gatt)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "BLE [${diagnosticModel()}]: excepción reintentando discovery: ${e.message}", e)
                        BleDiagnosticLog.recordFailure(
                            "Descubrimiento de servicios",
                            "Excepción al reintentar discoverServices (${e.javaClass.simpleName})"
                        )
                        scheduleDiscoveryTimeout(gatt)
                    }
                }
                return
            }
            discoveryRetryCount = 0
            handleServicesDiscovered(gatt, services)
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (gatt !== bluetoothGatt) {
                Log.d(TAG, "Callback de escritura de un GATT cerrado; ignorado")
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "BLE [${diagnosticModel()}]: escritura fallida en ${characteristic.uuid} (status=$status)")
                BleDiagnosticLog.recordFailure(
                    "Escritura GATT",
                    "La característica ${characteristic.uuid} devolvió status=$status"
                )
                _events.tryEmit(BleEvent.CharacteristicWriteFailed(characteristic.uuid, status))
            } else {
                @Suppress("DEPRECATION")
                val data = characteristic.value
                val hex = data?.joinToString(" ") { "%02x".format(it) } ?: ""
                Log.d(TAG, "writeCharacteristic OK: ${characteristic.uuid} [$hex]")
            }
            completeOp { it.completedByWrite(characteristic) }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "BLE [${diagnosticModel()}]: escritura de descriptor ${descriptor.uuid} fallida (status=$status)")
                BleDiagnosticLog.recordFailure(
                    "Descriptor GATT",
                    "El descriptor ${descriptor.uuid} devolvió status=$status"
                )
            } else {
                Log.d(TAG, "writeDescriptor OK: ${descriptor.uuid}")
            }
            completeOp { it.completedByDescriptorWrite(descriptor) }
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (gatt !== bluetoothGatt) {
                Log.d(TAG, "Callback de lectura de un GATT cerrado; ignorado")
                return
            }
            completeOp { it.completedByValue(characteristic) }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                handleCharacteristicValue(characteristic)
            } else {
                Log.w(TAG, "BLE [${diagnosticModel()}]: lectura fallida en ${characteristic.uuid} (status=$status)")
                BleDiagnosticLog.recordFailure(
                    "Lectura GATT",
                    "La característica ${characteristic.uuid} devolvió status=$status"
                )
            }
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            handleCharacteristicValue(characteristic)
            // Una notificación temprana en la característica leída satisface la
            // lectura pendiente (algunos stacks entregan así la respuesta).
            completeOp { it.completedByValue(characteristic) }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            @Suppress("DEPRECATION")
            characteristic.value = value
            handleCharacteristicValue(characteristic)
        }
    }

    private fun scheduleDiscoveryTimeout(gatt: BluetoothGatt) {
        discoveryTimeoutJob?.cancel()
        discoveryTimeoutJob = scope.launch {
            delay(if (discoveryRetryCount > 0) DISCOVERY_RETRY_TIMEOUT_MS else DISCOVERY_TIMEOUT_MS)
            if (!isConnected || fanCharacteristic != null) return@launch
            discoveryTimedOutFlag = true
            discoveryTimeoutReconnectPending = true
            Log.w(TAG, "BLE [${diagnosticModel()}]: timeout de discovery de servicios (${DISCOVERY_TIMEOUT_MS} ms)")
            BleDiagnosticLog.recordFailure(
                "Descubrimiento de servicios agotado",
                "No hubo una respuesta válida en ${if (discoveryRetryCount > 0) DISCOVERY_RETRY_TIMEOUT_MS else DISCOVERY_TIMEOUT_MS} segundos"
            )
            try {
                @Suppress("DEPRECATION")
                BleConnectionHelper.safeCloseGatt(gatt, TAG)
            } catch (e: Exception) {
                Log.w(TAG, "BLE [${diagnosticModel()}]: error cerrando GATT tras timeout: ${e.message}", e)
            }
            bluetoothGatt = null
            isConnected = false
            _state.value = ConnectionState.DISCONNECTED
            _events.tryEmit(BleEvent.Disconnected(-1, willReconnect = true))
            _events.tryEmit(BleEvent.ConnectionFailed("El cooler no responde al conectar"))
            scheduleReconnect()
        }
    }

    private fun handleServicesDiscovered(gatt: BluetoothGatt, services: List<BluetoothGattService>) {
        Log.d(TAG, "Servicios descubiertos: ${services.size}")
        val serviceSummary = services.joinToString(", ") { service ->
            "${service.uuid}[${service.characteristics.size} características]"
        }.take(1_500)
        BleDiagnosticLog.record(
            "Servicios GATT recibidos",
            "cantidad=${services.size}; ${serviceSummary.ifBlank { "sin servicios" }}"
        )
        services.forEach { service ->
            Log.d(TAG, "Servicio: ${service.uuid}")
            service.characteristics.forEach { c -> Log.d(TAG, "    -> ${c.uuid}") }
        }

        val fanService = gatt.getService(CoolerBleConstants.FAN_SERVICE_UUID)
        if (fanService != null) {
            coolingSwitchCharacteristic = fanService.getCharacteristic(
                UUID.fromString("00001011-0000-1000-8000-00805f9b34fb"),
            )
            fanCharacteristic = fanService.getCharacteristic(CoolerBleConstants.FAN_SPEED_CHARACTERISTIC_UUID)
            lightCharacteristic = fanService.getCharacteristic(CoolerBleConstants.LIGHT_CONTROL_UUID)
            autoModeCharacteristic = fanService.getCharacteristic(CoolerBleConstants.AUTO_MODE_CONTROL_UUID)
            temperatureCharacteristic = fanService.getCharacteristic(CoolerBleConstants.TEMPERATURE_NOTIFICATION_UUID)
            if (connectedCoolerDevice?.deviceType == CoolerDeviceType.JACKET_8_PRO) {
                coolerTemperatureCharacteristic = fanService.getCharacteristic(
                    UUID.fromString("00001014-0000-1000-8000-00805f9b34fb"),
                )
                reportedFanSpeedCharacteristic = fanService.getCharacteristic(
                    UUID.fromString("0000101c-0000-1000-8000-00805f9b34fb"),
                )
                legacyFanRpmCharacteristic = fanService.getCharacteristic(
                    UUID.fromString("00001019-0000-1000-8000-00805f9b34fb"),
                )
                fanPowerCharacteristic = fanService.getCharacteristic(
                    UUID.fromString("0000101d-0000-1000-8000-00805f9b34fb"),
                )
                legacyFanPowerCharacteristic = fanService.getCharacteristic(
                    UUID.fromString("0000101a-0000-1000-8000-00805f9b34fb"),
                )
                temperatureWarningCharacteristic = fanService.getCharacteristic(
                    UUID.fromString("0000101f-0000-1000-8000-00805f9b34fb"),
                )
            }
            if (connectedCoolerDevice?.deviceType?.supportsOverclocking == true) {
                overclockingCharacteristic = fanService.getCharacteristic(
                    UUID.fromString("00001017-0000-1000-8000-00805f9b34fb"),
                )
            }
        } else {
            // Fallback: buscar en todos los servicios
            Log.w(TAG, "BLE [${diagnosticModel()}]: servicio fan ${CoolerBleConstants.FAN_SERVICE_UUID} ausente; buscando características en todos los servicios")
            for (service in services) {
                service.getCharacteristic(UUID.fromString("00001011-0000-1000-8000-00805f9b34fb"))?.let {
                    coolingSwitchCharacteristic = it
                }
                service.getCharacteristic(CoolerBleConstants.FAN_SPEED_CHARACTERISTIC_UUID)?.let {
                    fanCharacteristic = it
                }
                service.getCharacteristic(CoolerBleConstants.LIGHT_CONTROL_UUID)?.let {
                    lightCharacteristic = it
                }
                service.getCharacteristic(CoolerBleConstants.AUTO_MODE_CONTROL_UUID)?.let {
                    autoModeCharacteristic = it
                }
                service.getCharacteristic(CoolerBleConstants.TEMPERATURE_NOTIFICATION_UUID)?.let {
                    temperatureCharacteristic = it
                }
                if (connectedCoolerDevice?.deviceType == CoolerDeviceType.JACKET_8_PRO) {
                    service.getCharacteristic(UUID.fromString("00001014-0000-1000-8000-00805f9b34fb"))?.let {
                        coolerTemperatureCharacteristic = it
                    }
                    service.getCharacteristic(UUID.fromString("0000101c-0000-1000-8000-00805f9b34fb"))?.let {
                        reportedFanSpeedCharacteristic = it
                    }
                    service.getCharacteristic(UUID.fromString("00001019-0000-1000-8000-00805f9b34fb"))?.let {
                        legacyFanRpmCharacteristic = it
                    }
                    service.getCharacteristic(UUID.fromString("0000101d-0000-1000-8000-00805f9b34fb"))?.let {
                        fanPowerCharacteristic = it
                    }
                    service.getCharacteristic(UUID.fromString("0000101a-0000-1000-8000-00805f9b34fb"))?.let {
                        legacyFanPowerCharacteristic = it
                    }
                    service.getCharacteristic(UUID.fromString("0000101f-0000-1000-8000-00805f9b34fb"))?.let {
                        temperatureWarningCharacteristic = it
                    }
                }
                if (connectedCoolerDevice?.deviceType?.supportsOverclocking == true) {
                    service.getCharacteristic(UUID.fromString("00001017-0000-1000-8000-00805f9b34fb"))?.let {
                        overclockingCharacteristic = it
                    }
                }
                if (fanCharacteristic != null && lightCharacteristic != null) break
            }
        }

        if (fanCharacteristic == null) {
            Log.e(
                TAG,
                "BLE [${diagnosticModel()}]: falta característica obligatoria de ventilador " +
                    "${CoolerBleConstants.FAN_SPEED_CHARACTERISTIC_UUID}; servicios=${services.map { it.uuid }}"
            )
            BleDiagnosticLog.recordFailure(
                "Servicio del cooler no reconocido",
                "No se encontró la característica de velocidad; servicios recibidos: ${serviceSummary.ifBlank { "ninguno" }}"
            )
            _events.tryEmit(BleEvent.ConnectionFailed("El cooler no expuso el servicio del ventilador"))
            closeGattInternal()
            _state.value = ConnectionState.DISCONNECTED
            // Mismo motivo que en onServicesDiscovered: sin reintento el motor
            // se queda muerto y el modo auto deja de supervisar el cooler.
            scheduleReconnect()
            return
        }

        val model = connectedCoolerDevice?.deviceType
        if (coolingSwitchCharacteristic == null) {
            logMissingCharacteristic("inicializar interruptor de enfriamiento", "00001011-0000-1000-8000-00805f9b34fb")
        }
        if (lightCharacteristic == null) {
            logMissingCharacteristic("inicializar control RGB", CoolerBleConstants.LIGHT_CONTROL_UUID.toString())
        }
        if (autoModeCharacteristic == null) {
            logMissingCharacteristic("inicializar modo automático", CoolerBleConstants.AUTO_MODE_CONTROL_UUID.toString())
        }
        if (model?.supportsOverclocking == true && overclockingCharacteristic == null) {
            logMissingCharacteristic("inicializar overclock", "00001017-0000-1000-8000-00805f9b34fb")
        }
        if (model == CoolerDeviceType.JACKET_8_PRO) {
            if (coolerTemperatureCharacteristic == null) {
                logMissingCharacteristic("inicializar temperatura del Heat Sink 8 Pro", "00001014-0000-1000-8000-00805f9b34fb")
            }
            if (temperatureCharacteristic == null) {
                logMissingCharacteristic("inicializar canal de estado del Heat Sink 8 Pro", "00001015-0000-1000-8000-00805f9b34fb")
            }
            if (temperatureWarningCharacteristic == null) {
                logMissingCharacteristic("inicializar protección térmica del Heat Sink 8 Pro", "0000101f-0000-1000-8000-00805f9b34fb")
            }
            if (reportedFanSpeedCharacteristic == null && legacyFanRpmCharacteristic == null) {
                logMissingCharacteristic("inicializar lectura de RPM del Heat Sink 8 Pro", "0000101c/00001019")
            }
            if (fanPowerCharacteristic == null && legacyFanPowerCharacteristic == null) {
                logMissingCharacteristic("inicializar lectura de potencia del Heat Sink 8 Pro", "0000101d/0000101a")
            }
        }

        Log.i(TAG, "═══════════════════════════════════════════════")
        connectedCoolerDevice?.let { device ->
            Log.i(TAG, "PERFIL ACTIVO: ${device.deviceType.deviceName}")
            Log.i(TAG, "  Generación: ${device.deviceType.generation}")
            Log.i(TAG, "  Manufacturer subTypes: ${device.deviceType.manufacturerSubTypes}")
            Log.i(TAG, "  Señal: ${device.signalQuality}% (${device.rssi} dBm)")
        }
        Log.i(TAG, "═══════════════════════════════════════════════")

        // Habilitar notificaciones con escritura CCCD (esto es lo que faltaba:
        // setCharacteristicNotification NO suscribe en el periférico).
        // Los CCCDs y la lectura inicial se encolan: la cola FIFO garantiza
        // una operación GATT a la vez sin necesidad de delays artificiales.
        enableNotifications(gatt, temperatureCharacteristic)
        enableNotifications(gatt, fanCharacteristic)
        coolingSwitchCharacteristic?.let {
            enqueueOp(ReadCharacteristicOp(it, "leer interruptor de enfriamiento inicial"))
        }
        enqueueOp(ReadCharacteristicOp(fanCharacteristic!!, "leer fan speed inicial"))
        reportedFanSpeedCharacteristic?.let {
            enqueueOp(ReadCharacteristicOp(it, "leer velocidad reportada 8 Pro"))
        }
        legacyFanRpmCharacteristic?.let {
            enqueueOp(ReadCharacteristicOp(it, "leer RPM 8 Pro"))
        }
        legacyFanPowerCharacteristic?.let {
            enqueueOp(ReadCharacteristicOp(it, "leer potencia de ventilador 8 Pro"))
        }
        fanPowerCharacteristic?.let {
            enqueueOp(ReadCharacteristicOp(it, "leer potencia actualizada 8 Pro"))
        }
        coolerTemperatureCharacteristic?.let {
            enqueueOp(ReadCharacteristicOp(it, "leer temperatura reportada 8 Pro"))
        }
        connectedCoolerDevice?.let { device ->
            _events.tryEmit(BleEvent.Connected(device))
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifications(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic?) {
        if (characteristic == null) return
        try {
            val ok = gatt.setCharacteristicNotification(characteristic, true)
            Log.d(TAG, "Notificaciones activadas en ${characteristic.uuid}: $ok")
            BleDiagnosticLog.record(
                "Notificaciones GATT",
                "configuración local para ${characteristic.uuid}: ${if (ok) "correcta" else "rechazada"}",
                if (ok) BleDiagnosticLog.Level.INFO else BleDiagnosticLog.Level.WARNING
            )
            if (!ok) {
                Log.w(TAG, "BLE [${diagnosticModel()}]: Android rechazó activar notificaciones en ${characteristic.uuid}")
            }
            val cccd = characteristic.getDescriptor(UUID.fromString(CCCD_UUID))
            if (cccd != null) {
                // La escritura del CCCD entra en la cola FIFO (respeta el op en vuelo)
                enqueueOp(
                    WriteDescriptorOp(
                        cccd,
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
                        "CCCD ${characteristic.uuid}"
                    )
                )
            } else {
                Log.w(TAG, "BLE [${diagnosticModel()}]: CCCD ausente en ${characteristic.uuid}; no se podrán recibir notificaciones")
                BleDiagnosticLog.record(
                    "Notificaciones GATT",
                    "No se encontró el CCCD en ${characteristic.uuid}",
                    BleDiagnosticLog.Level.WARNING
                )
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "BLE [${diagnosticModel()}]: SecurityException habilitando notificaciones: ${e.message}", e)
            BleDiagnosticLog.recordFailure(
                "Notificaciones GATT",
                "Android denegó la configuración (${e.javaClass.simpleName})"
            )
        } catch (e: Exception) {
            Log.e(TAG, "BLE [${diagnosticModel()}]: error habilitando notificaciones: ${e.message}", e)
            BleDiagnosticLog.recordFailure(
                "Notificaciones GATT",
                "Falló la configuración (${e.javaClass.simpleName})"
            )
        }
    }

    private fun handleCharacteristicValue(characteristic: BluetoothGattCharacteristic) {
        @Suppress("DEPRECATION")
        val data = characteristic.value ?: byteArrayOf()
        if (data.isEmpty()) {
            logInvalidPayload(characteristic, data)
            return
        }
        when (characteristic.uuid) {
            UUID.fromString("00001011-0000-1000-8000-00805f9b34fb") -> {
                val decoded = CoolerCoolingSwitchCodec.decode(data)
                if (decoded == null) logInvalidPayload(characteristic, data) else _coolingEnabled.value = decoded
            }
            UUID.fromString("00001014-0000-1000-8000-00805f9b34fb") -> {
                if (connectedCoolerDevice?.deviceType == CoolerDeviceType.JACKET_8_PRO) {
                    _coolerTemperatureCelsius.value = Cooler8ProStatusCodec.temperatureCelsius(data[0])
                }
            }
            UUID.fromString("00001017-0000-1000-8000-00805f9b34fb") -> {
                if (connectedCoolerDevice?.deviceType?.supportsOverclocking == true) {
                    val decoded = CoolerOverclockingCodec.decode(data)
                    if (decoded == null) logInvalidPayload(characteristic, data) else _overclockingEnabled.value = decoded
                }
            }
            UUID.fromString("0000101f-0000-1000-8000-00805f9b34fb") -> {
                if (connectedCoolerDevice?.deviceType == CoolerDeviceType.JACKET_8_PRO) {
                    val decoded = CoolerTemperatureWarningCodec.decode(data)
                    if (decoded == null) {
                        logInvalidPayload(characteristic, data)
                    } else {
                        _temperatureWarning.value = decoded
                        Log.d(TAG, "Configuración de alertas térmicas del Heat Sink 8 Pro recibida")
                    }
                }
            }
            CoolerBleConstants.FAN_SPEED_CHARACTERISTIC_UUID -> {
                emitFanSpeed(data)
            }
            UUID.fromString("0000101c-0000-1000-8000-00805f9b34fb") -> {
                if (connectedCoolerDevice?.deviceType == CoolerDeviceType.JACKET_8_PRO) {
                    val decoded = CoolerFanSpeedCodec.decodeRpm(data)
                    if (decoded == null) logInvalidPayload(characteristic, data) else _fanRpm.value = decoded
                }
            }
            UUID.fromString("00001019-0000-1000-8000-00805f9b34fb") -> {
                if (connectedCoolerDevice?.deviceType == CoolerDeviceType.JACKET_8_PRO) {
                    val decoded = CoolerFanSpeedCodec.decodeRpm(data)
                    if (decoded == null) logInvalidPayload(characteristic, data) else _fanRpm.value = decoded
                }
            }
            UUID.fromString("0000101a-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("0000101d-0000-1000-8000-00805f9b34fb"),
            -> {
                if (connectedCoolerDevice?.deviceType == CoolerDeviceType.JACKET_8_PRO) {
                    _fanPowerPercent.value = data[0].toInt() and 0xFF
                }
            }
            CoolerBleConstants.TEMPERATURE_NOTIFICATION_UUID -> {
                if (connectedCoolerDevice?.deviceType == CoolerDeviceType.JACKET_8_PRO) {
                    handleHeatSink8ProStatus(data)
                } else {
                    val raw = data[0].toInt() and 0xFF
                    _events.tryEmit(BleEvent.TemperatureRaw(raw))
                    Log.d(TAG, "Temperature raw: $raw")
                }
            }
            else -> {
                Log.d(TAG, "Notification en ${characteristic.uuid}: ${data.joinToString(" ") { "%02x".format(it) }}")
            }
        }
    }

    private fun emitFanSpeed(data: ByteArray) {
        val raw = CoolerFanSpeedCodec.decodeRaw(data) ?: run {
            Log.w(TAG, "BLE [${diagnosticModel()}]: payload de velocidad vacío en ${CoolerBleConstants.FAN_SPEED_CHARACTERISTIC_UUID}")
            BleDiagnosticLog.record(
                "Payload BLE no válido",
                "característica=${CoolerBleConstants.FAN_SPEED_CHARACTERISTIC_UUID}, bytes recibidos=${data.size}",
                BleDiagnosticLog.Level.WARNING
            )
            return
        }
        val percent = fanSpeedPercentage(raw)
        _fanSpeedPercent.value = percent
        _events.tryEmit(BleEvent.FanSpeedChanged(raw, percent))
        Log.d(TAG, "Fan speed: raw=$raw → $percent%")
    }

    private fun handleHeatSink8ProStatus(data: ByteArray) {
        val frame = Cooler8ProStatusCodec.decode(data) ?: run {
            Log.w(TAG, "BLE [${diagnosticModel()}]: frame 0x1015 no válido (${data.size} bytes)")
            BleDiagnosticLog.record(
                "Frame de estado BLE no válido",
                "característica=00001015-0000-1000-8000-00805f9b34fb, bytes recibidos=${data.size}",
                BleDiagnosticLog.Level.WARNING
            )
            return
        }
        when (frame.mode) {
            2 -> emitFanSpeed(byteArrayOf(frame.values[0]))
            4 -> _coolerTemperatureCelsius.value = Cooler8ProStatusCodec.temperatureCelsius(frame.values[0])
            5 -> _outputLoadStatus.value = frame.values[0].toInt() and 0xFF
            7 -> {
                val limit = Cooler8ProFanSpeedCodec.decodeLimit(frame.values)
                if (limit == null) {
                    Log.w(TAG, "BLE [${diagnosticModel()}]: límite de ventilador no válido en frame 0x1015 (modo 7, ${frame.values.size} bytes)")
                    BleDiagnosticLog.record(
                        "Frame de estado BLE no válido",
                        "modo=7, datos recibidos=${frame.values.size} bytes",
                        BleDiagnosticLog.Level.WARNING
                    )
                } else _fanLimitLevel.value = limit
            }
            8 -> {
                val rpm = CoolerFanSpeedCodec.decodeRpm(frame.values)
                if (rpm == null) {
                    Log.w(TAG, "BLE [${diagnosticModel()}]: RPM no válidas en frame 0x1015 (modo 8, ${frame.values.size} bytes)")
                    BleDiagnosticLog.record(
                        "Frame de estado BLE no válido",
                        "modo=8, datos recibidos=${frame.values.size} bytes",
                        BleDiagnosticLog.Level.WARNING
                    )
                } else _fanRpm.value = rpm
            }
            9 -> _fanPowerPercent.value = frame.values[0].toInt() and 0xFF
            10 -> {
                val event = Cooler8ProStatusCodec.warningEvent(frame.values)
                if (event == null) {
                    Log.w(TAG, "BLE [${diagnosticModel()}]: evento térmico no válido en frame 0x1015 (modo 10, ${frame.values.size} bytes)")
                    BleDiagnosticLog.record(
                        "Frame de estado BLE no válido",
                        "modo=10, datos recibidos=${frame.values.size} bytes",
                        BleDiagnosticLog.Level.WARNING
                    )
                } else _temperatureWarningEvent.value = event
            }
        }
        Log.d(TAG, "Estado 8 Pro recibido: modo=${frame.mode}")
    }

    // ------------------------------------------------ escaneo (callback)

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (isScanning) {
                synchronized(scanStatsLock) { scanResultCount++ }
            }
            val device = result.device
            val deviceName = result.scanRecord?.deviceName ?: try {
                device.name
            } catch (e: SecurityException) {
                BleDiagnosticLog.recordFailure(
                    "Escaneo BLE",
                    "Android denegó la lectura del nombre del dispositivo (${e.javaClass.simpleName})"
                )
                null
            }
            val rssi = result.rssi
            val scanRecord = result.scanRecord

            val targetMac = scanTargetMac
            if (targetMac != null && !device.address.equals(targetMac, ignoreCase = true)) {
                return
            }

            val advertisedService = scanRecord?.serviceUuids?.any { parcel ->
                parcel.uuid == CoolerBleConstants.ADVERTISING_SERVICE_UUID
            } == true
            val manufacturer = scanRecord?.getManufacturerSpecificData(
                CoolerBleConstants.MANUFACTURER_COMPANY_ID
            )
            val manufacturerSubtype = manufacturer
                ?.takeIf {
                    it.size >= 2 &&
                        (it[0].toInt() and 0xFF) == CoolerBleConstants.MANUFACTURER_MAIN_TYPE_FAN
                }
                ?.let { it[1].toInt() and 0xFF }
            val detectedType = CoolerDeviceType.fromScanRecord(scanRecord)
            val nameMatchedType = scanTargetType?.takeIf { it.matchesBleName(deviceName) }
            val candidateType = detectedType ?: nameMatchedType
            val nameMayIdentifyCooler = deviceName?.let { name ->
                listOf("redmagic", "red magic", "nubia", "magcooler", "heat sink", "rm ")
                    .any { name.contains(it, ignoreCase = true) }
            } == true
            if (candidateType != null || advertisedService || manufacturer != null || nameMayIdentifyCooler) {
                BleDiagnosticLog.recordCandidate(
                    name = deviceName,
                    model = candidateType?.deviceName,
                    rssi = rssi,
                    manufacturerSubtype = manufacturerSubtype,
                    hasCoolerService = advertisedService
                )
            }

            // Detección por protocolo real: service 00004a41 + manufacturer 2250
            // (mainType=5, subType=generación); nombre como arbitro final.
            val type = candidateType ?: return

            if (scanTargetType != null && type != scanTargetType) return

            // Conectar al primer cooler encontrado (comportamiento de la app original:
            // si la UI no pidió MAC concreta, acepta cualquier cooler válido)
            if (_state.value == ConnectionState.SCANNING) {
                Log.d(TAG, "Cooler encontrado: conectando a ${device.address}")
                BleDiagnosticLog.record(
                    "Cooler compatible encontrado",
                    "modelo=${type.deviceName}, RSSI=$rssi dBm, " +
                        "servicio anunciado=${if (advertisedService) "sí" else "no"}, " +
                        "subtipo fabricante=${manufacturerSubtype ?: "no disponible"}"
                )
                stopScan("cooler compatible encontrado")
                connect(device, type, rssi)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            _state.value = ConnectionState.DISCONNECTED
            recordScanSummary("fallido; código=$errorCode")
            Log.e(TAG, "BLE [${diagnosticModel()}]: escaneo falló (código=$errorCode)")
            BleDiagnosticLog.recordFailure("Escaneo BLE", "Android devolvió el código de error $errorCode")
            _events.tryEmit(BleEvent.ConnectionFailed("Error de escaneo ($errorCode)"))
        }
    }

    // ------------------------------------------------ reconexión

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        val targetMac = scanTargetMac
        val targetType = scanTargetType
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            Log.w(TAG, "BLE [${diagnosticModel()}]: máximo de reintentos de reconexión alcanzado ($MAX_RECONNECT_ATTEMPTS)")
            BleDiagnosticLog.recordFailure(
                "Reconexión agotada",
                "Se alcanzó el límite de $MAX_RECONNECT_ATTEMPTS intentos"
            )
            _events.tryEmit(BleEvent.ConnectionFailed("No se pudo reconectar tras $MAX_RECONNECT_ATTEMPTS intentos"))
            return
        }
        if (targetMac != null && targetType != null) {
            reconnectAttempts++
            val backoff = reconnectBackoffMs
            Log.d(TAG, "Programando reconexión $reconnectAttempts/$MAX_RECONNECT_ATTEMPTS en ${backoff}ms")
            BleDiagnosticLog.record(
                "Reconexión programada",
                "intento=$reconnectAttempts/$MAX_RECONNECT_ATTEMPTS; espera=${backoff} ms; modelo=${targetType.deviceName}",
                BleDiagnosticLog.Level.WARNING
            )
            reconnectJob = scope.launch {
                delay(backoff)
                startScan(
                    lowLatency = false,
                    targetMac = targetMac,
                    targetType = targetType,
                    resetAttempts = false,
                    isReconnectAttempt = true
                )
            }
            reconnectBackoffMs = (reconnectBackoffMs * 2).coerceAtMost(30000L)
            return
        }
        // Sin destino conocido: encadenar escaneos genéricos hasta agotar los intentos
        reconnectAttempts++
        val backoff = reconnectBackoffMs
        Log.d(TAG, "Programando reconexión genérica $reconnectAttempts/$MAX_RECONNECT_ATTEMPTS en ${backoff}ms")
        BleDiagnosticLog.record(
            "Reconexión programada",
            "intento=$reconnectAttempts/$MAX_RECONNECT_ATTEMPTS; espera=${backoff} ms; sin modelo objetivo",
            BleDiagnosticLog.Level.WARNING
        )
        reconnectJob = scope.launch {
            delay(backoff)
            startScan(lowLatency = false, resetAttempts = false, isReconnectAttempt = true)
        }
        reconnectBackoffMs = (reconnectBackoffMs * 2).coerceAtMost(30000L)
    }

    private fun handleDeadObjectException() {
        val context = appContext
        if (context == null) {
            closeGattInternal()
            scheduleReconnect()
            return
        }
        val prefs = context.getSharedPreferences(PREFS_DEAD_OBJECT, Context.MODE_PRIVATE)
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val lastDate = prefs.getString(KEY_DEAD_OBJECT_DATE, "")
        val count = if (lastDate == today) prefs.getInt(KEY_DEAD_OBJECT_COUNT, 0) else 0

        if (count >= MAX_DEAD_OBJECT_PER_DAY) {
            Log.e(TAG, "BLE [${diagnosticModel()}]: límite diario de DeadObjectException alcanzado ($MAX_DEAD_OBJECT_PER_DAY)")
            BleDiagnosticLog.recordFailure(
                "Error del enlace Bluetooth",
                "Se alcanzó el límite diario de recuperaciones DeadObjectException"
            )
            _events.tryEmit(BleEvent.ConnectionFailed("El cooler se desconecta frecuentemente. Reinícialo o el Bluetooth."))
            // El cierre del GATT puede entregar un STATE_DISCONNECTED tardío con
            // status != success; sin esto esa callback reanudaría los reintentos.
            suppressReconnectOnce = true
            scope.launch {
                delay(2_000)
                suppressReconnectOnce = false
            }
            closeGattInternal()
            return
        }

        prefs.edit {
            putInt(KEY_DEAD_OBJECT_COUNT, count + 1)
            putString(KEY_DEAD_OBJECT_DATE, today)
        }

        Log.w(TAG, "BLE [${diagnosticModel()}]: DeadObjectException (${count + 1}/$MAX_DEAD_OBJECT_PER_DAY hoy); se cierra GATT y se reconecta")
        BleDiagnosticLog.recordFailure(
            "Error del enlace Bluetooth",
            "DeadObjectException al usar GATT; recuperación ${count + 1}/$MAX_DEAD_OBJECT_PER_DAY"
        )
        closeGattInternal()
        scheduleReconnect()
    }

    fun isHealthy(): Boolean = isConnected && fanCharacteristic != null

    /**
     * true si el motor ya está conectando o conectado a esta MAC, aunque el
     * discovery de servicios siga pendiente. Evita que un segundo comandante
     * (p. ej. ACTION_START_AUTO tras la reconexión de onCreate) cierre el GATT
     * a mitad de discovery y provoque "Servicios descubiertos: 0".
     */
    fun isBusyWith(macAddress: String): Boolean =
        state.value != ConnectionState.DISCONNECTED &&
            connectedCoolerDevice?.address?.equals(macAddress, ignoreCase = true) == true

    fun currentConnectedAddress(): String? = connectedCoolerDevice?.address
}
