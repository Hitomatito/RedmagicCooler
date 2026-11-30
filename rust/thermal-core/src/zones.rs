//! Puerto de `ThermalZoneMapping.kt`: clasificación de zonas y agregación por rol.

use std::collections::{BTreeMap, HashMap};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum ZoneRole {
    Cpu,
    Gpu,
    Skin,
    Battery,
    Charger,
    Modem,
    Soc,
    Other,
}

impl ZoneRole {
    /// Igual que `ZoneRole.name` en Kotlin (usado en el inventario de zonas).
    pub fn name(self) -> &'static str {
        match self {
            ZoneRole::Cpu => "CPU",
            ZoneRole::Gpu => "GPU",
            ZoneRole::Skin => "SKIN",
            ZoneRole::Battery => "BATTERY",
            ZoneRole::Charger => "CHARGER",
            ZoneRole::Modem => "MODEM",
            ZoneRole::Soc => "SOC",
            ZoneRole::Other => "OTHER",
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ZoneReading {
    pub index: i32,
    /// `type` es palabra reservada en Rust; en Kotlin se llama `type`.
    pub kind: String,
    pub temp_c: f32,
}

#[derive(Debug, Clone, Default, PartialEq, uniffi::Record)]
pub struct ZoneProfile {
    pub by_index: HashMap<i32, ZoneRole>,
    pub by_type: HashMap<String, ZoneRole>,
}

/// Máximo por rol. `None` equivale a "no hubo zona de ese rol" en el mapa de Kotlin.
#[derive(Debug, Clone, Default, PartialEq, uniffi::Record)]
pub struct ZoneTemperatures {
    pub cpu: Option<f32>,
    pub gpu: Option<f32>,
    pub skin: Option<f32>,
    pub battery: Option<f32>,
    pub charger: Option<f32>,
    pub modem: Option<f32>,
    pub soc: Option<f32>,
    pub other: Option<f32>,
}

impl ZoneTemperatures {
    fn slot_mut(&mut self, role: ZoneRole) -> &mut Option<f32> {
        match role {
            ZoneRole::Cpu => &mut self.cpu,
            ZoneRole::Gpu => &mut self.gpu,
            ZoneRole::Skin => &mut self.skin,
            ZoneRole::Battery => &mut self.battery,
            ZoneRole::Charger => &mut self.charger,
            ZoneRole::Modem => &mut self.modem,
            ZoneRole::Soc => &mut self.soc,
            ZoneRole::Other => &mut self.other,
        }
    }
}

pub const MIN_ZONE_TEMP_C: f32 = 5.0;
pub const MAX_ZONE_TEMP_C: f32 = 115.0;

pub fn is_plausible_zone_temp(temp: f32) -> bool {
    temp.is_finite() && (MIN_ZONE_TEMP_C..=MAX_ZONE_TEMP_C).contains(&temp)
}

/**
 * Clasifica el nombre de una zona térmica. El orden importa: primero se descartan
 * tensión/corriente y después batería, carga y módem para que nunca entren en el
 * pico del SoC aunque su nombre contenga "soc".
 */
pub fn classify_zone_role(kind: &str) -> ZoneRole {
    let normalized = kind.trim().to_lowercase();
    if normalized.is_empty() {
        return ZoneRole::Other;
    }
    if normalized.contains("vbat")
        || normalized.contains("ibat")
        || normalized.contains("bcl")
    {
        return ZoneRole::Other;
    }
    if normalized.contains("battery") || normalized.contains("batt") || normalized.contains("bms") {
        return ZoneRole::Battery;
    }
    if normalized.contains("charg")
        || normalized.contains("chg")
        || normalized.contains("usb")
        || normalized.contains("typec")
        || normalized.contains("pd_therm")
    {
        return ZoneRole::Charger;
    }
    if normalized.contains("modem")
        || normalized.contains("mdm")
        || normalized.contains("pa_therm")
        || normalized.contains("pa-therm")
        || normalized.contains("mmw")
        || normalized.contains("wifi")
        || normalized.contains("conn_therm")
    {
        return ZoneRole::Modem;
    }
    if normalized.contains("skin")
        || normalized.contains("case")
        || normalized.contains("shell")
        || normalized.contains("back")
        || normalized.contains("cover")
        || normalized.contains("quiet_therm")
    {
        return ZoneRole::Skin;
    }
    if normalized.contains("gpu")
        || normalized.contains("kgsl")
        || normalized.contains("adreno")
        || normalized.contains("graphics")
    {
        return ZoneRole::Gpu;
    }
    if normalized.contains("cpu")
        || normalized.contains("tsens")
        || normalized.contains("cpuss")
        || normalized.contains("cluster")
        || normalized.contains("silver")
        || normalized.contains("gold")
        || normalized.contains("prime")
        || normalized.contains("apc")
    {
        return ZoneRole::Cpu;
    }
    if normalized.contains("soc") {
        return ZoneRole::Soc;
    }
    ZoneRole::Other
}

pub fn resolve_zone_role(index: i32, kind: &str, profile: &ZoneProfile) -> ZoneRole {
    let normalized = kind.trim().to_lowercase();
    profile
        .by_index
        .get(&index)
        .copied()
        .or_else(|| profile.by_type.get(&normalized).copied())
        .unwrap_or_else(|| classify_zone_role(&normalized))
}

pub fn resolve_reading_role(reading: &ZoneReading, profile: &ZoneProfile) -> ZoneRole {
    resolve_zone_role(reading.index, &reading.kind, profile)
}

pub fn aggregate_zone_roles(readings: Vec<ZoneReading>, profile: &ZoneProfile) -> ZoneTemperatures {
    let mut result = ZoneTemperatures::default();
    for reading in readings {
        if !is_plausible_zone_temp(reading.temp_c) {
            continue;
        }
        let slot = result.slot_mut(resolve_reading_role(&reading, profile));
        if slot.is_none_or(|previous| reading.temp_c > previous) {
            *slot = Some(reading.temp_c);
        }
    }
    result
}

pub fn hardware_peak_for_roles(roles: &ZoneTemperatures) -> f32 {
    roles.cpu.unwrap_or(0.0)
        .max(roles.gpu.unwrap_or(0.0))
        .max(roles.soc.unwrap_or(0.0))
}

/// Roles que consumen el control térmico; el resto solo alimenta el texto de depuración.
pub fn control_zone_roles() -> &'static [ZoneRole] {
    &[ZoneRole::Cpu, ZoneRole::Gpu, ZoneRole::Skin, ZoneRole::Soc]
}

pub fn zone_inventory_text(zones: &HashMap<i32, String>, profile: &ZoneProfile) -> String {
    // Copia ordenada: el inventario debe ser estable aunque el mapa de Kotlin
    // (HashMap) no garantice orden de iteración.
    let ordered: BTreeMap<i32, String> = zones.iter().map(|(k, v)| (*k, v.clone())).collect();
    ordered
        .iter()
        .map(|(index, kind)| {
            format!(
                "{}:{}:{}",
                index,
                kind,
                resolve_zone_role(*index, kind, profile).name()
            )
        })
        .collect::<Vec<_>>()
        .join(",")
}

/// Tabla base verificada en el Xiaomi vili (`ThermalZoneDefaults.forModel`).
pub fn default_zone_profile(model_key: &str) -> ZoneProfile {
    if model_key.trim().to_lowercase() == "xiaomi|2107113sg|vili" {
        let mut by_type = HashMap::new();
        by_type.insert("quiet_therm".to_owned(), ZoneRole::Skin);
        by_type.insert("socd".to_owned(), ZoneRole::Soc);
        ZoneProfile { by_index: HashMap::new(), by_type }
    } else {
        ZoneProfile::default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reading(index: i32, kind: &str, temp: f32) -> ZoneReading {
        ZoneReading { index, kind: kind.to_owned(), temp_c: temp }
    }

    #[test]
    fn clasifica_las_zonas_reales_del_xiaomi_vili() {
        let expected = [
            ("pa_therm0", ZoneRole::Modem),
            ("modem-mmw0-usr", ZoneRole::Modem),
            ("modem-skin-usr", ZoneRole::Modem),
            ("mdmss-1-step", ZoneRole::Modem),
            ("cpu-0-0-step", ZoneRole::Cpu),
            ("cpuss-0-usr", ZoneRole::Cpu),
            ("gpuss-0-step", ZoneRole::Gpu),
            ("quiet_therm", ZoneRole::Skin),
            ("socd", ZoneRole::Soc),
            ("battery", ZoneRole::Battery),
            ("charger_therm0", ZoneRole::Charger),
            ("usb", ZoneRole::Charger),
            ("nspss-0-step", ZoneRole::Other),
            ("aoss-0-usr", ZoneRole::Other),
            ("vbat", ZoneRole::Other),
            ("pm8350b-ibat-lvl0", ZoneRole::Other),
            ("pm8350c-bcl-lvl0", ZoneRole::Other),
        ];
        for (kind, role) in expected {
            assert_eq!(role, classify_zone_role(kind), "rol inesperado para {kind}");
        }
    }

    #[test]
    fn bateria_y_cargador_no_se_confunden_con_el_soc() {
        assert_eq!(ZoneRole::Battery, classify_zone_role("bms_soc"));
        assert_eq!(ZoneRole::Charger, classify_zone_role("soc_charger"));
        assert_eq!(ZoneRole::Battery, classify_zone_role("battery"));
    }

    #[test]
    fn la_piel_del_modem_no_es_la_piel_del_telefono() {
        assert_eq!(ZoneRole::Modem, classify_zone_role("modem-skin-usr"));
        assert_eq!(ZoneRole::Skin, classify_zone_role("quiet_therm"));
    }

    #[test]
    fn filtra_temperaturas_no_plausibles() {
        assert!(!is_plausible_zone_temp(4.185));
        assert!(!is_plausible_zone_temp(0.0));
        assert!(!is_plausible_zone_temp(f32::NAN));
        assert!(!is_plausible_zone_temp(116.0));
        assert!(is_plausible_zone_temp(5.0));
        assert!(is_plausible_zone_temp(30.0));
        assert!(is_plausible_zone_temp(115.0));
    }

    #[test]
    fn agrega_por_rol_tomando_el_maximo() {
        let readings = vec![
            reading(0, "cpu-0-0-usr", 45.0),
            reading(1, "cpu-0-1-usr", 52.0),
            reading(2, "gpuss-0-usr", 48.0),
            reading(3, "quiet_therm", 33.0),
            reading(4, "battery", 30.0),
        ];
        let roles = aggregate_zone_roles(readings, &ZoneProfile::default());
        assert_eq!(Some(52.0), roles.cpu);
        assert_eq!(Some(48.0), roles.gpu);
        assert_eq!(Some(33.0), roles.skin);
        assert_eq!(Some(30.0), roles.battery);
    }

    #[test]
    fn el_override_por_indice_gana_sobre_el_tipo() {
        let profile = ZoneProfile {
            by_index: HashMap::from([(2, ZoneRole::Cpu)]),
            by_type: HashMap::new(),
        };
        let roles = aggregate_zone_roles(vec![reading(2, "gpuss-0-usr", 50.0)], &profile);
        assert_eq!(Some(50.0), roles.cpu);
        assert_eq!(None, roles.gpu);
    }

    #[test]
    fn el_override_por_tipo_gana_sobre_el_clasificador() {
        let profile = ZoneProfile {
            by_index: HashMap::new(),
            by_type: HashMap::from([("quiet_therm".to_owned(), ZoneRole::Other)]),
        };
        let roles = aggregate_zone_roles(vec![reading(86, "quiet_therm", 33.0)], &profile);
        assert_eq!(Some(33.0), roles.other);
        assert_eq!(None, roles.skin);
    }

    #[test]
    fn el_pico_hardware_ignora_piel_bateria_carga_y_modem() {
        let roles = ZoneTemperatures {
            cpu: Some(50.0),
            gpu: Some(58.0),
            skin: Some(70.0),
            battery: Some(80.0),
            modem: Some(75.0),
            charger: Some(65.0),
            ..ZoneTemperatures::default()
        };
        assert_eq!(58.0, hardware_peak_for_roles(&roles));
    }

    #[test]
    fn filtrar_por_roles_de_control_preserva_la_agregacion_del_control() {
        let readings = vec![
            reading(0, "cpu-0-0-usr", 45.0),
            reading(1, "gpuss-0-usr", 48.0),
            reading(2, "quiet_therm", 33.0),
            reading(3, "socd", 41.0),
            reading(4, "battery", 30.0),
            reading(5, "modem-mmw0-usr", 60.0),
            reading(6, "vbat", 25.0),
        ];
        let filtered: Vec<_> = readings
            .clone()
            .into_iter()
            .filter(|r| control_zone_roles().contains(&resolve_reading_role(r, &ZoneProfile::default())))
            .collect();
        let full = aggregate_zone_roles(readings, &ZoneProfile::default());
        let from_filtered = aggregate_zone_roles(filtered, &ZoneProfile::default());
        assert_eq!(full.cpu, from_filtered.cpu);
        assert_eq!(full.gpu, from_filtered.gpu);
        assert_eq!(full.skin, from_filtered.skin);
        assert_eq!(full.soc, from_filtered.soc);
    }

    #[test]
    fn el_inventario_de_zonas_incluye_el_rol() {
        let zones = HashMap::from([
            (0, "cpu-0-0-usr".to_owned()),
            (1, "battery".to_owned()),
        ]);
        assert_eq!(
            "0:cpu-0-0-usr:CPU,1:battery:BATTERY",
            zone_inventory_text(&zones, &ZoneProfile::default())
        );
    }

    #[test]
    fn el_perfil_por_modelo_de_vili_se_aplica() {
        let profile = default_zone_profile("Xiaomi|2107113SG|vili");
        assert_eq!(Some(ZoneRole::Skin), profile.by_type.get("quiet_therm").copied());
        assert_eq!(Some(ZoneRole::Soc), profile.by_type.get("socd").copied());
        assert!(default_zone_profile("otro|modelo|x").by_type.is_empty());
    }
}
