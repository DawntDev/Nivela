//! Cuánto guarda en memoria un nodo. Se decide al compilar: un ESP32 tiene unos 300 KB de RAM para todo.

/// Lecturas por entregar en [`super::node::MeshNode`]. Al llenarse se descartan las más antiguas.
#[cfg(not(target_os = "espidf"))]
pub const MAX_PENDING: usize = 5_000;
/// Una hora. Cada lectura ocupa unos 500 bytes, y con 120 no quedaba memoria para HTTPS.
#[cfg(target_os = "espidf")]
pub const MAX_PENDING: usize = 64;

/// Lecturas por petición.
#[cfg(not(target_os = "espidf"))]
pub const BATCH: usize = 100;
/// Armar el mensaje gasta unos 2 KB por lectura.
#[cfg(target_os = "espidf")]
pub const BATCH: usize = 5;

/// Lecturas ya entregadas que se recuerdan para no repetirlas.
#[cfg(not(target_os = "espidf"))]
pub const MAX_DELIVERED: usize = 2_048;
#[cfg(target_os = "espidf")]
pub const MAX_DELIVERED: usize = 128;

/// Bloques distintos que se recuerdan para el diagnóstico.
#[cfg(not(target_os = "espidf"))]
pub const MAX_REMEMBERED_CAPTURES: usize = 5_000;
#[cfg(target_os = "espidf")]
pub const MAX_REMEMBERED_CAPTURES: usize = 60;

/// Bloques que se muestran en el diagnóstico.
#[cfg(not(target_os = "espidf"))]
pub const MAX_CAPTURES: usize = 30;
#[cfg(target_os = "espidf")]
pub const MAX_CAPTURES: usize = 4;
