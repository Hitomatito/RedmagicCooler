//! Puerto de `ThermalLogic.kt`: fusión térmica, rampa, histéresis y gates de mando.
//! Todo es puro: el tiempo se inyecta en `now_ms`, sin reloj ni Android.

pub const EMA_ALPHA_COMFORT: f32 = 0.35;
pub const EMA_ALPHA_HARDWARE: f32 = 0.25;
pub const TREND_LOOKAHEAD_MS: i64 = 30_000;
pub const UP_DEADBAND_PERCENT: i32 = 5;
pub const DOWN_DEADBAND_PERCENT: i32 = 10;
pub const SPEED_QUANTUM: i32 = 5;

pub const TEMP_SAFE: i32 = 40;
pub const TEMP_WARM: i32 = 50;
pub const TEMP_HOT: i32 = 55;
pub const TEMP_CRITICAL: i32 = 60;

pub const SPEED_INCREMENT: i32 = 10;
pub const EMERGENCY_INCREMENT: i32 = 20;
pub const INCREASE_DELAY_MS: i64 = 30_000;
pub const EMERGENCY_INCREASE_DELAY_MS: i64 = 10_000;
pub const DECREASE_DELAY_MS: i64 = 10_000;
pub const CRITICAL_SUSTAINED_MS: i64 = 45_000;
pub const CRITICAL_EXIT_TEMP: f32 = 50.0;
pub const CRITICAL_EXIT_MS: i64 = 30_000;

pub const THERMAL_STATUS_MODERATE: i32 = 2;
pub const THERMAL_STATUS_SEVERE: i32 = 3;

pub const SOC_EQUIV_MIN_C: f32 = 45.0;
pub const SOC_EQUIV_SPAN_C: f32 = 30.0;
pub const SOC_EQUIV_FLOOR_C: f32 = 40.0;
pub const SOC_EQUIV_RANGE_C: f32 = 20.0;
pub const SOC_EQUIV_MAX_C: f32 = 70.0;

pub const SCREEN_OFF_SOC_FACTOR: f32 = 0.85;
pub const CHARGING_BIAS_C: f32 = 2.0;

pub const NOISE_PERFORMANCE_THRESHOLD: i32 = 33;
pub const NOISE_QUIET_THRESHOLD: i32 = 67;
pub const NOISE_FACTOR_MIN: f32 = 0.75;
pub const NOISE_FACTOR_RANGE: f32 = 0.5;

pub const QUIET_INCREMENT: i32 = 5;
pub const PERFORMANCE_INCREMENT: i32 = 15;
pub const QUIET_INCREASE_DELAY_MS: i64 = 45_000;
pub const PERFORMANCE_INCREASE_DELAY_MS: i64 = 20_000;
pub const QUIET_DECREASE_DELAY_MS: i64 = 20_000;
pub const PERFORMANCE_DECREASE_DELAY_MS: i64 = 10_000;

pub const THERMAL_FRESH_MAX_AGE_MS: i64 = 60_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, uniffi::Enum)]
pub enum TempLevel {
    #[default]
    Safe,
    Warm,
    Hot,
    Critical,
}

