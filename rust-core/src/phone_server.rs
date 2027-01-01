//! On-demand lightweight HTTP server for adding playlists, custom parsers
//! (.js / .zip / .json), mirror configs, or backups from a phone browser.
//! Starts ONLY when the user opens the "From Phone" dialog and stops on close.

use crate::db::Database;
use crate::js_runtime::{install_zip_parser, validate_user_parser_id};
use crate::models::{SourceRecord, UserParserRecord, now_millis, now_unix};
use crate::sync_v1;
use axum::{
    Json, Router,
    body::Bytes,
    extract::{Query, Request, State},
    http::{HeaderMap, HeaderName, HeaderValue, StatusCode, header},
    middleware::{self, Next},
    response::{Html, IntoResponse, Response},
    routing::{get, post},
};
use ring::hmac;
use ring::rand::{SecureRandom, SystemRandom};
use serde::Deserialize;
use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tokio::net::TcpListener;
use tokio::sync::oneshot;

const MAX_PARSER_CODE_BYTES: usize = 2 * 1024 * 1024;
const MAX_PARSER_ZIP_BYTES: usize = 8 * 1024 * 1024;
const MAX_SYNC_IMPORT_BYTES: usize = 16 * 1024 * 1024;

#[derive(Clone)]
struct PhoneState {
    db: Database,
    token: String,
    allowed_origin: String,
    port: u16,
    on_parser_changed: Arc<dyn Fn() + Send + Sync>,
    import_count: Arc<AtomicU64>,
}

fn ct_eq_secret(provided: &[u8], expected: &[u8]) -> bool {
    let key = hmac::Key::new(hmac::HMAC_SHA256, b"sergplayer-phone-auth-v1");
    let expected_tag = hmac::sign(&key, expected);
    hmac::verify(&key, provided, expected_tag.as_ref()).is_ok()
}

fn generate_session_token() -> Result<String, String> {
    let mut buf = [0u8; 16];
    let rng = SystemRandom::new();
    rng.fill(&mut buf)
        .map_err(|_| "CSPRNG failure generating phone session token".to_string())?;
    Ok(hex::encode(buf))
}

async fn owasp_headers_middleware(req: Request, next: Next) -> Response {
    let mut resp = next.run(req).await;
    let headers = resp.headers_mut();
    headers.remove(header::SERVER);
    headers.remove(HeaderName::from_static("x-powered-by"));
    headers.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    headers.insert(header::X_FRAME_OPTIONS, HeaderValue::from_static("DENY"));
    headers.insert(
        header::REFERRER_POLICY,
        HeaderValue::from_static("no-referrer"),
    );
    headers.insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("no-store, max-age=0"),
    );
    headers.insert(
        HeaderName::from_static("cross-origin-opener-policy"),
        HeaderValue::from_static("same-origin"),
    );
    headers.insert(
        HeaderName::from_static("cross-origin-resource-policy"),
        HeaderValue::from_static("same-origin"),
    );
    headers.insert(
        HeaderName::from_static("x-dns-prefetch-control"),
        HeaderValue::from_static("off"),
    );
    headers.insert(
        HeaderName::from_static("x-permitted-cross-domain-policies"),
        HeaderValue::from_static("none"),
    );
    headers.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static(
            "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; form-action 'self'; object-src 'none'; frame-ancestors 'none'",
        ),
    );
    resp
}

