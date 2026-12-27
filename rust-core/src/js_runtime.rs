//! Embedded QuickJS runtime implementing the `sergPlayer` `sp.*` Host API
//! (`d:\test\webos\aSergPlayer4\app\src\modules\host-api.ts` + `PLUGIN_API.md`).
//! Embeds ALL 14 built-in modules via `include_str!` and supports user-added
//! `.js` / `.zip` parsers stored in SQLite. Dropped cleanly on `trim()` before
//! video playback to free RAM on 1 GB TV boxes.

use crate::db::Database;
use crate::dom_bridge::{DomStore, JS_WEB_POLYFILLS, SharedDomStore};
use crate::edge_proxy::EdgeProxyManager;
use crate::models::{MediaItem, PageResult, UserParserRecord, now_unix};
use crate::net::{HttpFetchOptions, NetClient, decode_bytes};
use base64::Engine as _;
use ring::digest;
use rquickjs::{Context, Function, Runtime};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::io::Read;
use std::rc::Rc;
use std::cell::RefCell;
use std::sync::{Arc, Mutex};
use url::Url;

pub struct BuiltinModule {
    pub dir: &'static str,
    pub id: &'static str,
    pub manifest: &'static str,
    pub code: &'static str,
}

#[cfg(feature = "full")]
pub const BUILTIN_MODULES: &[BuiltinModule] = &[
    BuiltinModule {
        dir: "rutor",
        id: "sp.parser.rutor",
        manifest: include_str!("../builtin_modules/rutor/manifest.json"),
        code: include_str!("../builtin_modules/rutor/main.js"),
    },
    BuiltinModule {
        dir: "torrentkino",
        id: "sp.parser.torrentkino",
        manifest: include_str!("../builtin_modules/torrentkino/manifest.json"),
        code: include_str!("../builtin_modules/torrentkino/main.js"),
    },
    BuiltinModule {
        dir: "filmix",
        id: "sp.parser.filmix",
        manifest: include_str!("../builtin_modules/filmix/manifest.json"),
        code: include_str!("../builtin_modules/filmix/main.js"),
    },
    BuiltinModule {
        dir: "seasonvar",
        id: "sp.parser.seasonvar",
        manifest: include_str!("../builtin_modules/seasonvar/manifest.json"),
        code: include_str!("../builtin_modules/seasonvar/main.js"),
    },
    BuiltinModule {
        dir: "novinki",
        id: "sp.parser.novinki",
        manifest: include_str!("../builtin_modules/novinki/manifest.json"),
        code: include_str!("../builtin_modules/novinki/main.js"),
    },
    BuiltinModule {
        dir: "freetv",
        id: "sp.parser.freetv",
        manifest: include_str!("../builtin_modules/freetv/manifest.json"),
        code: include_str!("../builtin_modules/freetv/main.js"),
    },
    BuiltinModule {
        dir: "liftw",
        id: "sp.parser.liftw",
        manifest: include_str!("../builtin_modules/liftw/manifest.json"),
        code: include_str!("../builtin_modules/liftw/main.js"),
    },
    BuiltinModule {
        dir: "megapeer",
        id: "sp.parser.megapeer",
        manifest: include_str!("../builtin_modules/megapeer/manifest.json"),
        code: include_str!("../builtin_modules/megapeer/main.js"),
    },
    BuiltinModule {
        dir: "nnmclub",
        id: "sp.parser.nnmclub",
        manifest: include_str!("../builtin_modules/nnmclub/manifest.json"),
        code: include_str!("../builtin_modules/nnmclub/main.js"),
    },
    BuiltinModule {
        dir: "balancers",
        id: "sp.balancer.online",
        manifest: include_str!("../builtin_modules/balancers/manifest.json"),
        code: include_str!("../builtin_modules/balancers/main.js"),
    },
    BuiltinModule {
        dir: "jackett",
        id: "sp.searcher.jackett",
        manifest: include_str!("../builtin_modules/jackett/manifest.json"),
        code: include_str!("../builtin_modules/jackett/main.js"),
    },
    BuiltinModule {
        dir: "jacred",
        id: "sp.searcher.jacred",
        manifest: include_str!("../builtin_modules/jacred/manifest.json"),
        code: include_str!("../builtin_modules/jacred/main.js"),
    },
    BuiltinModule {
        dir: "torrserve",
        id: "sp.torrserve",
        manifest: include_str!("../builtin_modules/torrserve/manifest.json"),
        code: include_str!("../builtin_modules/torrserve/main.js"),
    },
    BuiltinModule {
        dir: "parental",
        id: "sp.parental",
        manifest: include_str!("../builtin_modules/parental/manifest.json"),
        code: include_str!("../builtin_modules/parental/main.js"),
    },
];

#[cfg(not(feature = "full"))]
pub const BUILTIN_MODULES: &[BuiltinModule] = &[];

pub fn list_all_modules(db: &Database) -> Vec<UserParserRecord> {
    let disabled = db.disabled_builtin_modules();
    let mut out = Vec::new();
    for m in BUILTIN_MODULES {
        let mv: Value = serde_json::from_str(m.manifest).unwrap_or(Value::Null);
        let name = extract_localized(&mv, "name", m.id);
        let version = mv
            .get("version")
            .and_then(|v| v.as_str())
            .unwrap_or("1.0.0")
            .to_string();
        let kind = mv
            .get("kind")
            .and_then(|v| v.as_str())
            .unwrap_or("parser")
            .to_string();
        out.push(UserParserRecord {
            id: m.id.to_string(),
            name,
            version,
            kind,
            format: "js".to_string(),
            manifest_json: m.manifest.to_string(),
            enabled: !disabled.contains(m.id),
            builtin: true,
            installed_at: 0,
        });
    }
    for (rec, _) in db.list_user_parsers() {
        out.push(rec);
    }
    out
}

pub fn install_zip_parser(db: &Database, zip_bytes: &[u8]) -> Result<UserParserRecord, String> {
    let reader = std::io::Cursor::new(zip_bytes);
    let mut archive = zip::ZipArchive::new(reader).map_err(|e| format!("zip open: {e}"))?;
    let mut manifest_raw = String::new();
    {
        let mut f = archive
            .by_name("manifest.json")
            .map_err(|_| "manifest.json not found in zip".to_string())?;
        f.read_to_string(&mut manifest_raw)
            .map_err(|e| format!("read manifest: {e}"))?;
    }
    let mv: Value =
        serde_json::from_str(&manifest_raw).map_err(|e| format!("manifest JSON: {e}"))?;
    let entry = mv
        .get("entry")
        .and_then(|v| v.as_str())
        .unwrap_or("main.js")
        .to_string();
    let mut code = String::new();
    {
        let mut f = archive
            .by_name(&entry)
            .map_err(|_| format!("Entry {entry} not found in zip"))?;
        f.read_to_string(&mut code)
            .map_err(|e| format!("read {entry}: {e}"))?;
    }
    let id = mv
        .get("id")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    if id.is_empty() {
        return Err("manifest.json missing id".into());
    }
    let rec = UserParserRecord {
        id: id.clone(),
        name: extract_localized(&mv, "name", &id),
        version: mv
            .get("version")
            .and_then(|v| v.as_str())
            .unwrap_or("1.0.0")
            .to_string(),
        kind: mv
            .get("kind")
            .and_then(|v| v.as_str())
            .unwrap_or("parser")
            .to_string(),
        format: "js".to_string(),
        manifest_json: manifest_raw,
        enabled: true,
        builtin: false,
        installed_at: now_unix(),
    };
    db.upsert_user_parser(&rec, &code)?;
    // If manifest declares autoSource, ensure a corresponding source card exists in Sources
    if let Some(auto_src) = mv.get("autoSource").and_then(|v| v.as_object()) {
        let src_url = auto_src
            .get("url")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim()
            .to_string();
        if !src_url.is_empty() {
            let already = db
                .list_sources()
                .iter()
                .any(|s| s.parser_id.as_deref() == Some(id.as_str()));
            if !already {
                let src_name = auto_src
                    .get("name")
                    .and_then(|v| v.as_str())
                    .filter(|s| !s.trim().is_empty())
                    .map(|s| s.to_string())
                    .unwrap_or_else(|| rec.name.clone());
                let _ = db.upsert_source(&crate::models::SourceRecord {
                    id: format!("user:{id}"),
                    name: src_name,
                    url: src_url,
                    source_type: "parser".into(),
                    parser_id: Some(id.clone()),
                    enabled: true,
                    builtin: false,
                    sort_order: 200,
                    epg_url: None,
                    username: None,
                    password: None,
                });
            }
        }
    }
    Ok(rec)
}