impl TempLevel {
    /// Equivalente a `ordinal` en Kotlin: SAFE < WARM < HOT < CRITICAL.
    pub fn severity(self) -> u8 {
        match self {
            TempLevel::Safe => 0,
            TempLevel::Warm => 1,
            TempLevel::Hot => 2,
            TempLevel::Critical => 3,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct ThermalTuning {
    pub noise_preference: i32,
}

impl Default for ThermalTuning {
    /// Igual que `ThermalTuning(noisePreference: Int = 50)` en Kotlin.
    fn default() -> Self {
        Self { noise_preference: 50 }
    }
}

#[derive(Debug, Clone, PartialEq, Default, uniffi::Record)]
pub struct ThermalSample {
    pub battery_temp: f32,
    pub cpu_temp: f32,
    pub gpu_temp: f32,
    pub skin_temp: f32,
    pub hardware_peak_temp: f32,
    pub thermal_status: i32,
    pub charging: bool,
    pub screen_interactive: bool,
    pub other_zones_text: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Default, uniffi::Record)]
pub struct ControlState {
    pub last_recommended_speed: i32,
    pub last_speed_change_time_ms: i64,
    pub hardware_risk_since_ms: i64,
    pub critical_active: bool,
    pub critical_clear_since_ms: i64,
    pub smoothed_control_temp: f32,
    pub has_smoothed_value: bool,
    pub last_sample_time_ms: i64,
    pub smoothed_hardware_temp: f32,
    pub has_hardware_value: bool,
    pub last_hardware_sample_time_ms: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, Default, uniffi::Record)]
pub struct SmoothedSignal {
    pub value: f32,
    pub trend_per_second: f32,
    pub predicted: f32,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ThermalDecision {
    pub speed: i32,
    pub max_temp: f32,
    pub temp_level: TempLevel,
    pub hardware_peak_temp: f32,
    pub is_risk_confirmed: bool,
    pub control_source: String,
    pub adaptive_interval_ms: i64,
    pub state: ControlState,
}

#[derive(Debug, Clone, Copy, PartialEq)]
struct CriticalState {
    active: bool,
    since_ms: i64,
    clear_since_ms: i64,
}

fn sanitized_temp(temp: f32) -> f32 {
    if temp.is_finite() && temp > 0.0 { temp } else { 0.0 }
}

fn ema(previous: f32, raw: f32, alpha: f32) -> f32 {
    alpha * raw + (1.0 - alpha) * previous
}

fn trend(previous: f32, previous_time_ms: i64, current: f32, now_ms: i64) -> f32 {
    let dt_ms = now_ms - previous_time_ms;
    if dt_ms > 0 {
        (current - previous) / (dt_ms as f32 / 1000.0)
    } else {
        0.0
    }
}

fn control_base(sample: &ThermalSample) -> f32 {
    let skin = sanitized_temp(sample.skin_temp);
    let battery = sanitized_temp(sample.battery_temp);
    if skin > 0.0 { skin } else { battery }
}

fn hardware_base(sample: &ThermalSample) -> f32 {
    sanitized_temp(sample.hardware_peak_temp)
        .max(sanitized_temp(sample.cpu_temp))
        .max(sanitized_temp(sample.gpu_temp))
}

fn smooth_signal(
    previous: f32,
    previous_time_ms: i64,
    raw: f32,
    now_ms: i64,
    initialized: bool,
    alpha: f32,
) -> SmoothedSignal {
    let safe_raw = sanitized_temp(raw);
    let safe_previous = sanitized_temp(previous);
    let value = if initialized { ema(safe_previous, safe_raw, alpha) } else { safe_raw };
    let rate = if initialized {
        trend(safe_previous, previous_time_ms, value, now_ms)
    } else {
        0.0
    };
    let predicted = (value + rate * (TREND_LOOKAHEAD_MS as f32 / 1000.0)).max(0.0);
    SmoothedSignal { value, trend_per_second: rate, predicted }
}

/// Señal de confort: piel, o batería si el dispositivo no expone piel.
pub fn smooth(state: &ControlState, sample: &ThermalSample, now_ms: i64) -> SmoothedSignal {
    smooth_signal(
        state.smoothed_control_temp,
        state.last_sample_time_ms,
        control_base(sample),
        now_ms,
        state.has_smoothed_value,
        EMA_ALPHA_COMFORT,
    )
}

/// Señal del SoC (CPU/GPU): más lenta que la de confort para no reaccionar a picos.
pub fn smooth_hardware(state: &ControlState, sample: &ThermalSample, now_ms: i64) -> SmoothedSignal {
    smooth_signal(
        state.smoothed_hardware_temp,
        state.last_hardware_sample_time_ms,
        hardware_base(sample),
        now_ms,
        state.has_hardware_value,
        EMA_ALPHA_HARDWARE,
    )
}

pub fn temp_level_for_signal(value: f32) -> TempLevel {
    if value.is_nan() || value < TEMP_SAFE as f32 {
        TempLevel::Safe
    } else if value < TEMP_WARM as f32 {
        TempLevel::Warm
    } else if value < TEMP_HOT as f32 {
        TempLevel::Hot
    } else {
        TempLevel::Critical
    }
}

/// Curva más tendida que la anterior: solo llega a 100 % al crítico.
pub fn target_speed_for(temp: f32) -> i32 {
    if temp.is_nan() || temp < 0.0 {
        return 0;
    }
    if temp.is_infinite() {
        return if temp > 0.0 { 100 } else { 0 };
    }
    if temp < TEMP_SAFE as f32 {
        0
    } else if temp < TEMP_WARM as f32 {
        let ratio = (temp - TEMP_SAFE as f32) / (TEMP_WARM - TEMP_SAFE) as f32;
        ((20.0 + ratio * 25.0) as i32).clamp(0, 100)
    } else if temp < TEMP_HOT as f32 {
        let ratio = (temp - TEMP_WARM as f32) / (TEMP_HOT - TEMP_WARM) as f32;
        ((45.0 + ratio * 20.0) as i32).clamp(0, 100)
    } else if temp < TEMP_CRITICAL as f32 {
        let ratio = (temp - TEMP_HOT as f32) / (TEMP_CRITICAL - TEMP_HOT) as f32;
        ((65.0 + ratio * 25.0) as i32).clamp(0, 100)
    } else {
        100
    }
}

/// Lleva el SoC a la escala de confort: 45 °C -> 40 °C, 75 °C -> 60 °C.
pub fn soc_equivalent_temp(soc: f32) -> f32 {
    if !soc.is_finite() || soc <= 0.0 {
        return 0.0;
    }
    if soc <= SOC_EQUIV_MIN_C {
        return soc * (SOC_EQUIV_FLOOR_C / SOC_EQUIV_MIN_C);
    }
    let scaled = SOC_EQUIV_FLOOR_C
        + (soc - SOC_EQUIV_MIN_C) * (SOC_EQUIV_RANGE_C / SOC_EQUIV_SPAN_C);
    scaled.min(SOC_EQUIV_MAX_C)
}

/// Niveles 0-6 de Android expresados como temperatura equivalente de confort.
pub fn status_equivalent_temp(status: i32) -> f32 {
    match status.clamp(0, 6) {
        0 | 1 => 0.0,
        2 => 50.0,
        3 => 55.0,
        4 => 60.0,
        5 => 65.0,
        _ => 70.0,
    }
}

/// Suelo de velocidad que impone el sistema operativo cuando ya está limitando.
pub fn status_floor_speed(status: i32) -> i32 {
    match status.clamp(0, 6) {
        0 | 1 => 0,
        2 => 40,
        3 => 60,
        4 => 80,
        5 => 90,
        _ => 100,
    }
}

pub fn adaptive_interval(level: TempLevel, hardware_peak_temp: f32) -> i64 {
    let signal_level = temp_level_for_signal(hardware_peak_temp);
    let effective = if signal_level.severity() > level.severity() { signal_level } else { level };
    match effective {
        TempLevel::Safe => 45_000,
        TempLevel::Warm => 20_000,
        TempLevel::Hot => 10_000,
        TempLevel::Critical => 5_000,
    }
}

fn quantize_speed(speed: i32) -> i32 {
    (speed.clamp(0, 100) / SPEED_QUANTUM) * SPEED_QUANTUM
}

fn update_critical(state: &ControlState, sample: &ThermalSample, now_ms: i64, advance: bool) -> CriticalState {
    if !advance {
        return CriticalState {
            active: state.critical_active,
            since_ms: state.hardware_risk_since_ms,
            clear_since_ms: state.critical_clear_since_ms,
        };
    }
    let soc_temp = hardware_base(sample);
    let soc_hot = soc_temp >= TEMP_HOT as f32
        || sample.thermal_status >= THERMAL_STATUS_MODERATE;

    if state.critical_active {
        let cooling = !soc_hot && soc_temp < CRITICAL_EXIT_TEMP;
        let clear_since = if !cooling {
            0
        } else if state.critical_clear_since_ms == 0 {
            now_ms
        } else {
            state.critical_clear_since_ms
        };
        let still_active = !cooling || now_ms - clear_since < CRITICAL_EXIT_MS;
        CriticalState {
            active: still_active,
            since_ms: if still_active { state.hardware_risk_since_ms } else { 0 },
            clear_since_ms: if still_active { clear_since } else { 0 },
        }
    } else {
        let since = if soc_hot {
            if state.hardware_risk_since_ms == 0 { now_ms } else { state.hardware_risk_since_ms }
        } else {
            0
        };
        CriticalState {
            active: since != 0 && now_ms - since >= CRITICAL_SUSTAINED_MS,
            since_ms: since,
            clear_since_ms: 0,
        }
    }
}

pub fn decide(
    state: ControlState,
    sample: ThermalSample,
    now_ms: i64,
    advance: bool,
    tuning: ThermalTuning,
) -> ThermalDecision {
    let critical = update_critical(&state, &sample, now_ms, advance);
    let comfort = smooth(&state, &sample, now_ms);
    let hardware = smooth_hardware(&state, &sample, now_ms);

    let status = sample.thermal_status.clamp(0, 6);
    let risk_confirmed = critical.active || status >= THERMAL_STATUS_SEVERE;

    let charging_bias = if sample.charging && sample.screen_interactive { CHARGING_BIAS_C } else { 0.0 };
    let screen_factor = if sample.screen_interactive { 1.0 } else { SCREEN_OFF_SOC_FACTOR };
    let comfort_value = comfort.value + charging_bias;
    let comfort_predicted = comfort.predicted + charging_bias;
    let soc_value = soc_equivalent_temp(hardware.value) * screen_factor;
    let soc_predicted = soc_equivalent_temp(hardware.predicted) * screen_factor;
    let status_value = status_equivalent_temp(status);

    let fused_predicted = comfort_predicted.max(soc_predicted).max(status_value);
    let demand_temp = if risk_confirmed {
        fused_predicted.max(hardware.predicted)
    } else {
        fused_predicted
    };

    let noise_preference = tuning.noise_preference.clamp(0, 100);
    let noise_factor = NOISE_FACTOR_MIN + NOISE_FACTOR_RANGE * ((100 - noise_preference) as f32 / 100.0);
    let curve_demand = target_speed_for(demand_temp);
    let adjusted_demand = if risk_confirmed {
        curve_demand
    } else {
        ((curve_demand as f32 * noise_factor).round() as i32).clamp(0, 100)
    };
    let status_floor = status_floor_speed(status);
    let demand = adjusted_demand.max(status_floor);

    let current = state.last_recommended_speed.clamp(0, 100);
    let emergency = risk_confirmed;
    let floor_rising = !emergency && status_floor > current;
    let quiet = noise_preference >= NOISE_QUIET_THRESHOLD;
    let performance = noise_preference <= NOISE_PERFORMANCE_THRESHOLD;

    let increment = if emergency {
        EMERGENCY_INCREMENT
    } else if floor_rising {
        SPEED_INCREMENT
    } else if quiet {
        QUIET_INCREMENT
    } else if performance {
        PERFORMANCE_INCREMENT
    } else {
        SPEED_INCREMENT
    };
    let up_delay = if emergency {
        EMERGENCY_INCREASE_DELAY_MS
    } else if floor_rising {
        INCREASE_DELAY_MS
    } else if quiet {
        QUIET_INCREASE_DELAY_MS
    } else if performance {
        PERFORMANCE_INCREASE_DELAY_MS
    } else {
        INCREASE_DELAY_MS
    };
    let down_delay = if emergency {
        DECREASE_DELAY_MS
    } else if quiet {
        QUIET_DECREASE_DELAY_MS
    } else if performance {
        PERFORMANCE_DECREASE_DELAY_MS
    } else {
        DECREASE_DELAY_MS
    };

    let elapsed = now_ms - state.last_speed_change_time_ms;
    let rising = comfort.trend_per_second > 0.05 || hardware.trend_per_second > 0.05;

    let mut speed = current;
    let wants_up = demand > current;
    let can_up = elapsed >= up_delay && (emergency || demand >= current + UP_DEADBAND_PERCENT);
    if wants_up && can_up {
        speed = quantize_speed((current + increment).min(demand));
    } else if demand < current
        && elapsed >= down_delay
        && !rising
        && (demand == 0 || current - demand > DOWN_DEADBAND_PERCENT)
    {
        speed = quantize_speed((current - SPEED_INCREMENT).max(demand));
    }

    let changed = speed != current;
    let next_state = if advance {
        ControlState {
            last_recommended_speed: speed,
            last_speed_change_time_ms: if changed { now_ms } else { state.last_speed_change_time_ms },
            hardware_risk_since_ms: critical.since_ms,
            critical_active: critical.active,
            critical_clear_since_ms: critical.clear_since_ms,
            smoothed_control_temp: comfort.value,
            has_smoothed_value: true,
            last_sample_time_ms: now_ms,
            smoothed_hardware_temp: hardware.value,
            has_hardware_value: true,
            last_hardware_sample_time_ms: now_ms,
        }
    } else {
        state
    };

    let max_temp = comfort.value.max(hardware.value).max(sanitized_temp(sample.battery_temp));
    let level = temp_level_for_signal(max_temp);
    let source = if risk_confirmed && hardware.predicted > 0.0 && hardware.predicted >= fused_predicted {
        "hardware"
    } else if status_value > 0.0 && status_value >= soc_value && status_value >= comfort_value {
        "status"
    } else if soc_value > 0.0 && soc_value >= comfort_value {
        "soc"
    } else if sanitized_temp(sample.skin_temp) > 0.0 {
        "skin"
    } else if sanitized_temp(sample.battery_temp) > 0.0 {
        "battery"
    } else {
        "none"
    };

    ThermalDecision {
        speed,
        max_temp,
        temp_level: level,
        hardware_peak_temp: sample.hardware_peak_temp,
        is_risk_confirmed: risk_confirmed,
        control_source: source.to_owned(),
        adaptive_interval_ms: adaptive_interval(level, sample.hardware_peak_temp),
        state: next_state,
    }
}

/// Gate de comandos: el servicio escribe solo si el objetivo difiere a la vez del
/// eco y de la última velocidad comandada.
pub fn should_write_to_cooler(recommended: i32, current: i32, last_commanded: i32) -> bool {
    recommended != current && recommended != last_commanded
}

/// Una lectura térmica se muestra solo si tiene valor, fue tomada y no es vieja.
pub fn is_thermal_reading_fresh(max_temp: f32, sample_at_elapsed_ms: i64, now_elapsed_ms: i64) -> bool {
    max_temp > 0.0
        && sample_at_elapsed_ms > 0
        && now_elapsed_ms >= sample_at_elapsed_ms
        && now_elapsed_ms - sample_at_elapsed_ms <= THERMAL_FRESH_MAX_AGE_MS
}

#[cfg(test)]
mod tests {
    use super::*;