fn check_phone_auth(st: &PhoneState, headers: &HeaderMap) -> Result<(), (StatusCode, Json<serde_json::Value>)> {
    let Some(host_val) = headers.get(header::HOST).and_then(|v| v.to_str().ok()) else {
        return Err((
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({"ok": false, "error": "Missing Host header"})),
        ));
    };
    let host_lc = host_val.trim().to_lowercase();
    let expected_host = st.allowed_origin.trim_start_matches("http://").to_lowercase();
    let loopback_host = format!("127.0.0.1:{}", st.port);
    let localhost_host = format!("localhost:{}", st.port);
    if host_lc != expected_host && host_lc != loopback_host && host_lc != localhost_host {
        return Err((
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({"ok": false, "error": "Invalid Host"})),
        ));
    }
    if let Some(origin) = headers.get(header::ORIGIN).and_then(|v| v.to_str().ok()) {
        let orig = origin.trim().trim_end_matches('/');
        let loopback_origin = format!("http://127.0.0.1:{}", st.port);
        if orig != st.allowed_origin && orig != loopback_origin {
            return Err((
                StatusCode::FORBIDDEN,
                Json(serde_json::json!({"ok": false, "error": "Invalid Origin"})),
            ));
        }
    }
    let provided = headers
        .get("x-sp-token")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if st.token.is_empty() || !ct_eq_secret(provided.as_bytes(), st.token.as_bytes()) {
        return Err((
            StatusCode::UNAUTHORIZED,
            Json(serde_json::json!({"ok": false, "error": "Unauthorized: scan the QR code again"})),
        ));
    }
    Ok(())
}

pub struct PhoneServerHandle {
    pub url: String,
    pub port: u16,
    import_count: Arc<AtomicU64>,
    stop: Option<oneshot::Sender<()>>,
}

impl PhoneServerHandle {
    pub fn stop(mut self) {
        if let Some(tx) = self.stop.take() {
            let _ = tx.send(());
        }
    }
}

pub struct PhoneServerManager {
    active: Arc<Mutex<Option<PhoneServerHandle>>>,
}

impl PhoneServerManager {
    pub fn new() -> Self {
        Self {
            active: Arc::new(Mutex::new(None)),
        }
    }

    // NOT cancel-safe: binds an ephemeral socket and spawns the phone HTTP server task.
    pub async fn start(
        &self,
        db: Database,
        on_parser_changed: Arc<dyn Fn() + Send + Sync>,
    ) -> Result<String, String> {
        self.stop();
        let listener = TcpListener::bind("0.0.0.0:0")
            .await
            .map_err(|e| format!("phone bind: {e}"))?;
        let port = listener.local_addr().map_err(|e| e.to_string())?.port();
        let ip = local_ipv4().await.unwrap_or_else(|| "127.0.0.1".to_string());
        let token = generate_session_token()?;
        let allowed_origin = format!("http://{ip}:{port}");
        let url = format!("{allowed_origin}/?t={token}");

        let import_count = Arc::new(AtomicU64::new(0));
        let state = PhoneState {
            db,
            token,
            allowed_origin,
            port,
            on_parser_changed,
            import_count: Arc::clone(&import_count),
        };
        let app = Router::new()
            .route("/", get(index_page))
            .route("/api/sources", get(list_sources_api))
            .route("/api/playlist", post(add_playlist))
            .route("/api/playlist/delete", post(delete_playlist_api))
            .route("/api/parser", post(add_parser))
            .route("/api/parser-zip", post(add_parser_zip))
            .route("/api/profiles-export.zip", get(export_profiles_zip_api))
            .route("/api/profiles-import", post(import_profiles_api))
            .layer(middleware::from_fn(owasp_headers_middleware))
            .with_state(state);

        let (tx, rx) = oneshot::channel::<()>();
        tokio::spawn(async move {
            let _ = axum::serve(
                listener,
                app.into_make_service_with_connect_info::<SocketAddr>(),
            )
            .with_graceful_shutdown(async move {
                let _ = rx.await;
            })
            .await;
        });

        if let Ok(mut guard) = self.active.lock() {
            *guard = Some(PhoneServerHandle {
                url: url.clone(),
                port,
                import_count,
                stop: Some(tx),
            });
        }
        Ok(url)
    }

    pub fn stop(&self) {
        if let Ok(mut guard) = self.active.lock()
            && let Some(h) = guard.take()
        {
            h.stop();
        }
    }

    pub fn status_url(&self) -> Option<String> {
        self.active.lock().ok()?.as_ref().map(|h| h.url.clone())
    }

    pub fn status_info(&self) -> (Option<String>, u64) {
        let Ok(guard) = self.active.lock() else {
            return (None, 0);
        };
        match guard.as_ref() {
            Some(h) => (Some(h.url.clone()), h.import_count.load(Ordering::Relaxed)),
            None => (None, 0),
        }
    }
}