/// Manages a lazily-created, trimmable QuickJS VM executing on a dedicated single
/// thread so `rquickjs::Runtime` and `scraper::Html` stay `!Send` cleanly without unsafe code.
pub struct JsEngine {
    db: Database,
    net: NetClient,
    edge: EdgeProxyManager,
    rt_handle: tokio::runtime::Handle,
    // Increment to invalidate running JS VM when user installs/removes parsers or settings change.
    epoch: Arc<Mutex<u64>>,
    active_flag: Arc<Mutex<bool>>,
    tx: Arc<Mutex<Option<std::sync::mpsc::Sender<JsCommand>>>>,
}

enum JsCommand {
    Call {
        script_expr: String,
        reply: std::sync::mpsc::Sender<Result<String, String>>,
    },
    Shutdown,
}

impl JsEngine {
    pub fn new(
        db: Database,
        net: NetClient,
        edge: EdgeProxyManager,
        rt_handle: tokio::runtime::Handle,
    ) -> Self {
        Self {
            db,
            net,
            edge,
            rt_handle,
            epoch: Arc::new(Mutex::new(0)),
            active_flag: Arc::new(Mutex::new(false)),
            tx: Arc::new(Mutex::new(None)),
        }
    }

    /// Drops the QuickJS VM thread & DOM store immediately to reclaim RAM before playback.
    pub fn trim(&self) {
        if let Ok(mut guard) = self.tx.lock()
            && let Some(sender) = guard.take()
        {
            let _ = sender.send(JsCommand::Shutdown);
        }
        if let Ok(mut f) = self.active_flag.lock() {
            *f = false;
        }
    }

    pub fn invalidate(&self) {
        if let Ok(mut e) = self.epoch.lock() {
            *e += 1;
        }
        self.trim();
    }

    pub fn is_active(&self) -> bool {
        self.active_flag.lock().map(|v| *v).unwrap_or(false)
    }

    fn ensure_started(&self) -> Result<std::sync::mpsc::Sender<JsCommand>, String> {
        let mut guard = self.tx.lock().map_err(|e| e.to_string())?;
        if let Some(sender) = guard.as_ref() {
            return Ok(sender.clone());
        }

        let (cmd_tx, cmd_rx) = std::sync::mpsc::channel::<JsCommand>();
        let (init_tx, init_rx) = std::sync::mpsc::channel::<Result<(), String>>();

        let db = self.db.clone();
        let net = self.net.clone();
        let edge = self.edge.clone();
        let rt_handle = self.rt_handle.clone();
        let active_flag = self.active_flag.clone();

        std::thread::Builder::new()
            .name("serg-qjs".into())
            .stack_size(2 * 1024 * 1024)
            .spawn(move || {
                let dom: SharedDomStore = Rc::new(RefCell::new(DomStore::default()));
                let rt = match Runtime::new() {
                    Ok(r) => r,
                    Err(e) => {
                        let _ = init_tx.send(Err(format!("QuickJS Runtime init: {e}")));
                        return;
                    }
                };
                // Ceiling on QuickJS heap (freed completely on JsEngine::trim() before playback);
                // 48 MiB handles ~1.3 MiB catalog JSON ASTs (`series.json`, `top.json`) comfortably without OOM.
                rt.set_memory_limit(48 * 1024 * 1024);
                rt.set_max_stack_size(512 * 1024);

                let ctx = match Context::full(&rt) {
                    Ok(c) => c,
                    Err(e) => {
                        let _ = init_tx.send(Err(format!("QuickJS Context init: {e}")));
                        return;
                    }
                };

                let setup_res = ctx.with(|ctx| -> Result<(), String> {
                    install_native_hooks(&ctx, dom.clone(), db.clone(), net.clone(), edge.clone(), rt_handle.clone())?;
                    ctx.eval::<(), _>(JS_WEB_POLYFILLS)
                        .map_err(|e| format!("polyfills: {e}"))?;
                    ctx.eval::<(), _>(JS_HOST_BOOTSTRAP)
                        .map_err(|e| format!("host bootstrap: {e}"))?;

                    // Load enabled built-in modules (always keep novinki & core utility modules active if not explicitly disabled)
                    let disabled_builtins = db.disabled_builtin_modules();
                    for m in BUILTIN_MODULES {
                        if !disabled_builtins.contains(m.id) {
                            load_single_module(&ctx, m.id, m.manifest, m.code);
                        }
                    }
                    // Load user-installed JS parsers from SQLite
                    for (rec, code) in db.list_user_parsers() {
                        if rec.enabled && rec.format == "js" {
                            load_single_module(&ctx, &rec.id, &rec.manifest_json, &code);
                        }
                    }
                    Ok(())
                });

                if let Err(e) = setup_res {
                    let _ = init_tx.send(Err(e));
                    return;
                }
                if let Ok(mut f) = active_flag.lock() {
                    *f = true;
                }
                let _ = init_tx.send(Ok(()));

                while let Ok(cmd) = cmd_rx.recv() {
                    match cmd {
                        JsCommand::Shutdown => break,
                        JsCommand::Call { script_expr, reply } => {
                            let eval_res: Result<String, String> = ctx.with(|ctx| {
                                ctx.eval(script_expr.as_str())
                                    .map_err(|e| format!("js eval: {e}"))
                            });
                            let res = match eval_res {
                                Ok(_) => {
                                    // Pump pending microtasks AND scheduled JS timers until `__spLastResult` settles.
                                    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(42);
                                    loop {
                                        for _ in 0..400 {
                                            if !rt.is_job_pending() {
                                                break;
                                            }
                                            let _ = rt.execute_pending_job();
                                        }
                                        let settled = ctx.with(|ctx| {
                                            ctx.eval::<bool, _>(
                                                "globalThis.__spLastResult !== undefined && globalThis.__spLastResult.indexOf('\"error\":\"pending\"') < 0"
                                            ).unwrap_or(true)
                                        });
                                        if settled || std::time::Instant::now() >= deadline {
                                            break;
                                        }
                                        let pump_json = ctx.with(|ctx| {
                                            ctx.eval::<String, _>("globalThis.__spPumpTimers ? globalThis.__spPumpTimers() : '{\"fired\":0,\"nextDueMs\":-1}'")
                                                .unwrap_or_else(|_| "{\"fired\":0,\"nextDueMs\":-1}".into())
                                        });
                                        let pv: Value = serde_json::from_str(&pump_json).unwrap_or(Value::Null);
                                        let fired = pv.get("fired").and_then(|x| x.as_i64()).unwrap_or(0);
                                        let next_due = pv.get("nextDueMs").and_then(|x| x.as_i64()).unwrap_or(-1);
                                        if fired > 0 || rt.is_job_pending() {
                                            continue;
                                        }
                                        if next_due < 0 {
                                            break;
                                        }
                                        let sleep_ms = (next_due as u64).min(250);
                                        std::thread::sleep(std::time::Duration::from_millis(sleep_ms.max(5)));
                                    }
                                    let out = ctx.with(|ctx| {
                                        let _ = ctx.eval::<(), _>("if (globalThis.__spClearAllTimers) globalThis.__spClearAllTimers();");
                                        let raw_res = ctx.eval::<String, _>("globalThis.__spLastResult || '{}'")
                                            .map_err(|e| format!("read result: {e}"));
                                        let _ = ctx.eval::<(), _>("globalThis.__spLastResult = undefined;");
                                        raw_res
                                    });
                                    rt.run_gc();
                                    out
                                }
                                Err(e) => Err(e),
                            };
                            // Clear parsed DOM trees after each page call to keep RSS minimal
                            dom.borrow_mut().clear();
                            let _ = reply.send(res);
                        }
                    }
                }
                if let Ok(mut f) = active_flag.lock() {
                    *f = false;
                }
            })
            .map_err(|e| format!("spawn qjs thread: {e}"))?;

        match init_rx.recv() {
            Ok(Ok(())) => {
                *guard = Some(cmd_tx.clone());
                Ok(cmd_tx)
            }
            Ok(Err(e)) => Err(e),
            Err(e) => Err(format!("qjs init channel: {e}")),
        }
    }