    macro_rules! sample {
        ($($field:ident : $value:expr),* $(,)?) => {{
            let mut s = ThermalSample {
                screen_interactive: true,
                ..ThermalSample::default()
            };
            $(s.$field = $value;)*
            s
        }};
    }

    macro_rules! state {
        ($($field:ident : $value:expr),* $(,)?) => {{
            let mut s = ControlState::default();
            $(s.$field = $value;)*
            s
        }};
    }

    fn at(state: ControlState, sample: ThermalSample, now: i64, advance: bool) -> ThermalDecision {
        decide(state, sample, now, advance, ThermalTuning::default())
    }

    fn assert_close(expected: f32, actual: f32) {
        assert!((expected - actual).abs() < 0.001, "esperado {expected}, obtenido {actual}");
    }

    #[test]
    fn niveles_en_los_limites() {
        assert_eq!(TempLevel::Safe, temp_level_for_signal(39.9));
        assert_eq!(TempLevel::Warm, temp_level_for_signal(40.0));
        assert_eq!(TempLevel::Warm, temp_level_for_signal(49.9));
        assert_eq!(TempLevel::Hot, temp_level_for_signal(50.0));
        assert_eq!(TempLevel::Hot, temp_level_for_signal(54.9));
        assert_eq!(TempLevel::Critical, temp_level_for_signal(55.0));
    }