impl Default for PhoneServerManager {
    fn default() -> Self {
        Self::new()
    }
}

async fn index_page() -> Html<&'static str> {
    Html(PHONE_HTML)
}

#[derive(Deserialize)]
struct AddPlaylistReq {
    name: String,
    url: String,
    #[serde(rename = "type")]
    source_type: Option<String>,
    #[serde(rename = "epgUrl")]
    epg_url: Option<String>,
    username: Option<String>,
    password: Option<String>,
}

#[derive(Deserialize)]
struct DeleteSourceReq {
    id: String,
}

async fn list_sources_api(
    State(st): State<PhoneState>,
    headers: HeaderMap,
) -> impl IntoResponse {
    if let Err(err) = check_phone_auth(&st, &headers) {
        return err;
    }
    let db = st.db.clone();
    let sources = match tokio::task::spawn_blocking(move || db.list_sources()).await {
        Ok(list) => list,
        Err(e) => {
            tracing::error!("phone list_sources join failed: {e}");
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "error": "Failed to load sources"})),
            );
        }
    };
    // Strip credentials (username/password) from LAN API responses
    let list: Vec<serde_json::Value> = sources
        .into_iter()
        .map(|s| {
            serde_json::json!({
                "id": s.id,
                "name": s.name,
                "url": s.url,
                "type": s.source_type,
                "parserId": s.parser_id,
                "enabled": s.enabled,
                "builtin": s.builtin,
                "sortOrder": s.sort_order,
                "epgUrl": s.epg_url,
            })
        })
        .collect();
    (StatusCode::OK, Json(serde_json::json!({"ok": true, "sources": list})))
}

async fn delete_playlist_api(
    State(st): State<PhoneState>,
    headers: HeaderMap,
    Json(req): Json<DeleteSourceReq>,
) -> impl IntoResponse {
    if let Err(err) = check_phone_auth(&st, &headers) {
        return err;
    }
    let db = st.db.clone();
    let id = req.id;
    match tokio::task::spawn_blocking(move || db.delete_source(&id)).await {
        Ok(Ok(())) => (StatusCode::OK, Json(serde_json::json!({"ok": true}))),
        Ok(Err(e)) => {
            tracing::error!("phone delete_source failed: {e}");
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "error": "Failed to delete source"})),
            )
        }
        Err(e) => {
            tracing::error!("phone delete_source join failed: {e}");
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "error": "Failed to delete source"})),
            )
        }
    }
}

async fn add_playlist(
    State(st): State<PhoneState>,
    headers: HeaderMap,
    Json(req): Json<AddPlaylistReq>,
) -> impl IntoResponse {
    if let Err(err) = check_phone_auth(&st, &headers) {
        return err;
    }
    let url = req.url.trim().to_string();
    if url.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"ok": false, "error": "Empty URL"})),
        );
    }
    let name = if req.name.trim().is_empty() {
        "Playlist".to_string()
    } else {
        req.name.trim().to_string()
    };
    let s_type = req.source_type.unwrap_or_else(|| {
        let lower = url.to_lowercase();
        let path = lower.split('?').next().unwrap_or(&lower);
        if path.ends_with(".xml") {
            "fxml".into()
        } else if path.ends_with(".json") {
            "json".into()
        } else {
            "m3u".into()
        }
    });
    let id = format!("user:{}", now_millis());
    let rec = SourceRecord {
        id,
        name,
        url,
        source_type: s_type,
        parser_id: None,
        enabled: true,
        builtin: false,
        sort_order: 200,
        epg_url: req.epg_url.filter(|s| !s.trim().is_empty()),
        username: req.username.filter(|s| !s.trim().is_empty()),
        password: req.password.filter(|s| !s.trim().is_empty()),
    };
    let rec_id = rec.id.clone();
    let db = st.db.clone();
    match tokio::task::spawn_blocking(move || db.upsert_source(&rec)).await {
        Ok(Ok(())) => (
            StatusCode::OK,
            Json(serde_json::json!({"ok": true, "id": rec_id})),
        ),
        Ok(Err(e)) => {
            tracing::error!("phone upsert_source failed: {e}");
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "error": "Failed to save playlist"})),
            )
        }
        Err(e) => {
            tracing::error!("phone upsert_source join failed: {e}");
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "error": "Failed to save playlist"})),
            )
        }
    }
}