    pub fn call_async_json(&self, js_call: &str) -> Result<Value, String> {
        let sender = self.ensure_started()?;
        let wrapped = format!(
            r#"
            globalThis.__spLastResult = JSON.stringify({{ok:false,error:'pending'}});
            Promise.resolve().then(function() {{ return {js_call}; }}).then(
              function(data) {{ globalThis.__spLastResult = JSON.stringify({{ok:true,data:data}}); }},
              function(err) {{ globalThis.__spLastResult = JSON.stringify({{ok:false,error:String(err && err.message ? err.message : err)}}); }}
            );
            'ok'
            "#
        );
        let (reply_tx, reply_rx) = std::sync::mpsc::channel();
        sender
            .send(JsCommand::Call {
                script_expr: wrapped,
                reply: reply_tx,
            })
            .map_err(|e| format!("qjs send: {e}"))?;
        let raw = reply_rx
            .recv_timeout(std::time::Duration::from_secs(45))
            .map_err(|_| "Parser timed out".to_string())??;
        let parsed: Value = serde_json::from_str(&raw).map_err(|e| format!("bad parser json: {e}"))?;
        if parsed.get("ok").and_then(|b| b.as_bool()).unwrap_or(false) {
            Ok(parsed.get("data").cloned().unwrap_or(Value::Null))
        } else {
            Err(parsed
                .get("error")
                .and_then(|s| s.as_str())
                .unwrap_or("Parser error")
                .to_string())
        }
    }

    pub fn load_root(&self, url: &str) -> Result<PageResult, String> {
        let arg = serde_json::to_string(url).unwrap_or_else(|_| "\"\"".into());
        let data = self.call_async_json(&format!("globalThis.__spLoadRoot({arg})"))?;
        Ok(normalize_page(data, url))
    }

    pub fn load_page(&self, url: &str) -> Result<PageResult, String> {
        let arg = serde_json::to_string(url).unwrap_or_else(|_| "\"\"".into());
        let data = self.call_async_json(&format!("globalThis.__spLoadPage({arg})"))?;
        Ok(normalize_page(data, url))
    }

    pub fn load_item_info(&self, url: &str, parser_id: Option<&str>) -> Result<Value, String> {
        let arg = serde_json::to_string(url).unwrap_or_else(|_| "\"\"".into());
        let pid_arg = match parser_id.filter(|s| !s.trim().is_empty()) {
            Some(pid) => serde_json::to_string(pid).unwrap_or_else(|_| "null".into()),
            None => "null".into(),
        };
        let mut res = self.call_async_json(&format!("globalThis.__spLoadItemInfo({arg}, {pid_arg})"))?;
        if let Some(obj) = res.as_object_mut() {
            if !obj.contains_key("logo") || obj.get("logo").and_then(|v| v.as_str()).unwrap_or("").is_empty() {
                if let Some(p) = obj.get("poster").and_then(|v| v.as_str()).map(|s| s.to_string()).filter(|s| !s.is_empty()) {
                    obj.insert("logo".into(), json!(p));
                }
            }
        }
        Ok(res)
    }

    pub fn search_all(&self, query: &str) -> Result<Vec<MediaItem>, String> {
        let arg = serde_json::to_string(query).unwrap_or_else(|_| "\"\"".into());
        let data = self.call_async_json(&format!("globalThis.__spSearchAll({arg})"))?;
        let items: Vec<MediaItem> = data
            .as_array()
            .map(|arr| {
                arr.iter()
                    .enumerate()
                    .filter_map(|(i, v)| normalize_item(v, i))
                    .collect()
            })
            .unwrap_or_default();
        Ok(items)
    }

    pub fn card_search(&self, query: &Value, resource_codes: Option<&[String]>) -> Result<Vec<MediaItem>, String> {
        let q_arg = query.to_string();
        let rc_arg = match resource_codes {
            Some(codes) if !codes.is_empty() => serde_json::to_string(codes).unwrap_or_else(|_| "null".into()),
            _ => "null".into(),
        };
        let data = self.call_async_json(&format!("globalThis.__spCardSearch({q_arg}, {rc_arg})"))?;
        let items: Vec<MediaItem> = data
            .as_array()
            .map(|arr| {
                arr.iter()
                    .enumerate()
                    .filter_map(|(i, v)| normalize_item(v, i))
                    .collect()
            })
            .unwrap_or_default();
        Ok(items)
    }

    pub fn list_card_searchers(&self, resource_codes: Option<&[String]>) -> Result<Value, String> {
        let rc_arg = match resource_codes {
            Some(codes) if !codes.is_empty() => serde_json::to_string(codes).unwrap_or_else(|_| "null".into()),
            _ => "null".into(),
        };
        self.call_async_json(&format!("globalThis.__spListCardSearchers({rc_arg})"))
    }

    pub fn card_search_one(&self, searcher_id: &str, query: &Value) -> Result<Vec<MediaItem>, String> {
        let sid = serde_json::to_string(searcher_id).unwrap_or_else(|_| "\"\"".into());
        let q_arg = query.to_string();
        let data = self.call_async_json(&format!("globalThis.__spCardSearchOne({sid}, {q_arg})"))?;
        let items: Vec<MediaItem> = data
            .as_array()
            .map(|arr| {
                arr.iter()
                    .enumerate()
                    .filter_map(|(i, v)| normalize_item(v, i))
                    .collect()
            })
            .unwrap_or_default();
        Ok(items)
    }