    #[test]
    fn interpolacion_de_velocidad_objetivo() {
        assert_eq!(0, target_speed_for(39.0));
        assert_eq!(20, target_speed_for(40.0));
        assert_eq!(32, target_speed_for(45.0));
        assert_eq!(45, target_speed_for(50.0));
        assert_eq!(65, target_speed_for(55.0));
        assert_eq!(100, target_speed_for(60.0));
        assert_eq!(100, target_speed_for(80.0));
    }

    #[test]
    fn guardias_numericas_en_velocidad_y_nivel_de_senal() {
        assert_eq!(0, target_speed_for(f32::NAN));
        assert_eq!(100, target_speed_for(f32::INFINITY));
        assert_eq!(0, target_speed_for(f32::NEG_INFINITY));
        assert_eq!(0, target_speed_for(-10.0));
        assert_eq!(0, target_speed_for(-0.1));
        assert_eq!(TempLevel::Safe, temp_level_for_signal(f32::NAN));
        assert_eq!(TempLevel::Safe, temp_level_for_signal(f32::NEG_INFINITY));
        assert_eq!(TempLevel::Critical, temp_level_for_signal(f32::INFINITY));
        assert_eq!(TempLevel::Safe, temp_level_for_signal(-5.0));
    }

    #[test]
    fn primera_muestra_inicializa_ema() {
        let decision = at(ControlState::default(), sample!(skin_temp: 50.0), 1_000, true);
        assert_close(50.0, decision.max_temp);
        assert_close(50.0, decision.state.smoothed_control_temp);
        assert_close(0.0, smooth(&ControlState::default(), &sample!(skin_temp: 50.0), 1_000).trend_per_second);
    }

