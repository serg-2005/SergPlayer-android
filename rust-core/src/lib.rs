pub mod db;
pub mod dom_bridge;
pub mod edge_proxy;
pub mod epg;
pub mod episode_parse;
pub mod js_runtime;
pub mod json_parser;
pub mod mirrors;
pub mod models;
pub mod net;
pub mod phone_server;
pub mod playlists;
pub mod sync_v1;
pub mod torrent;
pub mod watch_identity;

#[cfg(target_os = "android")]
pub mod jni_bridge;

use db::Database;
use edge_proxy::EdgeProxyManager;
use js_runtime::{JsEngine, install_zip_parser, list_all_modules};
use json_parser::{JsonParserSpec, run_json_parser};
use mirrors::MirrorManager;
use models::{
    AppSettings, EdgeConfig, MediaItem, PageResult, SourceMirror, SourceRecord, UserParserRecord,
    is_humor_or_tvshow, is_humor_or_tvshow_ext, now_millis, now_unix,
};
use net::{HttpFetchOptions, NetClient};
use phone_server::PhoneServerManager;
use serde_json::{Value, json};
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::Arc;
use torrent::SeedpipeController;

pub struct AppCore {
    pub rt: tokio::runtime::Runtime,
    pub db: Database,
    pub edge: EdgeProxyManager,
    pub mirrors: MirrorManager,
    pub net: NetClient,
    pub js: Arc<JsEngine>,
    pub torrent: SeedpipeController,
    pub phone: PhoneServerManager,
    pub cache_dir: PathBuf,
    pub epg_lock: std::sync::Mutex<()>,
    pub total_ram_mb: u64,
    pub is_low_ram: bool,
}

struct TempFileGuard(PathBuf);

impl Drop for TempFileGuard {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}

impl AppCore {
    pub fn init(data_dir: &str, cache_dir: &str, total_ram_mb: u64, is_low_ram: bool) -> Result<Arc<Self>, String> {
        // Keep Tokio worker count small on 1 GB RAM devices to save thread stack memory.
        let worker_threads = if is_low_ram || total_ram_mb <= 1280 { 2 } else { 3 };
        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(worker_threads)
            .thread_stack_size(1024 * 1024)
            .enable_all()
            .build()
            .map_err(|e| format!("tokio init: {e}"))?;

        let db_path = PathBuf::from(data_dir).join("sergplayer5.db");
        let db = Database::open(&db_path)?;
        db.prune_expired_cache();
        seed_builtin_sources(&db);

        let edge = EdgeProxyManager::new(db.clone());
        let mirrors = MirrorManager::new(db.clone());
        let net = NetClient::new(edge.clone(), mirrors.clone(), &PathBuf::from(cache_dir));
        let settings = db.get_settings();
        net.set_timeout_sec(settings.timeout_sec);

        let js = Arc::new(JsEngine::new(
            db.clone(),
            net.clone(),
            edge.clone(),
            rt.handle().clone(),
        ));
        let torrent = SeedpipeController::new(total_ram_mb, is_low_ram, PathBuf::from(cache_dir), net.clone());
        torrent.set_config(settings.seedpipe_cache_mb, settings.seedpipe_max_peers);
        let phone = PhoneServerManager::new();

        Ok(Arc::new(Self {
            rt,
            db,
            edge,
            mirrors,
            net,
            js,
            torrent,
            phone,
            cache_dir: PathBuf::from(cache_dir),
            epg_lock: std::sync::Mutex::new(()),
            total_ram_mb,
            is_low_ram,
        }))
    }

    pub fn call(&self, method: &str, payload_json: &str) -> String {
        let payload: Value = serde_json::from_str(payload_json).unwrap_or(Value::Null);
        match self.dispatch(method, payload) {
            Ok(data) => json!({ "ok": true, "data": data }).to_string(),
            Err(err) => json!({ "ok": false, "error": err }).to_string(),
        }
    }

