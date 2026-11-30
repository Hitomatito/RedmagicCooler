//! Generador de bindings: `cargo run --bin uniffi-bindgen -- generate ...`.
//! Se checked-in el Kotlin generado para que Gradle no dependa de Rust en cada build.

fn main() {
    uniffi::uniffi_bindgen_main()
}
