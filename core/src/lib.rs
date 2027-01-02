#[cfg(feature = "forecast")]
pub mod alarms;
#[cfg(feature = "clarity")]
pub mod clarity;
pub mod drivers;
#[cfg(feature = "embedded-server")]
pub mod embedded_server;
#[cfg(feature = "forecast")]
pub mod forecast;
#[cfg(feature = "mesh")]
pub mod mesh;
pub mod model;
#[cfg(feature = "report")]
pub mod report;
pub mod sensors;
#[cfg(feature = "store")]
pub mod store;
#[cfg(feature = "store")]
pub mod trial;

uniffi::setup_scaffolding!();

/// Returns the version of the shared `nivela-core` Rust library.
#[uniffi::export]
pub fn nivela_core_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}
