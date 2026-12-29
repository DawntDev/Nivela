pub mod drivers;
pub mod embedded_server;
pub mod model;
pub mod sensors;

uniffi::setup_scaffolding!();

/// Returns the version of the shared `nivela-core` Rust library.
#[uniffi::export]
pub fn nivela_core_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}