    #[test]
    fn ema_suaviza_y_calcula_tendencia() {
        let signal = smooth(
            &state!(smoothed_control_temp: 50.0, has_smoothed_value: true),
            &sample!(skin_temp: 60.0),
            10_000,
        );
        assert_close(53.5, signal.value);
        assert_close(0.35, signal.trend_per_second);
        assert_close(64.0, signal.predicted);
    }

    #[test]
    fn tendencia_anticipa_y_dt_no_positivo_es_seguro() {
        let previous = state!(smoothed_control_temp: 40.0, has_smoothed_value: true);
        let rising = smooth(&previous, &sample!(skin_temp: 50.0), 10_000);
        let stable = smooth(&previous, &sample!(skin_temp: 40.0), 10_000);
        assert!(target_speed_for(rising.predicted) > target_speed_for(stable.predicted));

        let backwards = smooth(
            &state!(smoothed_control_temp: 40.0, has_smoothed_value: true, last_sample_time_ms: 10_000),
            &sample!(skin_temp: 50.0),
            5_000,
        );
        assert_close(0.0, backwards.trend_per_second);
        assert!(backwards.predicted.is_finite());
    }

    #[test]
    fn rampa_normal_espera_30_segundos_y_sube_de_diez() {
        let st = state!(last_recommended_speed: 20);
        assert_eq!(20, at(st, sample!(skin_temp: 55.0), 10_000, true).speed);
        let advanced = at(st, sample!(skin_temp: 55.0), 30_000, true);
        assert_eq!(30, advanced.speed);
        assert_eq!(30_000, advanced.state.last_speed_change_time_ms);
    }

