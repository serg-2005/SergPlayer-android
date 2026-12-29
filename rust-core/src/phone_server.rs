//! On-demand lightweight HTTP server for adding playlists, custom parsers
//! (.js / .zip / .json), mirror configs, or backups from a phone browser.
//! Starts ONLY when the user opens the "From Phone" dialog and stops on close.

use crate::db::Database;
use crate::js_runtime::{install_zip_parser, validate_user_parser_id};
use crate::models::{SourceRecord, UserParserRecord, now_millis, now_unix};
use axum::{
    Json, Router,
    body::Bytes,
    extract::State,
    http::{HeaderMap, StatusCode, header},
    response::{Html, IntoResponse},
    routing::{get, post},
};
use ring::rand::{SecureRandom, SystemRandom};
use serde::Deserialize;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use tokio::net::TcpListener;
use tokio::sync::oneshot;

const MAX_PARSER_CODE_BYTES: usize = 2 * 1024 * 1024;
const MAX_PARSER_ZIP_BYTES: usize = 8 * 1024 * 1024;

#[derive(Clone)]
struct PhoneState {
    db: Database,
    token: String,
    allowed_origin: String,
    port: u16,
    on_parser_changed: Arc<dyn Fn() + Send + Sync>,
}

fn generate_session_token() -> String {
    let mut buf = [0u8; 16];
    let rng = SystemRandom::new();
    if rng.fill(&mut buf).is_err() {
        let now = now_millis();
        buf[..8].copy_from_slice(&now.to_le_bytes());
    }
    hex::encode(buf)
}

fn check_phone_auth(st: &PhoneState, headers: &HeaderMap) -> Result<(), (StatusCode, Json<serde_json::Value>)> {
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
    if st.token.is_empty()
        || provided.len() != st.token.len()
        || provided.as_bytes() != st.token.as_bytes()
    {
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
        let ip = local_ipv4().unwrap_or_else(|| "127.0.0.1".to_string());
        let token = generate_session_token();
        let allowed_origin = format!("http://{ip}:{port}");
        let url = format!("{allowed_origin}/?t={token}");

        let state = PhoneState {
            db,
            token,
            allowed_origin,
            port,
            on_parser_changed,
        };
        let app = Router::new()
            .route("/", get(index_page))
            .route("/api/sources", get(list_sources_api))
            .route("/api/playlist", post(add_playlist))
            .route("/api/playlist/delete", post(delete_playlist_api))
            .route("/api/parser", post(add_parser))
            .route("/api/parser-zip", post(add_parser_zip))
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
    // Strip credentials (username/password) from LAN API responses
    let list: Vec<serde_json::Value> = st
        .db
        .list_sources()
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
    match st.db.delete_source(&req.id) {
        Ok(()) => (StatusCode::OK, Json(serde_json::json!({"ok": true}))),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({"ok": false, "error": e})),
        ),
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
    match st.db.upsert_source(&rec) {
        Ok(()) => (
            StatusCode::OK,
            Json(serde_json::json!({"ok": true, "id": rec.id})),
        ),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({"ok": false, "error": e})),
        ),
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
    match install_zip_parser(&st.db, &body) {
        Ok(rec) => {
            (st.on_parser_changed)();
            (
                StatusCode::OK,
                Json(serde_json::json!({"ok": true, "id": rec.id, "name": rec.name})),
            )
        }
        Err(e) => (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"ok": false, "error": e})),
        ),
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
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"ok": false, "error": e})),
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
    match st.db.upsert_user_parser(&rec, &req.code) {
        Ok(()) => {
            (st.on_parser_changed)();
            (
                StatusCode::OK,
                Json(serde_json::json!({"ok": true, "id": id})),
            )
        }
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(serde_json::json!({"ok": false, "error": e})),
        ),
    }
}

fn local_ipv4() -> Option<String> {
    let sock = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    sock.connect("8.8.8.8:80").ok()?;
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