    fn dispatch(&self, method: &str, p: Value) -> Result<Value, String> {
        match method {
            // ── Settings ────────────────────────────────────────────
            "settings.get" => serde_json::to_value(self.db.get_settings()).map_err(|e| e.to_string()),
            "settings.save" => {
                let s: AppSettings =
                    serde_json::from_value(p).map_err(|e| format!("bad settings: {e}"))?;
                self.db.save_settings(&s)?;
                self.net.set_timeout_sec(s.timeout_sec);
                self.torrent
                    .set_config(s.seedpipe_cache_mb, s.seedpipe_max_peers);
                Ok(json!(true))
            }

            // ── Sources & playlists ─────────────────────────────────
            "sources.list" => serde_json::to_value(self.db.list_sources()).map_err(|e| e.to_string()),
            "sources.add" => {
                let name = str_field(&p, "name").unwrap_or("Playlist").to_string();
                let url = str_field(&p, "url").unwrap_or("").trim().to_string();
                if url.is_empty() {
                    return Err("URL cannot be empty".into());
                }
                let s_type = str_field(&p, "type")
                    .filter(|s| !s.is_empty())
                    .map(|s| s.to_string())
                    .unwrap_or_else(|| {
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
                let rec = SourceRecord {
                    id: format!("user:{}", now_millis()),
                    name,
                    url,
                    source_type: s_type,
                    parser_id: None,
                    enabled: true,
                    builtin: false,
                    sort_order: 200,
                    epg_url: str_field(&p, "epgUrl").filter(|s| !s.trim().is_empty()).map(|s| s.trim().to_string()),
                    username: str_field(&p, "username").filter(|s| !s.trim().is_empty()).map(|s| s.trim().to_string()),
                    password: str_field(&p, "password").filter(|s| !s.trim().is_empty()).map(|s| s.trim().to_string()),
                };
                self.db.upsert_source(&rec)?;
                serde_json::to_value(rec).map_err(|e| e.to_string())
            }
            "sources.update" => {
                let id = str_field(&p, "id").unwrap_or("").trim();
                let existing = self.db.list_sources().into_iter().find(|s| s.id == id);
                let Some(mut rec) = existing else {
                    return Err("Source not found".into());
                };
                if let Some(n) = str_field(&p, "name").filter(|s| !s.trim().is_empty()) {
                    rec.name = n.trim().to_string();
                }
                if let Some(u) = str_field(&p, "url").filter(|s| !s.trim().is_empty()) {
                    rec.url = u.trim().to_string();
                }
                if let Some(t) = str_field(&p, "type").filter(|s| !s.trim().is_empty()) {
                    rec.source_type = t.trim().to_string();
                }
                if p.get("epgUrl").is_some() {
                    rec.epg_url = str_field(&p, "epgUrl").filter(|s| !s.trim().is_empty()).map(|s| s.trim().to_string());
                }
                if p.get("username").is_some() {
                    rec.username = str_field(&p, "username").filter(|s| !s.trim().is_empty()).map(|s| s.trim().to_string());
                }
                if p.get("password").is_some() {
                    rec.password = str_field(&p, "password").filter(|s| !s.trim().is_empty()).map(|s| s.trim().to_string());
                }
                self.db.upsert_source(&rec)?;
                serde_json::to_value(rec).map_err(|e| e.to_string())
            }
            "sources.reorder" => {
                let ids: Vec<String> = p
                    .get("ids")
                    .and_then(|v| v.as_array())
                    .map(|arr| arr.iter().filter_map(|x| x.as_str().map(|s| s.to_string())).collect())
                    .unwrap_or_default();
                self.db.reorder_sources(&ids)?;
                Ok(json!(true))
            }
            "sources.test" => {
                let url = str_field(&p, "url").unwrap_or("").trim();
                let s_type = str_field(&p, "type").unwrap_or("auto");
                let user = str_field(&p, "username");
                let pass = str_field(&p, "password");
                let started = std::time::Instant::now();
                let res = if s_type == "xtream" {
                    self.load_xtream_page(url, user.unwrap_or(""), pass.unwrap_or(""))
                } else {
                    self.load_catalog_page(url, s_type, true)
                };
                let ms = started.elapsed().as_millis() as u64;
                match res {
                    Ok(page) => Ok(json!({ "ok": true, "count": page.items.len(), "latencyMs": ms, "epgUrl": page.epg_url })),
                    Err(e) => Ok(json!({ "ok": false, "error": e, "latencyMs": ms })),
                }
            }
            "sources.delete" => {
                let id = str_field(&p, "id").unwrap_or("");
                self.db.delete_source(id)?;
                Ok(json!(true))
            }
            "sources.setEnabled" => {
                let id = str_field(&p, "id").unwrap_or("");
                let en = p.get("enabled").and_then(|b| b.as_bool()).unwrap_or(true);
                self.db.set_source_enabled(id, en)?;
                Ok(json!(true))
            }

            // ── Parsers / modules ───────────────────────────────────
            "parsers.list" => serde_json::to_value(list_all_modules(&self.db)).map_err(|e| e.to_string()),
            "parsers.settingsSchema" => Ok(self.js.list_parser_settings_schema()),
            "parsers.getSetting" => {
                let mod_id = str_field(&p, "moduleId").unwrap_or("");
                let key = str_field(&p, "key").unwrap_or("");
                Ok(self.db.get_module_setting(mod_id, key).unwrap_or(Value::Null))
            }
            "parsers.getAllSettings" => {
                let mod_id = str_field(&p, "moduleId").unwrap_or("");
                Ok(Value::Object(self.db.get_all_module_settings(mod_id)))
            }
            "parsers.setSetting" => {
                let mod_id = str_field(&p, "moduleId").unwrap_or("");
                let key = str_field(&p, "key").unwrap_or("");
                let val = p.get("value").cloned().unwrap_or(Value::Null);
                self.db.set_module_setting(mod_id, key, &val)?;
                self.js.invalidate();
                Ok(json!(true))
            }
            "parsers.runAction" => {
                let mod_id = str_field(&p, "moduleId").unwrap_or("");
                let key = str_field(&p, "key").unwrap_or("");
                self.js.run_module_action(mod_id, key)
            }
            "parsers.installCode" => {
                let code = str_field(&p, "code").unwrap_or("");
                let fmt = str_field(&p, "format").unwrap_or_else(|| {
                    if code.trim_start().starts_with('{') {
                        "json"
                    } else {
                        "js"
                    }
                });
                let id = str_field(&p, "id")
                    .filter(|s| !s.is_empty())
                    .map(|s| s.to_string())
                    .unwrap_or_else(|| format!("user.parser.{}", now_unix()));
                js_runtime::validate_user_parser_id(&id)?;
                let name = str_field(&p, "name")
                    .filter(|s| !s.is_empty())
                    .map(|s| s.to_string())
                    .unwrap_or_else(|| id.clone());
                let manifest = str_field(&p, "manifest")
                    .map(|s| s.to_string())
                    .unwrap_or_else(|| {
                        json!({"schema":1,"kind":"parser","id":id,"name":name,"version":"1.0.0"})
                            .to_string()
                    });
                let rec = UserParserRecord {
                    id: id.clone(),
                    name,
                    version: "1.0.0".into(),
                    kind: if fmt == "json" { "json-parser".into() } else { "parser".into() },
                    format: fmt.into(),
                    manifest_json: manifest,
                    enabled: true,
                    builtin: false,
                    installed_at: now_unix(),
                };
                self.db.upsert_user_parser(&rec, code)?;
                self.js.invalidate();
                serde_json::to_value(rec).map_err(|e| e.to_string())
            }
            "parsers.installUrl" => {
                let url = str_field(&p, "url").unwrap_or("").trim().to_string();
                if url.is_empty() {
                    return Err("URL пустой".into());
                }
                let bytes = self
                    .rt
                    .block_on(self.net.fetch_bytes_raw(&url, &HttpFetchOptions::default()))?;
                if url.to_lowercase().ends_with(".zip") || bytes.starts_with(b"PK") {
                    let rec = install_zip_parser(&self.db, &bytes)?;
                    self.js.invalidate();
                    serde_json::to_value(rec).map_err(|e| e.to_string())
                } else {
                    let code = String::from_utf8_lossy(&bytes).into_owned();
                    let fmt = if code.trim_start().starts_with('{') { "json" } else { "js" };
                    let name = url
                        .rsplit('/')
                        .next()
                        .unwrap_or("parser")
                        .to_string();
                    let rec = UserParserRecord {
                        id: format!("user.parser.{}", now_unix()),
                        name,
                        version: "1.0.0".into(),
                        kind: if fmt == "json" { "json-parser".into() } else { "parser".into() },
                        format: fmt.into(),
                        manifest_json: "{}".into(),
                        enabled: true,
                        builtin: false,
                        installed_at: now_unix(),
                    };
                    self.db.upsert_user_parser(&rec, &code)?;
                    self.js.invalidate();
                    serde_json::to_value(rec).map_err(|e| e.to_string())
                }
            }
            "parsers.installLocal" => {
                use std::io::Read;
                const MAX_LOCAL_PARSER_BYTES: u64 = 4 * 1024 * 1024;
                let path = str_field(&p, "path").unwrap_or("").trim().to_string();
                let file_name = str_field(&p, "fileName").unwrap_or("parser").trim().to_string();
                if path.is_empty() {
                    return Err("Путь к файлу пустой".into());
                }
                let file = std::fs::File::open(&path)
                    .map_err(|e| format!("Не удалось открыть файл: {e}"))?;
                let mut bytes = Vec::new();
                file.take(MAX_LOCAL_PARSER_BYTES + 1)
                    .read_to_end(&mut bytes)
                    .map_err(|e| format!("Не удалось прочитать файл: {e}"))?;
                if bytes.len() as u64 > MAX_LOCAL_PARSER_BYTES {
                    return Err("Файл парсера превышает лимит 4 МБ".into());
                }
                if file_name.to_lowercase().ends_with(".zip") || bytes.starts_with(b"PK") {
                    let rec = install_zip_parser(&self.db, &bytes)?;
                    self.js.invalidate();
                    serde_json::to_value(rec).map_err(|e| e.to_string())
                } else {
                    let code = String::from_utf8_lossy(&bytes).into_owned();
                    let fmt = if code.trim_start().starts_with('{') { "json" } else { "js" };
                    let rec = UserParserRecord {
                        id: format!("user.parser.{}", now_unix()),
                        name: if file_name.is_empty() { "parser".into() } else { file_name },
                        version: "1.0.0".into(),
                        kind: if fmt == "json" { "json-parser".into() } else { "parser".into() },
                        format: fmt.into(),
                        manifest_json: "{}".into(),
                        enabled: true,
                        builtin: false,
                        installed_at: now_unix(),
                    };
                    self.db.upsert_user_parser(&rec, &code)?;
                    self.js.invalidate();
                    serde_json::to_value(rec).map_err(|e| e.to_string())
                }
            }
            "parsers.delete" => {
                let id = str_field(&p, "id").unwrap_or("");
                self.db.delete_user_parser(id)?;
                self.js.invalidate();
                Ok(json!(true))
            }
            "parsers.setEnabled" => {
                let id = str_field(&p, "id").unwrap_or("");
                let en = p.get("enabled").and_then(|b| b.as_bool()).unwrap_or(true);
                let is_builtin = js_runtime::BUILTIN_MODULES.iter().any(|m| m.id == id);
                if is_builtin {
                    self.db.set_builtin_module_enabled(id, en)?;
                } else {
                    self.db.set_user_parser_enabled(id, en)?;
                }
                self.js.invalidate();
                Ok(json!(true))
            }

            // ── Home Vitrine & Rich Metadata ────────────────────────
            "home.load" => {
                let force_refresh = p.get("refresh").and_then(|b| b.as_bool()).unwrap_or(false);
                self.load_vitrine_feed("home.json", "home_last_ok", force_refresh)
            }
            "home.top" => {
                let force_refresh = p.get("refresh").and_then(|b| b.as_bool()).unwrap_or(false);
                self.load_vitrine_feed("top.json", "top_last_ok", force_refresh)
            }

            // ── Browsing & catalog ──────────────────────────────────
            "catalog.itemInfo" => {
                let detail = str_field(&p, "detailUrl").unwrap_or("").trim();
                let url = if !detail.is_empty() {
                    detail
                } else {
                    str_field(&p, "url").unwrap_or("").trim()
                };
                if url.is_empty() {
                    return Ok(json!({}));
                }
                let parser_id = str_field(&p, "parserId").map(|s| s.trim()).filter(|s| !s.is_empty());
                Ok(self.load_single_item_info(url, parser_id))
            }
            "catalog.batchItemInfo" => {
                let reqs: Vec<(String, String, Option<String>)> = p
                    .get("items")
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .take(12)
                            .filter_map(|x| {
                                let raw_url = x.get("url").and_then(|s| s.as_str()).unwrap_or("").trim();
                                let detail = x.get("detailUrl").and_then(|s| s.as_str()).unwrap_or("").trim();
                                let target = if !detail.is_empty() { detail } else { raw_url };
                                if target.is_empty() {
                                    return None;
                                }
                                let pid = x
                                    .get("parserId")
                                    .and_then(|s| s.as_str())
                                    .map(|s| s.trim().to_string())
                                    .filter(|s| !s.is_empty());
                                Some((raw_url.to_string(), target.to_string(), pid))
                            })
                            .collect()
                    })
                    .unwrap_or_default();

                let mut out = serde_json::Map::new();
                let mut rutor_jobs: Vec<(String, String, String, String)> = Vec::new();
                let mut js_jobs: Vec<(String, String, Option<String>)> = Vec::new();

                for (raw_url, target, pid) in reqs {
                    let cache_key = format!("iteminfo:{}:{target}", pid.as_deref().unwrap_or("auto"));
                    if let Some(cached) = self.db.get_page_cache(&cache_key)
                        && let Ok(v) = serde_json::from_str::<Value>(&cached)
                    {
                        out.insert(raw_url, v);
                        continue;
                    }
                    if let Some(tid) = extract_rutor_torrent_id(&target) {
                        rutor_jobs.push((raw_url, target, tid, cache_key));
                    } else {
                        js_jobs.push((raw_url, target, pid));
                    }
                }

                // Fetch Rutor torrent pages concurrently on Tokio (6-way parallel, zero QuickJS bottleneck!)
                if !rutor_jobs.is_empty() {
                    let net = self.net.clone();
                    let results: Vec<(String, String, Option<Value>)> = self.rt.block_on(async move {
                        use futures::StreamExt;
                        futures::stream::iter(rutor_jobs)
                            .map(|(raw_url, _target, tid, cache_key)| {
                                let net = net.clone();
                                async move {
                                    let info = fetch_rutor_item_info_async(&net, &tid).await;
                                    (raw_url, cache_key, info)
                                }
                            })
                            .buffer_unordered(6)
                            .collect()
                            .await
                    });
                    for (raw_url, cache_key, info_opt) in results {
                        if let Some(info) = info_opt {
                            if let Ok(s) = serde_json::to_string(&info) {
                                let _ = self.db.set_page_cache(&cache_key, &s, 1800);
                            }
                            out.insert(raw_url, info);
                        }
                    }
                }

                for (raw_url, target, pid) in js_jobs {
                    let info = self.load_single_item_info(&target, pid.as_deref());
                    if info.as_object().map(|o| !o.is_empty()).unwrap_or(false) {
                        out.insert(raw_url, info);
                    }
                }
                Ok(Value::Object(out))
            }
            "skins.importUrl" => {
                let url = str_field(&p, "url").unwrap_or("").trim().to_string();
                if url.is_empty() {
                    return Err("URL скина пустой".into());
                }
                let opts = HttpFetchOptions {
                    timeout_ms: Some(15_000),
                    max_bytes: Some(256 * 1024),
                    skip_mirrors: true,
                    ..Default::default()
                };
                let bytes = self.rt.block_on(self.net.fetch_bytes_raw(&url, &opts))?;
                let raw = String::from_utf8(bytes).map_err(|_| "Файл скина не в UTF-8".to_string())?;
                let mut val: Value = serde_json::from_str(&raw).map_err(|e| format!("Ошибка JSON скина: {e}"))?;
                validate_skin_json(&mut val)?;
                Ok(val)
            }
            "catalog.load" => {
                let url = str_field(&p, "url").unwrap_or("");
                let is_root = p.get("root").and_then(|b| b.as_bool()).unwrap_or(false);
                let force_refresh = p.get("refresh").and_then(|b| b.as_bool()).unwrap_or(false);
                let source_type = str_field(&p, "sourceType").unwrap_or("auto");

                let cache_key = format!("page:{}:{url}", if is_root { "r" } else { "p" });
                if !force_refresh
                    && let Some(cached) = self.db.get_page_cache(&cache_key)
                    && let Ok(mut page) = serde_json::from_str::<PageResult>(&cached)
                    && !(page.items.is_empty() && !page.warnings.is_empty())
                {
                    compact_page_descriptions(&mut page);
                    self.mark_page_favorites(&mut page);
                    return serde_json::to_value(page).map_err(|e| e.to_string());
                }

                let mut page = self.load_catalog_page(url, source_type, is_root)?;
                compact_page_descriptions(&mut page);
                self.mark_page_favorites(&mut page);
                if !(page.items.is_empty() && !page.warnings.is_empty())
                    && let Ok(json_str) = serde_json::to_string(&page)
                {
                    let _ = self.db.set_page_cache(&cache_key, &json_str, 300);
                }
                serde_json::to_value(page).map_err(|e| e.to_string())
            }
            "catalog.search" => {
                let query = str_field(&p, "query").unwrap_or("").trim();
                if query.is_empty() {
                    return Ok(json!([]));
                }
                let _ = self.db.add_search_history(query);
                let mut items = self.search_local_playlists(query);
                let mut remote = self.js.search_all(query).unwrap_or_default();
                items.append(&mut remote);
                self.mark_favorites(&mut items);
                serde_json::to_value(items).map_err(|e| e.to_string())
            }
            "catalog.listCardSearchers" => {
                let resource_codes: Option<Vec<String>> = p
                    .get("resourceCodes")
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|x| x.as_str().map(|s| s.trim().to_lowercase()))
                            .filter(|s| !s.is_empty())
                            .collect::<Vec<_>>()
                    })
                    .filter(|v| !v.is_empty());
                self.js.list_card_searchers(resource_codes.as_deref())
            }
            "catalog.cardSearchOne" => {
                let sid = str_field(&p, "searcherId").unwrap_or("");
                let query_val = p.get("query").cloned().unwrap_or_else(|| json!({}));
                let mut items = self.js.card_search_one(sid, &query_val).unwrap_or_default();
                self.mark_favorites(&mut items);
                serde_json::to_value(items).map_err(|e| e.to_string())
            }
            "catalog.findPersonParser" => {
                Ok(json!({ "parserId": self.js.find_person_parser().unwrap_or_default() }))
            }
            "catalog.cardSearch" => {
                let query_val = if let Some(qobj) = p.get("query").filter(|v| v.is_object()) {
                    qobj.clone()
                } else {
                    json!({
                        "title": str_field(&p, "title").unwrap_or(""),
                        "origTitle": str_field(&p, "origTitle"),
                        "kpId": str_field(&p, "kpId"),
                        "year": str_field(&p, "year"),
                        "country": str_field(&p, "country"),
                        "kind": str_field(&p, "kind"),
                    })
                };
                let resource_codes: Option<Vec<String>> = p
                    .get("resourceCodes")
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|x| x.as_str().map(|s| s.trim().to_lowercase()))
                            .filter(|s| !s.is_empty())
                            .collect::<Vec<_>>()
                    })
                    .filter(|v| !v.is_empty());
                let mut items = self
                    .js
                    .card_search(&query_val, resource_codes.as_deref())
                    .unwrap_or_default();
                self.mark_favorites(&mut items);
                serde_json::to_value(items).map_err(|e| e.to_string())
            }
            "episode.resolveNext" => {
                let items: Vec<MediaItem> = serde_json::from_value(
                    p.get("items").cloned().unwrap_or_else(|| json!([])),
                )
                .unwrap_or_default();
                let current_idx = p.get("currentIdx").and_then(|n| n.as_u64()).unwrap_or(0) as usize;
                let next_idx = episode_parse::resolve_next_auto_index(&items, current_idx);
                Ok(json!({ "nextIdx": next_idx }))
            }
            "cache.clear" => {
                self.db.clear_page_cache()?;
                self.net.clear_poster_cache();
                Ok(json!(true))
            }

            // ── Favorites & History ─────────────────────────────────
            "favorites.list" => serde_json::to_value(self.db.list_favorites()).map_err(|e| e.to_string()),
            "favorites.toggle" => {
                let item: MediaItem =
                    serde_json::from_value(p).map_err(|e| format!("bad item: {e}"))?;
                let added = self.db.toggle_favorite(&item)?;
                Ok(json!({ "isFavorite": added }))
            }
            "history.list" => {
                let limit = p.get("limit").and_then(|n| n.as_u64()).unwrap_or(80) as usize;
                serde_json::to_value(self.db.list_history(limit)).map_err(|e| e.to_string())
            }
            "history.getPosition" => {
                let key = str_field(&p, "key").unwrap_or("");
                let (pos, dur) = self.db.get_history_position(key).unwrap_or((0, 0));
                Ok(json!({ "positionMs": pos, "durationMs": dur }))
            }
            "history.save" => {
                let item: MediaItem = serde_json::from_value(
                    p.get("item").cloned().unwrap_or(Value::Null),
                )
                .map_err(|e| format!("bad item: {e}"))?;
                let pos = p.get("positionMs").and_then(|n| n.as_i64()).unwrap_or(0);
                let dur = p.get("durationMs").and_then(|n| n.as_i64()).unwrap_or(0);
                let page_url = str_field(&p, "pageUrl");
                let card_url = str_field(&p, "cardUrl").or(item.card_url.as_deref());
                let torrent_url = str_field(&p, "torrentUrl");
                self.db.save_history(&item, pos, dur, page_url, card_url, torrent_url)?;
                Ok(json!(true))
            }
            "history.delete" => {
                let key = str_field(&p, "key").unwrap_or("");
                self.db.delete_history(key)?;
                Ok(json!(true))
            }
            "history.clear" => {
                self.db.clear_history()?;
                Ok(json!(true))
            }
            "history.saveSeriesProgress" => {
                let series_key = str_field(&p, "seriesKey").unwrap_or("");
                let card_id = str_field(&p, "cardId").filter(|s| !s.is_empty());
                let kp_id = str_field(&p, "kpId").filter(|s| !s.is_empty());
                let imdb_id = str_field(&p, "imdbId").filter(|s| !s.is_empty());
                let btih = str_field(&p, "btih").filter(|s| !s.is_empty());
                let title = str_field(&p, "title").unwrap_or("");
                let logo = str_field(&p, "logo").filter(|s| !s.is_empty());
                let episode_tag = str_field(&p, "episodeTag").unwrap_or("");
                let season = p.get("season").and_then(|n| n.as_i64()).unwrap_or(0) as i32;
                let episode = p.get("episode").and_then(|n| n.as_i64()).unwrap_or(0) as i32;
                let total = p.get("totalEpisodes").and_then(|n| n.as_i64()).unwrap_or(0) as i32;
                if !series_key.is_empty() || card_id.is_some() || !title.is_empty() {
                    self.db.save_series_progress_ext(
                        series_key, card_id, kp_id, imdb_id, btih, title, logo, episode_tag, season, episode, total,
                    )?;
                }
                Ok(json!(true))
            }
            "history.listSeriesProgress" => {
                serde_json::to_value(self.db.list_series_progress()).map_err(|e| e.to_string())
            }

            // ── Family Profiles ─────────────────────────────────────
            "profiles.list" => Ok(json!({
                "activeId": self.db.active_profile_id(),
                "askOnStart": self.db.ask_profile_on_start(),
                "profiles": self.db.list_profiles_active(),
            })),
            "profiles.create" => {
                let name = str_field(&p, "name").unwrap_or("Профиль");
                let color = str_field(&p, "color");
                let kids = p.get("kids").and_then(|v| v.as_bool()).unwrap_or(false);
                let pin = str_field(&p, "pin");
                let created = self.db.create_profile(name, color, kids, pin)?;
                serde_json::to_value(created).map_err(|e| e.to_string())
            }
            "profiles.update" => {
                let id = str_field(&p, "id").unwrap_or("");
                let name = str_field(&p, "name");
                let color = str_field(&p, "color");
                let kids = p.get("kids").and_then(|v| v.as_bool());
                let pin_patch = if p.get("pin").is_some() {
                    Some(p.get("pin").and_then(|v| v.as_str()).filter(|s| !s.is_empty()))
                } else {
                    None
                };
                let updated = self.db.update_profile(id, name, color, kids, pin_patch)?;
                serde_json::to_value(updated).map_err(|e| e.to_string())
            }
            "profiles.delete" => {
                let id = str_field(&p, "id").unwrap_or("");
                let active_id = self.db.delete_profile(id)?;
                Ok(json!({ "activeId": active_id }))
            }
            "profiles.switch" => {
                let id = str_field(&p, "id").unwrap_or("");
                let profile = self.db.switch_profile(id)?;
                Ok(json!({ "activeId": profile.id, "profile": profile }))
            }
            "profiles.setAskOnStart" => {
                let ask = p.get("askOnStart").and_then(|v| v.as_bool()).unwrap_or(false);
                self.db.set_ask_profile_on_start(ask)?;
                Ok(json!(true))
            }

            // ── Per-Profile Skip Ranges & Track Preferences ─────────
            "skipPrefs.get" => {
                let sk = str_field(&p, "seriesKey").unwrap_or("");
                match self.db.get_skip_ranges(sk) {
                    Some(entry) => serde_json::to_value(entry).map_err(|e| e.to_string()),
                    None => Ok(json!({})),
                }
            }
            "skipPrefs.set" => {
                let sk = str_field(&p, "seriesKey").unwrap_or("");
                let intro: Option<crate::models::ManualSkipRange> = p
                    .get("intro")
                    .filter(|v| !v.is_null())
                    .and_then(|v| serde_json::from_value(v.clone()).ok());
                let preview: Option<crate::models::ManualSkipRange> = p
                    .get("preview")
                    .filter(|v| !v.is_null())
                    .and_then(|v| serde_json::from_value(v.clone()).ok());
                self.db.set_skip_ranges(sk, intro, preview)?;
                Ok(json!(true))
            }
            "skipPrefs.importLegacy" => {
                let raw = str_field(&p, "rawJson").unwrap_or("{}");
                self.db.import_legacy_skip_prefs(raw)?;
                Ok(json!(true))
            }
            "trackPrefs.get" => {
                let sk = str_field(&p, "seriesKey").unwrap_or("");
                match self.db.get_track_pref(sk) {
                    Some(entry) => serde_json::to_value(entry).map_err(|e| e.to_string()),
                    None => Ok(Value::Null),
                }
            }
            "trackPrefs.set" => {
                let sk = str_field(&p, "seriesKey").unwrap_or("");
                let audio: Option<crate::models::SavedAudioPref> = p
                    .get("audio")
                    .filter(|v| !v.is_null())
                    .and_then(|v| serde_json::from_value(v.clone()).ok());
                let subtitle: Option<crate::models::SavedSubtitlePref> = p
                    .get("subtitle")
                    .filter(|v| !v.is_null())
                    .and_then(|v| serde_json::from_value(v.clone()).ok());
                let pref = crate::models::SeriesTrackPref {
                    audio,
                    subtitle,
                    updated_at: now_millis(),
                };
                self.db.set_track_pref(sk, &pref)?;
                Ok(json!(true))
            }

            // ── Cross-Platform Sync (`sergplayer-sync-v1` / WebDAV) ─
            "sync.exportZipBase64" => {
                let archive = sync_v1::export_all_profiles_archive(&self.db);
                let count = archive.profiles.len();
                let b64 = sync_v1::encode_sync_zip_base64(&archive)?;
                Ok(json!({
                    "fileName": "sergplayer-profiles.zip",
                    "base64": b64,
                    "profilesCount": count,
                }))
            }
            "sync.exportToFile" => {
                let path = str_field(&p, "path").unwrap_or("").trim();
                if path.is_empty() {
                    return Err("Путь файла пустой".into());
                }
                let archive = sync_v1::export_all_profiles_archive(&self.db);
                let count = archive.profiles.len();
                let bytes = sync_v1::encode_sync_zip(&archive)?;
                let len = bytes.len();
                std::fs::write(path, &bytes).map_err(|e| format!("write zip: {e}"))?;
                Ok(json!({ "profilesCount": count, "bytes": len }))
            }
            "sync.importFile" => {
                let path = str_field(&p, "path").unwrap_or("").trim();
                if path.is_empty() {
                    return Err("Путь файла пустой".into());
                }
                let bytes = std::fs::read(path).map_err(|e| format!("read sync file: {e}"))?;
                let merged = sync_v1::import_sync_bytes(&self.db, &bytes)?;
                Ok(json!({ "mergedProfiles": merged }))
            }
            "sync.importUrl" => {
                let url = str_field(&p, "url").unwrap_or("").trim().to_string();
                if !url.starts_with("http://") && !url.starts_with("https://") {
                    return Err("Укажите корректный http/https URL".into());
                }
                let opts = HttpFetchOptions {
                    timeout_ms: Some(20_000),
                    max_bytes: Some(16 * 1024 * 1024),
                    skip_mirrors: true,
                    ..Default::default()
                };
                let bytes = self.rt.block_on(self.net.fetch_bytes_raw(&url, &opts))?;
                let merged = sync_v1::import_sync_bytes(&self.db, &bytes)?;
                Ok(json!({ "mergedProfiles": merged }))
            }
            "sync.importBase64" => {
                use base64::Engine as _;
                let b64 = str_field(&p, "base64").unwrap_or("");
                let bytes = base64::engine::general_purpose::STANDARD
                    .decode(b64.trim())
                    .map_err(|e| format!("base64 decode: {e}"))?;
                let merged = sync_v1::import_sync_bytes(&self.db, &bytes)?;
                Ok(json!({ "mergedProfiles": merged }))
            }
            "sync.webdavGetConfig" => {
                serde_json::to_value(sync_v1::get_webdav_config(&self.db)).map_err(|e| e.to_string())
            }
            "sync.webdavSaveConfig" => {
                let cfg: crate::models::WebdavSyncConfig =
                    serde_json::from_value(p).map_err(|e| format!("bad webdav config: {e}"))?;
                sync_v1::save_webdav_config(&self.db, cfg)?;
                Ok(json!(true))
            }
            "sync.webdavRun" => {
                let client = self.net.plain_client();
                let count = self.rt.block_on(sync_v1::sync_all_profiles_webdav(&self.db, &client))?;
                Ok(json!({ "syncedCount": count }))
            }
            "searchHistory.list" => {
                let limit = p.get("limit").and_then(|n| n.as_u64()).unwrap_or(30) as usize;
                serde_json::to_value(self.db.list_search_history(limit)).map_err(|e| e.to_string())
            }
            "searchHistory.add" => {
                let q = str_field(&p, "query").unwrap_or("");
                self.db.add_search_history(q)?;
                Ok(json!(true))
            }
            "searchHistory.delete" => {
                let q = str_field(&p, "query").unwrap_or("");
                self.db.delete_search_history(q)?;
                Ok(json!(true))
            }
            "searchHistory.clear" => {
                self.db.clear_search_history()?;
                Ok(json!(true))
            }

            // ── Mirrors (Mandatory user setting) ────────────────────
            "mirrors.list" => serde_json::to_value(self.mirrors.list()).map_err(|e| e.to_string()),
            "mirrors.save" => {
                let m: SourceMirror =
                    serde_json::from_value(p).map_err(|e| format!("bad mirror: {e}"))?;
                self.mirrors.save(&m)?;
                Ok(json!(true))
            }
            "mirrors.reset" => {
                let sid = str_field(&p, "sourceId");
                let list = self.mirrors.reset(sid)?;
                serde_json::to_value(list).map_err(|e| e.to_string())
            }
            "mirrors.probe" => {
                let sid = str_field(&p, "sourceId").unwrap_or("");
                let c = self.net.client();
                let res = self.rt.block_on(self.mirrors.probe_source(sid, &c));
                serde_json::to_value(res).map_err(|e| e.to_string())
            }

            // ── Edge Proxy (Mandatory user setting) ─────────────────
            "edge.getConfig" => serde_json::to_value(self.edge.get_config()).map_err(|e| e.to_string()),
            "edge.saveConfig" => {
                let cfg: EdgeConfig =
                    serde_json::from_value(p).map_err(|e| format!("bad edge cfg: {e}"))?;
                self.edge.save_config(&cfg)?;
                Ok(json!(true))
            }
            "edge.reset" => {
                let cfg = self.edge.reset_defaults()?;
                serde_json::to_value(cfg).map_err(|e| e.to_string())
            }
            "edge.probeGateways" => {
                let c = self.net.plain_client();
                let res = self.rt.block_on(self.edge.probe_gateways(&c));
                serde_json::to_value(res).map_err(|e| e.to_string())
            }

            // ── EPG ─────────────────────────────────────────────────
            "epg.refresh" => {
                let _guard = self.epg_lock.lock().map_err(|e| e.to_string())?;
                let settings = self.db.get_settings();
                let raw_urls = str_field(&p, "urls")
                    .filter(|s| !s.trim().is_empty())
                    .unwrap_or(&settings.epg_url);
                let urls: Vec<String> = raw_urls
                    .split(',')
                    .map(|s| s.trim().to_string())
                    .filter(|s| s.starts_with("http"))
                    .collect();
                if urls.is_empty() {
                    return Err("Не указан URL EPG".into());
                }
                let mut total_ch = 0usize;
                let mut total_pr = 0usize;
                let mut cleared = false;
                let tmp_path = self.cache_dir.join(format!("epg_download_{}.tmp", now_millis()));
                let _tmp_guard = TempFileGuard(tmp_path.clone());
                for u in &urls {
                    if self
                        .rt
                        .block_on(self.net.download_to_file(u, &tmp_path, 45_000, 80 * 1024 * 1024))
                        .is_ok()
                    {
                        if !cleared {
                            self.db.clear_epg()?;
                            cleared = true;
                        }
                        if let Ok((c, pr)) = epg::ingest_xmltv_file(&self.db, &tmp_path) {
                            total_ch += c;
                            total_pr += pr;
                        }
                        let _ = std::fs::remove_file(&tmp_path);
                    }
                }
                if total_ch > 0 || total_pr > 0 {
                    let _ = self.db.set_kv_setting("epg_loaded_at", &now_unix().to_string());
                    let _ = self.db.set_kv_setting("epg_stage", "2");
                }
                Ok(json!({ "channels": total_ch, "programs": total_pr }))
            }
            "epg.ensureLoaded" => {
                let _guard = self.epg_lock.lock().map_err(|e| e.to_string())?;
                let settings = self.db.get_settings();
                let stage = p.get("stage").and_then(|v| v.as_u64()).unwrap_or(1);
                let extra_urls = str_field(&p, "urls").unwrap_or("").trim();
                let mut urls: Vec<String> = Vec::new();
                for src in [extra_urls, settings.epg_url.as_str()] {
                    for part in src.split(',') {
                        let u = part.trim();
                        if u.starts_with("http") && !urls.iter().any(|x| x == u) {
                            urls.push(u.to_string());
                        }
                    }
                }
                if urls.is_empty() {
                    return Ok(json!({ "channels": 0, "programs": 0, "hasMore": false }));
                }
                let now = now_unix();
                let loaded_at: i64 = self
                    .db
                    .get_kv_setting("epg_loaded_at")
                    .and_then(|s| s.parse().ok())
                    .unwrap_or(0);
                let loaded_stage: u64 = self
                    .db
                    .get_kv_setting("epg_stage")
                    .and_then(|s| s.parse().ok())
                    .unwrap_or(0);
                let (cur_ch, cur_pr) = self.db.epg_stats();
                let is_fresh = cur_pr > 0 && (now - loaded_at) < 12 * 3600;
                if is_fresh && loaded_stage >= stage {
                    return Ok(json!({
                        "channels": cur_ch,
                        "programs": cur_pr,
                        "hasMore": stage == 1 && loaded_stage < 2 && urls.len() > 1,
                        "cached": true
                    }));
                }

                let tmp_path = self.cache_dir.join(format!("epg_download_{}.tmp", now_millis()));
                let _tmp_guard = TempFileGuard(tmp_path.clone());
                let mut added_ch = 0usize;
                let mut added_pr = 0usize;
                if stage <= 1 {
                    // Stage 1: fast primary feed (e.g. epg2.xml ~9 MB with icons + programmes)
                    // Download FIRST so a network failure never wipes existing cached EPG.
                    if let Some(first) = urls.first()
                        && self
                            .rt
                            .block_on(self.net.download_to_file(first, &tmp_path, 30_000, 40 * 1024 * 1024))
                            .is_ok()
                    {
                        if !is_fresh {
                            let _ = self.db.clear_epg();
                        }
                        if let Ok((c, pr)) = epg::ingest_xmltv_file(&self.db, &tmp_path) {
                            added_ch += c;
                            added_pr += pr;
                        }
                        let _ = std::fs::remove_file(&tmp_path);
                    }
                    if added_ch > 0 || added_pr > 0 {
                        let _ = self.db.set_kv_setting("epg_loaded_at", &now.to_string());
                        let _ = self.db.set_kv_setting("epg_stage", if urls.len() > 1 { "1" } else { "2" });
                    }
                    let (c, pr) = self.db.epg_stats();
                    Ok(json!({
                        "channels": c,
                        "programs": pr,
                        "hasMore": urls.len() > 1,
                        "cached": false
                    }))
                } else {
                    // Stage 2: secondary feeds (e.g. edem.xml.gz streamed via disk <2 MiB RAM)
                    for u in urls.iter().skip(1) {
                        if self
                            .rt
                            .block_on(self.net.download_to_file(u, &tmp_path, 60_000, 80 * 1024 * 1024))
                            .is_ok()
                        {
                            if let Ok((c, pr)) = epg::ingest_xmltv_file(&self.db, &tmp_path) {
                                added_ch += c;
                                added_pr += pr;
                            }
                            let _ = std::fs::remove_file(&tmp_path);
                        }
                    }
                    if added_ch > 0 || added_pr > 0 {
                        let _ = self.db.set_kv_setting("epg_loaded_at", &now.to_string());
                        let _ = self.db.set_kv_setting("epg_stage", "2");
                    }
                    let (c, pr) = self.db.epg_stats();
                    Ok(json!({ "channels": c, "programs": pr, "hasMore": false, "added": added_pr }))
                }
            }
            "epg.nowNext" => {
                let cid = str_field(&p, "channelId").unwrap_or("");
                let cname = str_field(&p, "channelName").filter(|s| !s.is_empty());
                let now = now_unix();
                serde_json::to_value(self.db.query_epg_now_next_smart(cid, cname, now))
                    .map_err(|e| e.to_string())
            }
            "epg.batchNowNext" => {
                let now = now_unix();
                let chans: Vec<(String, String, String)> = p
                    .get("channels")
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|c| {
                                let k = c.get("key").and_then(|x| x.as_str())?.to_string();
                                let tid = c.get("tvgId").and_then(|x| x.as_str()).unwrap_or("").to_string();
                                let nm = c.get("name").and_then(|x| x.as_str()).unwrap_or("").to_string();
                                Some((k, tid, nm))
                            })
                            .collect()
                    })
                    .unwrap_or_default();
                serde_json::to_value(self.db.batch_epg_now_next(&chans, now))
                    .map_err(|e| e.to_string())
            }
            "epg.batchLive" => {
                let now = now_unix();
                let chans: Vec<(String, String, String)> = p
                    .get("channels")
                    .and_then(|v| v.as_array())
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|c| {
                                let k = c.get("key").and_then(|x| x.as_str())?.to_string();
                                let tid = c.get("tvgId").and_then(|x| x.as_str()).unwrap_or("").to_string();
                                let nm = c.get("name").and_then(|x| x.as_str()).unwrap_or("").to_string();
                                Some((k, tid, nm))
                            })
                            .collect()
                    })
                    .unwrap_or_default();
                serde_json::to_value(self.db.batch_epg_live(&chans, now))
                    .map_err(|e| e.to_string())
            }
            "epg.schedule" => {
                let cid = str_field(&p, "channelId").unwrap_or("");
                let now = now_unix();
                serde_json::to_value(self.db.query_epg_schedule(cid, now - 3600, now + 86_400))
                    .map_err(|e| e.to_string())
            }
            "epg.stats" => {
                let (c, pr) = self.db.epg_stats();
                Ok(json!({ "channels": c, "programs": pr }))
            }

            // ── Seedpipe Torrent Engine ─────────────────────────────
            "torrent.add" => {
                let link = str_field(&p, "url").unwrap_or("").trim();
                if link.is_empty() {
                    return Err("Пустая торрент-ссылка".into());
                }
                let (ih, name, files) = self.rt.block_on(self.torrent.add_torrent(link))?;
                Ok(json!({ "infoHash": ih, "name": name, "files": files }))
            }
            "torrent.status" => {
                let ih = str_field(&p, "infoHash");
                serde_json::to_value(self.torrent.get_status(ih)).map_err(|e| e.to_string())
            }
            "torrent.remove" => {
                let ih = str_field(&p, "infoHash").unwrap_or("");
                self.rt.block_on(self.torrent.remove_torrent(ih))?;
                Ok(json!(true))
            }
            "torrent.stopAll" => {
                self.rt.block_on(self.torrent.stop_all());
                Ok(json!(true))
            }
            "net.relayUrl" => {
                let url = str_field(&p, "url").unwrap_or("");
                let headers: HashMap<String, String> = p
                    .get("headers")
                    .and_then(|v| serde_json::from_value(v.clone()).ok())
                    .unwrap_or_default();
                let relayed = self.rt.block_on(self.torrent.relay_url(url, &headers));
                Ok(json!({ "url": relayed }))
            }

            // ── Phone QR Upload Server ──────────────────────────────
            "phone.start" => {
                let js_ref = Arc::clone(&self.js);
                let cb = Arc::new(move || js_ref.invalidate());
                let url = self.rt.block_on(self.phone.start(self.db.clone(), cb))?;
                Ok(json!({ "url": url }))
            }
            "phone.stop" => {
                self.phone.stop();
                Ok(json!(true))
            }
            "phone.status" => {
                let (url, import_count) = self.phone.status_info();
                Ok(json!({ "url": url, "importCount": import_count }))
            }

            // ── Diagnostics ─────────────────────────────────────────
            "diag.info" => {
                let (cache_bytes, max_peers) = self.torrent.recommended_budget();
                let (epg_ch, epg_pr) = self.db.epg_stats();
                Ok(json!({
                    "totalRamMb": self.total_ram_mb,
                    "isLowRam": self.is_low_ram,
                    "seedpipePort": self.torrent.current_port(),
                    "seedpipeCacheMb": cache_bytes >> 20,
                    "seedpipeMaxPeers": max_peers,
                    "quickJsActive": self.js.is_active(),
                    "edgeMode": self.edge.get_config().mode,
                    "edgeLastUsed": self.edge.get_config().last_used_gateway,
                    "epgChannels": epg_ch,
                    "epgPrograms": epg_pr,
                    "version": env!("CARGO_PKG_VERSION")
                }))
            }
            _ => Err(format!("Unknown RPC method: {method}")),
        }
    }

    fn load_single_item_info(&self, url: &str, parser_id: Option<&str>) -> Value {
        let cache_key = format!("iteminfo:{}:{url}", parser_id.unwrap_or("auto"));
        if let Some(cached) = self.db.get_page_cache(&cache_key)
            && let Ok(v) = serde_json::from_str::<Value>(&cached)
        {
            return v;
        }
        if let Some(tid) = extract_rutor_torrent_id(url)
            && let Some(info) = self.rt.block_on(fetch_rutor_item_info_async(&self.net, &tid))
        {
            if let Ok(raw) = serde_json::to_string(&info) {
                let _ = self.db.set_page_cache(&cache_key, &raw, 1800);
            }
            return info;
        }
        let info = self.js.load_item_info(url, parser_id).unwrap_or_else(|_| json!({}));
        if let Some(obj) = info.as_object()
            && !obj.is_empty()
            && let Ok(raw) = serde_json::to_string(&info)
        {
            let _ = self.db.set_page_cache(&cache_key, &raw, 1800);
        }
        info
    }

    fn vitrine_base_candidates(&self) -> Vec<String> {
        const DEFAULT_WORKERS: &str = "https://sergplayer-catalog.alconet.workers.dev/";
        const GITHUB_MIRROR: &str = "https://raw.githubusercontent.com/serg-2005/sergPlayer/catalog-mirror/";
        let mut primary = self
            .db
            .get_module_setting("sp.parser.novinki", "catalogUrl")
            .and_then(|v| v.as_str().map(|s| s.trim().to_string()))
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| DEFAULT_WORKERS.to_string());
        if !primary.starts_with("http://") && !primary.starts_with("https://") {
            primary = format!("https://{primary}");
        }
        for suffix in ["/index.json", "/home.json", "/top.json"] {
            if let Some(stripped) = primary.strip_suffix(suffix) {
                primary = stripped.to_string();
            }
        }
        if !primary.ends_with('/') {
            primary.push('/');
        }
        let mut out = vec![primary.clone()];
        if primary.contains("sergplayer-catalog.alconet.workers.dev") {
            out.push(GITHUB_MIRROR.to_string());
        }
        out
    }

    fn load_vitrine_feed(&self, file: &str, fallback_kv_key: &str, force_refresh: bool) -> Result<Value, String> {
        let cache_key = format!("vitrine:{file}");
        if !force_refresh
            && let Some(cached) = self.db.get_page_cache(&cache_key)
            && let Ok(mut v) = serde_json::from_str::<Value>(&cached)
        {
            self.annotate_vitrine_payload(&mut v);
            return Ok(v);
        }

        let candidates = self.vitrine_base_candidates();
        let mut fetched: Option<(String, Value)> = None;
        let mut last_err = String::from("Vitrine fetch failed");

        for (idx, base) in candidates.iter().enumerate() {
            let url = format!("{base}{file}");
            let opts = HttpFetchOptions {
                timeout_ms: Some(if idx == 0 && candidates.len() > 1 { 6_500 } else { 12_000 }),
                max_bytes: Some(8 * 1024 * 1024),
                skip_mirrors: true,
                ..Default::default()
            };
            match self.rt.block_on(self.net.fetch_text(&url, opts)) {
                Ok(text) => match serde_json::from_str::<Value>(&text) {
                    Ok(v) if v.is_object() => {
                        fetched = Some((base.clone(), v));
                        break;
                    }
                    Ok(_) => last_err = "Invalid vitrine JSON root".into(),
                    Err(e) => last_err = format!("Vitrine JSON parse: {e}"),
                },
                Err(e) => last_err = e,
            }
        }

        if let Some((base, mut val)) = fetched {
            resolve_vitrine_assets(&mut val, &base);
            if let Ok(raw) = serde_json::to_string(&val) {
                let _ = self.db.set_page_cache(&cache_key, &raw, 300);
                let _ = self.db.set_kv_setting(fallback_kv_key, &raw);
            }
            self.annotate_vitrine_payload(&mut val);
            return Ok(val);
        }

        if let Some(saved) = self.db.get_kv_setting(fallback_kv_key)
            && let Ok(mut v) = serde_json::from_str::<Value>(&saved)
        {
            self.annotate_vitrine_payload(&mut v);
            return Ok(v);
        }
        Err(last_err)
    }

    fn annotate_vitrine_payload(&self, val: &mut Value) {
        self.db.sync_catalog_updates(val);
        let favs = self.db.favorite_matcher();
        let mark_item = |obj: &mut serde_json::Map<String, Value>| {
            let raw_id = obj.get("id").and_then(|x| x.as_str()).unwrap_or("").to_string();
            let title = obj.get("title").and_then(|x| x.as_str()).unwrap_or("").to_string();
            let orig = obj.get("origTitle").and_then(|x| x.as_str()).unwrap_or("").to_string();
            let kind = obj.get("kind").and_then(|x| x.as_str()).map(|s| s.to_string());
            let is_fav = favs.matches_raw(&raw_id, "", &title, &orig);
            obj.insert("isFavorite".into(), json!(is_fav));
            if is_humor_or_tvshow_ext(&title, None, kind.as_deref(), None) {
                obj.insert("keepTorrentMeta".into(), json!(true));
            }
        };
        if let Some(rows) = val.get_mut("rows").and_then(|x| x.as_array_mut()) {
            for row in rows {
                if let Some(items) = row.get_mut("items").and_then(|x| x.as_array_mut()) {
                    for it in items {
                        if let Some(obj) = it.as_object_mut() {
                            mark_item(obj);
                        }
                    }
                }
            }
        }
        if let Some(items) = val.get_mut("items").and_then(|x| x.as_array_mut()) {
            for it in items {
                if let Some(obj) = it.as_object_mut() {
                    mark_item(obj);
                }
            }
        }
    }

    fn load_catalog_page(&self, url: &str, source_type: &str, is_root: bool) -> Result<PageResult, String> {
        let lower = url.to_lowercase();
        let settings = self.db.get_settings();

        // Check declarative JSON/CSS user parsers first (0 QuickJS overhead)
        for (rec, code) in self.db.list_user_parsers() {
            if rec.enabled && rec.format == "json"
                && let Ok(spec) = serde_json::from_str::<JsonParserSpec>(&code)
                && (url.starts_with(&spec.base_url) || url == spec.root_url)
            {
                return self
                    .rt
                    .block_on(run_json_parser(&spec, url, &self.net));
            }
        }

        // Xtream Codes source lookup
        if source_type == "xtream" || lower.contains("player_api.php") {
            let src = self.db.list_sources().into_iter().find(|s| s.url == url || s.source_type == "xtream" && url.starts_with(&s.url));
            let (base, user, pass) = if let Some(s) = src {
                (s.url, s.username.unwrap_or_default(), s.password.unwrap_or_default())
            } else {
                extract_xtream_from_url(url)
            };
            return self.load_xtream_page(&base, &user, &pass);
        }

        // Direct M3U / FXML / JSON playlists (Dimonovich FreeTV routes through sp.parser.freetv!)
        let looks_m3u = source_type == "m3u"
            || lower.ends_with(".m3u")
            || lower.ends_with(".m3u8");
        let looks_fxml = source_type == "fxml" || lower.ends_with(".xml");
        let looks_json = source_type == "json" || lower.ends_with(".json");

        if (looks_m3u || looks_fxml || looks_json) && lower.starts_with("http") {
            let text = self
                .rt
                .block_on(self.net.fetch_text(url, HttpFetchOptions::default()))?;
            if looks_m3u || text.trim_start().starts_with("#EXTM3U") {
                return Ok(playlists::parse_m3u(&text, url, &settings.udpxy_url));
            }
            return playlists::parse_json_or_fxml(&text, url);
        }

        // Otherwise dispatch to QuickJS (all enabled built-in + user JS parsers)
        if is_root {
            self.js.load_root(url)
        } else {
            self.js.load_page(url)
        }
    }

    fn load_xtream_page(&self, origin: &str, username: &str, password: &str) -> Result<PageResult, String> {
        let base = origin.trim().trim_end_matches('/');
        let parsed_base = url::Url::parse(base).map_err(|_| "Некорректный URL Xtream".to_string())?;
        if !matches!(parsed_base.scheme(), "http" | "https") {
            return Err("Неподдерживаемая схема URL Xtream".to_string());
        }
        let build_xtream_url = |action: &str| -> Result<String, String> {
            let mut u = url::Url::parse(&format!("{base}/player_api.php"))
                .map_err(|_| "Некорректный URL Xtream".to_string())?;
            u.query_pairs_mut()
                .append_pair("username", username)
                .append_pair("password", password)
                .append_pair("action", action);
            Ok(u.to_string())
        };
        let settings = self.db.get_settings();
        let live_cats = self
            .rt
            .block_on(self.net.fetch_text(&build_xtream_url("get_live_categories")?, HttpFetchOptions::default()))
            .unwrap_or_else(|_| "[]".into());
        let live_streams = self
            .rt
            .block_on(self.net.fetch_text(&build_xtream_url("get_live_streams")?, HttpFetchOptions::default()))?;
        let (vod_cats, vod_streams) = if settings.include_vod {
            let vc = self
                .rt
                .block_on(self.net.fetch_text(&build_xtream_url("get_vod_categories")?, HttpFetchOptions::default()))
                .ok();
            let vs = self
                .rt
                .block_on(self.net.fetch_text(&build_xtream_url("get_vod_streams")?, HttpFetchOptions::default()))
                .ok();
            (vc, vs)
        } else {
            (None, None)
        };
        Ok(playlists::parse_xtream_streams(
            base,
            username,
            password,
            &live_cats,
            &live_streams,
            vod_cats.as_deref(),
            vod_streams.as_deref(),
        ))
    }

    fn search_local_playlists(&self, query: &str) -> Vec<MediaItem> {
        let q = query.trim().to_lowercase();
        if q.len() < 2 {
            return Vec::new();
        }
        let mut out = Vec::new();
        for src in self.db.list_sources() {
            if !src.enabled || src.source_type == "parser" {
                continue;
            }
            let cache_key = format!("page:r:{}", src.url);
            let page = self
                .db
                .get_page_cache(&cache_key)
                .and_then(|raw| serde_json::from_str::<PageResult>(&raw).ok())
                .or_else(|| {
                    let loaded = self.load_catalog_page(&src.url, &src.source_type, true).ok()?;
                    if let Ok(raw) = serde_json::to_string(&loaded) {
                        let _ = self.db.set_page_cache(&cache_key, &raw, 300);
                    }
                    Some(loaded)
                });
            let Some(page) = page else { continue };
            for mut it in page.items {
                let hit = it.name.to_lowercase().contains(&q)
                    || it.orig_title.as_deref().unwrap_or("").to_lowercase().contains(&q)
                    || it.group.as_deref().unwrap_or("").to_lowercase().contains(&q)
                    || it.actors.iter().any(|a| a.to_lowercase().contains(&q))
                    || it.directors.iter().any(|d| d.to_lowercase().contains(&q));
                if hit {
                    if it.source_id.is_none() {
                        it.source_id = Some(src.id.clone());
                    }
                    if it.source_name.is_none() {
                        it.source_name = Some(src.name.clone());
                    }
                    out.push(it);
                    if out.len() >= 120 {
                        return out;
                    }
                }
            }
        }
        out
    }

    fn mark_page_favorites(&self, page: &mut PageResult) {
        let favs = self.db.favorite_matcher();
        for item in page.items.iter_mut() {
            item.is_favorite = favs.matches_item(item);
            if is_humor_or_tvshow(&item.name, item.group.as_deref()) {
                item.keep_torrent_meta = Some(true);
            }
        }
        if let Some(card) = page.card.as_mut()
            && let Some(meta) = card.get_mut("meta").and_then(|m| m.as_object_mut())
        {
            let id = meta.get("id").and_then(|x| x.as_str()).unwrap_or("");
            let url = meta.get("url").and_then(|x| x.as_str()).unwrap_or(&page.url);
            let name = meta.get("name").or_else(|| meta.get("title")).and_then(|x| x.as_str()).unwrap_or(&page.title);
            let orig = meta.get("origTitle").and_then(|x| x.as_str()).unwrap_or("");
            let is_fav = favs.matches_raw(id, url, name, orig);
            meta.insert("isFavorite".into(), json!(is_fav));
        }
    }

    fn mark_favorites(&self, items: &mut [MediaItem]) {
        let favs = self.db.favorite_matcher();
        for item in items.iter_mut() {
            item.is_favorite = favs.matches_item(item);
            if is_humor_or_tvshow(&item.name, item.group.as_deref()) {
                item.keep_torrent_meta = Some(true);
            }
        }
    }

    pub fn trim_memory(&self, _level: i32) {
        self.js.trim();
        self.torrent.trim_memory();
        self.db.prune_expired_cache();
    }

    pub fn shutdown(&self) {
        self.phone.stop();
        self.js.trim();
        self.rt.block_on(self.torrent.stop_all());
    }
}