    pub fn find_person_parser(&self) -> Option<String> {
        self.call_async_json("globalThis.__spFindPersonParser()")
            .ok()
            .and_then(|v| v.as_str().map(|s| s.to_string()))
            .filter(|s| !s.is_empty())
    }

    pub fn list_parser_settings_schema(&self) -> Value {
        self.call_async_json("globalThis.__spListSettings()")
            .unwrap_or_else(|_| json!([]))
    }

    pub fn run_module_action(&self, module_id: &str, key: &str) -> Result<Value, String> {
        let m = serde_json::to_string(module_id).unwrap_or_default();
        let k = serde_json::to_string(key).unwrap_or_default();
        self.call_async_json(&format!("globalThis.__spRunAction({m}, {k})"))
    }
}

fn load_single_module(ctx: &rquickjs::Ctx<'_>, id: &str, manifest: &str, code: &str) {
    let id_js = serde_json::to_string(id).unwrap_or_else(|_| "\"\"".into());
    let manifest_js = serde_json::to_string(manifest).unwrap_or_else(|_| "\"{}\"".into());
    let pre = format!("globalThis.__spBeginModule({id_js}, {manifest_js});");
    if let Err(e) = ctx.eval::<(), _>(pre.as_str()) {
        tracing::warn!(module = id, %e, "begin module failed");
        return;
    }
    if let Err(e) = ctx.eval::<(), _>(code) {
        tracing::warn!(module = id, %e, "module eval failed");
    }
}

fn opt_string(v: Option<&Value>) -> Option<String> {
    match v? {
        Value::String(s) if !s.is_empty() => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

fn opt_i64(v: Option<&Value>) -> Option<i64> {
    match v? {
        Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|f| f as i64)),
        Value::String(s) => s.trim().parse::<i64>().ok(),
        _ => None,
    }
}

fn opt_string_vec(v: Option<&Value>) -> Vec<String> {
    match v {
        Some(Value::Array(arr)) => arr
            .iter()
            .filter_map(|x| x.as_str().map(|s| s.trim().to_string()))
            .filter(|s| !s.is_empty())
            .collect(),
        _ => Vec::new(),
    }
}

fn normalize_item(v: &Value, idx: usize) -> Option<MediaItem> {
    let obj = v.as_object()?;
    let url = opt_string(obj.get("url")).unwrap_or_default();
    let name = opt_string(obj.get("name"))
        .or_else(|| opt_string(obj.get("title")))
        .unwrap_or_default();
    if url.is_empty() && name.is_empty() {
        return None;
    }
    let id = opt_string(obj.get("id")).unwrap_or_else(|| {
        if !url.is_empty() {
            url.clone()
        } else {
            format!("item:{idx}")
        }
    });
    let kind = opt_string(obj.get("kind")).unwrap_or_else(|| "movie".into());
    let mut headers = HashMap::new();
    if let Some(hmap) = obj.get("headers").and_then(|x| x.as_object()) {
        for (k, hv) in hmap {
            if let Some(s) = hv.as_str() {
                headers.insert(k.clone(), s.to_string());
            }
        }
    }
    let subtitles = obj
        .get("subtitles")
        .and_then(|x| x.as_array())
        .map(|arr| {
            arr.iter()
                .filter_map(|s| {
                    let su = opt_string(s.get("url"))?;
                    Some(crate::models::SubtitleItem {
                        url: su,
                        label: opt_string(s.get("label")).unwrap_or_default(),
                        lang: opt_string(s.get("lang")).unwrap_or_default(),
                    })
                })
                .collect()
        })
        .unwrap_or_default();
    Some(MediaItem {
        id,
        name,
        url,
        kind,
        group: opt_string(obj.get("group")),
        logo: opt_string(obj.get("logo")).or_else(|| opt_string(obj.get("poster"))),
        description: opt_string(obj.get("description")),
        description_html: opt_string(obj.get("descriptionHtml")),
        size: opt_string(obj.get("size")),
        seeds: opt_i64(obj.get("seeds")),
        leeches: opt_i64(obj.get("leeches")),
        year: opt_string(obj.get("year")),
        quality: opt_string(obj.get("quality")),
        kp_id: opt_string(obj.get("kpId")),
        imdb_id: opt_string(obj.get("imdbId")),
        tvg_id: opt_string(obj.get("tvgId")),
        source_id: opt_string(obj.get("sourceId")).or_else(|| opt_string(obj.get("parserId"))),
        source_name: opt_string(obj.get("sourceName")),
        direct_play: obj.get("directPlay").and_then(|x| x.as_bool()),
        force_list: obj.get("forceList").and_then(|x| x.as_bool()),
        keep_in_list: obj.get("keepInList").and_then(|x| x.as_bool()),
        standalone: obj.get("standalone").and_then(|x| x.as_bool()),
        headers,
        subtitles,
        is_favorite: obj.get("isFavorite").and_then(|x| x.as_bool()).unwrap_or(false),
        keep_torrent_meta: obj.get("keepTorrentMeta").and_then(|x| x.as_bool()),
        tag: opt_string(obj.get("tag")),
        orig_title: opt_string(obj.get("origTitle")),
        rating: opt_string(obj.get("rating")),
        rating_imdb: opt_string(obj.get("ratingImdb")),
        badge: opt_string(obj.get("badge")),
        country: opt_string(obj.get("country")),
        genres: opt_string(obj.get("genres")),
        duration_min: opt_i64(obj.get("durationMin")).or_else(|| {
            opt_i64(obj.get("duration")).filter(|&v| v > 0 && v <= 10_000)
        }),
        translation: opt_string(obj.get("translation")),
        actors: opt_string_vec(obj.get("actors")),
        actor_profiles: obj
            .get("actorProfiles")
            .and_then(|x| x.as_array())
            .cloned()
            .unwrap_or_default(),
        directors: opt_string_vec(obj.get("directors")),
        detail_url: opt_string(obj.get("detailUrl")),
        parser_id: opt_string(obj.get("parserId")),
        search_on: opt_string(obj.get("searchOn")),
        number: opt_i64(obj.get("number")),
        catchup: opt_string(obj.get("catchup")),
        catchup_source: opt_string(obj.get("catchupSource")),
        card_url: opt_string(obj.get("cardUrl")),
        alt_urls: opt_string_vec(obj.get("altUrls")),
    })
}