    #[test]
    fn riesgo_confirmado_usa_incremento_de_emergencia() {
        let decision = at(
            state!(last_recommended_speed: 20, critical_active: true),
            sample!(skin_temp: 55.0, hardware_peak_temp: 58.0),
            60_000,
            true,
        );
        assert!(decision.is_risk_confirmed);
        assert_eq!(40, decision.speed);
        assert_close(58.0, decision.max_temp);
    }

    #[test]
    fn riesgo_confirmado_eleva_el_objetivo_segun_el_pico_hardware() {
        let decision = at(
            state!(last_recommended_speed: 60, critical_active: true),
            sample!(skin_temp: 40.0, hardware_peak_temp: 60.0),
            60_000,
            true,
        );
        assert!(decision.is_risk_confirmed);
        assert_close(60.0, decision.max_temp);
        assert_eq!(80, decision.speed);
    }

    #[test]
    fn emergencia_sube_cada_diez_segundos() {
        let decision = at(
            state!(last_recommended_speed: 20, critical_active: true, last_speed_change_time_ms: 50_000),
            sample!(skin_temp: 40.0, hardware_peak_temp: 60.0),
            60_000,
            true,
        );
        assert_eq!(40, decision.speed);
    }

    #[test]
    fn riesgo_no_confirmado_antes_de_45_segundos() {
        let decision = at(
            state!(last_recommended_speed: 20, hardware_risk_since_ms: 30_000),
            sample!(skin_temp: 50.0, hardware_peak_temp: 58.0),
            60_000,
            true,
        );
        assert!(!decision.is_risk_confirmed);
        assert_eq!(30, decision.speed);
    }

    #[test]
    fn estado_termico_del_sistema_tambien_confirma_riesgo() {
        let first = at(
            state!(last_recommended_speed: 20, hardware_risk_since_ms: 30_000),
            sample!(skin_temp: 40.0, thermal_status: 2),
            60_000,
            true,
        );
        assert!(!first.is_risk_confirmed);
        let second = at(first.state, sample!(skin_temp: 40.0, thermal_status: 2), 80_000, true);
        assert!(second.is_risk_confirmed);
    }

    #[test]
    fn salida_de_riesgo_requiere_30_segundos_por_debajo_de_50() {
        let en_banda = at(
            state!(last_recommended_speed: 100, critical_active: true),
            sample!(skin_temp: 40.0, hardware_peak_temp: 54.0),
            60_000,
            true,
        );
        assert!(en_banda.is_risk_confirmed);
        assert_eq!(0, en_banda.state.critical_clear_since_ms);

        let esperando = at(
            state!(last_recommended_speed: 100, critical_active: true),
            sample!(skin_temp: 40.0, hardware_peak_temp: 48.0),
            60_000,
            true,
        );
        assert!(esperando.is_risk_confirmed);
        assert_eq!(60_000, esperando.state.critical_clear_since_ms);

        let salido = at(esperando.state, sample!(skin_temp: 40.0, hardware_peak_temp: 48.0), 95_000, true);
        assert!(!salido.is_risk_confirmed);
        assert_eq!(0, salido.state.critical_clear_since_ms);
    }

    #[test]
    fn reentrada_exige_otros_45_segundos() {
        let esperando = at(
            state!(last_recommended_speed: 100, critical_active: true, hardware_risk_since_ms: 10_000),
            sample!(skin_temp: 40.0, hardware_peak_temp: 48.0),
            125_000,
            true,
        );
        assert!(esperando.is_risk_confirmed);

        let salido = at(esperando.state, sample!(skin_temp: 40.0, hardware_peak_temp: 48.0), 155_000, true);
        assert!(!salido.is_risk_confirmed);
        assert_eq!(0, salido.state.hardware_risk_since_ms);

        let recalentado = at(salido.state, sample!(skin_temp: 40.0, hardware_peak_temp: 60.0), 160_000, true);
        assert!(!recalentado.is_risk_confirmed);
        assert_eq!(160_000, recalentado.state.hardware_risk_since_ms);

        let confirmado = at(recalentado.state, sample!(skin_temp: 40.0, hardware_peak_temp: 60.0), 205_000, true);
        assert!(confirmado.is_risk_confirmed);
    }

    #[test]
    fn reduccion_gradual_con_banda_muerta() {
        let st = state!(last_recommended_speed: 80, last_speed_change_time_ms: 50_000);
        assert_eq!(70, at(st, sample!(skin_temp: 41.0), 60_000, true).speed);
        let near_target = state!(last_recommended_speed: 30, last_speed_change_time_ms: 50_000);
        assert_eq!(30, at(near_target, sample!(skin_temp: 41.0), 60_000, true).speed);
    }

