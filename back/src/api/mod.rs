pub mod backups;
pub mod nivela;

use axum::extract::DefaultBodyLimit;
use axum::http::{HeaderMap, StatusCode};
use axum::Router;
use sha1::{Digest, Sha1};
use tokio::sync::broadcast;
use tower_http::cors::{Any, CorsLayer};
use tower_http::services::{ServeDir, ServeFile};

use crate::adapters;
use crate::db::Db;
use crate::forecast::Forecasts;
use crate::push::PushService;

#[derive(Clone)]
pub struct AppState {
    pub db: Db,
    pub push: PushService,
    pub tx: broadcast::Sender<String>,
    pub api_secret: String,
    pub public_read: bool,
    pub low_limit: i32,
    pub high_limit: i32,
    pub tz_offset_secs: i32,
    pub forecasts: Forecasts,
}

#[derive(Clone, Debug)]
pub struct AdapterFlags {
    pub enable_nightscout: bool,
    pub enable_juggluco_compat: bool,
}

pub fn build_router(
    state: AppState,
    flags: AdapterFlags,
    web_dist: Option<String>,
) -> Router {
    let cors = CorsLayer::new()
        .allow_origin(Any)
        .allow_methods(Any)
        .allow_headers(Any);

    // 1) Pure Nivela core routes (zero dependency on Juggluco or Nightscout)
    let mut router = nivela::routes().merge(backups::routes());

    // 2) Optional decoupled compatibility adapters
    if flags.enable_nightscout {
        router = router.merge(adapters::nightscout::routes());
    }
    if flags.enable_juggluco_compat {
        router = router.merge(adapters::juggluco_legacy::routes());
    }

    let mut router = router
        .layer(DefaultBodyLimit::max(8 * 1024 * 1024))
        .layer(cors)
        .with_state(state);

    if let Some(dir) = web_dist.filter(|d| !d.trim().is_empty()) {
        let index = format!("{}/index.html", dir.trim_end_matches('/'));
        router = router.fallback_service(ServeDir::new(dir).not_found_service(ServeFile::new(index)));
    }

    router
}

pub fn extract_secret<'a>(headers: &'a HeaderMap, query_secret: Option<&'a str>) -> &'a str {
    headers
        .get("x-device-token")
        .or_else(|| headers.get("api-secret"))
        .or_else(|| headers.get("x-api-secret"))
        .and_then(|v| v.to_str().ok())
        .or_else(|| {
            headers
                .get("authorization")
                .and_then(|v| v.to_str().ok())
                .map(|s| s.strip_prefix("Bearer ").unwrap_or(s))
        })
        .or(query_secret)
        .unwrap_or("")
}

/// Checks master admin credentials ONLY (`NIVELA_API_SECRET` plain or SHA-1).
/// Revocable `niv_dev_*` device tokens are NEVER accepted for admin actions
/// (inviting phones/meshes, revoking devices, managing shares, editing mesh nodes, backups).
/// Authenticates admin actions: accepts the server master secret (`NIVELA_API_SECRET`, plain or SHA1)
/// OR an active, revocable `phone-admin` device token (`niv_dev_*`).
pub fn check_master_admin(state: &AppState, headers: &HeaderMap, query_secret: Option<&str>) -> bool {
    if state.api_secret.is_empty() {
        return true;
    }
    let candidate = extract_secret(headers, query_secret);
    if candidate == state.api_secret {
        return true;
    }
    let mut hasher = Sha1::new();
    hasher.update(state.api_secret.as_bytes());
    let expected_sha1 = hex::encode(hasher.finalize());
    if candidate.eq_ignore_ascii_case(&expected_sha1) {
        return true;
    }
    if candidate.starts_with("niv_dev_") {
        if let Ok(Some(dev)) = state.db.validate_device_token(&candidate) {
            return dev.role == "phone-admin";
        }
    }
    false
}

/// Authenticates a Mesh node strictly via an active, admin-invited Mesh node token
/// (`niv_dev_*` with `role == "mesh-node"`).
/// Master admin secrets (`NIVELA_API_SECRET`) and linked phone tokens (`role == "phone"`)
/// are NEVER accepted on Mesh endpoints.
pub fn authenticate_mesh_node(
    state: &AppState,
    headers: &HeaderMap,
    query_secret: Option<&str>,
) -> Option<crate::model::DeviceTokenSummary> {
    let candidate = extract_secret(headers, query_secret);
    if !candidate.starts_with("niv_dev_") {
        return None;
    }
    match state.db.validate_device_token(candidate) {
        Ok(Some(dev)) if dev.role == "mesh-node" => Some(dev),
        _ => None,
    }
}

/// Checks master admin OR any active linked device token (`niv_dev_*`).
/// Used for sensor reading ingestion, diary treatments, and authenticated reads.
pub fn check_device_secret(state: &AppState, headers: &HeaderMap, query_secret: Option<&str>) -> bool {
    if check_master_admin(state, headers, query_secret) {
        return true;
    }
    let candidate = extract_secret(headers, query_secret);
    candidate.starts_with("niv_dev_")
        && matches!(state.db.validate_device_token(candidate), Ok(Some(_)))
}

/// Como [`check_device_secret`], pero sin los nodos Mesh: solo traen lecturas, no deciden cómo se ven.
pub fn check_person_secret(state: &AppState, headers: &HeaderMap, query_secret: Option<&str>) -> bool {
    check_device_secret(state, headers, query_secret) && authenticate_mesh_node(state, headers, query_secret).is_none()
}

