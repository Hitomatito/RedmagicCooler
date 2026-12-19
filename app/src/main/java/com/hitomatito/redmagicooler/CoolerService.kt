package com.hitomatito.redmagicooler

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.hitomatito.redmagicooler.model.CoolerBleConstants
import com.hitomatito.redmagicooler.model.CoolerProfile
import com.hitomatito.redmagicooler.model.LightEffect
import com.hitomatito.redmagicooler.model.RGBConfig
import com.hitomatito.redmagicooler.data.ProfileRepository
import com.hitomatito.redmagicooler.data.ThermalTelemetry
import com.hitomatito.redmagicooler.ble.CoolerBleManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.core.content.edit
import kotlin.math.abs

/**
 * Servicio de primer plano para control automático del cooler
 * Permite monitoreo continuo sin mantener la app abierta
 */
/**
 * Estado completo de la notificación: temperatura cruda para lo que lee el usuario
 * y señal suavizada del controlador como información secundaria. Evita el antiguo
 * par `status`/`temp` ambiguo que mezclaba ambos conceptos.
 */
private data class NotificationState(
    val status: String,
    val speed: Int,
    val rawTempC: Float?,
    val rawLabel: String,
    val controlTempC: Float,
    val level: ThermalMonitor.TempLevel?,
)

class CoolerService : Service() {
    companion object {
        private const val TAG = "CoolerService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "cooler_service_channel_v2"
        // Azul de la paleta clara de respaldo (los dispositivos con Material You ignoran el tint).
        private const val NOTIFICATION_COLOR = 0xFF415F91.toInt()
        // Niveles térmicos que se pasan a la notificación; cualquier otro texto es estado transitorio.
        private val THERMAL_STATUSES = setOf("Normal", "Tibio", "Caliente", "Critico")

        const val ACTION_START_AUTO = "com.hitomatito.redmagicooler.START_AUTO"
        const val ACTION_STOP_AUTO = "com.hitomatito.redmagicooler.STOP_AUTO"
        const val ACTION_SWITCH_TO_MANUAL = "com.hitomatito.redmagicooler.SWITCH_TO_MANUAL"
        const val ACTION_SET_DEVICE_TYPE = "com.hitomatito.redmagicooler.SET_DEVICE_TYPE"
        const val ACTION_USE_CONNECTED_DEVICE = "com.hitomatito.redmagicooler.ACTION_USE_CONNECTED_DEVICE"
        const val EXTRA_DEVICE_TYPE = "device_type"
        
        // SharedPreferences keys
        private const val PREFS_NAME = "cooler_service_prefs"
        private const val KEY_LAST_TEMP = "last_temperature"
        private const val KEY_LAST_SPEED = "last_speed"
        
        // Logging condicional según el variant: debug=true, release=false.
        // En release, además, R8 elimina Log.d/Log.i (ver proguard-rules.pro).
        private val DEBUG = BuildConfig.DEBUG
        
        // Métricas de batería
        private const val KEY_BATTERY_START = "battery_start_level"
        private const val KEY_BATTERY_START_TIME = "battery_start_time"
    }
    
    private var thermalDataCollectionJob: Job? = null
    private var calibrationJob: Job? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val thermalTelemetry by lazy { ThermalTelemetry(this) }
    // La conexión GATT y la detección viven en CoolerBleManager (propietario único).
    // El servicio actúa como cliente: observa eventos y emite comandos.
    private val isConnected: Boolean
        get() = CoolerBleManager.state.value == CoolerBleManager.ConnectionState.CONNECTED
    @Volatile private var currentTemp = 0f
    // Lectura cruda para la notificación (la tarjeta usa su propio flujo de UI).
    @Volatile private var currentRawTemp: Float? = null
    @Volatile private var rawTempLabel = "Piel"
    @Volatile private var notificationStatus = "Modo automático"
    private var notificationSnapshotJob: Job? = null
    // currentSpeed/lastCommandedSpeed se escriben desde el colector de eventos BLE y
    // se leen/escriben desde el colector térmico (Dispatchers.Default, multi-hilo):
    // @Volatile por el mismo criterio que los flags del watchdog del motor BLE.
    @Volatile private var currentSpeed = 0
    // Ultima velocidad realmente comandada al cooler. El eco FanSpeedChanged puede
    // pisar currentSpeed con el RPM del arranque; comparar solo contra el eco
    // provocaria reescrituras en cada sample mientras el ventilador estabiliza.
    // Se invalida (-1) en cada desconexion/conexión para que el reconectado del motor
    // rearme el cooler tras un ciclo de energia del aparato.
    @Volatile private var lastCommandedSpeed = -1
    private var lastNotificationTime = 0L
    private var lastNotifiedSpeed = -1
    private var lastNotifiedTemp: Float? = null
    private var lastNotifiedStatus = ""
    private var lastNotifiedLevel: ThermalMonitor.TempLevel? = null
    private var currentSpeedFromRead = -1 // Para almacenar resultado de lecturas BLE
    private var lastLoggedRecommendedSpeed = -1
    
    // Perfil específico para el modo automático
    private var activeProfile: CoolerProfile? = null
    
    // Configuración RGB pendiente de aplicar
    private var pendingRGBConfig: RGBConfig? = null
    
    override fun onCreate() {
        super.onCreate()
        logDebug("Servicio creado")
        
        // Inicializar métricas de batería
        initBatteryMetrics()
        
        createNotificationChannel()
        
        // Restaurar estado guardado
        loadState()
        
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            createNotification(currentNotificationState("Iniciando...", currentSpeed)),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        )
        
        // Monitor térmico único compartido con la actividad
        ThermalMonitorManager.initialize(this)
        startNotificationSampling()
        ThermalMonitorManager.setNoisePreference(activeProfile?.noisePreference ?: 50)
        CoolerBleManager.init(this)
        observeBleEvents()
        observeNoisePreference()
        
