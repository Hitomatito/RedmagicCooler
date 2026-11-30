//! Núcleo térmico puro: puerta de mando del ventilador y clasificación de zonas.
//!
//! No usa Android ni reloj propio: el tiempo se inyecta como `now_ms`.
//! Puerto de `ThermalLogic.kt` y `ThermalZoneMapping.kt`.

#![forbid(unsafe_code)]
#![deny(clippy::unwrap_used, clippy::panic, clippy::unreachable, clippy::indexing_slicing)]

uniffi::setup_scaffolding!();

pub mod ffi;
pub mod logic;
pub mod zones;

pub use logic::*;
pub use zones::*;
