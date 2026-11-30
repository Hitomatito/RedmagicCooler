//! Superficie UniFFI: adaptador delgado sobre la lógica pura. Sin estado, sin async.
//! Los tipos son los mismos Records/Enums del núcleo, sin copias de lógica.

use std::collections::HashMap;

use crate::logic;
use crate::zones;

/// Todas las constantes de la curva en un solo viaje por la frontera.
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct ThermalConstants {
    pub temp_safe: i32,
    pub temp_warm: i32,
    pub temp_hot: i32,
    pub temp_critical: i32,
    pub speed_increment: i32,
    pub emergency_increment: i32,
    pub increase_delay_ms: i64,
    pub emergency_increase_delay_ms: i64,
    pub decrease_delay_ms: i64,
    pub critical_sustained_ms: i64,
    pub critical_exit_temp: f32,
    pub critical_exit_ms: i64,
    pub thermal_status_moderate: i32,
    pub thermal_status_severe: i32,
    pub soc_equiv_min_c: f32,
    pub soc_equiv_span_c: f32,
    pub soc_equiv_floor_c: f32,
    pub soc_equiv_range_c: f32,
    pub soc_equiv_max_c: f32,
    pub screen_off_soc_factor: f32,
    pub charging_bias_c: f32,
    pub noise_performance_threshold: i32,
    pub noise_quiet_threshold: i32,
    pub noise_factor_min: f32,
    pub noise_factor_range: f32,
    pub quiet_increment: i32,
    pub performance_increment: i32,
    pub quiet_increase_delay_ms: i64,
    pub performance_increase_delay_ms: i64,
    pub quiet_decrease_delay_ms: i64,
    pub performance_decrease_delay_ms: i64,
    pub thermal_fresh_max_age_ms: i64,
}

#[uniffi::export]
pub fn thermal_constants() -> ThermalConstants {
    ThermalConstants {
        temp_safe: logic::TEMP_SAFE,
        temp_warm: logic::TEMP_WARM,
        temp_hot: logic::TEMP_HOT,
        temp_critical: logic::TEMP_CRITICAL,
        speed_increment: logic::SPEED_INCREMENT,
        emergency_increment: logic::EMERGENCY_INCREMENT,
        increase_delay_ms: logic::INCREASE_DELAY_MS,
        emergency_increase_delay_ms: logic::EMERGENCY_INCREASE_DELAY_MS,
        decrease_delay_ms: logic::DECREASE_DELAY_MS,
        critical_sustained_ms: logic::CRITICAL_SUSTAINED_MS,
        critical_exit_temp: logic::CRITICAL_EXIT_TEMP,
        critical_exit_ms: logic::CRITICAL_EXIT_MS,
        thermal_status_moderate: logic::THERMAL_STATUS_MODERATE,
        thermal_status_severe: logic::THERMAL_STATUS_SEVERE,
        soc_equiv_min_c: logic::SOC_EQUIV_MIN_C,
        soc_equiv_span_c: logic::SOC_EQUIV_SPAN_C,
        soc_equiv_floor_c: logic::SOC_EQUIV_FLOOR_C,
        soc_equiv_range_c: logic::SOC_EQUIV_RANGE_C,
        soc_equiv_max_c: logic::SOC_EQUIV_MAX_C,
        screen_off_soc_factor: logic::SCREEN_OFF_SOC_FACTOR,
        charging_bias_c: logic::CHARGING_BIAS_C,
        noise_performance_threshold: logic::NOISE_PERFORMANCE_THRESHOLD,
        noise_quiet_threshold: logic::NOISE_QUIET_THRESHOLD,
        noise_factor_min: logic::NOISE_FACTOR_MIN,
        noise_factor_range: logic::NOISE_FACTOR_RANGE,
        quiet_increment: logic::QUIET_INCREMENT,
        performance_increment: logic::PERFORMANCE_INCREMENT,
        quiet_increase_delay_ms: logic::QUIET_INCREASE_DELAY_MS,
        performance_increase_delay_ms: logic::PERFORMANCE_INCREASE_DELAY_MS,
        quiet_decrease_delay_ms: logic::QUIET_DECREASE_DELAY_MS,
        performance_decrease_delay_ms: logic::PERFORMANCE_DECREASE_DELAY_MS,
        thermal_fresh_max_age_ms: logic::THERMAL_FRESH_MAX_AGE_MS,
    }
}