fn str_field<'a>(v: &'a Value, key: &str) -> Option<&'a str> {
    v.get(key).and_then(|x| x.as_str())
}

fn resolve_asset(raw: &str, base: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.starts_with("http://")
        || trimmed.starts_with("https://")
        || trimmed.starts_with("data:")
    {
        return trimmed.to_string();
    }
    format!("{base}{}", trimmed.trim_start_matches('/'))
}

fn resolve_vitrine_assets(val: &mut Value, base: &str) {
    let fix_item = |obj: &mut serde_json::Map<String, Value>| {
        if let Some(p) = obj.get("poster").and_then(|x| x.as_str()).map(|s| s.to_string()) {
            obj.insert("poster".into(), json!(resolve_asset(&p, base)));
        }
        if let Some(arr) = obj.get_mut("actorProfiles").and_then(|x| x.as_array_mut()) {
            for a in arr {
                if let Some(aobj) = a.as_object_mut()
                    && let Some(ph) = aobj.get("photo").and_then(|x| x.as_str()).map(|s| s.to_string())
                {
                    aobj.insert("photo".into(), json!(resolve_asset(&ph, base)));
                }
            }
        }
    };
    if let Some(rows) = val.get_mut("rows").and_then(|x| x.as_array_mut()) {
        for row in rows {
            if let Some(items) = row.get_mut("items").and_then(|x| x.as_array_mut()) {
                for it in items {
                    if let Some(obj) = it.as_object_mut() {
                        fix_item(obj);
                    }
                }
            }
        }
    }
    if let Some(items) = val.get_mut("items").and_then(|x| x.as_array_mut()) {
        for it in items {
            if let Some(obj) = it.as_object_mut() {
                fix_item(obj);
            }
        }
    }

}

