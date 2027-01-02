//! Respaldos de la app del teléfono. Los sube el teléfono y los descarga quien administra el servidor.
//!
//! Cada uno es un archivo suelto junto a la base, no dentro: así no engordan el respaldo del servidor.

use std::path::{Path, PathBuf};

use axum::body::Bytes;
use axum::extract::{DefaultBodyLimit, Path as UrlPath, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::{Json, Router};
use chrono::{DateTime, Utc};
use serde::Serialize;
use serde_json::json;

use super::{check_master_admin, check_person_secret, extract_secret, AppState};
use crate::db::random_hex;

/// Los que se guardan de cada teléfono.
const KEEP: usize = 7;
const MAX_BYTES: usize = 64 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PhoneBackup {
    pub id: String,
    pub label: String,
    pub created_ms: i64,
    pub size: i64,
}

pub fn routes() -> Router<AppState> {
    Router::new()
        .route("/api/nivela/backups", get(list).post(upload).layer(DefaultBodyLimit::max(MAX_BYTES)))
        .route("/api/nivela/backups/{id}", get(download))
}

/// Los ids salen de aquí y de la base, nunca de la petición.
fn file(dir: &Path, id: &str) -> PathBuf {
    dir.join(format!("{id}.zip"))
}

fn failed(e: impl std::fmt::Display) -> Response {
    tracing::error!("phone backup: {e}");
    (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error": "backup storage failed"}))).into_response()
}

fn unauthorized() -> Response {
    (StatusCode::UNAUTHORIZED, Json(json!({"error": "unauthorized"}))).into_response()
}

async fn upload(State(state): State<AppState>, headers: HeaderMap, body: Bytes) -> Response {
    if !check_person_secret(&state, &headers, None) {
        return unauthorized();
    }
    if !body.starts_with(b"PK\x03\x04") {
        return (StatusCode::BAD_REQUEST, Json(json!({"error": "a zip file is required"}))).into_response();
    }
    // Un teléfono conectado con el secreto del servidor no tiene nombre propio
    let (device, label) = match state.db.validate_device_token(extract_secret(&headers, None)) {
        Ok(Some(device)) => (device.device_id, device.label),
        Ok(None) => (String::new(), String::new()),
        Err(e) => return failed(e),
    };
    let backup = PhoneBackup { id: random_hex(12), label, created_ms: Utc::now().timestamp_millis(), size: body.len() as i64 };
    let saved = tokio::task::spawn_blocking(move || save(&state, &device, backup, &body)).await;
    match saved {
        Ok(Ok(backup)) => (StatusCode::CREATED, Json(backup)).into_response(),
        Ok(Err(e)) => failed(e),
        Err(e) => failed(e),
    }
}

fn save(state: &AppState, device: &str, backup: PhoneBackup, body: &[u8]) -> Result<PhoneBackup, Box<dyn std::error::Error + Send + Sync>> {
    let dir = state.db.backups_dir();
    std::fs::create_dir_all(dir)?;
    let partial = dir.join(format!("{}.part", backup.id));
    std::fs::write(&partial, body).and_then(|()| std::fs::rename(&partial, file(dir, &backup.id))).inspect_err(|_| {
        let _ = std::fs::remove_file(&partial);
    })?;
    // Los viejos se borran cuando el nuevo ya está a salvo
    for old in state.db.add_phone_backup(device, &backup, KEEP)? {
        let _ = std::fs::remove_file(file(dir, &old));
    }
    Ok(backup)
}

async fn list(State(state): State<AppState>, headers: HeaderMap) -> Response {
    if !check_master_admin(&state, &headers, None) {
        return unauthorized();
    }
    match state.db.list_phone_backups() {
        Ok(found) => Json(found).into_response(),
        Err(e) => failed(e),
    }
}

async fn download(State(state): State<AppState>, headers: HeaderMap, UrlPath(id): UrlPath<String>) -> Response {
    if !check_master_admin(&state, &headers, None) {
        return unauthorized();
    }
    let missing = || (StatusCode::NOT_FOUND, Json(json!({"error": "not found"}))).into_response();
    let backup = match state.db.list_phone_backups() {
        Ok(all) => all.into_iter().find(|b| b.id == id),
        Err(e) => return failed(e),
    };
    let Some(backup) = backup else { return missing() };
    let Ok(bytes) = tokio::fs::read(file(state.db.backups_dir(), &backup.id)).await else { return missing() };
    let day = DateTime::<Utc>::from_timestamp_millis(backup.created_ms).unwrap_or_default().format("%Y-%m-%d");
    (
        [
            (header::CONTENT_TYPE, "application/zip".to_string()),
            (header::CONTENT_DISPOSITION, format!("attachment; filename=\"nivela-respaldo-{day}.zip\"")),
            (header::CACHE_CONTROL, "no-store".to_string()),
        ],
        bytes,
    )
        .into_response()
}