#[uniffi::export]
pub fn decide(
    state: logic::ControlState,
    sample: logic::ThermalSample,
    now_ms: i64,
    advance: bool,
    tuning: logic::ThermalTuning,
) -> logic::ThermalDecision {
    logic::decide(state, sample, now_ms, advance, tuning)
}

#[uniffi::export]
pub fn smooth(
    state: logic::ControlState,
    sample: logic::ThermalSample,
    now_ms: i64,
) -> logic::SmoothedSignal {
    logic::smooth(&state, &sample, now_ms)
}

#[uniffi::export]
pub fn smooth_hardware(
    state: logic::ControlState,
    sample: logic::ThermalSample,
    now_ms: i64,
) -> logic::SmoothedSignal {
    logic::smooth_hardware(&state, &sample, now_ms)
}

#[uniffi::export]
pub fn temp_level_for_signal(value: f32) -> logic::TempLevel {
    logic::temp_level_for_signal(value)
}

#[uniffi::export]
pub fn target_speed_for(temp: f32) -> i32 {
    logic::target_speed_for(temp)
}

#[uniffi::export]
pub fn soc_equivalent_temp(soc: f32) -> f32 {
    logic::soc_equivalent_temp(soc)
}

#[uniffi::export]
pub fn status_equivalent_temp(status: i32) -> f32 {
    logic::status_equivalent_temp(status)
}

#[uniffi::export]
pub fn status_floor_speed(status: i32) -> i32 {
    logic::status_floor_speed(status)
}

#[uniffi::export]
pub fn adaptive_interval(level: logic::TempLevel, hardware_peak_temp: f32) -> i64 {
    logic::adaptive_interval(level, hardware_peak_temp)
}

#[uniffi::export]
pub fn should_write_to_cooler(recommended: i32, current: i32, last_commanded: i32) -> bool {
    logic::should_write_to_cooler(recommended, current, last_commanded)
}

#[uniffi::export]
pub fn is_thermal_reading_fresh(max_temp: f32, sample_at_elapsed_ms: i64, now_elapsed_ms: i64) -> bool {
    logic::is_thermal_reading_fresh(max_temp, sample_at_elapsed_ms, now_elapsed_ms)
}

#[uniffi::export]
pub fn classify_zone_role(kind: String) -> zones::ZoneRole {
    zones::classify_zone_role(&kind)
}

#[uniffi::export]
pub fn resolve_zone_role(index: i32, kind: String, profile: zones::ZoneProfile) -> zones::ZoneRole {
    zones::resolve_zone_role(index, &kind, &profile)
}

#[uniffi::export]
pub fn aggregate_zone_roles(
    readings: Vec<zones::ZoneReading>,
    profile: zones::ZoneProfile,
) -> zones::ZoneTemperatures {
    zones::aggregate_zone_roles(readings, &profile)
}

#[uniffi::export]
pub fn hardware_peak_for_roles(roles: zones::ZoneTemperatures) -> f32 {
    zones::hardware_peak_for_roles(&roles)
}

#[uniffi::export]
pub fn is_plausible_zone_temp(temp: f32) -> bool {
    zones::is_plausible_zone_temp(temp)
}

#[uniffi::export]
pub fn zone_inventory_text(zones: HashMap<i32, String>, profile: zones::ZoneProfile) -> String {
    zones::zone_inventory_text(&zones, &profile)
}

#[uniffi::export]
pub fn default_zone_profile(model_key: String) -> zones::ZoneProfile {
    zones::default_zone_profile(&model_key)
}

#[uniffi::export]
pub fn control_zone_roles() -> Vec<zones::ZoneRole> {
    zones::control_zone_roles().to_vec()
}