async fn add_parser_zip(
    State(st): State<PhoneState>,
    headers: HeaderMap,
    body: Bytes,
) -> impl IntoResponse {
    if let Err(err) = check_phone_auth(&st, &headers) {
        return err;
    }
    if body.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"ok": false, "error": "Empty ZIP payload"})),
        );
    }
    if body.len() > MAX_PARSER_ZIP_BYTES {
        return (
            StatusCode::PAYLOAD_TOO_LARGE,
            Json(serde_json::json!({"ok": false, "error": "ZIP package exceeds 8 MiB limit"})),
        );
    }
    let db = st.db.clone();
    match tokio::task::spawn_blocking(move || install_zip_parser(&db, &body)).await {
        Ok(Ok(rec)) => {
            (st.on_parser_changed)();
            (
                StatusCode::OK,
                Json(serde_json::json!({"ok": true, "id": rec.id, "name": rec.name})),
            )
        }
        Ok(Err(e)) => {
            tracing::warn!("phone install_zip_parser rejected: {e}");
            (
                StatusCode::BAD_REQUEST,
                Json(serde_json::json!({"ok": false, "error": "Invalid parser ZIP package"})),
            )
        }
        Err(e) => {
            tracing::error!("phone install_zip_parser join failed: {e}");
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "error": "Failed to install parser"})),
            )
        }
    }
}

#[derive(Deserialize)]
struct AddParserReq {
    id: Option<String>,
    name: Option<String>,
    format: Option<String>, // "js" | "json"
    code: String,
    manifest: Option<String>,
}

async fn add_parser(
    State(st): State<PhoneState>,
    headers: HeaderMap,
    Json(req): Json<AddParserReq>,
) -> impl IntoResponse {
    if let Err(err) = check_phone_auth(&st, &headers) {
        return err;
    }
    if req.code.trim().is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"ok": false, "error": "Пустой код парсера"})),
        );
    }
    if req.code.len() > MAX_PARSER_CODE_BYTES {
        return (
            StatusCode::PAYLOAD_TOO_LARGE,
            Json(serde_json::json!({"ok": false, "error": "Код парсера превышает 2 МБ"})),
        );
    }
    let fmt = req.format.unwrap_or_else(|| {
        if req.code.trim_start().starts_with('{') {
            "json".into()
        } else {
            "js".into()
        }
    });
    let id = req
        .id
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| format!("user.parser.{}", now_millis()));
    if id.starts_with("sp.") {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"ok": false, "error": "Reserved parser id prefix (sp.*)"})),
        );
    }
    if let Err(e) = validate_user_parser_id(&id) {
        tracing::warn!("phone parser id rejected: {e}");
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"ok": false, "error": "Invalid or reserved parser ID"})),
        );
    }
    let name = req
        .name
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| id.clone());
    let manifest = req.manifest.unwrap_or_else(|| {
        serde_json::json!({
            "schema": 1,
            "kind": "parser",
            "id": id,
            "name": name,
            "version": "1.0.0",
        })
        .to_string()
    });
    let rec = UserParserRecord {
        id: id.clone(),
        name,
        version: "1.0.0".into(),
        kind: if fmt == "json" { "json-parser".into() } else { "parser".into() },
        format: fmt,
        manifest_json: manifest,
        enabled: true,
        builtin: false,
        installed_at: now_unix(),
    };
    let db = st.db.clone();
    let code = req.code;
    match tokio::task::spawn_blocking(move || db.upsert_user_parser(&rec, &code)).await {
        Ok(Ok(())) => {
            (st.on_parser_changed)();
            (
                StatusCode::OK,
                Json(serde_json::json!({"ok": true, "id": id})),
            )
        }
        Ok(Err(e)) => {
            tracing::error!("phone upsert_user_parser failed: {e}");
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "error": "Failed to save parser"})),
            )
        }
        Err(e) => {
            tracing::error!("phone upsert_user_parser join failed: {e}");
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"ok": false, "error": "Failed to save parser"})),
            )
        }
    }
}