fn normalize_page(val: Value, fallback_url: &str) -> PageResult {
    let items: Vec<MediaItem> = val
        .get("items")
        .and_then(|x| x.as_array())
        .map(|arr| {
            arr.iter()
                .enumerate()
                .filter_map(|(i, v)| normalize_item(v, i))
                .collect()
        })
        .unwrap_or_default();
    let groups: Vec<String> = val
        .get("groups")
        .and_then(|x| x.as_array())
        .map(|arr| arr.iter().filter_map(|v| v.as_str().map(|s| s.to_string())).collect())
        .unwrap_or_default();
    let warnings: Vec<String> = val
        .get("warnings")
        .and_then(|x| x.as_array())
        .map(|arr| arr.iter().filter_map(|v| v.as_str().map(|s| s.to_string())).collect())
        .unwrap_or_default();
    let controls: Vec<Value> = val
        .get("controls")
        .and_then(|x| x.as_array())
        .cloned()
        .unwrap_or_default();

    let sorts: Vec<Value> = val
        .get("sorts")
        .and_then(|x| x.as_array())
        .cloned()
        .unwrap_or_default();

    let mut page = PageResult {
        url: opt_string(val.get("url")).unwrap_or_else(|| fallback_url.to_string()),
        title: opt_string(val.get("title")).unwrap_or_default(),
        items,
        groups,
        warnings,
        fetched_at: opt_i64(val.get("fetchedAt")).unwrap_or_else(now_unix),
        next_page_url: opt_string(val.get("nextPageUrl")),
        description: opt_string(val.get("description")),
        description_html: opt_string(val.get("descriptionHtml")),
        logo: opt_string(val.get("logo")),
        force_list: val.get("forceList").and_then(|x| x.as_bool()).unwrap_or(false),
        controls,
        source_filters: Vec::new(),
        parser_id: opt_string(val.get("parserId")),
        card: val.get("card").filter(|c| !c.is_null()).cloned(),
        sorts,
        sort: opt_string(val.get("sort")),
        sort_param: opt_string(val.get("sortParam")),
        sort_toggle: val.get("sortToggle").and_then(|x| x.as_bool()).unwrap_or(false),
        epg_url: opt_string(val.get("epgUrl")),
    };
    if page.url.is_empty() {
        page.url = fallback_url.to_string();
    }
    if page.fetched_at == 0 {
        page.fetched_at = now_unix();
    }
    // TorrentKino release pages already set forceList: true; catalog pages stay grid-capable!
    // Add fallback · торрент / · live tags only on forceList pages where missing.
    if page.force_list
        && (page.url.to_lowercase().contains("torrentkino")
            || page.parser_id.as_deref() == Some("sp.parser.torrentkino"))
    {
        for item in &mut page.items {
            if item.url.starts_with("magnet:") || item.url.contains("/torrent") {
                if item.tag.is_none() && !item.name.contains("торрент") {
                    item.tag = Some("· торрент".into());
                }
            } else if item.kind == "live" && item.tag.is_none() && !item.name.contains("live") {
                item.tag = Some("· live".into());
            }
        }
    }
    // Apply humor / TV show metadata preservation rule from AGENTS.md
    let card_kind = page
        .card
        .as_ref()
        .and_then(|c| c.get("query").and_then(|q| q.get("catalogKind")).and_then(|x| x.as_str()));
    let card_feed = page
        .card
        .as_ref()
        .and_then(|c| c.get("feed").and_then(|x| x.as_str()));
    let page_is_humor_tv = crate::models::is_humor_or_tvshow_ext(&page.title, None, card_kind, card_feed);
    for item in &mut page.items {
        if page_is_humor_tv || crate::models::is_humor_or_tvshow(&item.name, item.group.as_deref()) {
            item.keep_torrent_meta = Some(true);
        }
    }
    page
}

fn extract_localized(v: &Value, field: &str, fallback: &str) -> String {
    match v.get(field) {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Object(map)) => map
            .get("ru")
            .or_else(|| map.get("en"))
            .and_then(|x| x.as_str())
            .unwrap_or(fallback)
            .to_string(),
        _ => fallback.to_string(),
    }
}

