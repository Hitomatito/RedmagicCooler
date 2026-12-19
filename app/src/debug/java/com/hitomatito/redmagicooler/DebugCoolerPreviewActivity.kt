package com.hitomatito.redmagicooler

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hitomatito.redmagicooler.model.CoolerProfile
import com.hitomatito.redmagicooler.model.LightEffect
import com.hitomatito.redmagicooler.model.RGBConfig
import com.hitomatito.redmagicooler.model.CoolerTemperatureWarning
import com.hitomatito.redmagicooler.model.CoolerTemperatureWarningEvent
import com.hitomatito.redmagicooler.ui.CoolerProfileUiStatus
import com.hitomatito.redmagicooler.ui.ProfileConfigScreen
import com.hitomatito.redmagicooler.ui.RGBControlSheet
import com.hitomatito.redmagicooler.ui.theme.RedmagiCoolerTheme
import kotlinx.coroutines.flow.MutableStateFlow

/** Previsualizador de QA en debug. No abre GATT ni envía escrituras Bluetooth. */
@OptIn(ExperimentalMaterial3Api::class)
class DebugCoolerPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val modelName = intent.getStringExtra(EXTRA_MODEL).orEmpty()
        val type = CoolerDeviceType.entries.firstOrNull { it.name == modelName }
            ?: CoolerDeviceType.JACKET_8_PRO
        val initialAuto = intent.getBooleanExtra(EXTRA_AUTO, false)
        val autoDecision = decide(
            state = ControlState(),
            sample = ThermalSample(skinTemp = 45f, batteryTemp = 39f),
            nowMs = SystemClock.elapsedRealtime(),
            advance = true,
        )

        setContent {
            var profile by remember {
                mutableStateOf(
                CoolerProfile(
                    name = type.deviceName,
                    deviceType = type,
                    macAddress = "02:00:00:00:00:01",
                    isConnected = true,
                    isAutoMode = initialAuto,
                ),
                )
            }
            var status by remember {
                mutableStateOf(
                CoolerProfileUiStatus(
                    temperatureWarning = CoolerTemperatureWarning(true, true, false, false, 7, 60, 5),
                    overclockingEnabled = false,
                    coolingEnabled = true,
                    coolerTemperature = 42,
                    fanRpm = 2100,
                    fanPower = 70,
                    fanLimit = 60,
                    outputLoadStatus = 1,
                    temperatureWarningEvent = CoolerTemperatureWarningEvent(1, 7, 63),
                ),
                )
            }
            var showRgb by remember { mutableStateOf(false) }
            val thermalData = remember {
                MutableStateFlow(
                ThermalMonitor.ThermalData(
                    batteryTemp = 39f,
                    skinTemp = 40f,
                    maxTemp = autoDecision.maxTemp,
                    recommendedSpeed = autoDecision.speed,
                    tempLevel = autoDecision.tempLevel,
                    sampleAtElapsedMs = 1L,
                ),
                )
            }

            RedmagiCoolerTheme {
                Surface {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Text(
                            "Vista simulada · ${type.deviceName} · sin BLE",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Text(
                            "Prueba auto: entrada térmica sintética 45 °C → ${autoDecision.speed}%",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                        )
                        ProfileConfigScreen(
                            profile = profile,
                            thermalDataFlow = thermalData,
                            actualSpeed = profile.fanSpeed,
                            onNavigateBack = { finish() },
                            onNavigateToRGB = { showRgb = true },
                            onSetFanSpeed = { profile = profile.copy(fanSpeed = it) },
                            onToggleAutoMode = {
                                profile = profile.copy(isAutoMode = !profile.isAutoMode)
                            },
                            onNoisePreferenceChange = { profile = profile.copy(noisePreference = it) },
                            onCoolingEnabledChange = { status = status.copy(coolingEnabled = it) },
                            onTemperatureWarningChange = { status = status.copy(temperatureWarning = it) },
                            onOverclockingChange = { status = status.copy(overclockingEnabled = it) },
                            onConnect = {},
                            onDisconnect = {},
                            onDeleteProfile = { finish() },
                            onRenameProfile = { profile = profile.copy(name = it) },
                            statusOverrideForTesting = status,
                        )
                        if (showRgb) {
                            ModalBottomSheet(
                                onDismissRequest = { showRgb = false },
                                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                            ) {
                                RGBControlSheet(
                                    isConnected = true,
                                    rgbConfig = profile.rgbConfig,
                                    onDismiss = { showRgb = false },
                                    onSetColorful = {
                                        profile = profile.copy(rgbConfig = RGBConfig(LightEffect.COLORFUL, 0, 0, 0))
                                    },
                                    onSetBreathFullColor = {
                                        profile = profile.copy(rgbConfig = RGBConfig(LightEffect.BREATH_FULLCOLOR, 0, 0, 0))
                                    },
                                    onSetBreathSingleColor = { red, green, blue ->
                                        profile = profile.copy(rgbConfig = RGBConfig(LightEffect.BREATH_SINGLE, red, green, blue))
                                    },
                                    onSetAlwaysBright = { red, green, blue ->
                                        profile = profile.copy(rgbConfig = RGBConfig(LightEffect.ALWAYS_BRIGHT, red, green, blue))
                                    },
                                    onTurnOffLight = {
                                        profile = profile.copy(rgbConfig = RGBConfig(LightEffect.ALWAYS_BRIGHT, 0, 0, 0))
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_MODEL = "preview_model"
        const val EXTRA_AUTO = "preview_auto"
    }
}