async fn export_profiles_zip_api(
    State(st): State<PhoneState>,
    headers: HeaderMap,
    Query(q): Query<HashMap<String, String>>,
) -> Response {
    let header_tok = headers.get("x-sp-token").and_then(|v| v.to_str().ok()).unwrap_or("");
    let query_tok = q.get("t").map(String::as_str).unwrap_or("");
    let provided = if !header_tok.is_empty() { header_tok } else { query_tok };
    if st.token.is_empty() || !ct_eq_secret(provided.as_bytes(), st.token.as_bytes()) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(serde_json::json!({"ok": false, "error": "Unauthorized"})),
        )
            .into_response();
    }
    let db = st.db.clone();
    match tokio::task::spawn_blocking(move || {
        sync_v1::encode_sync_zip(&sync_v1::export_all_profiles_archive(&db))
    })
    .await
    {
        Ok(Ok(bytes)) => (
            StatusCode::OK,
            [
                (header::CONTENT_TYPE, "application/zip"),
                (
                    header::CONTENT_DISPOSITION,
                    "attachment; filename=\"sergplayer-profiles.zip\"",
                ),
            ],
            bytes,
        )
            .into_response(),
        _ => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({"ok": false, "error": "Failed to export profiles"})),
        )
            .into_response(),
    }
}

async fn import_profiles_api(
    State(st): State<PhoneState>,
    headers: HeaderMap,
    body: Bytes,
) -> impl IntoResponse {
    if let Err(err) = check_phone_auth(&st, &headers) {
        return err;
    }
    if body.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"ok": false, "error": "Empty payload"})),
        );
    }
    if body.len() > MAX_SYNC_IMPORT_BYTES {
        return (
            StatusCode::PAYLOAD_TOO_LARGE,
            Json(serde_json::json!({"ok": false, "error": "Archive exceeds 16 MiB limit"})),
        );
    }
    let db = st.db.clone();
    match tokio::task::spawn_blocking(move || sync_v1::import_sync_bytes(&db, &body)).await {
        Ok(Ok(merged)) => {
            st.import_count.fetch_add(1, Ordering::Relaxed);
            (
                StatusCode::OK,
                Json(serde_json::json!({"ok": true, "merged": merged})),
            )
        }
        Ok(Err(e)) => (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"ok": false, "error": e})),
        ),
        Err(_) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({"ok": false, "error": "Failed to merge profiles"})),
        ),
    }
}

async fn local_ipv4() -> Option<String> {
    let sock = tokio::net::UdpSocket::bind("0.0.0.0:0").await.ok()?;
    sock.connect("8.8.8.8:80").await.ok()?;
    Some(sock.local_addr().ok()?.ip().to_string())
}