        // CRÍTICO: Solo conectar si hay un perfil configurado
        if (activeProfile != null) {
            logDebug("Perfil cargado: ${activeProfile?.displayName}, iniciando reconexión automática")
            activeProfile?.let { p ->
                CoolerBleManager.setPersistentReconnect(true, p.macAddress, p.deviceType)
                reconnectIfFree(p.macAddress, p.deviceType)
            }
            startThermalMonitoring()
        } else {
            logDebug("No hay perfil configurado, esperando configuracion desde MainActivity")
            updateNotification(currentNotificationState("Esperando configuración...", 0))
        }
    }
    
    /** Reanuda el enlace solo si otro comandante no tiene el GATT en vuelo. */
    private fun reconnectIfFree(mac: String, type: CoolerDeviceType) {
        if (CoolerBleManager.isBusyWith(mac)) {
            logDebug("Enlace en curso con $mac: se reutiliza sin reconectar")
            return
        }
        CoolerBleManager.requestReconnect(mac, type)
    }

    /** Traduce los eventos del motor BLE al estado/notificaciones del servicio. */
    private fun observeBleEvents() {
        serviceScope.launch {
            CoolerBleManager.events.collect { event ->
                when (event) {
                    is CoolerBleManager.BleEvent.Connected -> {
                        logDebug("Cooler conectado: ${event.device.deviceType.deviceName}")
                        val expectedMac = activeProfile?.macAddress
                        if (expectedMac.isNullOrBlank() ||
                            !expectedMac.equals(event.device.address, ignoreCase = true)
                        ) {
                            logDebug("Conexión ignorada por no coincidir con el perfil automático")
                            updateNotification(currentNotificationState("Esperando cooler del perfil"))
                            return@collect
                        }
                        activeProfile?.let { profile ->
                            if (profile.deviceType.autoModeCommand(enabled = true) != 0.toByte() && profile.isAutoMode) {
                                val command = profile.deviceType.autoModeCommand(enabled = true)
                                if (!CoolerBleManager.setAutoMode(command)) {
                                    Log.w(TAG, "No se pudo encolar la activación de auto del Heat Sink 8 Pro")
                                }
                            }
                        }
                        // Rearmar el guard de comandos: tras el reconectado el cooler puede
                        // estar en una velocidad fisica distinta de la ultima comandada.
                        lastCommandedSpeed = -1
                        activeProfile?.let { p ->
                            ProfileRepository.getInstance(this@CoolerService).updateConnectionState(p.id, true)
                        }
                        pendingRGBConfig?.let { cfg ->
                            CoolerBleManager.applyPendingRGB(cfg)
                            pendingRGBConfig = null
                        }
                        updateNotification(currentNotificationState("Conectado"))
                    }
                    is CoolerBleManager.BleEvent.Disconnected -> {
                        logDebug("Cooler desconectado (status=${event.status})")
                        lastCommandedSpeed = -1
                        // Solo reflejar la desconexión: el modo auto NO se desactiva aquí
                        // (el motor BLE reintenta solo); el modo se cambia vía ACTION_SWITCH_TO_MANUAL.
                        activeProfile?.let { p ->
                            ProfileRepository.getInstance(this@CoolerService).updateConnectionState(p.id, false)
                        }
                        updateNotification(
                            currentNotificationState(
                                if (event.willReconnect) "Reconectando" else "Desconectado"
                            )
                        )
                    }
                    is CoolerBleManager.BleEvent.FanSpeedChanged -> {
                        currentSpeed = event.percent
                        if (currentSpeedFromRead == -1) {
                            currentSpeedFromRead = event.percent
                            logDebug("Velocidad leída del cooler: ${event.percent}% (raw: ${event.raw})")
                        }
                    }
                    is CoolerBleManager.BleEvent.TemperatureRaw -> {
                        logDebug("Temperatura cruda del cooler: ${event.raw}")
                    }
                    is CoolerBleManager.BleEvent.ConnectionFailed -> {
                        Log.e(TAG, "Error de conexión BLE: ${event.reason}")
                        updateNotification(currentNotificationState("Reconectando"))
                    }
                    is CoolerBleManager.BleEvent.DiscoveryRetry -> {
                        logDebug("Reintentando descubrimiento de servicios (${event.attempt}/${event.max})...")
                    }
                    is CoolerBleManager.BleEvent.CharacteristicWriteFailed -> {
                        if (event.uuid == CoolerBleConstants.FAN_SPEED_CHARACTERISTIC_UUID) {
                            currentSpeed = currentSpeedFromRead.coerceAtLeast(0)
                            lastCommandedSpeed = -1
                            logDebug("Escritura de velocidad fallida (status=${event.status}); se reintentará")
                        }
                    }
                }
            }
        }
    }

    /** Mantiene sincronizada la preferencia de ruido del perfil activo. */
    private fun observeNoisePreference() {
        serviceScope.launch {
            ProfileRepository.getInstance(this@CoolerService).profiles.collect { profiles ->
                val active = activeProfile ?: return@collect
                val stored = profiles.find { it.id == active.id }
                    // Perfiles sintéticos (prefs legacy sin PROFILE_ID): emparejar por MAC.
                    ?: profiles.find { it.macAddress.isNotBlank() && it.macAddress == active.macAddress }
                    ?: return@collect
                // Solo se sincroniza el monitor: activeProfile se construye con el
                // valor almacenado y escribirlo aquí competiría con el hilo principal.
                ThermalMonitorManager.setNoisePreference(stored.noisePreference)
            }
        }
    }

    /** Preferencia guardada del perfil; 50 si aún no existe. */
    private fun storedNoisePreference(profileId: String?): Int =
        profileId?.let {
            ProfileRepository.getInstance(this).getProfile(it)?.noisePreference
        } ?: 50

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_AUTO -> {
                // Al iniciar modo automático, cargar perfil desde el intent
                val profileId = intent.getStringExtra("PROFILE_ID")
                val deviceTypeName = intent.getStringExtra(EXTRA_DEVICE_TYPE)
                val deviceMac = intent.getStringExtra("DEVICE_MAC")
                val deviceName = intent.getStringExtra("DEVICE_NAME")

                if (deviceTypeName != null && deviceMac != null) {
                    val deviceType = try {
                        CoolerDeviceType.valueOf(deviceTypeName)
                    } catch (_: IllegalArgumentException) {
                        null
                    }

                    if (deviceType != null) {
                        // Crear perfil activo para el servicio
                        activeProfile = CoolerProfile(
                            id = profileId ?: "service_profile",
                            name = deviceName ?: deviceType.deviceName,
                            deviceType = deviceType,
                            macAddress = deviceMac,
                            isConnected = false,
                            isAutoMode = true,
                            noisePreference = storedNoisePreference(profileId)
                        )

                        logDebug("Modo automatico iniciado con perfil: ${activeProfile?.displayName}")
                        ThermalMonitorManager.setNoisePreference(activeProfile?.noisePreference ?: 50)

                        // Guardar preferencia
                        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                            .edit {
                                putString("ACTIVE_PROFILE_ID", activeProfile?.id)
                                    .putString(
                                        "ACTIVE_PROFILE_TYPE",
                                        activeProfile?.deviceType?.name
                                    )
                                    .putString("ACTIVE_PROFILE_MAC", activeProfile?.macAddress)
                                    .putString("ACTIVE_PROFILE_NAME", activeProfile?.name)
                            }

                        // Cargar configuración RGB si viene en el Intent
                        if (intent.hasExtra("RGB_EFFECT")) {
                            val effectCode = intent.getIntExtra("RGB_EFFECT", LightEffect.ALWAYS_BRIGHT.code.toInt()).toByte()
                            val effect = LightEffect.entries.find { it.code == effectCode } ?: LightEffect.ALWAYS_BRIGHT
                            val red = intent.getIntExtra("RGB_RED", 0)
                            val green = intent.getIntExtra("RGB_GREEN", 0)
                            val blue = intent.getIntExtra("RGB_BLUE", 0)

                            // Guardar para aplicar después de conectar
                            pendingRGBConfig = RGBConfig(effect, red, green, blue)
                            logDebug("Configuracion RGB cargada: ${effect.name} R:$red G:$green B:$blue")
                        }

                        // Reutilizar conexión si el motor BLE ya está conectado a ESTE cooler
                        // (evita el ciclo desconectar+volver a conectar+re-discovery al activar Auto).
                        // También vale si el enlace está arriba pero el discovery sigue pendiente:
                        // reconectar aquí cierra el GATT a mitad de discovery y deja 0 servicios.
                        val yaConectado = CoolerBleManager.isHealthy() &&
                            CoolerBleManager.currentConnectedAddress()?.equals(deviceMac, ignoreCase = true) == true
                        val conexionEnCurso = CoolerBleManager.isBusyWith(deviceMac)
                        if (yaConectado || conexionEnCurso) {
                            logDebug("Ya conectado al cooler. No hace falta reconectar (modo automático)")
                            val autoCommand = deviceType.autoModeCommand(enabled = true)
                            if (yaConectado && autoCommand != 0.toByte() &&
                                !CoolerBleManager.setAutoMode(autoCommand)
                            ) {
                                Log.w(TAG, "No se pudo encolar la activación de auto de ${deviceType.deviceName}")
                            }
                            pendingRGBConfig?.let { cfg ->
                                CoolerBleManager.applyPendingRGB(cfg)
                                pendingRGBConfig = null
                            }
                        } else {
                            // Conectar directamente al dispositivo usando su MAC
                            logDebug("Conectando al dispositivo del perfil: $deviceMac")
                            activeProfile?.let { p -> CoolerBleManager.connectByMac(p.macAddress, p.deviceType) }
                        }
                        // Solo el modo auto mantiene vivo el guardia de reconexión.
                        CoolerBleManager.setPersistentReconnect(
                            enabled = true,
                            macAddress = activeProfile?.macAddress,
                            deviceType = activeProfile?.deviceType,
                        )
                        // Realizar calibración inicial después de conectar
                        performInitialCalibration()
                        startThermalMonitoring()
                    } else {
                        Log.e(TAG, "Tipo de dispositivo invalido recibido: $deviceTypeName")
                        updateNotification(currentNotificationState("Error: Perfil inválido", 0))
                    }
                } else {
                    Log.e(TAG, "Informacion de perfil incompleta en ACTION_START_AUTO")
                    updateNotification(currentNotificationState("Error: Sin perfil", 0))
                }
            }
            ACTION_STOP_AUTO -> {
                logDebug("ACTION_STOP_AUTO: Deteniendo servicio y liberando recursos")
                
                 // Detener monitoreo térmico automático; el monitor compartido sigue alimentando la UI
                thermalDataCollectionJob?.cancel()
                thermalDataCollectionJob = null
                cancelCalibration()
                CoolerBleManager.setPersistentReconnect(false)

                // Desconectar el motor BLE de forma intencional (cancela reintentos)
                CoolerBleManager.disconnect()
                
                // Actualizar estado del perfil en el repositorio
                activeProfile?.let { profile ->
                    ProfileRepository.getInstance(this).updateAutoMode(profile.id, false)
                    ProfileRepository.getInstance(this).updateConnectionState(profile.id, false)
                }
                
                // Limpiar el perfil activo: si queda en memoria, onDestroy → saveState()
                // lo vuelve a persistir y una recreación del servicio reactivaría el modo auto.
                clearActiveProfileState()

                // Limpiar estado guardado
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit { clear() }
                
                // Detener servicio (NO mata el proceso de la app)
                stopSelf()
            }
            ACTION_SWITCH_TO_MANUAL -> {
                logDebug("ACTION_SWITCH_TO_MANUAL: Cambiando a modo manual sin desconectar")
                switchToManualMode(startId)
            }
            ACTION_USE_CONNECTED_DEVICE -> {
                // Conectar directamente usando la MAC del dispositivo ya conectado
                val deviceMac = intent.getStringExtra("DEVICE_MAC")
                if (deviceMac != null) {
                    // Mismo guard que ACTION_START_AUTO: si el motor ya está conectado
                    // o conectando a esta MAC, connectByMac cerraría el GATT en vuelo.
                    val yaConectado = CoolerBleManager.isHealthy() &&
                        CoolerBleManager.currentConnectedAddress()?.equals(deviceMac, ignoreCase = true) == true
                    if (yaConectado || CoolerBleManager.isBusyWith(deviceMac)) {
                        logDebug("Enlace existente con $deviceMac: se reutiliza sin reconectar")
                    } else {
                        logDebug("Conectando directamente a dispositivo: $deviceMac (sin escaneo)")
                        activeProfile?.let { p -> CoolerBleManager.connectByMac(deviceMac, p.deviceType) }
                    }
                } else {
                    Log.e(TAG, "No se recibio MAC del dispositivo")
                }
            }
            ACTION_SET_DEVICE_TYPE -> {
                // Cambiar perfil activo
                val profileId = intent.getStringExtra("PROFILE_ID")
                val deviceTypeName = intent.getStringExtra(EXTRA_DEVICE_TYPE)
                val deviceMac = intent.getStringExtra("DEVICE_MAC")
                val deviceName = intent.getStringExtra("DEVICE_NAME")

                if (deviceTypeName != null && deviceMac != null) {
                    val deviceType = try {
                        CoolerDeviceType.valueOf(deviceTypeName)
                    } catch (_: IllegalArgumentException) {
                        null
                    }

                    if (deviceType != null) {
                        activeProfile = CoolerProfile(
                            id = profileId ?: "service_profile",
                            name = deviceName ?: deviceType.deviceName,
                            deviceType = deviceType,
                            macAddress = deviceMac,
                            isConnected = false,
                            isAutoMode = true,
                            noisePreference = storedNoisePreference(profileId)
                        )

                        logDebug("Perfil activo configurado: ${activeProfile?.displayName}")
                        ThermalMonitorManager.setNoisePreference(activeProfile?.noisePreference ?: 50)

                        // Guardar preferencia
                        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                            .edit {
                                putString("ACTIVE_PROFILE_ID", activeProfile?.id)
                                putString("ACTIVE_PROFILE_TYPE", activeProfile?.deviceType?.name)
                                putString("ACTIVE_PROFILE_MAC", activeProfile?.macAddress)
                                putString("ACTIVE_PROFILE_NAME", activeProfile?.name)
                            }

                        // El motor BLE decide el estado real de escaneo/conexión
                        CoolerBleManager.stopScan()

                        // Solo iniciar conexión si hay perfil configurado
                        if (activeProfile != null) {
                            activeProfile?.let { p ->
                                CoolerBleManager.setPersistentReconnect(true, p.macAddress, p.deviceType)
                                reconnectIfFree(p.macAddress, p.deviceType)
                            }
                            startThermalMonitoring()
                        }
                    }
                }
            }
        }
        return START_STICKY
    }
    
    override fun onBind(intent: Intent?): IBinder? = null
    
    override fun onDestroy() {
        super.onDestroy()
        logDebug("Servicio destruido")
        
        // Mostrar métricas finales de batería
        logBatteryMetrics()
        
        // La conexión NO se cierra aquí (el GATT es compartido con MainActivity).
        // El modo auto se apaga en ACTION_STOP_AUTO y en switchToManualMode; si el
        // perfil sigue activo al destruirse el servicio, el modo auto sigue vigente
        // y desactivarlo aquí dejaría la UI en manual mientras el cooler sigue en auto.
        activeProfile?.let { profile ->
            try {
                val repository = ProfileRepository.getInstance(this)
                val stillConnected =
                    CoolerBleManager.state.value == CoolerBleManager.ConnectionState.CONNECTED
                if (!stillConnected) {
                    repository.updateConnectionState(profile.id, false)
                }
                logDebug(
                    "Estado del perfil ${profile.name} limpiado en onDestroy " +
                        "(BLE conectado=$stillConnected)"
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error limpiando estado del perfil: ${e.message}")
            }
        }
        
        // Guardar estado antes de destruir
        saveState()
        
        // Detener monitoreo y cancelar coroutines.
        // La conexión GATT la mantiene CoolerBleManager (compartida con MainActivity):
        // no la cerramos aquí para que la app pueda seguir usándola tras salir del servicio.
        thermalDataCollectionJob?.cancel()
        thermalDataCollectionJob = null
        notificationSnapshotJob?.cancel()
        notificationSnapshotJob = null
        cancelCalibration()
        // Si el perfil sigue activo el servicio fue matado por el sistema y el
        // modo auto continúa: se conserva el guardia. Si no, se apaga.
        if (activeProfile == null) CoolerBleManager.setPersistentReconnect(false)
        serviceScope.cancel()
    }
    
    /**
     * Cambia el dispositivo a modo manual escribiendo a la característica de control automático
     * Según el logcat de la app original, se escribe 0x00 para cambiar el modo
     * Este método NO desconecta el dispositivo, solo cambia el modo de operación
     */
    private fun switchToManualMode(targetStartId: Int? = null) {
        // stopSelf(startId) solo detiene si ningún startId más reciente llegó desde
        // entonces: si el usuario reactiva el modo auto durante los 2000 ms de gracia,
        // la orden de paro diferida con el startId obsoleto se ignora y la sesión
        // automática recién iniciada sobrevive (evita la carrera descrita en el plan).
        val manualCommand = activeProfile?.deviceType?.autoModeCommand(enabled = false)
            ?: CoolerBleConstants.AUTO_MODE_COMMAND
        if (!CoolerBleManager.setAutoMode(manualCommand)) {
            Log.e(TAG, "No se pudo escribir el comando de cambio a modo manual")
            // Sin GATT el cooler puede seguir en auto, pero gana la intención del usuario:
            // apagamos el control automático de la app para no dejar el switch trabado
            // y permitir el control manual cuando vuelva a conectarse.
            activeProfile?.let { profile ->
                ProfileRepository.getInstance(this).updateAutoMode(profile.id, false)
            }
            clearActiveProfileState()
            thermalDataCollectionJob?.cancel()
            thermalDataCollectionJob = null
            cancelCalibration()
            CoolerBleManager.setPersistentReconnect(false)
            updateNotification(currentNotificationState("Manual (sin conexión)"))
            serviceScope.launch {
                delay(2000)
                if (targetStartId != null) stopSelf(targetStartId) else stopSelf()
            }
            return
        }
        
        try {
            run {
                // Actualizar perfil en el repositorio
                activeProfile?.let { profile ->
                    ProfileRepository.getInstance(this).updateAutoMode(profile.id, false)
                    logDebug("Perfil actualizado: modo manual activado")
                }
                // Sin esto, el perfil seguiría en memoria y en prefs: onDestroy lo
                // reaparecería y una recreación del servicio reactivaría el auto.
                clearActiveProfileState()
                
                // Actualizar notificación
                updateNotification(currentNotificationState("Modo Manual"))
                
                // Detener monitoreo térmico automático; el monitor compartido sigue alimentando la UI
                thermalDataCollectionJob?.cancel()
                thermalDataCollectionJob = null
                cancelCalibration()
                CoolerBleManager.setPersistentReconnect(false)
                
                // Opcional: detener el servicio después de cambiar a manual
                // El servicio puede seguir activo para mantener la conexión
                serviceScope.launch {
                    delay(2000) // Dar tiempo para que el comando se procese
                    logDebug("Deteniendo servicio después de cambiar a modo manual")
                    if (targetStartId != null) stopSelf(targetStartId) else stopSelf()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Excepción al cambiar a modo manual: ${e.message}", e)
            updateNotification(currentNotificationState("No se pudo cambiar a modo manual"))
        }
    }
    
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Control Automático del Cooler",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Monitoreo térmico y control automático del RedMagic Cooler"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            
            val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }
    
    private fun createNotification(state: NotificationState): Notification {
        val stopIntent = Intent(this, CoolerService::class.java).apply { action = ACTION_STOP_AUTO }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val manualIntent = Intent(this, CoolerService::class.java).apply { action = ACTION_SWITCH_TO_MANUAL }
        val manualPendingIntent = PendingIntent.getService(
            this, 1, manualIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = Intent(this, MainActivity::class.java)
        val openPendingIntent = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val isThermal = state.status in THERMAL_STATUSES
        val profileLabel = activeProfile?.displayName?.let { "RedMagic Cooler · $it" } ?: "RedMagic Cooler"
        val rawText = state.rawTempC?.let { "%.1f".format(it) }
        val levelLabel = notificationLevelLabel(state.level)
        val fanLabel = if (state.speed > 0) "Ventilador ${state.speed}%" else "Ventilador en reposo"
        val title = if (isThermal) {
            val temperature = rawText?.let { "${state.rawLabel} $it °C" } ?: "Sin lectura térmica"
            listOfNotNull(temperature, levelLabel, fanLabel).joinToString(" · ")
        } else {
            "Modo automático"
        }
        val contentText = if (isThermal) {
            val control = state.controlTempC.takeIf { it > 0f }
                ?.let { "Control térmico ${"%.1f".format(it)} °C" }
            if (rawText != null) {
                listOfNotNull("${state.rawLabel} en directo", control)
                    .joinToString(" · ")
            } else {
                listOfNotNull("Control ${state.status.lowercase()}", "Sensor directo sin lectura", control)
                    .joinToString(" · ")
            }
        } else {
            state.status
        }

        val collapsed = RemoteViews(packageName, R.layout.notification_cooler_collapsed)
        if (isThermal) {
            collapsed.setTextViewText(
                R.id.notif_main,
                if (rawText != null) {
                    "${state.rawLabel} $rawText °C · ${levelLabel ?: "Nivel —"} · ${state.speed}%"
                } else {
                    "Sensor sin lectura · ${state.speed}%"
                },
            )
            collapsed.setProgressBar(R.id.notif_progress, 100, state.speed.coerceIn(0, 100), false)
            val (avatar, fan) = when (state.level) {
                ThermalMonitor.TempLevel.SAFE -> R.drawable.notif_avatar_ok to R.drawable.notif_fan_ok
                ThermalMonitor.TempLevel.WARM -> R.drawable.notif_avatar_warm to R.drawable.notif_fan_warm
                ThermalMonitor.TempLevel.HOT -> R.drawable.notif_avatar_hot to R.drawable.notif_fan_hot
                ThermalMonitor.TempLevel.CRITICAL -> R.drawable.notif_avatar_critical to R.drawable.notif_fan_critical
                null -> R.drawable.notif_avatar_idle to R.drawable.notif_fan_idle
            }
            collapsed.setImageViewResource(R.id.notif_avatar, fan)
            try {
                collapsed.setInt(R.id.notif_avatar, "setBackgroundResource", avatar)
            } catch (e: Exception) {
                logDebug("No se pudo cambiar el avatar de la notificación: ${e.message}")
            }
        } else {
            collapsed.setTextViewText(R.id.notif_main, "RedMagic Cooler · ${state.status}")
            collapsed.setProgressBar(R.id.notif_progress, 0, 0, true)
            collapsed.setImageViewResource(R.id.notif_avatar, R.drawable.notif_fan_idle)
            try {
                collapsed.setInt(R.id.notif_avatar, "setBackgroundResource", R.drawable.notif_avatar_idle)
            } catch (e: Exception) {
                logDebug("No se pudo cambiar el avatar de la notificación: ${e.message}")
            }
        }

        val publicVersion = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Control automático activo")
            .setContentText("RedMagic Cooler · Abre la app para ver el estado")
            .setSubText("RedMagic Cooler")
            .setSmallIcon(R.drawable.ic_notification_fan)
            .setColor(NOTIFICATION_COLOR)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSubText(profileLabel)
            .setSmallIcon(R.drawable.ic_notification_fan)
            .setColor(NOTIFICATION_COLOR)
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(openPendingIntent)
            .addAction(0, "Manual", manualPendingIntent)
            .addAction(0, "Detener", stopPendingIntent)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(state: NotificationState) {
        notificationStatus = state.status
        lastNotificationTime = System.currentTimeMillis()
        lastNotifiedTemp = state.rawTempC
        lastNotifiedSpeed = state.speed
        lastNotifiedStatus = state.status
        lastNotifiedLevel = state.level
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, createNotification(state))
    }

    /** Throttle coordinado con el muestreo de 5 s: nunca más rápido que la lectura. */
    private fun updateNotificationIfNeeded(state: NotificationState, forceUpdate: Boolean = false) {
        val now = System.currentTimeMillis()
        val previousTemp = lastNotifiedTemp
        val tempChanged = when {
            state.rawTempC == null -> previousTemp != null
            previousTemp == null -> true
            else -> abs(state.rawTempC - previousTemp) >= 0.5f
        }
        val changed = tempChanged ||
            state.speed != lastNotifiedSpeed ||
            state.status != lastNotifiedStatus ||
            state.level != lastNotifiedLevel ||
            now - lastNotificationTime >= 10_000L
        if (forceUpdate || changed) {
            updateNotification(state)
        } else {
            notificationStatus = state.status
        }
    }

    /**
     * Lee la velocidad actual del cooler desde el dispositivo BLE
     * @return velocidad en porcentaje (0-100) o -1 si no se pudo leer
     */
    private suspend fun readCurrentFanSpeed(): Int {
        // La lectura la envia CoolerBleManager; la respuesta llega como evento FanSpeedChanged
        if (!CoolerBleManager.readFanSpeed()) {
            return -1
        }
        var attempts = 0
        while (attempts < 20 && currentSpeedFromRead == -1) {
            delay(100L)
            attempts++
        }
        val speed = currentSpeedFromRead
        currentSpeedFromRead = -1 // Reset para proxima lectura
        return speed
    }
    
    /** Cancela la calibración en curso: no debe escribir velocidad fuera del modo auto. */
    private fun cancelCalibration() {
        calibrationJob?.cancel()
        calibrationJob = null
    }

    /** Ajuste inicial con el mismo gate que el bucle automático; solo refleja escrituras reales. */
    private fun applyCalibrationSpeed(recommendedSpeed: Int, reason: String) {
        if (!shouldWriteToCooler(recommendedSpeed, currentSpeed, lastCommandedSpeed)) return
        logDebug("Aplicando ajuste inicial ($reason): $currentSpeed% → $recommendedSpeed%")
        if (setFanSpeed(recommendedSpeed)) currentSpeed = recommendedSpeed
    }

    /**
     * Realiza calibración inicial al activar modo automático
     * Obtiene datos térmicos y velocidad actual del cooler inmediatamente
     */
    private fun performInitialCalibration() {
        cancelCalibration()
        calibrationJob = serviceScope.launch {
            try {
                logDebug("Iniciando calibración inicial del modo automático...")

                // Esperar 2 segundos para que la conexión BLE se estabilice
                delay(2000L)
                // delay puede completarse justo antes de la cancelación y la corrutina
                // reanudarse fuera del modo auto: comprobar estado tras el suspension point.
                if (!isActive || activeProfile?.isAutoMode != true) {
                    logDebug("Calibración cancelada: el modo automático ya no está activo")
                    return@launch
                }

                // Obtener la instantánea térmica más reciente del monitor compartido
                val thermalData = ThermalMonitorManager.currentFreshData()
                currentTemp = thermalData.maxTemp
                
                logDebug("Calibración inicial - Temperatura: ${thermalData.maxTemp}°C, Nivel: ${thermalData.tempLevel}")
                
                // Leer velocidad actual del cooler desde el dispositivo
                if (isActiveCoolerConnected()) {
                    try {
                        // Intentar leer la velocidad actual del cooler
                        val currentDeviceSpeed = readCurrentFanSpeed()
                        if (!isActiveCoolerConnected()) return@launch
                        if (currentDeviceSpeed >= 0) {
                            currentSpeed = currentDeviceSpeed
                            logDebug("Calibración inicial - Velocidad actual del cooler: $currentSpeed%")
                            
                            // Actualizar notificación con datos calibrados
                            val tempStatus = when (thermalData.tempLevel) {
                                ThermalMonitor.TempLevel.SAFE -> "Normal"
                                ThermalMonitor.TempLevel.WARM -> "Tibio" 
                                ThermalMonitor.TempLevel.HOT -> "Caliente"
                                ThermalMonitor.TempLevel.CRITICAL -> "Critico"
                            }
                            updateNotificationIfNeeded(currentNotificationState(tempStatus, currentSpeed, thermalData.maxTemp))
                            
                            // Si la velocidad recomendada es significativamente diferente, aplicar ajuste inicial
                            val recommendedSpeed = thermalData.recommendedSpeed
                            if (abs(recommendedSpeed - currentSpeed) >= 15) {
                                applyCalibrationSpeed(recommendedSpeed, "lectura del cooler")
                            } else {
                                logDebug("Velocidad actual ($currentSpeed%) está cerca de la recomendada ($recommendedSpeed%), manteniendo")
                            }
                        } else {
                            logDebug("No se pudo leer velocidad actual del cooler, usando velocidad recomendada")
                            applyCalibrationSpeed(thermalData.recommendedSpeed, "sin lectura")
                        }
                    } catch (e: CancellationException) {
                        // La cancelación (manual/stop/destroy) nunca debe caer en el
                        // fallback: relanzarla evita escribir velocidad tras salir de auto.
                        throw e
                    } catch (e: Exception) {
                        logDebug("Error leyendo velocidad actual: ${e.message}, usando velocidad recomendada")
                        applyCalibrationSpeed(thermalData.recommendedSpeed, "error de lectura")
                    }
                } else {
                    logDebug("Cooler no conectado, esperando conexión para calibración")
                }
                
                logDebug("Calibración inicial completada")
                
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logDebug("Error en calibración inicial: ${e.message}")
            }
        }
    }

    /** Muestreo de sensores de la notificación, con dueño en el servicio (5 s). */
    private fun startNotificationSampling() {
        notificationSnapshotJob?.cancel()
        notificationSnapshotJob = serviceScope.launch {
            while (isActive) {
                ThermalMonitorManager.currentUiSnapshot()?.let { snapshot ->
                    val directTemp = snapshot.skinTempC.takeIf { it > 0f }
                        ?: snapshot.batteryTempC.takeIf { it > 0f }
                    currentRawTemp = directTemp.takeIf { snapshot.sampleAtElapsedMs > 0L }
                    rawTempLabel = if (snapshot.skinTempC > 0f) "Piel" else "Batería"
                    updateNotificationIfNeeded(currentNotificationState())
                }
                delay(5_000)
            }
        }
    }

    private fun currentNotificationState(
        status: String = notificationStatus,
        speed: Int = currentSpeed,
        controlTempC: Float = currentTemp,
    ): NotificationState = NotificationState(
        status = status,
        speed = speed,
        rawTempC = currentRawTemp,
        rawLabel = rawTempLabel,
        controlTempC = controlTempC,
        level = currentRawTemp?.let(::tempLevelForSignal),
    )

    private fun notificationLevelLabel(level: ThermalMonitor.TempLevel?): String? = when (level) {
        ThermalMonitor.TempLevel.SAFE -> "Normal"
        ThermalMonitor.TempLevel.WARM -> "Tibio"
        ThermalMonitor.TempLevel.HOT -> "Caliente"
        ThermalMonitor.TempLevel.CRITICAL -> "Crítico"
        null -> null
    }

    private fun startThermalMonitoring() {
        // Solo la controladora automática consume el estado compartido; la UI tiene su propio colector.
        thermalDataCollectionJob?.cancel()
        thermalDataCollectionJob = serviceScope.launch {
            ThermalMonitorManager.thermalData.collect { data ->
            if (data.recommendedSpeed != lastLoggedRecommendedSpeed) {
                logDebug("Monitor térmico: ${data.tempSources}")
                lastLoggedRecommendedSpeed = data.recommendedSpeed
            }
            currentTemp = data.maxTemp
            thermalTelemetry.logSample(data, currentSpeed)

            if (isActiveCoolerConnected()) {
                val recommendedSpeed = data.recommendedSpeed
                
                // ThermalLogic temporiza sus propias rampas (upDelay/downDelay según la
                // preferencia de ruido); el servicio manda solo cuando el objetivo del
                // controlador difiere a la vez de la velocidad actual y de la última comandada.
                if (shouldWriteToCooler(recommendedSpeed, currentSpeed, lastCommandedSpeed)) {
                    setFanSpeed(recommendedSpeed)
                    
                    // Log informativo para temperaturas elevadas
                    if (data.tempLevel == ThermalMonitor.TempLevel.HOT || 
                        data.tempLevel == ThermalMonitor.TempLevel.CRITICAL) {
                        logDebug("Ajuste automático: ${data.maxTemp}°C → $recommendedSpeed%")
                    }
                }
                
                val tempStatus = when (data.tempLevel) {
                    ThermalMonitor.TempLevel.SAFE -> "Normal"
                    ThermalMonitor.TempLevel.WARM -> "Tibio"
                    ThermalMonitor.TempLevel.HOT -> "Caliente"
                    ThermalMonitor.TempLevel.CRITICAL -> "Critico"
                }
                
                // Actualizar notificación (se actualizará automáticamente si hay cambios significativos)
                updateNotificationIfNeeded(currentNotificationState(tempStatus, currentSpeed, data.maxTemp))
            } else {
                updateNotificationIfNeeded(currentNotificationState("Esperando conexión", 0, data.maxTemp))
            }
            }
        }
    }

    /** Evita enviar órdenes automáticas a otro cooler conectado manualmente. */
    private fun isActiveCoolerConnected(): Boolean {
        val expectedMac = activeProfile?.macAddress ?: return false
        return CoolerBleManager.isHealthy() &&
            CoolerBleManager.currentConnectedAddress()?.equals(expectedMac, ignoreCase = true) == true
    }
    
    @Suppress("DEPRECATION")
    private fun setFanSpeed(speed: Int): Boolean {
        val normalized = CoolerBleManager.normalizedFanSpeedPercent(speed)
        if (!CoolerBleManager.setFanSpeed(normalized)) {
            logDebug("Saltando ajuste de velocidad: no conectado")
            return false
        }
        val clamped = normalized.coerceIn(0, 100)
        val rawValue = CoolerBleManager.fanSpeedRawValue(clamped)
        val previousSpeed = currentSpeed
        currentSpeed = clamped
        lastCommandedSpeed = clamped
        logDebug("Ajustando velocidad automáticamente: $clamped% (raw: $rawValue)")
        
        // Actualizar notificación inmediatamente al cambiar velocidad
        if (previousSpeed != clamped) {
            val tempStatus = when {
                currentTemp >= ThermalMonitor.TEMP_CRITICAL -> "Critico"
                currentTemp >= ThermalMonitor.TEMP_HOT -> "Caliente"
                currentTemp >= ThermalMonitor.TEMP_WARM -> "Tibio"
                else -> "Normal"
            }
            updateNotification(currentNotificationState(tempStatus, currentSpeed, currentTemp))
        }
        return true
    }
    
    /**
     * Limpia el perfil activo en memoria y en prefs. Es necesario al detener el
     * modo auto o pasar a manual: si el perfil quedara en memoria, onDestroy →
     * saveState() lo volvería a persistir y una recreación del servicio
     * (START_STICKY) reactivaría el monitoreo térmico sin que el usuario lo pida.
     */
    private fun clearActiveProfileState() {
        activeProfile = null
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit {
            remove("ACTIVE_PROFILE_ID")
            remove("ACTIVE_PROFILE_TYPE")
            remove("ACTIVE_PROFILE_MAC")
            remove("ACTIVE_PROFILE_NAME")
        }
    }

    private fun saveState() {
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            prefs.edit().apply {
                putFloat(KEY_LAST_TEMP, currentTemp)
                putInt(KEY_LAST_SPEED, currentSpeed)
                
                // Guardar perfil activo
                activeProfile?.let { profile ->
                    putString("ACTIVE_PROFILE_ID", profile.id)
                    putString("ACTIVE_PROFILE_TYPE", profile.deviceType.name)
                    putString("ACTIVE_PROFILE_MAC", profile.macAddress)
                    putString("ACTIVE_PROFILE_NAME", profile.name)
                } ?: run {
                    // Limpiar si no hay perfil activo
                    remove("ACTIVE_PROFILE_ID")
                    remove("ACTIVE_PROFILE_TYPE")
                    remove("ACTIVE_PROFILE_MAC")
                    remove("ACTIVE_PROFILE_NAME")
                }
                
                apply()
            }
            logDebug("Estado guardado: temp=$currentTemp, speed=$currentSpeed, profile=${activeProfile?.displayName ?: "ninguno"}")
        } catch (e: Exception) {
            Log.e(TAG, "Error guardando estado: ${e.message}")
        }
    }
    
    private fun loadState() {
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            currentTemp = prefs.getFloat(KEY_LAST_TEMP, 0f)
            currentSpeed = prefs.getInt(KEY_LAST_SPEED, 0)

            // Cargar perfil activo
            val profileId = prefs.getString("ACTIVE_PROFILE_ID", null)
            val deviceTypeName = prefs.getString("ACTIVE_PROFILE_TYPE", null)
            val deviceMac = prefs.getString("ACTIVE_PROFILE_MAC", null)
            val deviceName = prefs.getString("ACTIVE_PROFILE_NAME", null)

            if (deviceTypeName != null && deviceMac != null) {
                val deviceType = try {
                    CoolerDeviceType.valueOf(deviceTypeName)
                } catch (_: IllegalArgumentException) {
                    null
                }

                if (deviceType != null) {
                    activeProfile = CoolerProfile(
                        id = profileId ?: "service_profile",
                        name = deviceName ?: deviceType.deviceName,
                        deviceType = deviceType,
                        macAddress = deviceMac,
                        isConnected = false,
                        isAutoMode = true,
                        noisePreference = storedNoisePreference(profileId)
                    )
                }
            }

            logDebug("Estado restaurado: temp=$currentTemp, speed=$currentSpeed, profile=${activeProfile?.displayName ?: "ninguno"}")
        } catch (e: Exception) {
            Log.e(TAG, "Error cargando estado: ${e.message}")
        }
    }
    
    // Funciones de logging condicional
    private fun logDebug(message: String) {
        if (DEBUG) {
            Log.d(TAG, message)
        }
    }
    
    /**
     * Establece el color y efecto de luz RGB del cooler
     * @param effect Efecto de luz a aplicar
     * @param red Componente rojo (0-255)
     * @param green Componente verde (0-255)
     * @param blue Componente azul (0-255)
     */
    @Suppress("DEPRECATION")
    fun setRGBLight(effect: LightEffect, red: Int = 0, green: Int = 0, blue: Int = 0) {
        // Formato: [modo][RR][GG][BB] - gestionado por el motor BLE
        if (!CoolerBleManager.setRGBLight(effect, red, green, blue)) {
            Log.e(TAG, "Error enviando comando RGB (no conectado o write fallido)")
            return
        }
        val hexColor = "%02x%02x%02x%02x".format(
            effect.code.toInt() and 0xFF,
            red and 0xFF,
            green and 0xFF,
            blue and 0xFF
        )
        logDebug("Comando RGB enviado: $hexColor (efecto: ${effect.name}, R:$red G:$green B:$blue)")
    }
    
    // Funciones de métricas de batería
    private fun initBatteryMetrics() {
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val batteryLevel = getCurrentBatteryLevel()
            val currentTime = System.currentTimeMillis()
            
            prefs.edit().apply {
                putInt(KEY_BATTERY_START, batteryLevel)
                putLong(KEY_BATTERY_START_TIME, currentTime)
                apply()
            }
            
            logDebug("Métricas iniciales: Batería=$batteryLevel%")
        } catch (e: Exception) {
            Log.e(TAG, "Error inicializando métricas de batería: ${e.message}")
        }
    }
    
    private fun logBatteryMetrics() {
        try {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val startLevel = prefs.getInt(KEY_BATTERY_START, -1)
            val startTime = prefs.getLong(KEY_BATTERY_START_TIME, 0)
            
            if (startLevel >= 0 && startTime > 0) {
                val endLevel = getCurrentBatteryLevel()
                val endTime = System.currentTimeMillis()
                val batteryUsed = startLevel - endLevel
                val durationMinutes = (endTime - startTime) / 60000
                
                if (durationMinutes > 0) {
                    val batteryPerHour = (batteryUsed.toFloat() / durationMinutes) * 60
                    logDebug("=== MÉTRICAS DE BATERÍA ===")
                    logDebug("Duración: ${durationMinutes}min")
                    logDebug("Batería inicial: $startLevel%")
                    logDebug("Batería final: $endLevel%")
                    logDebug("Batería usada: $batteryUsed%")
                    logDebug("Consumo estimado: ${"%.2f".format(batteryPerHour)}%/hora")
                    logDebug("=========================")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error calculando métricas de batería: ${e.message}")
        }
    }
    
    private fun getCurrentBatteryLevel(): Int {
        return try {
            val batteryStatus = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            
            if (level >= 0 && scale > 0) {
                (level * 100 / scale.toFloat()).toInt()
            } else {
                -1
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error obteniendo nivel de batería: ${e.message}")
            -1
        }
    }
}