fn validate_skin_json(val: &mut Value) -> Result<(), String> {
    let obj = val.as_object_mut().ok_or("Скин должен быть JSON-объектом")?;
    let schema = obj.get("schema").and_then(|v| v.as_i64()).unwrap_or(0);
    if schema != 1 {
        return Err("Поддерживаются только скины schema: 1".into());
    }
    let id = obj
        .get("id")
        .and_then(|v| v.as_str())
        .map(|s| s.trim().to_lowercase())
        .unwrap_or_default();
    let valid_id = !id.is_empty()
        && id.len() <= 40
        && id
            .chars()
            .next()
            .map(|c| c.is_ascii_alphanumeric())
            .unwrap_or(false)
        && id
            .chars()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-' || c == '_');
    if !valid_id {
        return Err("Некорректный id скина".into());
    }
    let name = obj
        .get("name")
        .and_then(|v| v.as_str())
        .map(|s| s.trim().to_string())
        .unwrap_or_default();
    if name.is_empty() {
        return Err("У скина отсутствует name".into());
    }
    if !obj.get("tokens").map(|v| v.is_object()).unwrap_or(false) {
        return Err("У скина отсутствует объект tokens".into());
    }
    obj.insert("id".into(), json!(id));
    obj.insert("name".into(), json!(name.chars().take(60).collect::<String>()));
    Ok(())
}