const PHONE_HTML: &str = r#"<!doctype html>
<html lang="ru">
<head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>sergPlayer Lite — Добавить с телефона</title>
<style>
body{background:#0f141c;color:#e8eef7;font-family:system-ui,sans-serif;max-width:520px;margin:0 auto;padding:18px}
h1{font-size:20px;margin:0 0 14px}
section{background:#18212e;border:1px solid #2b384d;border-radius:10px;padding:14px;margin-bottom:14px}
label{display:block;font-size:13px;color:#9fb0c8;margin:8px 0 4px}
input,textarea,select{width:100%;box-sizing:border-box;background:#0d131b;color:#fff;border:1px solid #33435c;border-radius:8px;padding:10px;font-size:15px}
button{margin-top:12px;width:100%;padding:12px;background:#2f7bf6;color:#fff;border:0;border-radius:8px;font-size:15px;font-weight:600}
#msg{margin-top:10px;font-size:14px;min-height:20px}
</style>
</head>
<body>
<h1>sergPlayer Lite</h1>
<section id="profiles">
<h2>Профили и синхронизация (webOS / Android)</h2>
<button onclick="downloadProfiles()">Скачать архив профилей (.zip)</button>
<label>Объединить из файла (.zip / .json)</label><input id="prFile" type="file" accept=".zip,.json">
<button onclick="uploadProfiles()">Загрузить и объединить профили</button>
</section>
<section>
<h2>Playlist (M3U / FXML / JSON / Xtream)</h2>
<label>Name</label><input id="plName" placeholder="My IPTV">
<label>URL / Xtream Host</label><input id="plUrl" placeholder="https://example.com/list.m3u">
<label>Type</label><select id="plType" onchange="toggleXtream()"><option value="m3u">M3U / M3U8</option><option value="fxml">FXML / XML</option><option value="json">JSON</option><option value="xtream">Xtream Codes</option></select>
<div id="xtBox" style="display:none"><label>Username</label><input id="xtUser"><label>Password</label><input id="xtPass" type="password"></div>
<label>EPG URL (optional)</label><input id="plEpg" placeholder="http://epg.example/epg.xml.gz">
<button onclick="sendPlaylist()">Add Playlist</button>
</section>
<section>
<h2>Parser (.zip / .js / .json)</h2>
<label>Upload .zip package</label><input id="paZip" type="file" accept=".zip">
<button onclick="sendZip()">Upload .zip Parser</button>
<label>Name</label><input id="paName" placeholder="My parser">
<label>Format</label><select id="paFmt"><option value="js">sergPlayer JS (sp.*)</option><option value="json">Declarative JSON/CSS</option></select>
<label>Code</label><textarea id="paCode" rows="6" placeholder="main.js or JSON schema"></textarea>
<button onclick="sendParser()">Install Code Parser</button>
</section>
<div id="msg"></div>
<script>
const SP_TOKEN=(new URLSearchParams(location.search)).get('t')||'';
const msg=(t,ok)=>{const e=document.getElementById('msg');e.textContent=t;e.style.color=ok?'#4ade80':'#f87171'};
function toggleXtream(){document.getElementById('xtBox').style.display=plType.value==='xtream'?'block':'none';}
async function downloadProfiles(){
  location.href='/api/profiles-export.zip?t='+encodeURIComponent(SP_TOKEN);
}
async function uploadProfiles(){
  const f=prFile.files&&prFile.files[0]; if(!f){msg('Выберите файл .zip или .json',false);return;}
  const r=await fetch('/api/profiles-import',{method:'POST',headers:{'X-SP-Token':SP_TOKEN},body:await f.arrayBuffer()});
  const d=await r.json(); msg(d.ok?'Объединено профилей: '+d.merged:'Ошибка: '+d.error,d.ok);
}
async function sendPlaylist(){
  const r=await fetch('/api/playlist',{method:'POST',headers:{'Content-Type':'application/json','X-SP-Token':SP_TOKEN},body:JSON.stringify({name:plName.value,url:plUrl.value,type:plType.value,epgUrl:plEpg.value,username:xtUser.value,password:xtPass.value})});
  const d=await r.json(); msg(d.ok?'OK!':'Error: '+d.error,d.ok);
}
async function sendZip(){
  const f=paZip.files&&paZip.files[0]; if(!f){msg('Select a .zip file',false);return;}
  const r=await fetch('/api/parser-zip',{method:'POST',headers:{'X-SP-Token':SP_TOKEN},body:await f.arrayBuffer()});
  const d=await r.json(); msg(d.ok?'Installed: '+d.name:'Error: '+d.error,d.ok);
}
async function sendParser(){
  const r=await fetch('/api/parser',{method:'POST',headers:{'Content-Type':'application/json','X-SP-Token':SP_TOKEN},body:JSON.stringify({name:paName.value,format:paFmt.value,code:paCode.value})});
  const d=await r.json(); msg(d.ok?'Installed!':'Error: '+d.error,d.ok);
}
</script>
</body></html>
"#;