    #[test]
    fn velocidad_acotada_entre_cero_y_cien() {
        assert_eq!(100, at(state!(last_recommended_speed: 95), sample!(skin_temp: 60.0), 60_000, true).speed);
        assert_eq!(0, at(state!(last_recommended_speed: 5), sample!(skin_temp: 39.0), 60_000, true).speed);
    }

    #[test]
    fn advance_falso_no_muta_el_estado() {
        let st = state!(
            last_recommended_speed: 20,
            smoothed_control_temp: 45.0,
            has_smoothed_value: true,
            last_sample_time_ms: 10_000,
        );
        let decision = at(st, sample!(skin_temp: 55.0), 60_000, false);
        assert_eq!(30, decision.speed);
        assert_eq!(st, decision.state);
    }

    #[test]
    fn intervalo_adaptativo() {
        assert_eq!(45_000, adaptive_interval(TempLevel::Safe, 0.0));
        assert_eq!(20_000, adaptive_interval(TempLevel::Warm, 0.0));
        assert_eq!(10_000, adaptive_interval(TempLevel::Hot, 0.0));
        assert_eq!(5_000, adaptive_interval(TempLevel::Critical, 0.0));
        assert_eq!(10_000, adaptive_interval(TempLevel::Safe, 50.0));
    }

    #[test]
    fn fusion_del_soc_reacciona_antes_sin_usar_el_pico_crudo() {
        let decision = at(
            state!(last_recommended_speed: 40),
            sample!(skin_temp: 40.0, hardware_peak_temp: 60.0),
            30_000,
            true,
        );
        assert_eq!(45, decision.speed);
        assert_close(60.0, decision.max_temp);
        assert!(!decision.is_risk_confirmed);
        assert_eq!("soc", decision.control_source);
    }

    #[test]
    fn estado_termico_severo_exige_suelo_y_emergencia() {
        let decision = at(
            state!(last_recommended_speed: 20),
            sample!(skin_temp: 30.0, thermal_status: 3),
            30_000,
            true,
        );
        assert!(decision.is_risk_confirmed);
        assert_eq!(40, decision.speed);
    }

    #[test]
    fn estado_termico_moderado_aplica_suelo_sin_confirmar_riesgo() {
        let decision = at(
            ControlState::default(),
            sample!(skin_temp: 30.0, thermal_status: 2),
            60_000,
            true,
        );
        assert!(!decision.is_risk_confirmed);
        assert_eq!(10, decision.speed);
        assert_eq!("status", decision.control_source);
    }

    #[test]
    fn en_silencio_el_suelo_del_so_sube_con_tiempos_normales() {
        let st = state!(last_recommended_speed: 35, last_speed_change_time_ms: 20_000);
        let decision = decide(
            st,
            sample!(skin_temp: 30.0, thermal_status: 2),
            55_000,
            false,
            ThermalTuning { noise_preference: 100 },
        );
        assert!(!decision.is_risk_confirmed);
        assert_eq!(40, decision.speed);
    }

    #[test]
    fn tras_caer_a_cero_la_subida_respeta_el_dwell_y_no_bombea() {
        let st = state!(last_recommended_speed: 0, last_speed_change_time_ms: 20_000);
        assert_eq!(0, at(st, sample!(skin_temp: 42.0), 35_000, false).speed);
        assert_eq!(10, at(st, sample!(skin_temp: 42.0), 55_000, false).speed);
    }

    #[test]
    fn cargar_con_pantalla_encendida_sube_el_sesgo() {
        let charging = at(state!(last_recommended_speed: 25), sample!(skin_temp: 44.0, charging: true), 30_000, true);
        let idle = at(state!(last_recommended_speed: 25), sample!(skin_temp: 44.0), 30_000, true);
        assert_eq!(35, charging.speed);
        assert_eq!(30, idle.speed);
    }

    #[test]
    fn pantalla_apagada_amortigua_el_soc() {
        let off = at(
            state!(last_recommended_speed: 40),
            sample!(skin_temp: 30.0, hardware_peak_temp: 70.0, screen_interactive: false),
            30_000,
            true,
        );
        let on = at(
            state!(last_recommended_speed: 40),
            sample!(skin_temp: 30.0, hardware_peak_temp: 70.0),
            30_000,
            true,
        );
        assert_eq!(40, off.speed);
        assert_eq!(50, on.speed);
    }

    #[test]
    fn no_baja_mientras_la_demanda_sigue_subiendo() {
        let st = state!(last_recommended_speed: 80, smoothed_control_temp: 40.0, has_smoothed_value: true);
        assert_eq!(80, at(st, sample!(skin_temp: 50.0), 10_000, true).speed);
    }