#[cfg(not(feature = "full"))]
fn seed_builtin_sources(_db: &Database) {}

#[cfg(feature = "full")]
fn seed_builtin_sources(db: &Database) {
    let builtins = [
        ("builtin:novinki", "Новинки", "novinki://", "parser", "sp.parser.novinki", 10),
        ("builtin:rutor", "rutor.info", "https://rutor.info", "parser", "sp.parser.rutor", 20),
        ("builtin:torrentkino", "TorrentKino", "https://torrentkino.org", "parser", "sp.parser.torrentkino", 30),
        ("builtin:filmix", "Filmix", "https://filmix.gg", "parser", "sp.parser.filmix", 40),
        ("builtin:seasonvar", "Seasonvar", "https://seasonvar.ru", "parser", "sp.parser.seasonvar", 50),
        ("builtin:megapeer", "MegaPeer", "https://megapeer.vip", "parser", "sp.parser.megapeer", 60),
        ("builtin:nnmclub", "NNM-Club", "https://nnmclub.to", "parser", "sp.parser.nnmclub", 70),
        ("builtin:liftw", "Lift", "https://liftw.ws", "parser", "sp.parser.liftw", 80),
        ("builtin:freetv", "Бесплатное ТВ", "freetv://", "parser", "sp.parser.freetv", 90),
    ];
    let existing_list = db.list_sources();
    let existing: std::collections::HashSet<String> =
        existing_list.iter().map(|s| s.id.clone()).collect();
    // Migrate legacy builtin:freetv m3u record to freetv:// parser (matches webOS category folders)
    if let Some(ft) = existing_list.iter().find(|s| s.id == "builtin:freetv" && s.source_type == "m3u") {
        let mut migrated = ft.clone();
        migrated.url = "freetv://".into();
        migrated.source_type = "parser".into();
        migrated.parser_id = Some("sp.parser.freetv".into());
        db.upsert_source(&migrated).ok();
    }
    for (id, name, url, stype, pid, order) in builtins {
        if !existing.contains(id) {
            db.upsert_source(&SourceRecord {
                id: id.into(),
                name: name.into(),
                url: url.into(),
                source_type: stype.into(),
                parser_id: Some(pid.into()),
                enabled: true,
                builtin: true,
                sort_order: order,
                epg_url: None,
                username: None,
                password: None,
            })
            .ok();
        }
    }
    // In --full builds, preconfigure default JacRed server (jac.red) if the user hasn't set one yet
    if db.get_module_setting("sp.searcher.jacred", "mirrors").is_none() {
        db.set_module_setting(
            "sp.searcher.jacred",
            "mirrors",
            &Value::String("https://jac.red".into()),
        )
        .ok();
    }
}