pub fn authorize_read(
    state: &AppState,
    headers: &HeaderMap,
    token: Option<&str>,
    secret: Option<&str>,
) -> Result<(bool, Option<String>), StatusCode> {
    if let Some(t) = token.filter(|s| !s.is_empty()) {
        return match state.db.validate_share(t) {
            Ok(Some(sh)) => Ok((true, Some(sh.label))),
            Ok(None) => Err(StatusCode::UNAUTHORIZED),
            Err(_) => Err(StatusCode::INTERNAL_SERVER_ERROR),
        };
    }
    if check_device_secret(state, headers, secret) {
        return Ok((false, None));
    }
    if state.public_read {
        return Ok((true, Some("Vista local".into())));
    }
    Err(StatusCode::UNAUTHORIZED)
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::Body;
    use axum::http::{Method, Request};
    use http_body_util::BodyExt;
    use serde_json::{json, Value};
    use std::path::PathBuf;
    use tower::ServiceExt;

    fn test_router(public_read: bool) -> (Router, PathBuf) {
        let tmp = std::env::temp_dir().join(format!(
            "nivela_http_{}.db",
            crate::db::random_hex(6)
        ));
        let db = Db::open(&tmp).unwrap();
        let push = PushService::init(&db, None, "mailto:test@nivela.local".into()).unwrap();
        let (tx, _) = broadcast::channel::<String>(32);
        let state = AppState {
            db,
            push,
            tx,
            api_secret: "super-secret-key".into(),
            public_read,
            low_limit: 70,
            high_limit: 180,
            tz_offset_secs: -6 * 3600,
            forecasts: Forecasts::default(),
        };
        let flags = AdapterFlags {
            enable_nightscout: true,
            enable_juggluco_compat: true,
        };
        (build_router(state, flags, None), tmp)
    }

    fn cleanup(path: &PathBuf) {
        let _ = std::fs::remove_file(path);
        let _ = std::fs::remove_file(format!("{}-wal", path.display()));
        let _ = std::fs::remove_file(format!("{}-shm", path.display()));
    }

    async fn read_body(resp: axum::response::Response) -> Vec<u8> {
        resp.into_body().collect().await.unwrap().to_bytes().to_vec()
    }

    #[tokio::test]
    async fn treatments_can_be_asked_by_dates_or_by_hours() {
        let (app, db_path) = test_router(true);
        let now_ms = chrono::Utc::now().timestamp_millis();
        let day = 86_400_000;
        let ask = |method: Method, uri: String, body: String| {
            let request = Request::builder()
                .method(method)
                .uri(uri)
                .header("content-type", "application/json")
                .header("api-secret", "super-secret-key")
                .body(Body::from(body))
                .unwrap();
            let app = app.clone();
            async move {
                let resp = app.oneshot(request).await.unwrap();
                assert_eq!(resp.status(), StatusCode::OK);
                serde_json::from_slice::<Value>(&read_body(resp).await).unwrap()
            }
        };
        let meals: Vec<Value> = [1, 45, 100]
            .iter()
            .map(|ago| json!({"_id": format!("meal-{ago}"), "eventType": "Carb Correction", "timestamp": now_ms - ago * day, "carbs": 45}))
            .collect();
        ask(Method::POST, "/api/nivela/treatments".into(), json!(meals).to_string()).await;
        let found = |query: String| {
            let asked = ask(Method::GET, format!("/api/nivela/treatments?{query}"), String::new());
            async move { asked.await.as_array().unwrap().iter().map(|t| t["_id"].as_str().unwrap().to_string()).collect::<Vec<_>>() }
        };

        // Older than the 30 days that hours can reach, and nothing outside the dates
        assert_eq!(found(format!("from={}&to={}&hours=720&count=10000", now_ms - 90 * day, now_ms - 2 * day)).await, ["meal-45"]);
        assert_eq!(found(format!("from={}", now_ms - 90 * day)).await, ["meal-1", "meal-45"]);
        // Without dates nothing changes
        assert_eq!(found("hours=9999".into()).await, ["meal-1"]);
        cleanup(&db_path);
    }

    #[tokio::test]
    async fn a_phone_can_ask_what_changed_in_the_diary() {
        let (app, db_path) = test_router(false);
        let now_ms = chrono::Utc::now().timestamp_millis();
        let ask = |method: Method, uri: String, body: String| {
            let request = Request::builder()
                .method(method)
                .uri(uri)
                .header("content-type", "application/json")
                .header("api-secret", "super-secret-key")
                .body(Body::from(body))
                .unwrap();
            let app = app.clone();
            async move {
                let resp = app.oneshot(request).await.unwrap();
                assert_eq!(resp.status(), StatusCode::OK);
                serde_json::from_slice::<Value>(&read_body(resp).await).unwrap()
            }
        };
        let changes = |since: i64| ask(Method::GET, format!("/api/nivela/treatments/changes?since={since}"), String::new());
        let save = |id: &str, carbs: i64| {
            let meal = json!({"_id": id, "eventType": "Carb Correction", "timestamp": now_ms - 400 * 86_400_000, "carbs": carbs});
            ask(Method::POST, "/api/nivela/treatments".into(), meal.to_string())
        };
        save("a", 10).await;
        let first = ask(Method::GET, "/api/nivela/treatments/changes".into(), String::new()).await;
        assert!(first["now"].as_i64().unwrap() >= now_ms);
        assert_eq!((&first["changed"], &first["deleted"]), (&json!([]), &json!([])), "la primera vez no cuenta lo de antes");

        let since = chrono::Utc::now().timestamp_millis() + 1;
        tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        // Lo que cuenta es cuándo se cambió, no de cuándo es la comida
        save("a", 20).await;
        save("b", 30).await;
        ask(Method::DELETE, "/api/nivela/treatments/b".into(), String::new()).await;
        let seen = changes(since).await;
        assert_eq!(seen["changed"].as_array().unwrap().iter().map(|t| (t["_id"].as_str().unwrap(), t["carbs"].as_f64().unwrap())).collect::<Vec<_>>(), [("a", 20.0)]);
        assert_eq!(seen["deleted"], json!(["b"]));
        // Deshacer el borrado
        save("b", 30).await;
        let seen = changes(since).await;
        assert_eq!((seen["changed"].as_array().unwrap().len(), &seen["deleted"]), (2, &json!([])));
        assert_eq!(changes(chrono::Utc::now().timestamp_millis() + 1_000).await["changed"], json!([]));

        let resp = app.oneshot(Request::builder().uri("/api/nivela/treatments/changes?since=1").body(Body::empty()).unwrap()).await.unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);
        cleanup(&db_path);
    }

    #[tokio::test]
    async fn phone_backups_are_kept_and_only_an_admin_downloads_them() {
        let (app, db_path) = test_router(true);
        let call = |method: Method, uri: String, key: String, body: Vec<u8>| {
            let app = app.clone();
            async move {
                let request = Request::builder().method(method).uri(uri).header("api-secret", key).body(Body::from(body)).unwrap();
                let resp = app.oneshot(request).await.unwrap();
                (resp.status(), read_body(resp).await)
            }
        };
        let admin = || "super-secret-key".to_string();
        let uri = || "/api/nivela/backups".to_string();
        let db = Db::open(&db_path).unwrap();
        let token = |role: &str| {
            let code = db.create_pair_code(role, "", "Pixel", 5).unwrap().code;
            db.redeem_pair_code(&code, None, None).unwrap().unwrap().1
        };
        let (phone, node) = (token("phone"), token("mesh-node"));
        let zip = |n: u8, size: usize| [b"PK\x03\x04".to_vec(), vec![n; size]].concat();

        for key in [String::new(), "otra".into(), node] {
            assert_eq!(call(Method::POST, uri(), key, zip(0, 10)).await.0, StatusCode::UNAUTHORIZED);
        }
        assert_eq!(call(Method::POST, uri(), phone.clone(), b"no es un zip".to_vec()).await.0, StatusCode::BAD_REQUEST);

        // Uno de otro teléfono no cuenta para el límite de este, y cabe aunque pase del límite de las demás rutas
        assert_eq!(call(Method::POST, uri(), admin(), zip(99, 9 * 1024 * 1024)).await.0, StatusCode::CREATED);
        for n in 1..=9 {
            assert_eq!(call(Method::POST, uri(), phone.clone(), zip(n, 10)).await.0, StatusCode::CREATED);
        }
        assert_eq!(call(Method::GET, uri(), phone.clone(), vec![]).await.0, StatusCode::UNAUTHORIZED);
        assert_eq!(call(Method::GET, uri(), String::new(), vec![]).await.0, StatusCode::UNAUTHORIZED);
        let (status, body) = call(Method::GET, uri(), admin(), vec![]).await;
        assert_eq!(status, StatusCode::OK);
        let found: Vec<Value> = serde_json::from_slice(&body).unwrap();
        assert_eq!(found.iter().map(|b| b["label"].as_str().unwrap()).collect::<Vec<_>>(), [vec!["Pixel"; 7], vec![""]].concat());
        assert_eq!(std::fs::read_dir(db.backups_dir()).unwrap().count(), 8);

        let one = format!("/api/nivela/backups/{}", found[0]["id"].as_str().unwrap());
        assert_eq!(call(Method::GET, one.clone(), admin(), vec![]).await, (StatusCode::OK, zip(9, 10)));
        assert_eq!(call(Method::GET, one, phone, vec![]).await.0, StatusCode::UNAUTHORIZED);
        for bad in ["nada", "..%2Fnivela", "%2Fetc%2Fpasswd"] {
            assert_eq!(call(Method::GET, format!("/api/nivela/backups/{bad}"), admin(), vec![]).await.0, StatusCode::NOT_FOUND);
        }
        std::fs::remove_dir_all(db.backups_dir()).unwrap();
        cleanup(&db_path);
    }

    #[tokio::test]
    async fn full_api_lifecycle_entries_reports_export_treatments_shares_mesh_and_backup() {
        let (app, db_path) = test_router(false);
        let now_ms = chrono::Utc::now().timestamp_millis();

        // 1) /health is always accessible
        let resp = app
            .clone()
            .oneshot(Request::builder().uri("/health").body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        // 2) Unauthorized POST rejected (401)
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/entries")
                    .header("content-type", "application/json")
                    .body(Body::from(r#"{"sgv":110}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        // 3) Push entries with SHA-1 api-secret (like Juggluco / Nightscout Uploader)
        let mut hasher = Sha1::new();
        hasher.update(b"super-secret-key");
        let sha1_secret = hex::encode(hasher.finalize());

        let payload = json!([
            {"_id": "x22000DEMO1#1", "sgv": 108, "date": now_ms - 15 * 60_000, "device": "x22000DEMO1"},
            {"_id": "x22000DEMO1#2", "sgv": 118, "date": now_ms - 10 * 60_000, "device": "x22000DEMO1"},
            {"_id": "x22000DEMO1#3", "sgv": 124, "date": now_ms - 5 * 60_000, "device": "x22000DEMO1"}
        ]);
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/v1/entries")
                    .header("content-type", "application/json")
                    .header("api-secret", &sha1_secret)
                    .body(Body::from(payload.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        // 4) Mesh ingest rejects master admin secret and requires a dedicated mesh-node token
        let mesh_body = json!({
            "nodeId": "rpi-bedroom",
            "name": "Recámara Pi",
            "sensorId": "x22000DEMO1",
            "rssi": -58,
            "entries": [{"sgv": 126, "date": now_ms - 60_000, "sensorId": "x22000DEMO1"}]
        });
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/mesh/ingest")
                    .header("content-type", "application/json")
                    .header("api-secret", "super-secret-key")
                    .body(Body::from(mesh_body.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/devices/pair-code")
                    .header("content-type", "application/json")
                    .header("api-secret", "super-secret-key")
                    .body(Body::from(r#"{"role":"mesh-node","label":"Recámara Pi","room":"Recámara"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::CREATED);
        let pair_json: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/devices/redeem")
                    .header("content-type", "application/json")
                    .body(Body::from(json!({"code": pair_json["code"]}).to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let mesh_token = serde_json::from_slice::<Value>(&read_body(resp).await).unwrap()["deviceToken"]
            .as_str()
            .unwrap()
            .to_string();

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/mesh/ingest")
                    .header("content-type", "application/json")
                    .header("api-secret", &mesh_token)
                    .body(Body::from(mesh_body.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        // 5) Treatments CRUD
        let trt_body = json!({"_id": "trt_1", "eventType": "Meal Bolus", "carbs": 45.0, "insulin": 4.5, "notes": "Desayuno"});
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/treatments")
                    .header("content-type", "application/json")
                    .header("api-secret", "super-secret-key")
                    .body(Body::from(trt_body.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        // 6) Create share token, verify read works with ?token= and fails after revoke
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/shares")
                    .header("content-type", "application/json")
                    .header("api-secret", "super-secret-key")
                    .body(Body::from(r#"{"label":"Endocrinóloga","expireHours":24}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::CREATED);
        let share: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        let token = share["token"].as_str().unwrap().to_string();

        // Read entries, sensors, report, export.csv, export.json using share token
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/nivela/entries?days=2&token={token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let entries_json: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(entries_json["count"].as_u64(), Some(4));

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/nivela/sensors?token={token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let sensors_json: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(sensors_json.as_array().unwrap().len(), 1);
        assert_eq!(sensors_json[0]["sensorId"], "x22000DEMO1");

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/nivela/report?days=14&token={token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let report_json: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(report_json["days"].as_i64(), Some(14));
        assert_eq!(report_json["stats"]["count"].as_u64(), Some(4));
        assert_eq!(report_json["treatmentsCount"].as_u64(), Some(1));
        assert!(!report_json["daily"].as_array().unwrap().is_empty());

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/nivela/export.csv?days=7&token={token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let csv_text = String::from_utf8(read_body(resp).await).unwrap();
        assert!(csv_text.starts_with("timestamp_ms,date_iso,sgv_mgdl"));
        assert_eq!(csv_text.lines().count(), 5); // header + 4 rows

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/nivela/export.json?days=7&token={token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let exp_json: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(exp_json["entriesCount"].as_u64(), Some(4));

        // 7) Admin backup returns valid SQLite binary (and rejects share token)
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/nivela/admin/backup?token={token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/nivela/admin/backup")
                    .header("api-secret", "super-secret-key")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let sqlite_bytes = read_body(resp).await;
        assert!(sqlite_bytes.starts_with(b"SQLite format 3\0"));

        // 8) Revoke share token -> subsequent read returns 401
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::DELETE)
                    .uri(format!("/api/nivela/shares/{token}"))
                    .header("api-secret", "super-secret-key")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(format!("/api/nivela/entries?token={token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        // 9) Delete treatment
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::DELETE)
                    .uri("/api/nivela/treatments/trt_1")
                    .header("api-secret", "super-secret-key")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        // 10) Web Push: VAPID key + subscribe + list + snooze + unsubscribe
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/nivela/push/vapid-key")
                    .header("api-secret", "super-secret-key")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let vapid_json: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert!(vapid_json["publicKey"].as_str().unwrap().len() >= 80);

        let sub_req = json!({
            "subscription": {
                "endpoint": "https://fcm.googleapis.com/fcm/send/test-device-1",
                "keys": {
                    "p256dh": "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4",
                    "auth": "BTBZMqHH6r4Tts7J_aSIgg"
                }
            },
            "label": "S26 Ultra",
            "unit": "mg/dL",
            "settings": {
                "on": true,
                "zones": {
                    "very-low": { "on": true, "limit": 65 },
                    "very-high": { "on": true, "limit": 260 },
                    "high": { "on": true, "limit": 190, "repeat": 90 }
                }
            }
        });
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/push/subscribe")
                    .header("content-type", "application/json")
                    .header("api-secret", "super-secret-key")
                    .body(Body::from(sub_req.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let sub_res: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(sub_res["veryLowLimit"].as_i64(), Some(65));
        assert_eq!(sub_res["veryHighLimit"].as_i64(), Some(260));
        assert_eq!(
            (sub_res["highOn"].as_bool(), sub_res["highLimit"].as_i64(), sub_res["highRepeatMinutes"].as_i64()),
            (Some(true), Some(190), Some(90))
        );

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/nivela/push/subscriptions")
                    .header("api-secret", "super-secret-key")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let subs_list: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(subs_list.as_array().unwrap().len(), 1);

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/push/snooze")
                    .header("content-type", "application/json")
                    .header("api-secret", "super-secret-key")
                    .body(Body::from(r#"{"endpoint":"https://fcm.googleapis.com/fcm/send/test-device-1","minutes":30}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/push/unsubscribe")
                    .header("content-type", "application/json")
                    .header("api-secret", "super-secret-key")
                    .body(Body::from(r#"{"endpoint":"https://fcm.googleapis.com/fcm/send/test-device-1"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        cleanup(&db_path);
    }

    #[tokio::test]
    async fn mesh_topology_optimal_source_and_leader_handoff_lifecycle() {
        let (app, db_path) = test_router(true);

        // Issue a dedicated mesh-node token (master admin secret must NOT be accepted on mesh endpoints)
        async fn issue_mesh_token(app: Router, label: &str, room: &str) -> String {
            let resp = app
                .clone()
                .oneshot(
                    Request::builder()
                        .method(Method::POST)
                        .uri("/api/nivela/devices/pair-code")
                        .header("content-type", "application/json")
                        .header("api-secret", "super-secret-key")
                        .body(Body::from(json!({"role":"mesh-node","label":label,"room":room}).to_string()))
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(resp.status(), StatusCode::CREATED);
            let pc: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
            let resp = app
                .clone()
                .oneshot(
                    Request::builder()
                        .method(Method::POST)
                        .uri("/api/nivela/devices/redeem")
                        .header("content-type", "application/json")
                        .body(Body::from(json!({"code": pc["code"]}).to_string()))
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(resp.status(), StatusCode::OK);
            serde_json::from_slice::<Value>(&read_body(resp).await).unwrap()["deviceToken"]
                .as_str()
                .unwrap()
                .to_string()
        }

        let mesh_token_1 = issue_mesh_token(app.clone(), "", "").await;
        let mesh_token_2 = issue_mesh_token(app.clone(), "", "").await;

        // Master admin secret MUST be rejected on all Mesh node endpoints
        for (uri, body) in [
            ("/api/nivela/mesh/heartbeat", r#"{"nodeId":"admin-node"}"#),
            ("/api/nivela/mesh/ingest", r#"{"nodeId":"admin-node","entries":[]}"#),
            ("/api/nivela/mesh/lease/acquire", r#"{"nodeId":"admin-node","sensorId":"x22000DEMO1"}"#),
            ("/api/nivela/mesh/lease/release", r#"{"nodeId":"admin-node","sensorId":"x22000DEMO1"}"#),
        ] {
            let resp = app
                .clone()
                .oneshot(
                    Request::builder()
                        .method(Method::POST)
                        .uri(uri)
                        .header("content-type", "application/json")
                        .header("api-secret", "super-secret-key")
                        .body(Body::from(body))
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(resp.status(), StatusCode::UNAUTHORIZED, "master admin must not authenticate on {uri}");
        }

        // Node 1 (laptop-sala, gatt-capable) reports weak RSSI (-78)
        let hb1 = json!({
            "nodeId": "laptop-sala",
            "name": "Laptop Sala",
            "room": "Sala",
            "platform": "linux-bluez",
            "capabilities": "passive,gatt",
            "uptimeSecs": 120,
            "version": "0.1.0",
            "sightings": [{
                "sensorId": "x22000DEMO1",
                "sensorType": "aidex-x",
                "mac": "AA:BB:CC:11:22:33",
                "name": "AiDEX X-22000DEMO1",
                "rssi": -78
            }]
        });
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/mesh/heartbeat")
                    .header("content-type", "application/json")
                    .header("api-secret", &mesh_token_1)
                    .body(Body::from(hb1.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        // Node 2 (rpi-cuarto, gatt-capable) reports stronger RSSI (-54)
        let hb2 = json!({
            "nodeId": "rpi-cuarto",
            "name": "Raspberry Cuarto",
            "room": "Recámara",
            "platform": "linux-bluez",
            "capabilities": "passive,gatt",
            "uptimeSecs": 300,
            "bluetoothSilentSecs": 7,
            "version": "0.1.0",
            "sightings": [{
                "sensorId": "x22000DEMO1",
                "sensorType": "aidex-x",
                "mac": "AA:BB:CC:11:22:33",
                "name": "AiDEX X-22000DEMO1",
                "rssi": -54
            }]
        });
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/mesh/heartbeat")
                    .header("content-type", "application/json")
                    .header("api-secret", &mesh_token_2)
                    .body(Body::from(hb2.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let hb2_json: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(hb2_json["directives"][0]["role"], "leader");

        // Topology picks rpi-cuarto as recommended optimal source
        let resp = app
            .clone()
            .oneshot(Request::builder().uri("/api/nivela/mesh/topology").body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let topo: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(topo["onlineNodes"].as_u64(), Some(2));
        assert_eq!(topo["sensors"][0]["recommendedNodeId"], "rpi-cuarto");
        let heard = |id: &str| topo["nodes"].as_array().unwrap().iter().find(|n| n["nodeId"] == id).unwrap()["bluetoothAgeSeconds"].as_i64();
        assert_eq!((heard("laptop-sala"), heard("rpi-cuarto").map(|s| (7..12).contains(&s))), (None, Some(true)));
        assert_eq!(topo["sensors"][0]["candidates"].as_array().unwrap().len(), 2);

        // rpi-cuarto acquires GATT lease -> granted
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/mesh/lease/acquire")
                    .header("content-type", "application/json")
                    .header("api-secret", &mesh_token_2)
                    .body(Body::from(r#"{"nodeId":"rpi-cuarto","sensorId":"x22000DEMO1","rssi":-54}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let dec1: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(dec1["granted"], true);

        // laptop-sala tries to acquire GATT lease -> denied (single active GATT guarantee)
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/mesh/lease/acquire")
                    .header("content-type", "application/json")
                    .header("api-secret", &mesh_token_1)
                    .body(Body::from(r#"{"nodeId":"laptop-sala","sensorId":"x22000DEMO1","rssi":-78}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let dec2: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(dec2["granted"], false);
        assert_eq!(dec2["leaderNodeId"], "rpi-cuarto");

        // rpi-cuarto releases lease -> voluntary handoff succeeds
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/mesh/lease/release")
                    .header("content-type", "application/json")
                    .header("api-secret", &mesh_token_2)
                    .body(Body::from(r#"{"nodeId":"rpi-cuarto","sensorId":"x22000DEMO1"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        // Clean delete of node
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::DELETE)
                    .uri("/api/nivela/mesh/nodes/rpi-cuarto")
                    .header("api-secret", "super-secret-key")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        // Now laptop-sala is sole node and can acquire lease cleanly
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/mesh/lease/acquire")
                    .header("content-type", "application/json")
                    .header("api-secret", &mesh_token_1)
                    .body(Body::from(r#"{"nodeId":"laptop-sala","sensorId":"x22000DEMO1","rssi":-78}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let dec3: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(dec3["granted"], true);
        assert_eq!(dec3["leaderNodeId"], "laptop-sala");

        // Rename mesh node -> user-set name/room sticks across subsequent heartbeats!
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::PATCH)
                    .uri("/api/nivela/mesh/nodes/laptop-sala")
                    .header("content-type", "application/json")
                    .header("api-secret", "super-secret-key")
                    .body(Body::from(r#"{"name":"Estudio Principal","room":"Estudio"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let renamed: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(renamed["name"], "Estudio Principal");
        assert_eq!(renamed["room"], "Estudio");

        // Subsequent heartbeat with old name does NOT overwrite user's locked name/room
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/mesh/heartbeat")
                    .header("content-type", "application/json")
                    .header("api-secret", &mesh_token_1)
                    .body(Body::from(hb1.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let resp = app
            .clone()
            .oneshot(Request::builder().uri("/api/nivela/mesh/nodes").body(Body::empty()).unwrap())
            .await
            .unwrap();
        let nodes: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(nodes[0]["name"], "Estudio Principal");
        assert_eq!(nodes[0]["room"], "Estudio");

        // Tarea «actualizar»: solo admin, solo nodos que saben hacerlo, y se entrega una única vez
        async fn send(app: &Router, uri: &str, secret: &str, body: Value) -> (StatusCode, Value) {
            let req = Request::builder()
                .method(Method::POST)
                .uri(uri)
                .header("content-type", "application/json")
                .header("api-secret", secret)
                .body(Body::from(body.to_string()))
                .unwrap();
            let resp = app.clone().oneshot(req).await.unwrap();
            let status = resp.status();
            (status, serde_json::from_slice(&read_body(resp).await).unwrap_or(Value::Null))
        }
        let tasks = "/api/nivela/mesh/nodes/laptop-sala/tasks";
        let hb = "/api/nivela/mesh/heartbeat";
        let beat = |version: &str| json!({"nodeId": "laptop-sala", "capabilities": "passive,gatt,update", "version": version});
        assert_eq!(send(&app, tasks, &mesh_token_1, json!({"type": "update"})).await.0, StatusCode::UNAUTHORIZED);
        assert_eq!(send(&app, tasks, "super-secret-key", json!({"type": "update"})).await.0, StatusCode::CONFLICT);
        send(&app, hb, &mesh_token_1, beat("0.2.1")).await;
        assert_eq!(send(&app, tasks, "super-secret-key", json!({"type": "shell"})).await.0, StatusCode::BAD_REQUEST);
        let (code, node) = send(&app, tasks, "super-secret-key", json!({"type": "update"})).await;
        assert_eq!((code, node["task"]["status"].as_str()), (StatusCode::ACCEPTED, Some("pending")));
        assert_eq!(send(&app, hb, &mesh_token_1, beat("0.2.1")).await.1["tasks"][0]["type"], "update");
        assert_eq!(send(&app, hb, &mesh_token_1, beat("0.2.1")).await.1["tasks"], json!([]));
        send(&app, hb, &mesh_token_1, beat("0.2.2")).await;
        let resp = app
            .clone()
            .oneshot(Request::builder().uri("/api/nivela/mesh/nodes").body(Body::empty()).unwrap())
            .await
            .unwrap();
        let nodes: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        let mine = nodes.as_array().unwrap().iter().find(|n| n["nodeId"] == "laptop-sala").unwrap();
        assert_eq!((mine["version"].as_str(), mine["task"]["status"].as_str()), (Some("0.2.2"), Some("done")));

        // Si falla, el registro llega solo al administrador: la lista puede ser pública
        let (_, node) = send(&app, tasks, "super-secret-key", json!({"type": "update"})).await;
        send(&app, hb, &mesh_token_1, beat("0.2.2")).await;
        let mut failed = beat("0.2.2");
        failed["task"] = json!({"id": node["task"]["id"], "status": "failed", "detail": "installer", "log": "Invalid handle"});
        send(&app, hb, &mesh_token_1, failed).await;
        for uri in ["/api/nivela/mesh/nodes", "/api/nivela/mesh/topology"] {
            for (secret, log) in [("super-secret-key", Some("Invalid handle")), (mesh_token_1.as_str(), None), ("", None)] {
                let req = Request::builder().uri(uri).header("api-secret", secret).body(Body::empty()).unwrap();
                let body: Value = serde_json::from_slice(&read_body(app.clone().oneshot(req).await.unwrap()).await).unwrap();
                let list = body.get("nodes").unwrap_or(&body).as_array().unwrap();
                let task = &list.iter().find(|n| n["nodeId"] == "laptop-sala").unwrap()["task"];
                assert_eq!((task["status"].as_str(), task["log"].as_str()), (Some("failed"), log), "{uri} {secret}");
            }
        }

        // A mesh-node token created with web-configured label/room ("Juegos") wins over CLI values
        let juegos_token = issue_mesh_token(app.clone(), "PC Juegos", "Juegos").await;
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/mesh/heartbeat")
                    .header("content-type", "application/json")
                    .header("api-secret", &juegos_token)
                    .body(Body::from(r#"{"nodeId":"win-pc","name":"DESKTOP-XYZ","room":"Otra"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let resp = app
            .clone()
            .oneshot(Request::builder().uri("/api/nivela/mesh/nodes").body(Body::empty()).unwrap())
            .await
            .unwrap();
        let nodes_after: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        let win_node = nodes_after
            .as_array()
            .unwrap()
            .iter()
            .find(|n| n["nodeId"] == "win-pc")
            .unwrap();
        assert_eq!(win_node["name"], "PC Juegos");
        assert_eq!(win_node["room"], "Juegos");

        // QR one-time pair code -> redeem once -> device token works -> revoke locks it out
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/devices/pair-code")
                    .header("content-type", "application/json")
                    .header("api-secret", "super-secret-key")
                    .body(Body::from(r#"{"role":"phone","label":"S26 Ultra"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::CREATED);
        let pc: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        let code = pc["code"].as_str().unwrap().to_string();
        assert_eq!(code.len(), 6);
        assert!(pc["qrUri"].as_str().unwrap().starts_with("nivela://pair?"));

        // Redeem once succeeds
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/devices/redeem")
                    .header("content-type", "application/json")
                    .body(Body::from(json!({"code": code, "label": "Mi Teléfono"}).to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let redeemed: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        let dev_id = redeemed["deviceId"].as_str().unwrap().to_string();
        let dev_token = redeemed["deviceToken"].as_str().unwrap().to_string();
        assert!(dev_token.starts_with("niv_dev_"));

        // Second redeem of same code is rejected (one-time)
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/devices/redeem")
                    .header("content-type", "application/json")
                    .body(Body::from(json!({"code": code}).to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        // Device token authenticates sensor readings + treatments cleanly...
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/entries")
                    .header("content-type", "application/json")
                    .header("x-device-token", &dev_token)
                    .body(Body::from(r#"{"sgv":115,"sensorId":"x22000DEMO1"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        // ...but a phone token CANNOT invite other devices, create shares, or connect/modify Mesh nodes!
        for (method, uri, body) in [
            (Method::POST, "/api/nivela/devices/pair-code", r#"{"role":"phone"}"#),
            (Method::GET, "/api/nivela/devices", ""),
            (Method::POST, "/api/nivela/shares", r#"{"label":"evil"}"#),
            (Method::POST, "/api/nivela/mesh/heartbeat", r#"{"nodeId":"rogue-node"}"#),
            (Method::POST, "/api/nivela/mesh/ingest", r#"{"nodeId":"rogue-node","entries":[]}"#),
            (Method::PATCH, "/api/nivela/mesh/nodes/n1", r#"{"name":"hacked"}"#),
        ] {
            let resp = app
                .clone()
                .oneshot(
                    Request::builder()
                        .method(method)
                        .uri(uri)
                        .header("content-type", "application/json")
                        .header("x-device-token", &dev_token)
                        .body(Body::from(body))
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(resp.status(), StatusCode::UNAUTHORIZED, "phone token must not access {uri}");
        }

        // Admin-invited mesh-node token CAN connect as a Mesh node, but still CANNOT invite devices
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/devices/pair-code")
                    .header("content-type", "application/json")
                    .header("api-secret", "super-secret-key")
                    .body(Body::from(r#"{"role":"mesh-node","label":"Sala"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::CREATED);
        let mpc: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        let mcode = mpc["code"].as_str().unwrap().to_string();
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/devices/redeem")
                    .header("content-type", "application/json")
                    .body(Body::from(json!({"code": mcode}).to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let mtok = serde_json::from_slice::<Value>(&read_body(resp).await).unwrap()["deviceToken"]
            .as_str()
            .unwrap()
            .to_string();

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/mesh/heartbeat")
                    .header("content-type", "application/json")
                    .header("x-device-token", &mtok)
                    .body(Body::from(r#"{"nodeId":"sala-pi","name":"Sala"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/devices/pair-code")
                    .header("content-type", "application/json")
                    .header("x-device-token", &mtok)
                    .body(Body::from(r#"{"role":"phone"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        // Revoke device -> token immediately rejected
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::DELETE)
                    .uri(format!("/api/nivela/devices/{dev_id}"))
                    .header("api-secret", "super-secret-key")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/entries")
                    .header("content-type", "application/json")
                    .header("x-device-token", &dev_token)
                    .body(Body::from(r#"{"sgv":116,"sensorId":"x22000DEMO1"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        // Phone-admin role: revocable admin token without exposing master NIVELA_API_SECRET
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/devices/pair-code")
                    .header("content-type", "application/json")
                    .header("api-secret", "super-secret-key")
                    .body(Body::from(r#"{"role":"phone-admin","label":"Mi Telefono Admin"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::CREATED);
        let admin_pair: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(admin_pair["role"], "phone-admin");

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/devices/redeem")
                    .header("content-type", "application/json")
                    .body(Body::from(json!({"code": admin_pair["code"]}).to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let redeemed_admin: Value = serde_json::from_slice(&read_body(resp).await).unwrap();
        assert_eq!(redeemed_admin["role"], "phone-admin");
        let admin_phone_tok = redeemed_admin["deviceToken"].as_str().unwrap().to_string();
        let admin_phone_id = redeemed_admin["deviceId"].as_str().unwrap().to_string();

        // Phone-admin can list devices & issue mesh codes without NIVELA_API_SECRET
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/nivela/devices")
                    .header("api-secret", &admin_phone_tok)
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/devices/pair-code")
                    .header("content-type", "application/json")
                    .header("api-secret", &admin_phone_tok)
                    .body(Body::from(r#"{"role":"mesh","room":"Sala"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::CREATED);

        // Phone-admin STILL cannot impersonate a mesh-node on /mesh/heartbeat
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::POST)
                    .uri("/api/nivela/mesh/heartbeat")
                    .header("content-type", "application/json")
                    .header("api-secret", &admin_phone_tok)
                    .body(Body::from(r#"{"nodeId":"spoof"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        // Master admin revokes phone-admin -> loses admin & read access immediately
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(Method::DELETE)
                    .uri(format!("/api/nivela/devices/{admin_phone_id}"))
                    .header("api-secret", "super-secret-key")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/nivela/devices")
                    .header("api-secret", &admin_phone_tok)
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        cleanup(&db_path);
    }

    async fn call(app: &Router, method: Method, uri: &str, secret: &str, body: Value) -> (StatusCode, Value) {
        let mut request = Request::builder().method(method).uri(uri).header("content-type", "application/json");
        if !secret.is_empty() {
            request = request.header("api-secret", secret);
        }
        let body = if body.is_null() { Body::empty() } else { Body::from(body.to_string()) };
        let resp = app.clone().oneshot(request.body(body).unwrap()).await.unwrap();
        let status = resp.status();
        (status, serde_json::from_slice(&read_body(resp).await).unwrap_or(Value::Null))
    }

    async fn token(app: &Router, role: &str) -> String {
        let (_, code) = call(app, Method::POST, "/api/nivela/devices/pair-code", ADMIN, json!({"role": role})).await;
        let (_, device) = call(app, Method::POST, "/api/nivela/devices/redeem", "", json!({"code": code["code"]})).await;
        device["deviceToken"].as_str().unwrap().to_string()
    }

    const ADMIN: &str = "super-secret-key";
    const SETTINGS: &str = "/api/nivela/settings";

    #[tokio::test]
    async fn the_server_sends_the_forecast_and_one_setting_changes_it_for_everyone() {
        let (app, db_path) = test_router(true);
        let (phone, node) = (token(&app, "phone").await, token(&app, "mesh-node").await);
        let now = chrono::Utc::now().timestamp_millis();
        let days = |from: i64, to: i64| -> Value {
            (from..to).map(|i| json!({"sgv": 120 + (i % 60 - 30).abs(), "date": now - 60_000 - i * 300_000, "sensorId": "S1"})).collect()
        };
        call(&app, Method::POST, "/api/nivela/entries", &phone, days(0, 288 * 12)).await;

        let (_, seen) = call(&app, Method::GET, "/api/nivela/overview?hours=2", "", Value::Null).await;
        assert_eq!(seen["personalForecast"], false);
        let points = seen["forecast"].as_array().unwrap();
        assert_eq!(points.len(), 7, "media hora");
        assert_eq!(points[0]["date"], seen["latest"]["date"]);
        assert_eq!(points[0]["mgdl"].as_f64(), seen["latest"]["sgv"].as_f64());

        // Ni quien solo mira ni un nodo lo pueden cambiar
        let on = json!({"personalForecast": true});
        for secret in ["", node.as_str(), "wrong"] {
            assert_eq!(call(&app, Method::PUT, SETTINGS, secret, on.clone()).await.0, StatusCode::UNAUTHORIZED);
        }
        let (status, kept) = call(&app, Method::PUT, SETTINGS, ADMIN, on).await;
        assert_eq!((status, &kept["personalForecast"]), (StatusCode::OK, &json!(true)));
        let (_, seen) = call(&app, Method::GET, "/api/nivela/overview?hours=2", "", Value::Null).await;
        assert_eq!(seen["personalForecast"], true);
        let points = seen["forecast"].as_array().unwrap();
        assert_eq!(points.len(), 25, "margen a dos horas");
        assert!(points[12]["line"] == true && points[13]["line"] == false);

        // El teléfono que no sabía del cambio recibe el más reciente; con uno posterior, gana el suyo
        let old = json!({"personalForecast": false, "changedMs": now - 1000});
        assert_eq!(call(&app, Method::PUT, SETTINGS, &phone, old).await.1, kept);
        let newer = json!({"personalForecast": false, "changedMs": kept["changedMs"].as_i64().unwrap() + 1});
        tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        assert_eq!(call(&app, Method::PUT, SETTINGS, &phone, newer).await.1["personalForecast"], false);

        // Sigue ahí al reiniciar
        assert!(Db::open(&db_path).unwrap().settings().changed_ms > kept["changedMs"].as_i64().unwrap());
        cleanup(&db_path);
    }

    #[tokio::test]
    async fn an_old_reading_has_no_forecast() {
        let (app, db_path) = test_router(true);
        let now = chrono::Utc::now().timestamp_millis();
        let entries: Value = (0..12).map(|i| json!({"sgv": 120, "date": now - 660_000 - i * 300_000, "sensorId": "S1"})).collect();
        call(&app, Method::POST, "/api/nivela/entries", ADMIN, entries).await;
        let (_, seen) = call(&app, Method::GET, "/api/nivela/overview", "", Value::Null).await;
        assert_eq!(seen["forecast"], json!([]));
        cleanup(&db_path);
    }

    #[tokio::test]
    async fn mesh_readings_take_the_calibration_of_the_phone() {
        let (app, db_path) = test_router(true);
        let (phone, node) = (token(&app, "phone").await, token(&app, "mesh-node").await);
        let now = chrono::Utc::now().timestamp_millis();
        let minutes = |m: i64| now - m * 60_000;
        let path = "/api/nivela/calibrations";
        let calibration = |b: f64| json!([{"sensorId": "s1", "points": [{"timeMs": minutes(60), "a": 1.0, "b": b}]}]);

        call(&app, Method::POST, "/api/nivela/entries", &phone, json!([{"sgv": 130, "date": minutes(10), "sensorId": "S1"}])).await;
        assert_eq!(call(&app, Method::PUT, path, &node, calibration(30.0)).await.0, StatusCode::UNAUTHORIZED);
        assert_eq!(call(&app, Method::PUT, path, &phone, calibration(9e9)).await.0, StatusCode::BAD_REQUEST);
        assert_eq!(call(&app, Method::PUT, path, &phone, calibration(30.0)).await.1["changed"], true);
        assert_eq!(call(&app, Method::PUT, path, &phone, calibration(30.0)).await.1["changed"], false);

        let ingest = json!({"nodeId": "n1", "rssi": -50, "entries": [{"sgv": 101, "date": minutes(5), "sensorId": "S1"}]});
        call(&app, Method::POST, "/api/nivela/mesh/ingest", &node, ingest).await;
        let seen = |v: Value| (v["sgv"].clone(), v["rawSgv"].clone(), v["delta"].clone());
        let latest = call(&app, Method::GET, "/api/nivela/overview", "", Value::Null).await.1["latest"].clone();
        assert_eq!(seen(latest), (json!(131), json!(101), json!(1.0)), "el cambio compara valores calibrados");

        let (_, all) = call(&app, Method::GET, "/api/nivela/entries", "", Value::Null).await;
        assert_eq!(seen(all["entries"][0].clone()).0, 130, "la del teléfono ya venía calibrada");
        assert!(all["entries"][0]["rawSgv"].is_null());
        let (_, all) = call(&app, Method::GET, "/api/v1/entries.json?count=1", "", Value::Null).await;
        assert_eq!(all[0]["sgv"], 131, "también por Nightscout");

        // Al borrarla en el teléfono vuelve el valor del sensor, porque nunca se perdió
        call(&app, Method::PUT, path, &phone, json!([{"sensorId": "S1", "points": []}])).await;
        let latest = call(&app, Method::GET, "/api/nivela/overview", "", Value::Null).await.1["latest"].clone();
        assert_eq!((latest["sgv"].clone(), latest["rawSgv"].is_null()), (json!(101), true));
        cleanup(&db_path);
    }

    #[tokio::test]
    async fn nightscout_apps_read_the_same_as_from_the_phone() {
        let (app, tmp) = test_router(false);
        let secret = "super-secret-key";
        let now_ms = chrono::Utc::now().timestamp_millis();
        let at = |minutes: i64| now_ms - minutes * 60_000;
        let readings: Vec<_> = (0..40).map(|m| json!({"_id": format!("A#{}", 40 - m), "sgv": 150 - m, "date": at(m), "device": "A", "direction": "FortyFiveUp"})).collect();
        assert_eq!(call(&app, Method::POST, "/api/v1/entries.json", secret, json!(readings)).await.0, StatusCode::OK);
        let meals = json!([
            {"_id": "b", "eventType": "Meal Bolus", "timestamp": at(5), "carbs": 30},
            {"_id": "a", "eventType": "Meal Bolus", "timestamp": at(90), "carbs": 45}
        ]);
        assert_eq!(call(&app, Method::POST, "/api/v1/treatments", secret, meals).await.0, StatusCode::OK);

        let get = |path: String| {
            let app = app.clone();
            async move {
                let (code, body) = call(&app, Method::GET, &path, secret, Value::Null).await;
                assert_eq!(code, StatusCode::OK, "{path}: {body}");
                body
            }
        };
        let count = |v: &Value| v.as_array().unwrap().len();
        assert_eq!(count(&get(format!("/api/v1/entries.json?find[date][$gte]={}&count=100", at(2))).await), 3);
        assert_eq!(get("/api/v1/entries/current.json".into()).await[0]["sgv"], 150);
        assert_eq!(get("/sgv.json?count=1".into()).await[0]["units_hint"], "mgdl");
        let face = get("/pebble?count=2".into()).await;
        assert_eq!((&face["bgs"][0]["sgv"], &face["bgs"][0]["bgdelta"], count(&face["bgs"])), (&json!("150"), &json!(5), 2));
        let now = get("/api/v2/properties".into()).await;
        assert_eq!((&now["bgnow"]["last"], &now["delta"]["display"], count(&now["buckets"])), (&json!(150), &json!("+5"), 4));
        let v3 = get("/api/v3/entries?sort$desc=date&limit=2&fields=sgv".into()).await;
        assert_eq!(v3["result"], json!([{"sgv": 150}, {"sgv": 149}]));
        assert_eq!(count(&get("/api/v1/treatments?find[carbs][$gt]=40".into()).await), 1);
        assert_eq!(count(&get("/api/v1/treatments?hours=1".into()).await), 1);
        assert_eq!(call(&app, Method::GET, "/api/v1/entries.json?find[date][$gte]=ayer", secret, Value::Null).await.0, StatusCode::BAD_REQUEST);
        assert_eq!(call(&app, Method::GET, "/api/v1/profile.json", secret, Value::Null).await.0, StatusCode::NOT_FOUND);

        // Lo borrado también se cuenta a quien sincroniza, aunque pida los cambios de uno en uno
        let first = get("/api/v3/treatments/history/0?limit=1".into()).await["result"].clone();
        assert_eq!(count(&first), 2, "llegaron juntos: no se cortan");
        let since = first[1]["srvModified"].as_i64().unwrap();
        tokio::time::sleep(std::time::Duration::from_millis(3)).await;
        assert_eq!(call(&app, Method::DELETE, "/api/nivela/treatments/a", secret, Value::Null).await.0, StatusCode::OK);
        let gone = get(format!("/api/v3/treatments/history/{since}")).await["result"].clone();
        assert_eq!((count(&gone), &gone[0]["_id"], &gone[0]["isValid"]), (1, &json!("a"), &json!(false)));
        assert_eq!(get("/api/v3/lastModified".into()).await["result"]["collections"]["treatments"], gone[0]["srvModified"]);

        // Sin clave no se lee nada, salvo el estado
        for path in ["/pebble", "/api/v2/properties", "/api/v3/entries", "/api/v1/entries/current", "/api/v2/authorization/request/mala"] {
            assert_eq!(call(&app, Method::GET, path, "", Value::Null).await.0, StatusCode::UNAUTHORIZED, "{path}");
        }
        assert_eq!(call(&app, Method::GET, "/status.json", "", Value::Null).await.1["hasLatest"], true);
        // Un enlace compartido vale como token, también cambiado por un permiso, y no deja escribir
        let (_, share) = call(&app, Method::POST, "/api/nivela/shares", secret, json!({"label": "Reloj"})).await;
        let token = share["token"].as_str().unwrap();
        let (code, permit) = call(&app, Method::GET, &format!("/api/v2/authorization/request/token={token}"), "", Value::Null).await;
        assert_eq!((code, permit["token"].as_str()), (StatusCode::OK, Some(token)));
        assert_eq!(call(&app, Method::GET, "/api/v3/entries", token, Value::Null).await.0, StatusCode::OK);
        assert_eq!(call(&app, Method::GET, &format!("/pebble?token={token}"), "", Value::Null).await.0, StatusCode::OK);
        assert_eq!(call(&app, Method::POST, "/api/v1/entries", token, json!([])).await.0, StatusCode::UNAUTHORIZED);
        let _ = std::fs::remove_file(tmp);
    }

    #[tokio::test]
    async fn a_mixed_upload_keeps_everything_that_is_good() {
        let (app, tmp) = test_router(false);
        let secret = "super-secret-key";
        let now_ms = chrono::Utc::now().timestamp_millis();
        let iso = nivela_glucose::nightscout::iso(now_ms - 60_000);
        let mixed = json!([
            {"type": "sgv", "sgv": 120.0, "date": now_ms as f64, "device": "A", "direction": null, "rssi": null},
            {"type": "sgv", "sgv": "118", "dateString": iso, "device": "A"},
            {"type": "mbg", "mbg": 131, "date": now_ms - 120_000, "device": "meter"},
            {"type": "cal", "slope": 1, "intercept": 0, "scale": 1, "date": now_ms},
            {"type": "sgv", "date": now_ms}
        ]);
        for _ in 0..2 {
            let (code, body) = call(&app, Method::POST, "/api/v1/entries", secret, mixed.clone()).await;
            assert_eq!((code, &body["received"], &body["ignored"]), (StatusCode::OK, &json!(5), &json!(2)), "{body}");
        }
        let (_, list) = call(&app, Method::GET, "/api/v1/entries.json", secret, Value::Null).await;
        assert_eq!(list.as_array().unwrap().iter().map(|e| e["sgv"].as_i64().unwrap()).collect::<Vec<_>>(), [120, 118]);
        let (_, diary) = call(&app, Method::GET, "/api/v1/treatments", secret, Value::Null).await;
        assert_eq!((diary.as_array().unwrap().len(), &diary[0]["eventType"], &diary[0]["glucose"]), (1, &json!("BG Check"), &json!(131.0)));
        assert_eq!(call(&app, Method::POST, "/api/v1/entries", secret, json!([{"type": "sgv"}])).await.0, StatusCode::BAD_REQUEST);

        let meal = json!({"eventType": "Meal Bolus", "created_at": iso, "timestamp": iso, "carbs": "45", "insulin": null, "glucose": 5.5, "units": "mmol", "duration": 0.0});
        assert_eq!(call(&app, Method::POST, "/api/v1/treatments", secret, meal).await.0, StatusCode::OK);
        let (_, diary) = call(&app, Method::GET, "/api/v1/treatments?find[eventType]=Meal+Bolus", secret, Value::Null).await;
        assert_eq!((&diary[0]["carbs"], &diary[0]["glucose"], &diary[0]["date"]), (&json!(45.0), &json!(99.0), &json!(now_ms - 60_000)));
        let _ = std::fs::remove_file(tmp);
    }

    #[tokio::test]
    async fn what_the_app_exports_can_be_uploaded_here() {
        use nivela_glucose::nightscout::{export, Entry, Treatment};
        let (app, tmp) = test_router(false);
        let secret = "super-secret-key";
        let now_ms = chrono::Utc::now().timestamp_millis();
        let entries: Vec<_> = (0..30).rev().map(|m| Entry { time_ms: now_ms - m * 300_000, mgdl: 100 + m as i32, ..Entry::default() }).collect();
        let meal = Treatment {
            id: "comida".into(), time_ms: now_ms - 600_000, event_type: "Carb Correction".into(), carbs: Some(12.5), insulin: None, duration_mins: None,
            glucose_mgdl: None, notes: Some("Pan".into()), entered_by: "Nivela".into(), modified_ms: 0, valid: true,
        };
        let file: Value = serde_json::from_str(&export(&entries, &[meal], now_ms)).unwrap();
        for _ in 0..2 {
            assert_eq!(call(&app, Method::POST, "/api/v1/entries", secret, file["entries"].clone()).await.0, StatusCode::OK);
            assert_eq!(call(&app, Method::POST, "/api/v1/treatments", secret, file["treatments"].clone()).await.0, StatusCode::OK);
        }
        let (_, all) = call(&app, Method::GET, "/api/v1/entries.json?count=100", secret, Value::Null).await;
        let pairs: Vec<_> = all.as_array().unwrap().iter().map(|e| (e["date"].as_i64().unwrap(), e["sgv"].as_i64().unwrap() as i32)).collect();
        assert_eq!(pairs, entries.iter().rev().map(|e| (e.time_ms, e.mgdl)).collect::<Vec<_>>());
        let (_, diary) = call(&app, Method::GET, "/api/v1/treatments", secret, Value::Null).await;
        assert_eq!((diary.as_array().unwrap().len(), &diary[0]["_id"], &diary[0]["carbs"], &diary[0]["notes"]), (1, &json!("comida"), &json!(12.5), &json!("Pan")));
        let _ = std::fs::remove_file(tmp);
    }
}