    #[test]
    fn cpu_y_gpu_alimentan_la_senal_del_soc() {
        let decision = at(
            state!(last_recommended_speed: 40),
            sample!(cpu_temp: 52.0, gpu_temp: 62.0),
            30_000,
            true,
        );
        assert_eq!(50, decision.speed);
        assert_close(62.0, decision.max_temp);
    }

    #[test]
    fn la_preferencia_silenciosa_sube_mas_lento() {
        let st = state!(last_recommended_speed: 20);
        let quiet = ThermalTuning { noise_preference: 100 };
        assert_eq!(20, decide(st, sample!(skin_temp: 55.0), 30_000, true, quiet).speed);
        assert_eq!(25, decide(st, sample!(skin_temp: 55.0), 45_000, true, quiet).speed);
    }

    #[test]
    fn la_preferencia_de_rendimiento_sube_antes() {
        let st = state!(last_recommended_speed: 20);
        let performance = ThermalTuning { noise_preference: 0 };
        assert_eq!(20, decide(st, sample!(skin_temp: 55.0), 10_000, true, performance).speed);
        assert_eq!(35, decide(st, sample!(skin_temp: 55.0), 20_000, true, performance).speed);
    }

    #[test]
    fn el_silencio_baja_la_demanda_y_el_rendimiento_la_sube() {
        let quiet = decide(
            state!(last_recommended_speed: 50),
            sample!(skin_temp: 50.0),
            45_000,
            true,
            ThermalTuning { noise_preference: 100 },
        );
        let performance = decide(
            state!(last_recommended_speed: 50),
            sample!(skin_temp: 50.0),
            20_000,
            true,
            ThermalTuning { noise_preference: 0 },
        );
        let emergency = decide(
            state!(last_recommended_speed: 20, critical_active: true),
            sample!(skin_temp: 55.0),
            60_000,
            true,
            ThermalTuning { noise_preference: 100 },
        );
        assert_eq!(40, quiet.speed);
        assert_eq!(55, performance.speed);
        assert_eq!(40, emergency.speed);
    }

    #[test]
    fn el_gate_de_escritura_suprime_el_eco_pero_rearma_tras_desconexion() {
        assert!(!should_write_to_cooler(40, 45, 40));
        assert!(!should_write_to_cooler(40, 40, 40));
        assert!(should_write_to_cooler(50, 40, 40));
        assert!(should_write_to_cooler(50, 0, -1));
    }

    #[test]
    fn una_lectura_solo_es_valida_si_es_reciente() {
        assert!(is_thermal_reading_fresh(35.7, 100_000, 105_000));
        assert!(is_thermal_reading_fresh(35.7, 100_000, 145_000));
        assert!(is_thermal_reading_fresh(35.7, 100_000, 160_000));
        assert!(!is_thermal_reading_fresh(35.7, 100_000, 160_001));
        assert!(!is_thermal_reading_fresh(35.7, 0, 105_000));
        assert!(!is_thermal_reading_fresh(0.0, 100_000, 105_000));
        assert!(!is_thermal_reading_fresh(35.7, 100_000, 90_000));
    }

    #[test]
    fn la_curva_objetivo_es_monotona_y_acotada_en_todo_su_dominio() {
        assert_eq!(0, target_speed_for(f32::NEG_INFINITY));
        assert_eq!(100, target_speed_for(f32::INFINITY));
        let mut previous = target_speed_for(-20.0);
        let mut t = -20.0;
        while t <= 80.0 {
            let speed = target_speed_for(t);
            assert!((0..=100).contains(&speed), "velocidad fuera de rango en {t}: {speed}");
            assert!(speed >= previous, "curva no monotona en {t}: {speed} < {previous}");
            previous = speed;
            t += 0.25;
        }
        assert_eq!(100, previous);
    }

    #[test]
    fn el_equivalente_del_soc_es_continuo_acotado_y_monotono() {
        assert!(
            (soc_equivalent_temp(SOC_EQUIV_MIN_C) - soc_equivalent_temp(SOC_EQUIV_MIN_C - 0.01)).abs() < 0.02
        );
        let mut previous = 0.0;
        let mut soc = 0.0;
        while soc <= 100.0 {
            let value = soc_equivalent_temp(soc);
            assert!((0.0..=SOC_EQUIV_MAX_C).contains(&value), "fuera de rango con soc={soc}: {value}");
            assert!(value >= previous, "no monotono con soc={soc}: {value} < {previous}");
            previous = value;
            soc += 0.5;
        }
        assert_close(SOC_EQUIV_MAX_C, soc_equivalent_temp(90.0));
    }
}