fn extract_xtream_from_url(raw: &str) -> (String, String, String) {
    if let Ok(u) = url::Url::parse(raw) {
        let origin = format!(
            "{}://{}{}",
            u.scheme(),
            u.host_str().unwrap_or(""),
            u.port().map(|p| format!(":{p}")).unwrap_or_default()
        );
        let mut user = String::new();
        let mut pass = String::new();
        for (k, v) in u.query_pairs() {
            if k == "username" {
                user = v.into_owned();
            } else if k == "password" {
                pass = v.into_owned();
            }
        }
        return (origin, user, pass);
    }
    (raw.to_string(), String::new(), String::new())
}

/// Extracts numeric torrent ID from `rutor://torrent/<id>` or Rutor site URLs.
fn extract_rutor_torrent_id(url: &str) -> Option<String> {
    let trimmed = url.trim();
    if let Some(rest) = trimmed.strip_prefix("rutor://torrent/") {
        let id: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
        if !id.is_empty() {
            return Some(id);
        }
    }
    let lower = trimmed.to_lowercase();
    if (lower.contains("rutor.") || lower.contains("6tor."))
        && let Some(pos) = lower.find("/torrent/")
    {
        let rest = &trimmed[pos + 9..];
        let id: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
        if !id.is_empty() {
            return Some(id);
        }
    }
    None
}

// cancel-safe: stateless HTTP fetch followed by pure HTML parsing.
async fn fetch_rutor_item_info_async(net: &NetClient, torrent_id: &str) -> Option<Value> {
    let page_url = format!("https://rutor.info/torrent/{torrent_id}");
    let opts = HttpFetchOptions {
        timeout_ms: Some(12_000),
        max_bytes: Some(2 * 1024 * 1024),
        ..Default::default()
    };
    let html = net.fetch_text(&page_url, opts).await.ok()?;
    parse_rutor_item_info_html(&html)
}

fn parse_rutor_item_info_html(html: &str) -> Option<Value> {
    use scraper::{Html, Selector};
    let doc = Html::parse_document(html);
    let details_sel = Selector::parse("#details").ok()?;
    let details = doc.select(&details_sel).next()?;
    let img_sel = Selector::parse("img[src]").ok()?;
    let mut poster: Option<String> = None;
    for img in details.select(&img_sel) {
        let Some(raw_src) = img.value().attr("src") else { continue };
        let mut src = raw_src.trim().to_string();
        if src.starts_with("//") {
            src = format!("https:{src}");
        }
        if !src.starts_with("http://") && !src.starts_with("https://") {
            continue;
        }
        let low = src.to_lowercase();
        if low.contains("imdb.com")
            || low.contains("rating.kinopoisk")
            || low.contains("smiley")
            || low.contains("/icon")
            || low.contains("/s/")
            || low.contains("counter")
            || low.contains("liveinternet")
            || low.contains("top.mail")
            || low.contains("/banner")
            || low.ends_with(".gif")
            || low.contains(".gif?")
        {
            continue;
        }
        poster = Some(src);
        break;
    }

    // Extract clean plain-text synopsis
    let mut text = details.text().collect::<Vec<_>>().join(" ");
    text = text.split_whitespace().collect::<Vec<_>>().join(" ");
    for marker in ["О фильме:", "О сериале:", "О мультфильме:", "Описание:", "Сюжет:", "О фильме"] {
        if let Some(pos) = text.find(marker)
            && pos < 4000
        {
            text = text[pos + marker.len()..].trim_start_matches([':', ' ']).to_string();
            break;
        }
    }
    if text.chars().count() > 1400 {
        let cut: String = text.chars().take(1400).collect();
        text = format!("{}...", cut.trim_end());
    }

    if poster.is_none() && text.is_empty() {
        return None;
    }
    let mut map = serde_json::Map::new();
    if let Some(p) = poster {
        map.insert("logo".into(), json!(p));
    }
    if !text.is_empty() {
        map.insert("description".into(), json!(text));
    }
    Some(Value::Object(map))
}

/// Deduplicates identical large `descriptionHtml` payloads repeated across multi-file
/// release items (e.g. Rutor series with 39 episodes each carrying a 20–34 KB HTML copy).
/// Hoists the HTML once to `page.description` to cut JNI / SQLite / RAM usage by ~30x.
fn compact_page_descriptions(page: &mut PageResult) {
    if page.items.len() <= 1 {
        return;
    }
    let Some(first_html) = page
        .items
        .iter()
        .find_map(|it| it.description_html.as_deref().filter(|s| s.len() >= 256))
        .map(|s| s.to_string())
    else {
        return;
    };
    let match_count = page
        .items
        .iter()
        .filter(|it| it.description_html.as_deref() == Some(first_html.as_str()))
        .count();
    if match_count < 2 {
        return;
    }
    let should_hoist = page
        .description
        .as_deref()
        .map(|d| d.trim().len() < 40)
        .unwrap_or(true);
    if should_hoist {
        page.description = Some(first_html.clone());
    }
    for it in &mut page.items {
        if it.description_html.as_deref() == Some(first_html.as_str()) {
            it.description_html = None;
        }
    }
}

#[cfg(test)]
#[expect(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::panic,
    clippy::print_stdout,
    reason = "unit and manual integration tests"
)]
mod tests {
    use super::*;