fn install_native_hooks(
    ctx: &rquickjs::Ctx<'_>,
    dom: SharedDomStore,
    db: Database,
    net: NetClient,
    edge: EdgeProxyManager,
    rt: tokio::runtime::Handle,
) -> Result<(), String> {
    let g = ctx.globals();

    // DOMParser hooks
    let d1 = dom.clone();
    g.set(
        "__spDomParse",
        Function::new(ctx.clone(), move |html: String| -> u64 {
            d1.borrow_mut().parse_html(&html)
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let d2 = dom.clone();
    g.set(
        "__spDomQuery",
        Function::new(
            ctx.clone(),
            move |doc_id: u64, path: String, sel: String| -> Vec<String> {
                d2.borrow().query_all(doc_id, &path, &sel)
            },
        )
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let d3 = dom.clone();
    g.set(
        "__spDomInfo",
        Function::new(ctx.clone(), move |doc_id: u64, path: String| -> String {
            d3.borrow().node_info(doc_id, &path).to_string()
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let d4 = dom.clone();
    g.set(
        "__spDomText",
        Function::new(ctx.clone(), move |doc_id: u64, path: String| -> String {
            d4.borrow().get_text(doc_id, &path)
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let d5 = dom.clone();
    g.set(
        "__spDomInnerHtml",
        Function::new(ctx.clone(), move |doc_id: u64, path: String| -> String {
            d5.borrow().get_inner_html(doc_id, &path)
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let d6 = dom.clone();
    g.set(
        "__spDomAttr",
        Function::new(
            ctx.clone(),
            move |doc_id: u64, path: String, name: String| -> Option<String> {
                d6.borrow().get_attr(doc_id, &path, &name)
            },
        )
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let d7 = dom.clone();
    g.set(
        "__spDomMatches",
        Function::new(
            ctx.clone(),
            move |doc_id: u64, path: String, sel: String| -> bool {
                d7.borrow().matches(doc_id, &path, &sel)
            },
        )
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let d8 = dom.clone();
    g.set(
        "__spDomClosest",
        Function::new(
            ctx.clone(),
            move |doc_id: u64, path: String, sel: String| -> Option<String> {
                d8.borrow().closest(doc_id, &path, &sel)
            },
        )
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let d9 = dom.clone();
    g.set(
        "__spDomRemove",
        Function::new(ctx.clone(), move |doc_id: u64, path: String| {
            d9.borrow_mut().remove_node(doc_id, &path);
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let d10 = dom.clone();
    g.set(
        "__spDomReplaceWith",
        Function::new(ctx.clone(), move |doc_id: u64, path: String, text: String| {
            d10.borrow_mut().replace_node_with_text(doc_id, &path, &text);
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let d11 = dom;
    g.set(
        "__spDomSetAttr",
        Function::new(
            ctx.clone(),
            move |doc_id: u64, path: String, name: String, val: Option<String>| {
                d11.borrow_mut().set_attr(doc_id, &path, &name, val);
            },
        )
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    // URL parsing
    g.set(
        "__spParseUrl",
        Function::new(ctx.clone(), |input: String, base: String| -> String {
            let parsed = if !base.is_empty() {
                Url::parse(&base).and_then(|b| b.join(&input))
            } else {
                Url::parse(&input)
            };
            match parsed {
                Ok(u) => {
                    let origin = if let Some(h) = u.host_str() {
                        match u.port() {
                            Some(p) => format!("{}://{}:{p}", u.scheme(), h),
                            None => format!("{}://{h}", u.scheme()),
                        }
                    } else {
                        String::new()
                    };
                    let host = match (u.host_str(), u.port()) {
                        (Some(h), Some(p)) => format!("{h}:{p}"),
                        (Some(h), None) => h.to_string(),
                        _ => String::new(),
                    };
                    json!({
                        "href": u.as_str(),
                        "protocol": format!("{}:", u.scheme()),
                        "username": u.username(),
                        "password": u.password().unwrap_or(""),
                        "host": host,
                        "hostname": u.host_str().unwrap_or(""),
                        "port": u.port().map(|p| p.to_string()).unwrap_or_default(),
                        "pathname": u.path(),
                        "search": u.query().map(|q| format!("?{q}")).unwrap_or_default(),
                        "hash": u.fragment().map(|f| format!("#{f}")).unwrap_or_default(),
                        "origin": origin
                    })
                    .to_string()
                }
                Err(e) => json!({ "error": e.to_string() }).to_string(),
            }
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    // Base64 / UTF-8 / Encoding / SHA-256
    g.set(
        "__spAtob",
        Function::new(ctx.clone(), |s: String| -> String {
            let cleaned: String = s.chars().filter(|c| !c.is_ascii_whitespace()).collect();
            let trimmed = cleaned.trim_end_matches('=');
            base64::engine::general_purpose::STANDARD
                .decode(&cleaned)
                .or_else(|_| base64::engine::general_purpose::STANDARD_NO_PAD.decode(trimmed))
                .or_else(|_| base64::engine::general_purpose::URL_SAFE_NO_PAD.decode(trimmed))
                .map(|b| b.into_iter().map(|x| x as char).collect())
                .unwrap_or_default()
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    g.set(
        "__spBtoa",
        Function::new(ctx.clone(), |s: String| -> String {
            let bytes: Vec<u8> = s.chars().map(|c| c as u8).collect();
            base64::engine::general_purpose::STANDARD.encode(bytes)
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    g.set(
        "__spDecodeBytes",
        Function::new(ctx.clone(), |bytes: Vec<u8>, label: String| -> String {
            decode_bytes(&bytes, Some(&label))
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    g.set(
        "__spEncodeUtf8",
        Function::new(ctx.clone(), |s: String| -> Vec<u8> { s.into_bytes() })
            .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    g.set(
        "__spSha256",
        Function::new(ctx.clone(), |bytes: Vec<u8>| -> Vec<u8> {
            digest::digest(&digest::SHA256, &bytes).as_ref().to_vec()
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    // Native HTTP fetch (transparently applies MirrorManager + EdgeProxyManager!)
    let net_fetch = net;
    let rt_fetch = rt;
    g.set(
        "__spNativeFetch",
        Function::new(ctx.clone(), move |req_json: String| -> String {
            let v: Value = serde_json::from_str(&req_json).unwrap_or(Value::Null);
            let url = v
                .get("url")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string();
            let method = v
                .get("method")
                .and_then(|x| x.as_str())
                .unwrap_or("GET")
                .to_string();
            let body = v
                .get("body")
                .and_then(|x| x.as_str())
                .map(|s| s.to_string());
            let timeout_ms = v.get("timeoutMs").and_then(|x| x.as_u64());
            let mut headers = HashMap::new();
            if let Some(hobj) = v.get("headers").and_then(|x| x.as_object()) {
                for (k, hv) in hobj {
                    if let Some(s) = hv.as_str() {
                        headers.insert(k.clone(), s.to_string());
                    }
                }
            }
            let with_cookies = v
                .get("cookies")
                .and_then(|x| x.as_bool())
                .unwrap_or(false);
            let raw_fetch = v
                .get("rawFetch")
                .and_then(|x| x.as_bool())
                .unwrap_or(false);
            let opts = HttpFetchOptions {
                method,
                headers,
                body,
                timeout_ms,
                force_edge: v
                    .get("proxied")
                    .and_then(|x| x.as_bool())
                    .unwrap_or(false),
                with_cookies,
                charset: v
                    .get("charset")
                    .and_then(|x| x.as_str())
                    .map(|s| s.to_string()),
                ..Default::default()
            };
            if raw_fetch {
                match rt_fetch.block_on(net_fetch.fetch_raw_envelope(&url, &opts)) {
                    Ok(raw) => {
                        let b64 = base64::engine::general_purpose::STANDARD.encode(&raw.body);
                        json!({
                            "ok": true,
                            "status": raw.status,
                            "headers": raw.headers,
                            "bodyBase64": b64,
                            "url": raw.url,
                        }).to_string()
                    }
                    Err(e) => json!({ "ok": false, "error": e }).to_string(),
                }
            } else if with_cookies {
                match rt_fetch.block_on(net_fetch.fetch_raw_envelope(&url, &opts)) {
                    Ok(raw) => {
                        let b64 = base64::engine::general_purpose::STANDARD.encode(&raw.body);
                        let envelope = json!({
                            "status": raw.status,
                            "headers": raw.headers,
                            "setCookie": raw.set_cookie,
                            "bodyBase64": b64,
                            "url": raw.url,
                        });
                        json!({ "ok": true, "status": raw.status, "text": envelope.to_string() }).to_string()
                    }
                    Err(e) => json!({ "ok": false, "error": e }).to_string(),
                }
            } else {
                match rt_fetch.block_on(net_fetch.fetch_text(&url, opts)) {
                    Ok(text) => json!({ "ok": true, "status": 200, "text": text }).to_string(),
                    Err(e) => json!({ "ok": false, "error": e }).to_string(),
                }
            }
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    // Settings / KV / Config
    let db_sg = db.clone();
    g.set(
        "__spSettingGet",
        Function::new(ctx.clone(), move |mod_id: String, key: String| -> Option<String> {
            db_sg
                .get_module_setting(&mod_id, &key)
                .map(|v| v.to_string())
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let db_ss = db.clone();
    g.set(
        "__spSettingSet",
        Function::new(
            ctx.clone(),
            move |mod_id: String, key: String, val_json: String| -> bool {
                let v: Value = serde_json::from_str(&val_json).unwrap_or(Value::Null);
                db_ss.set_module_setting(&mod_id, &key, &v).is_ok()
            },
        )
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let db_kg = db.clone();
    g.set(
        "__spKvGet",
        Function::new(ctx.clone(), move |mod_id: String, key: String| -> Option<String> {
            db_kg.get_module_kv(&mod_id, &key).map(|v| v.to_string())
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let db_ks = db.clone();
    g.set(
        "__spKvSet",
        Function::new(
            ctx.clone(),
            move |mod_id: String, key: String, val_json: String| -> bool {
                let v: Value = serde_json::from_str(&val_json).unwrap_or(Value::String(val_json.clone()));
                db_ks.set_module_kv(&mod_id, &key, &v).is_ok()
            },
        )
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let db_kd = db.clone();
    g.set(
        "__spKvDel",
        Function::new(ctx.clone(), move |mod_id: String, key: String| -> bool {
            db_kd.remove_module_kv(&mod_id, &key).is_ok()
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let db_src = db.clone();
    g.set(
        "__spSourcesList",
        Function::new(ctx.clone(), move || -> String {
            serde_json::to_string(&db_src.list_sources()).unwrap_or_else(|_| "[]".into())
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let edge_tpl = edge;
    g.set(
        "__spProxyTemplate",
        Function::new(ctx.clone(), move || -> String {
            edge_tpl.active_proxy_template()
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let db_to = db.clone();
    g.set(
        "__spTimeoutSec",
        Function::new(ctx.clone(), move || -> u64 {
            db_to.get_settings().timeout_sec
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let db_loc = db.clone();
    g.set(
        "__spLocale",
        Function::new(ctx.clone(), move || -> String {
            db_loc.get_settings().language
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    let db_mods = db;
    g.set(
        "__spModulesList",
        Function::new(ctx.clone(), move || -> String {
            let list = list_all_modules(&db_mods);
            let compact: Vec<Value> = list
                .into_iter()
                .map(|m| {
                    json!({
                        "id": m.id,
                        "name": m.name,
                        "kind": m.kind,
                        "version": m.version,
                        "enabled": m.enabled,
                        "builtin": m.builtin,
                    })
                })
                .collect();
            serde_json::to_string(&compact).unwrap_or_else(|_| "[]".into())
        })
        .map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;

    Ok(())
}

const JS_HOST_BOOTSTRAP: &str = r#"
(function(global) {
  var parsers = [];
  var cardSearchers = [];
  var settingsSections = [];
  var urlHandlers = [];
  var infoProviders = [];
  var currentModuleId = '';
  var currentManifest = {};
  var listeners = {};

  function cleanLabel(s) {
    return String(s == null ? '' : s).replace(/\u00a0/g, ' ').replace(/\s+/g, ' ').trim();
  }
  function resolveUrl(href, base) {
    try { return new URL(String(href || ''), String(base || '')).href; } catch (e) { return String(href || ''); }
  }
  function isMediaUrl(u) {
    return /^magnet:/i.test(u) || /\.(mp4|mkv|m3u8|ts|avi|mov|webm|m4v)(\?|$)/i.test(String(u || ''));
  }
  function hashString(s) {
    var h = 0; var str = String(s || '');
    for (var i = 0; i < str.length; i++) h = (h * 31 + str.charCodeAt(i)) | 0;
    return Math.abs(h).toString(16);
  }
  function mediaKind(u) {
    var s = String(u || '');
    if (/\.m3u8(\?|$)/i.test(s) || /\/live\//i.test(s)) return 'live';
    if (isMediaUrl(s)) return 'movie';
    for (var i = 0; i < parsers.length; i++) {
      try { if (parsers[i].match && parsers[i].match(s)) return 'page'; } catch (e) {}
    }
    return 'item';
  }

  function makeSpApi(modId, manifest) {
    var strings = (manifest && manifest.strings) || {};
    var manifestDefaults = {};
    if (manifest && Array.isArray(manifest.settings)) {
      manifest.settings.forEach(function(def) {
        if (def && def.key && def.default !== undefined) {
          manifestDefaults[def.key] = def.default;
        }
      });
    }
    var modListeners = {};
    function doFetch(url, opts, proxied) {
      var o = opts || {};
      var res = JSON.parse(__spNativeFetch(JSON.stringify({
        url: String(url),
        method: o.method || (o.post ? 'POST' : 'GET'),
        headers: o.headers || {},
        body: o.body != null ? String(o.body) : (o.post && o.post.body ? String(o.post.body) : null),
        timeoutMs: o.timeoutMs || null,
        proxied: Boolean(proxied),
        cookies: Boolean(o.cookies || o.withCookies),
        charset: o.charset || null
      })));
      if (!res.ok) {
        var err = new Error(res.error || 'Network error');
        err.kind = /timeout/i.test(err.message) ? 'timeout' : (/HTTP /.test(err.message) ? 'http' : 'network');
        return Promise.reject(err);
      }
      return Promise.resolve(res.text || '');
    }

    return {
      moduleId: modId,
      apiVersion: 1,
      locale: function() {
        try { return __spLocale() || 'ru'; } catch (e) { return 'ru'; }
      },
      t: function(key, vars) {
        var lang = 'ru';
        try { lang = __spLocale() || 'ru'; } catch (e) {}
        var dict = strings[lang] || strings.ru || strings.en || {};
        var text = dict[key] !== undefined ? String(dict[key]) : String(key);
        if (vars && typeof vars === 'object') {
          Object.keys(vars).forEach(function(k) {
            text = text.split('{' + k + '}').join(String(vars[k] == null ? '' : vars[k]));
          });
        }
        return text;
      },
      registerParser: function(def) {
        parsers = parsers.filter(function(p) { return p.id !== def.id; });
        parsers.push(Object.assign({ moduleId: modId }, def));
      },
      registerCardSearcher: function(def) {
        cardSearchers = cardSearchers.filter(function(s) { return s.id !== def.id; });
        cardSearchers.push(Object.assign({ moduleId: modId }, def));
      },
      registerSettings: function(def) {
        settingsSections = settingsSections.filter(function(s) { return s.id !== def.id; });
        settingsSections.push(Object.assign({ moduleId: modId }, def));
      },
      registerUrlHandler: function(def) { urlHandlers.push(Object.assign({ moduleId: modId }, def)); },
      registerInfoProvider: function(def) { infoProviders.push(Object.assign({ moduleId: modId }, def)); },
      registerEngine: function() {},
      registerGate: function() {},
      registerMenu: function() {},
      registerNetworkRelay: function() {},
      http: {
        fetchText: function(url, opts) { return doFetch(url, opts, false); },
        fetchProxied: function(url, opts) { return doFetch(url, opts, true); },
        allowProxyHosts: function() {}
      },
      settings: {
        get: function(key, fallback) {
          var raw = __spSettingGet(modId, String(key));
          if (raw === undefined || raw === null) {
            if (Object.prototype.hasOwnProperty.call(manifestDefaults, key)) return manifestDefaults[key];
            return fallback;
          }
          try { return JSON.parse(raw); } catch (e) { return raw; }
        },
        set: function(key, value) {
          __spSettingSet(modId, String(key), JSON.stringify(value));
          var cbs = modListeners[key] || [];
          cbs.forEach(function(fn) { try { fn(value); } catch (e) {} });
          return Promise.resolve();
        },
        changed: function(key, cb) {
          if (!modListeners[key]) modListeners[key] = [];
          modListeners[key].push(cb);
          return function() {};
        }
      },
      storage: {
        get: function(key) {
          var raw = __spKvGet(modId, String(key));
          if (raw === undefined || raw === null) return Promise.resolve(null);
          try { return Promise.resolve(JSON.parse(raw)); } catch (e) { return Promise.resolve(raw); }
        },
        set: function(key, value) {
          __spKvSet(modId, String(key), JSON.stringify(value));
          return Promise.resolve();
        },
        remove: function(key) {
          __spKvDel(modId, String(key));
          return Promise.resolve();
        }
      },
      config: {
        proxyTemplate: function() { return __spProxyTemplate(); },
        timeoutSec: function() { return __spTimeoutSec(); }
      },
      sources: {
        list: function() { try { return JSON.parse(__spSourcesList()); } catch (e) { return []; } }
      },
      cardSearchers: {
        list: function() {
          return cardSearchers.map(function(s) {
            return { id: s.id, name: s.name, role: s.role, resourceCode: s.resourceCode };
          });
        }
      },
      parsers: {
        forEngine: function(eid) {
          return parsers.filter(function(p) { return !eid || p.engine === eid; });
        }
      },
      modules: {
        list: function() {
          try { return JSON.parse(__spModulesList()); } catch (e) { return []; }
        },
        installFromUrl: function() { return Promise.resolve({ok:false}); }
      },
      utils: { hashString: hashString, cleanLabel: cleanLabel, resolveUrl: resolveUrl, isMediaUrl: isMediaUrl, mediaKind: mediaKind },
      log: {
        info: function() {},
        warn: function() {},
        error: function() {},
        debug: function() {}
      },
      ui: {
        toast: function() {},
        openItems: function() {},
        confirm: function() { return Promise.resolve(false); },
        input: function() { return Promise.resolve(null); },
        select: function() { return Promise.resolve(null); }
      },
      playback: { open: function() {}, preparing: function() {} },
      events: {
        on: function(ev, fn) { if (!listeners[ev]) listeners[ev] = []; listeners[ev].push(fn); return function() {}; },
        emit: function(ev, payload) { (listeners[ev] || []).forEach(function(f) { try { f(payload); } catch(e){} }); }
      }
    };
  }

  global.__spBeginModule = function(id, manifestJson) {
    currentModuleId = id;
    try { currentManifest = JSON.parse(manifestJson || '{}'); } catch (e) { currentManifest = {}; }
  };

  global.__spModuleRegister = function(registerFn) {
    try {
      var api = makeSpApi(currentModuleId, currentManifest);
      registerFn(api);
    } catch (e) {
      /* isolate faulty user module */
    }
  };

  function findParser(url) {
    for (var i = 0; i < parsers.length; i++) {
      try { if (parsers[i].match && parsers[i].match(url)) return parsers[i]; } catch (e) {}
    }
    return null;
  }

  global.__spLoadRoot = async function(url) {
    var p = findParser(url);
    if (!p) throw new Error('No parser for ' + url);
    var ctx = { url: url, sourceUrl: url, sourceId: p.id, titleHint: '' };
    var res = await (p.loadRoot ? p.loadRoot(ctx) : p.loadPage(ctx));
    res.parserId = p.id;
    return res;
  };

  global.__spLoadPage = async function(url) {
    var p = findParser(url);
    if (!p) throw new Error('No parser for ' + url);
    var ctx = { url: url, sourceUrl: url, sourceId: p.id, titleHint: '' };
    var res = await p.loadPage(ctx);
    res.parserId = p.id;
    return res;
  };

  global.__spLoadItemInfo = async function(url, parserId) {
    var p = null;
    if (parserId) {
      for (var i = 0; i < parsers.length; i++) {
        if (parsers[i].id === parserId) { p = parsers[i]; break; }
      }
    }
    if (!p) p = findParser(url);
    if (!p || typeof p.loadItemInfo !== 'function') return {};
    try {
      var res = await p.loadItemInfo(url);
      if (res && typeof res === 'object') {
        if (!res.logo && res.poster) res.logo = res.poster;
        return res;
      }
      return {};
    } catch (e) {
      return {};
    }
  };

  function isModuleSourceEnabled(modId) {
    if (!modId) return true;
    try {
      var srcs = JSON.parse(__spSourcesList() || '[]');
      for (var i = 0; i < srcs.length; i++) {
        if (srcs[i] && srcs[i].parserId === modId) {
          return srcs[i].enabled !== false;
        }
      }
    } catch (e) {}
    return true;
  }

  function orderedEnabledSearchers(resourceCodes) {
    var list = cardSearchers.filter(function(s) {
      return s && s.search && isModuleSourceEnabled(s.moduleId);
    });
    if (Array.isArray(resourceCodes) && resourceCodes.length > 0) {
      var wanted = {};
      resourceCodes.forEach(function(c) {
        var norm = String(c || '').trim().toLowerCase();
        if (norm) wanted[norm] = true;
      });
      list = list.filter(function(s) {
        return wanted[String(s.resourceCode || '').trim().toLowerCase()] === true;
      });
    } else {
      var roleOrder = { balancer: 0, searcher: 1, resource: 2 };
      list.sort(function(a, b) {
        var oa = roleOrder[a.role] !== undefined ? roleOrder[a.role] : 9;
        var ob = roleOrder[b.role] !== undefined ? roleOrder[b.role] : 9;
        return oa - ob;
      });
    }
    return list;
  }

  global.__spListCardSearchers = function(resourceCodes) {
    return orderedEnabledSearchers(resourceCodes).map(function(s) {
      return { id: s.id, name: s.name || s.id, role: s.role || 'searcher', resourceCode: s.resourceCode || '' };
    });
  };

  global.__spCardSearchOne = async function(searcherId, req) {
    var s = null;
    for (var i = 0; i < cardSearchers.length; i++) {
      if (cardSearchers[i].id === searcherId) { s = cardSearchers[i]; break; }
    }
    if (!s || !s.search) return [];
    try {
      var found = await s.search(req || {});
      if (!Array.isArray(found)) return [];
      return found.filter(function(it) { return it && it.url; }).map(function(item) {
        return Object.assign({ sourceId: s.id, sourceName: s.name }, item);
      });
    } catch (e) {
      return [];
    }
  };

  global.__spFindPersonParser = function() {
    for (var i = 0; i < parsers.length; i++) {
      var p = parsers[i];
      if (!isModuleSourceEnabled(p.moduleId)) continue;
      try { if (p.match && p.match('torrentkino://person/test')) return p.id; } catch (e) {}
    }
    return '';
  };

  global.__spSearchAll = async function(query) {
    var out = [];
    var list = orderedEnabledSearchers(null);
    for (var i = 0; i < list.length; i++) {
      var s = list[i];
      try {
        var found = await s.search({ title: query, query: query });
        if (Array.isArray(found)) {
          found.forEach(function(item) {
            out.push(Object.assign({ sourceId: s.id, sourceName: s.name }, item));
          });
        }
      } catch (e) {}
    }
    return out;
  };

  global.__spCardSearch = async function(req, resourceCodes) {
    var out = [];
    var seen = {};
    function dedupeKey(item) {
      var u = String((item && item.url) || '').trim();
      var btih = /btih:([a-f0-9]{32,40})/i.exec(u);
      if (btih) return 'btih:' + btih[1].toLowerCase();
      return 'url:' + u.toLowerCase();
    }
    var list = orderedEnabledSearchers(resourceCodes);
    for (var i = 0; i < list.length; i++) {
      var s = list[i];
      try {
        var found = await s.search(req || {});
        if (Array.isArray(found)) {
          found.forEach(function(item) {
            if (!item || !item.url) return;
            var key = dedupeKey(item);
            if (seen[key]) return;
            seen[key] = true;
            out.push(Object.assign({ sourceId: s.id, sourceName: s.name }, item));
          });
        }
      } catch (e) {}
    }
    return out;
  };

  global.__spListParsers = function() {
    return parsers.map(function(p) { return { id: p.id, name: p.name }; });
  };

  global.__spListSettings = function() {
    return settingsSections.map(function(s) {
      return {
        id: s.id,
        moduleId: s.moduleId,
        title: s.title,
        settings: (s.settings || []).map(function(def) {
          return {
            key: def.key,
            label: def.label,
            type: def.type,
            default: def.default,
            options: def.options,
            readonly: def.readonly
          };
        })
      };
    });
  };

  global.__spRunAction = async function(modId, key) {
    for (var i = 0; i < settingsSections.length; i++) {
      var s = settingsSections[i];
      if (s.moduleId !== modId) continue;
      var list = s.settings || [];
      for (var j = 0; j < list.length; j++) {
        if (list[j].key === key && typeof list[j].onAction === 'function') {
          return await list[j].onAction();
        }
      }
    }
    return null;
  };
})(typeof globalThis !== 'undefined' ? globalThis : this);
"#;