    #[test]
    fn core_init_rpc_and_quickjs_load() {
        let dir = tempfile::tempdir().unwrap();
        let core = AppCore::init(
            dir.path().to_str().unwrap(),
            dir.path().to_str().unwrap(),
            1024,
            true,
        )
        .unwrap();
        let sources = core.call("sources.list", "{}");
        assert!(sources.contains("builtin:rutor"));
        assert!(sources.contains("builtin:torrentkino"));
        let mirrors = core.call("mirrors.list", "{}");
        assert!(mirrors.contains("rutor.info"));
        let edge = core.call("edge.getConfig", "{}");
        assert!(edge.contains("auto_cascade"));

        // Verify QuickJS loads ALL built-in parsers cleanly with zero panics
        let registered = core.js.call_async_json("globalThis.__spListParsers()").unwrap();
        let reg_ids: Vec<&str> = registered
            .as_array()
            .expect("parsers list must be array")
            .iter()
            .filter_map(|v| v.get("id").and_then(|s| s.as_str()))
            .collect();
        for expected in [
            "sp.parser.rutor",
            "sp.parser.torrentkino",
            "sp.parser.freetv",
            "sp.parser.filmix",
            "sp.parser.seasonvar",
            "sp.parser.novinki",
            "sp.parser.megapeer",
            "sp.parser.nnmclub",
            "sp.parser.liftw",
        ] {
            assert!(
                reg_ids.contains(&expected),
                "Expected parser {expected} in registered list: {reg_ids:?}"
            );
        }

        // Verify settings schema is non-empty
        let schema_raw = core.call("parsers.settingsSchema", "{}");
        let schema_v: serde_json::Value = serde_json::from_str(&schema_raw).unwrap();
        assert_eq!(schema_v["ok"], true);
        let schema_arr = schema_v["data"].as_array().expect("settingsSchema must be array");
        assert!(!schema_arr.is_empty(), "settingsSchema must not be empty");

        // Verify DOMParser bridge works end-to-end inside QuickJS
        let dom_res = core
            .js
            .call_async_json(
                r#"(function(){
                    var doc = new DOMParser().parseFromString('<div class="item"><a href="https://rutor.info/t/1">Тест Фильм</a></div>', 'text/html');
                    var a = doc.querySelector('.item a');
                    return { text: a.textContent, href: a.getAttribute('href') };
                })()"#,
            )
            .unwrap();
        assert_eq!(dom_res["text"], "Тест Фильм");
        assert_eq!(dom_res["href"], "https://rutor.info/t/1");

        // Verify trim unloads QuickJS VM cleanly
        core.trim_memory(15);
        assert!(!core.js.is_active());
    }

    /// Real live network smoke test covering vitrine ("Новинки") + all built-in catalogs + card search.
    /// Run explicitly: `cargo test --lib live_vitrine_and_catalogs_smoke -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn live_vitrine_and_catalogs_smoke() {
        let dir = tempfile::tempdir().unwrap();
        let core = AppCore::init(
            dir.path().to_str().unwrap(),
            dir.path().to_str().unwrap(),
            1024,
            true,
        )
        .unwrap();

        let call_json = |method: &str, payload: serde_json::Value| -> serde_json::Value {
            let raw = core.call(method, &payload.to_string());
            serde_json::from_str(&raw).unwrap()
        };

        println!("\n=== 1) EDGE GATEWAYS PROBE ===");
        let edge_probe = call_json("edge.probeGateways", json!({}));
        if let Some(arr) = edge_probe["data"].as_array() {
            let ok_n = arr.iter().filter(|x| x["ok"] == true).count();
            println!("Edge gateways OK: {ok_n} / {}", arr.len());
            for g in arr {
                println!(
                    "  {} {} ({} ms) {}",
                    if g["ok"] == true { "✓" } else { "✗" },
                    g["name"].as_str().unwrap_or(""),
                    g["latencyMs"].as_u64().unwrap_or(0),
                    g["error"].as_str().unwrap_or("")
                );
            }
        }

        println!("\n=== 2) VITRINE (novinki://) ===");
        let nov_root = call_json("catalog.load", json!({"url": "novinki://", "root": true, "refresh": true}));
        assert_eq!(nov_root["ok"], true, "novinki root failed: {nov_root}");
        let nov_items = nov_root["data"]["items"].as_array().cloned().unwrap_or_default();
        println!("novinki:// root items: {} (title={})", nov_items.len(), nov_root["data"]["title"]);
        for it in &nov_items {
            println!("  - {} -> {}", it["name"].as_str().unwrap_or(""), it["url"].as_str().unwrap_or(""));
        }

        let nov_movies = call_json("catalog.load", json!({"url": "novinki://feed/movies", "root": false, "refresh": true}));
        println!("novinki://feed/movies ok={} err={}", nov_movies["ok"], nov_movies["error"]);
        if nov_movies["ok"] == true {
            let items = nov_movies["data"]["items"].as_array().cloned().unwrap_or_default();
            println!("  movies count={} warnings={}", items.len(), nov_movies["data"]["warnings"]);
            if let Some(first) = items.first() {
                let first_url = first["url"].as_str().unwrap_or("");
                println!("  first movie: {} | logo={} | url={}", first["name"], first["logo"], first_url);
                let card = call_json("catalog.load", json!({"url": first_url, "root": false, "refresh": true}));
                let c_items = card["data"]["items"].as_array().cloned().unwrap_or_default();
                println!("  first card ok={} items={} desc_len={} err={}",
                    card["ok"],
                    c_items.len(),
                    card["data"]["description"].as_str().map(|s| s.len()).unwrap_or(0),
                    card["error"]
                );
                for ci in c_items.iter().take(5) {
                    println!("    * [{}] {} -> {}", ci["group"].as_str().unwrap_or(""), ci["name"].as_str().unwrap_or(""), ci["url"].as_str().unwrap_or(""));
                }
            }
        }

        let nov_humor = call_json("catalog.load", json!({"url": "novinki://feed/humor", "root": false, "refresh": true}));
        if nov_humor["ok"] == true {
            let items = nov_humor["data"]["items"].as_array().cloned().unwrap_or_default();
            let kept = items.iter().filter(|x| x["keepTorrentMeta"] == true).count();
            println!("novinki://feed/humor count={} keepTorrentMeta={}", items.len(), kept);
        } else {
            println!("novinki://feed/humor FAILED: {}", nov_humor["error"]);
        }

        println!("\n=== 3) ALL BUILT-IN CATALOGS ===");
        let tests = [
            ("rutor", "https://rutor.info", "parser"),
            ("torrentkino", "https://torrentkino.org", "parser"),
            ("filmix", "https://filmix.gg", "parser"),
            ("seasonvar", "https://seasonvar.ru", "parser"),
            ("megapeer", "https://megapeer.vip", "parser"),
            ("nnmclub", "https://nnmclub.to", "parser"),
            ("liftw", "https://liftw.ws", "parser"),
            ("freetv", "https://raw.githubusercontent.com/Dimonovich/TV/Dimonovich/FREE/TV", "m3u"),
        ];
        for (label, url, stype) in tests {
            let r = call_json("catalog.load", json!({"url": url, "root": true, "sourceType": stype, "refresh": true}));
            if r["ok"] == true {
                let items = r["data"]["items"].as_array().cloned().unwrap_or_default();
                let force_list = r["data"]["forceList"].as_bool().unwrap_or(false);
                println!("  ✓ {label:<12} items={:<4} forceList={:<5} warnings={}", items.len(), force_list, r["data"]["warnings"]);
                if let Some(first) = items.first() {
                    let furl = first["url"].as_str().unwrap_or("");
                    println!("      first: {} -> {}", first["name"].as_str().unwrap_or(""), furl);
                    // Also open first sub-page for rutor / torrentkino / filmix
                    if matches!(label, "rutor" | "torrentkino" | "filmix") && first["kind"] == "page" && !furl.is_empty() {
                        let sub = call_json("catalog.load", json!({"url": furl, "root": false, "refresh": true}));
                        let s_items = sub["data"]["items"].as_array().cloned().unwrap_or_default();
                        println!("      sub-page ok={} items={} forceList={} err={}", sub["ok"], s_items.len(), sub["data"]["forceList"], sub["error"]);
                        if let Some(sf) = s_items.first() {
                            println!("      sub-first: [{}] {} (tag={}) -> {}", sf["kind"], sf["name"], sf["tag"], sf["url"]);
                            if label == "rutor" && sf["kind"] == "page" {
                                let topic = call_json("catalog.load", json!({"url": sf["url"], "root": false, "refresh": true}));
                                let t_items = topic["data"]["items"].as_array().cloned().unwrap_or_default();
                                println!("      rutor-topic ok={} items={} err={}", topic["ok"], t_items.len(), topic["error"]);
                                if let Some(tf) = t_items.first() {
                                    println!("      rutor-topic-first: [{}] {} -> {}", tf["kind"], tf["name"], tf["url"].as_str().unwrap_or("").chars().take(80).collect::<String>());
                                }
                            }
                        }
                    }
                }
            } else {
                println!("  ✗ {label:<12} ERROR: {}", r["error"]);
            }
        }

        println!("\n=== 4) CARD SEARCH / BALANCERS ===");
        let cs = call_json("catalog.cardSearch", json!({"title": "Интерстеллар", "kpId": "258687", "year": "2014"}));
        let cs_items = cs["data"].as_array().cloned().unwrap_or_default();
        println!("cardSearch ok={} total_items={} err={}", cs["ok"], cs_items.len(), cs["error"]);
        let mut by_src: std::collections::BTreeMap<String, usize> = std::collections::BTreeMap::new();
        for it in &cs_items {
            *by_src.entry(it["sourceName"].as_str().unwrap_or("?").to_string()).or_default() += 1;
        }
        for (k, v) in by_src {
            println!("  - {k}: {v}");
        }

        println!("\n=== 5) HOME.LOAD (VITRINE SHOWCASE) ===");
        let home = call_json("home.load", json!({"refresh": true}));
        assert_eq!(home["ok"], true, "home.load failed: {home}");
        let h_rows = home["data"]["rows"].as_array().cloned().unwrap_or_default();
        println!("home.load rows: {}", h_rows.len());
        assert!(h_rows.len() >= 10, "expected >=10 rows in home.json, got {}", h_rows.len());
        let first_row = &h_rows[0];
        let first_item = first_row["items"].as_array().and_then(|a| a.first()).expect("first row item");
        println!(
            "  first row={} items={} sample={} poster={}",
            first_row["id"],
            first_row["items"].as_array().map(|a| a.len()).unwrap_or(0),
            first_item["title"],
            first_item["poster"]
        );
        let poster_s = first_item["poster"].as_str().unwrap_or("");
        assert!(poster_s.is_empty() || poster_s.starts_with("http"), "poster not resolved: {poster_s}");

        println!("\n=== 6) CATALOG.ITEMINFO ===");
        let first_feed = first_row["id"].as_str().unwrap_or("movies");
        let first_id = first_item["id"].as_str().unwrap_or("");
        let nov_url = format!("novinki://item/{first_feed}/{first_id}");
        let info = call_json("catalog.itemInfo", json!({"url": nov_url}));
        assert_eq!(info["ok"], true, "catalog.itemInfo failed: {info}");
        println!(
            "  novinki itemInfo keys={:?}",
            info["data"].as_object().map(|m| m.keys().cloned().collect::<Vec<_>>())
        );

        println!("\n=== 7) SERIES CARD + MISSING RESOURCES ===");
        if let Some(series_row) = h_rows.iter().find(|r| r["id"] == "series")
            && let Some(s_item) = series_row["items"].as_array().and_then(|a| a.first())
        {
            let s_id = s_item["id"].as_str().unwrap_or("");
            let s_url = format!("novinki://item/series/{}", crate::edge_proxy::url_encode(s_id));
            let s_card = call_json("catalog.load", json!({"url": s_url, "root": false, "refresh": true}));
            assert_eq!(s_card["ok"], true, "series card failed: {s_card}");
            let card_obj = &s_card["data"]["card"];
            println!(
                "  series={} items={} query.kind={} missing={}",
                s_item["title"],
                s_card["data"]["items"].as_array().map(|a| a.len()).unwrap_or(0),
                card_obj["query"]["kind"],
                card_obj["missingResources"]
            );
            assert_eq!(card_obj["query"]["kind"], "series", "expected series card query.kind");
            if let Some(missing) = card_obj["missingResources"].as_array().filter(|a| !a.is_empty()) {
                let codes: Vec<String> = missing
                    .iter()
                    .filter_map(|x| x.as_str().map(|s| s.to_string()))
                    .collect();
                let ms = call_json(
                    "catalog.cardSearch",
                    json!({ "query": card_obj["query"], "resourceCodes": codes }),
                );
                assert_eq!(ms["ok"], true, "missingResources cardSearch failed: {ms}");
                println!(
                    "  missingResources search added={}",
                    ms["data"].as_array().map(|a| a.len()).unwrap_or(0)
                );
            } else {
                let fs = call_json("catalog.cardSearch", json!({ "query": card_obj["query"] }));
                assert_eq!(fs["ok"], true, "series full cardSearch failed: {fs}");
                println!(
                    "  series full cardSearch found={}",
                    fs["data"].as_array().map(|a| a.len()).unwrap_or(0)
                );
            }
        }
    }

    /// Deep live audit across ALL 9 built-in sources comparing parity with webOS:
    /// checks root, category, itemInfo, posters (real HTTP fetch), descriptions, sorts/controls,
    /// and Grid vs List prokladka rules.
    /// Run explicitly: `cargo test --lib live_all_sources_deep_audit -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn live_all_sources_deep_audit() {
        let dir = tempfile::tempdir().unwrap();
        let core = AppCore::init(
            dir.path().to_str().unwrap(),
            dir.path().to_str().unwrap(),
            1024,
            true,
        )
        .unwrap();

        let call_json = |method: &str, payload: serde_json::Value| -> serde_json::Value {
            let raw = core.call(method, &payload.to_string());
            serde_json::from_str(&raw).unwrap()
        };

        let should_keep_page = |page: &serde_json::Value, opener_view: &str| -> (bool, Option<serde_json::Value>) {
            let items = page["items"].as_array().cloned().unwrap_or_default();
            let has_card = page.get("card").map(|c| !c.is_null()).unwrap_or(false);
            let only = if !has_card && items.len() == 1 && items[0]["kind"] == "movie" {
                Some(items[0].clone())
            } else {
                None
            };
            let keep = match &only {
                Some(o) => {
                    let dp = o.get("directPlay").and_then(|v| v.as_bool());
                    let kl = o.get("keepInList").and_then(|v| v.as_bool()).unwrap_or(false);
                    dp == Some(false) && (opener_view == "grid" || kl)
                }
                None => true,
            };
            (keep, only)
        };

        let check_poster = |label: &str, url: &str| {
            if url.is_empty() {
                println!("    [poster] {label}: EMPTY");
                return false;
            }
            match core.rt.block_on(core.net.fetch_image_cached(url)) {
                Ok(bytes) => {
                    let ok = bytes.len() > 500;
                    println!("    [poster] {label}: {} ({} bytes) {url}", if ok { "OK" } else { "TINY" }, bytes.len());
                    ok
                }
                Err(e) => {
                    println!("    [poster] {label}: FAIL ({e}) {url}");
                    false
                }
            }
        };

        let sources = [
            ("novinki", "novinki://"),
            ("rutor", "https://rutor.info"),
            ("torrentkino", "https://torrentkino.org"),
            ("filmix", "https://filmix.gg"),
            ("seasonvar", "https://seasonvar.ru"),
            ("megapeer", "https://megapeer.vip"),
            ("nnmclub", "https://nnmclub.to"),
            ("liftw", "https://liftw.ws"),
            ("freetv", "freetv://"),
        ];

        let mut failures: Vec<String> = Vec::new();
        println!("\n================ DEEP AUDIT: ALL 9 SOURCES ================");
        for (name, root_url) in sources {
            println!("\n--- [{name}] root: {root_url} ---");
            let r = call_json("catalog.load", json!({"url": root_url, "root": true, "sourceType": "parser", "refresh": true}));
            if r["ok"] != true {
                let msg = format!("{name}: root failed: {}", r["error"]);
                println!("  ✗ {msg}");
                failures.push(msg);
                continue;
            }
            let root = &r["data"];
            let r_items = root["items"].as_array().cloned().unwrap_or_default();
            let r_force = root["forceList"].as_bool().unwrap_or(false);
            let r_sorts = root["sorts"].as_array().map(|a| a.len()).unwrap_or(0);
            let r_ctrls = root["controls"].as_array().map(|a| a.len()).unwrap_or(0);
            println!("  root OK: items={} forceList={r_force} sorts={r_sorts} controls={r_ctrls} warn={}", r_items.len(), root["warnings"]);
            if name == "torrentkino" && r_force {
                failures.push("torrentkino root MUST NOT forceList (Grid mode broken)".into());
            }
            if r_items.is_empty() {
                failures.push(format!("{name}: root returned 0 items"));
                continue;
            }

            // Pick a non-search first page item
            let mut cat_item = r_items.iter().find(|i| i["kind"] == "page" && i.get("searchOn").is_none()).or_else(|| r_items.first()).unwrap().clone();
            println!("  level1 sample: [{}] {} -> {}", cat_item["kind"].as_str().unwrap_or(""), cat_item["name"].as_str().unwrap_or(""), cat_item["url"].as_str().unwrap_or(""));

            // Drill into level 2 if level 1 is a category page
            let mut list_page = root.clone();
            if cat_item["kind"] == "page" && !matches!(name, "seasonvar" | "megapeer") {
                let l1 = call_json("catalog.load", json!({"url": cat_item["url"], "root": false, "refresh": true}));
                if l1["ok"] != true {
                    let msg = format!("{name}: level1 failed: {}", l1["error"]);
                    println!("  ✗ {msg}");
                    failures.push(msg);
                    continue;
                }
                list_page = l1["data"].clone();
                let l1_items = list_page["items"].as_array().cloned().unwrap_or_default();
                let l1_force = list_page["forceList"].as_bool().unwrap_or(false);
                let l1_sorts = list_page["sorts"].as_array().map(|a| a.len()).unwrap_or(0);
                let l1_ctrls = list_page["controls"].as_array().map(|a| a.len()).unwrap_or(0);
                let l1_with_logo = l1_items.iter().filter(|i| i.get("logo").and_then(|v| v.as_str()).map(|s| !s.is_empty()).unwrap_or(false)).count();
                println!("  level1 OK: items={} withLogo={l1_with_logo} forceList={l1_force} sorts={l1_sorts} controls={l1_ctrls} warn={}", l1_items.len(), list_page["warnings"]);
                if name == "torrentkino" && l1_force {
                    failures.push("torrentkino catalog MUST NOT forceList (Grid mode broken)".into());
                }
                if name == "freetv" && !l1_force {
                    failures.push("freetv group page SHOULD forceList=true".into());
                }
                if let Some(first_sub) = l1_items.iter().find(|i| i["kind"] == "page" && i.get("searchOn").is_none()) {
                    cat_item = first_sub.clone();
                } else {
                    if let Some(first_any) = l1_items.first() {
                        cat_item = first_any.clone();
                    }
                }
            }

            // Test catalog.itemInfo + poster fetch on sample item
            let sample_url = cat_item["detailUrl"].as_str().filter(|s| !s.is_empty()).unwrap_or(cat_item["url"].as_str().unwrap_or(""));
            let sample_logo = cat_item["logo"].as_str().unwrap_or("").to_string();
            let sample_parser = list_page["parserId"].as_str();
            let mut resolved_logo = sample_logo.clone();
            if cat_item["kind"] != "live" && !sample_url.is_empty() {
                let info = call_json("catalog.itemInfo", json!({"url": sample_url, "parserId": sample_parser}));
                let i_logo = info["data"]["logo"].as_str().unwrap_or("");
                let i_desc_len = info["data"]["description"].as_str().or_else(|| info["data"]["descriptionHtml"].as_str()).map(|s| s.len()).unwrap_or(0);
                println!("  itemInfo: logo_len={} desc_len={} quality={}", i_logo.len(), i_desc_len, info["data"]["quality"]);
                if resolved_logo.is_empty() && !i_logo.is_empty() {
                    resolved_logo = i_logo.to_string();
                }
            }
            if !resolved_logo.is_empty() {
                check_poster(name, &resolved_logo);
            } else if name != "freetv" && name != "rutor" {
                println!("    [poster] {name}: no logo on sample item");
            }

            // Open release/detail page for movie/series sources and check Grid vs List transitions
            if cat_item["kind"] == "page" && name != "freetv" {
                let rel = call_json("catalog.load", json!({"url": cat_item["url"], "root": false, "refresh": true}));
                if rel["ok"] != true {
                    let err_s = rel["error"].as_str().unwrap_or("");
                    if name == "filmix" && err_s.contains("Войдите в Filmix") {
                        println!("  (expected) filmix release requires user login: {err_s}");
                        continue;
                    }
                    let msg = format!("{name}: release page failed: {}", rel["error"]);
                    println!("  ✗ {msg}");
                    failures.push(msg);
                    continue;
                }
                let rpage = &rel["data"];
                let rel_items = rpage["items"].as_array().cloned().unwrap_or_default();
                let rel_force = rpage["forceList"].as_bool().unwrap_or(false);
                let first_rel_desc = rel_items.first().and_then(|i| i["description"].as_str().or_else(|| i["descriptionHtml"].as_str())).map(|s| s.len()).unwrap_or(0);
                let first_rel_logo = rel_items.first().and_then(|i| i["logo"].as_str()).unwrap_or("");
                let rel_desc_len = rpage["description"].as_str().or_else(|| rpage["descriptionHtml"].as_str()).map(|s| s.len()).unwrap_or(0).max(first_rel_desc);
                let rel_logo = rpage["logo"].as_str().filter(|s| !s.is_empty()).unwrap_or(first_rel_logo);
                let (keep_grid, only_opt) = should_keep_page(rpage, "grid");
                let (keep_list, _) = should_keep_page(rpage, "list");
                println!("  release OK: items={} forceList={rel_force} desc_len={rel_desc_len} logo_len={} keepGrid={keep_grid} keepList={keep_list} warn={}",
                    rel_items.len(), rel_logo.len(), rpage["warnings"]);
                if let Some(only) = &only_opt {
                    println!("    single-item: name={} dp={} keepInList={} tag={} url={}",
                        only["name"], only["directPlay"], only["keepInList"], only["tag"],
                        only["url"].as_str().unwrap_or("").chars().take(60).collect::<String>());
                    if name == "torrentkino" && (!rel_force || !keep_list) {
                        failures.push("torrentkino single release must have forceList=true and keepInList=true".into());
                    }
                    if name == "rutor" && (!keep_grid || keep_list) {
                        failures.push(format!("rutor single release transition mismatch: keepGrid={keep_grid} keepList={keep_list}"));
                    }
                }
                if !rel_logo.is_empty() && resolved_logo.is_empty() {
                    check_poster(&format!("{name}-release"), rel_logo);
                }
                if let Some(next_u) = rpage["nextPageUrl"].as_str()
                    && next_u.ends_with("/online")
                {
                    let onl = call_json("catalog.load", json!({"url": next_u, "root": false, "refresh": true}));
                    let onl_items = onl["data"]["items"].as_array().map(|a| a.len()).unwrap_or(0);
                    println!("    /online continuation: ok={} items={} err={}", onl["ok"], onl_items, onl["error"]);
                }
            }
        }

        println!("\n================ AUDIT SUMMARY ================");
        if failures.is_empty() {
            println!("ALL 9 SOURCES PASSED DEEP AUDIT!");
        } else {
            for f in &failures {
                println!("  FAIL: {f}");
            }
            panic!("Deep audit had {} failure(s): {:?}", failures.len(), failures);
        }
    }

    #[test]
    fn compact_page_descriptions_hoists_duplicate_rutor_html() {
        let big_html = "<div>".to_string() + &"Описание раздачи ".repeat(100) + "</div>";
        let mut page = PageResult {
            url: "rutor://torrent/905510".into(),
            title: "Tulsa King".into(),
            items: (1..=39)
                .map(|i| MediaItem {
                    id: format!("rutor:905510:file:{i}"),
                    name: format!("Tulsa.King.S01E{i:02}.mp4"),
                    url: format!("http://TORRSERVE_IP:8090/stream/ep{i}.mp4?link=magnet:?xt=urn:btih:abc&index={i}"),
                    kind: "movie".into(),
                    description: Some("180 МБ".into()),
                    description_html: Some(big_html.clone()),
                    ..Default::default()
                })
                .collect(),
            ..Default::default()
        };
        compact_page_descriptions(&mut page);
        assert_eq!(page.description.as_deref(), Some(big_html.as_str()));
        assert!(page.items.iter().all(|it| it.description_html.is_none()));
    }

    #[test]
    fn rutor_native_poster_and_id_extractor() {
        assert_eq!(extract_rutor_torrent_id("rutor://torrent/1120398").as_deref(), Some("1120398"));
        assert_eq!(extract_rutor_torrent_id("http://rutor.is/torrent/905510/korol").as_deref(), Some("905510"));
        assert_eq!(extract_rutor_torrent_id("rutor://browse/1/1"), None);
        let html = r#"<html><body><table id="details"><tr><td>
            <img src="https://rating.kinopoisk.ru/123.gif"/>
            <img src="//i129.fastpic.org/big/2026/1225/03/poster.jpg"/>
            О фильме: Захватывающий сериал про выживание.
        </td></tr></table></body></html>"#;
        let info = parse_rutor_item_info_html(html).expect("parsed");
        assert_eq!(info["logo"], "https://i129.fastpic.org/big/2026/1225/03/poster.jpg");
        assert!(info["description"].as_str().unwrap_or("").contains("Захватывающий"));
    }
}
