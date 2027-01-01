//! Embedded Seedpipe torrent engine + localhost HTTP Range streaming & `/relay`
//! endpoint on a single loopback socket (`127.0.0.1:7373..=7380` or ephemeral).

use crate::edge_proxy::EdgeProxyManager;
use crate::models::{TorrentFileInfo, TorrentStatusInfo};
use crate::net::NetClient;
use ring::rand::{SecureRandom, SystemRandom};
use axum::{
    Router,
    body::Body,
    extract::{Query, State},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
    routing::get,
};
use futures::StreamExt;
use seedpipe_engine::{
    AddOptions, Engine, EngineConfig, Link, MetaStore, Restored, StoreError, TorrentRecord,
};
use seedpipe_wire::Id20;
use serde::Deserialize;
use std::collections::HashMap;
use std::path::PathBuf;
use std::str::FromStr;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex};
use tokio::net::TcpListener;
use tokio::sync::oneshot;

const VIDEO_EXTS: &[&str] = &[
    ".mp4", ".mkv", ".avi", ".mov", ".webm", ".m4v", ".ts", ".m2ts", ".mpg", ".mpeg", ".wmv", ".flv",
];
const SUB_EXTS: &[&str] = &[".srt", ".vtt", ".ass", ".ssa", ".sub"];

/// Minimal `MetaStore` that persists ONLY the Seedpipe DHT routing table (`dht/nodes`, ~15 KiB)
/// across app restarts so cold torrent startups find peers immediately without a 20–50 s DHT bootstrap.
/// Torrents themselves remain ephemeral (`NoStore` semantics).
struct DhtOnlyStore {
    dht_path: PathBuf,
}

impl DhtOnlyStore {
    fn new(cache_dir: PathBuf) -> Self {
        Self {
            dht_path: cache_dir.join("seedpipe_dht_nodes.bin"),
        }
    }
}

impl MetaStore for DhtOnlyStore {
    fn load_all(&self) -> Result<Restored, StoreError> {
        Ok(Restored::default())
    }
    fn load_info(&self, _: &Id20) -> Result<Option<Vec<u8>>, StoreError> {
        Ok(None)
    }
    fn save_meta(&self, _: &TorrentRecord, _: &[u8]) -> Result<(), StoreError> {
        Ok(())
    }
    fn save_record(&self, _: &TorrentRecord) -> Result<(), StoreError> {
        Ok(())
    }
    fn save_record_durable(&self, _: &TorrentRecord) -> Result<(), StoreError> {
        Ok(())
    }
    fn remove(&self, _: &Id20) -> Result<(), StoreError> {
        Ok(())
    }
    fn get_values(&self, keys: &[&str]) -> Result<Vec<Option<Vec<u8>>>, StoreError> {
        Ok(keys
            .iter()
            .map(|&k| {
                if k == "dht/nodes" {
                    std::fs::read(&self.dht_path)
                        .ok()
                        .filter(|b| !b.is_empty() && b.len() <= 256 * 1024)
                } else {
                    None
                }
            })
            .collect())
    }
    fn put_values(&self, values: &[(&str, &[u8])]) -> Result<(), StoreError> {
        for &(k, v) in values {
            if k == "dht/nodes" && !v.is_empty() && v.len() <= 256 * 1024 {
                if let Some(parent) = self.dht_path.parent() {
                    let _ = std::fs::create_dir_all(parent);
                }
                let tmp = self.dht_path.with_extension("tmp");
                if std::fs::write(&tmp, v).is_ok() {
                    let _ = std::fs::rename(&tmp, &self.dht_path);
                }
            }
        }
        Ok(())
    }
    fn flush(&self) -> Result<(), StoreError> {
        Ok(())
    }
}

pub struct SeedpipeController {
    total_ram_mb: u64,
    is_low_ram: bool,
    cache_dir: PathBuf,
    net: NetClient,
    start_lock: Arc<tokio::sync::Mutex<()>>,
    state: Arc<Mutex<Option<RunningSeedpipe>>>,
    override_cache_mb: Arc<AtomicI64>,
    override_max_peers: Arc<AtomicI64>,
}

struct RunningSeedpipe {
    port: u16,
    relay_token: String,
    engine: Engine,
    cache_cap_bytes: u64,
    stop_tx: Option<oneshot::Sender<()>>,
}

#[derive(Clone)]
struct RelayState {
    net: NetClient,
    token: String,
    port: u16,
}

fn generate_relay_token() -> Result<String, String> {
    let mut buf = [0u8; 16];
    let rng = SystemRandom::new();
    rng.fill(&mut buf)
        .map_err(|_| "CSPRNG failure generating relay token".to_string())?;
    Ok(hex::encode(buf))
}

fn ct_eq_relay_token(provided: &[u8], expected: &[u8]) -> bool {
    let key = ring::hmac::Key::new(ring::hmac::HMAC_SHA256, b"sergplayer-relay-auth-v1");
    let expected_tag = ring::hmac::sign(&key, expected);
    ring::hmac::verify(&key, provided, expected_tag.as_ref()).is_ok()
}

impl SeedpipeController {
    pub fn new(total_ram_mb: u64, is_low_ram: bool, cache_dir: PathBuf, net: NetClient) -> Self {
        Self {
            total_ram_mb,
            is_low_ram,
            cache_dir,
            net,
            start_lock: Arc::new(tokio::sync::Mutex::new(())),
            state: Arc::new(Mutex::new(None)),
            override_cache_mb: Arc::new(AtomicI64::new(0)),
            override_max_peers: Arc::new(AtomicI64::new(0)),
        }
    }

    pub fn recommended_budget(&self) -> (u64, usize) {
        let user_mb = self.override_cache_mb.load(Ordering::Relaxed);
        let user_peers = self.override_max_peers.load(Ordering::Relaxed);
        let auto_mb = if self.is_low_ram || self.total_ram_mb <= 1280 {
            28
        } else if self.total_ram_mb <= 2200 {
            48
        } else {
            64
        };
        let auto_peers = if self.is_low_ram || self.total_ram_mb <= 1280 {
            35
        } else if self.total_ram_mb <= 2200 {
            60
        } else {
            80
        };
        let mb = if user_mb > 0 {
            u64::try_from(user_mb.clamp(16, 256)).unwrap_or(auto_mb)
        } else {
            auto_mb
        };
        let peers = if user_peers > 0 {
            usize::try_from(user_peers.clamp(10, 150)).unwrap_or(auto_peers)
        } else {
            auto_peers
        };
        (mb << 20, peers)
    }

    pub fn set_config(&self, cache_mb: i64, max_peers: i64) {
        self.override_cache_mb.store(cache_mb, Ordering::Relaxed);
        self.override_max_peers.store(max_peers, Ordering::Relaxed);
    }

    pub fn current_port(&self) -> u16 {
        self.state
            .lock()
            .ok()
            .and_then(|g| g.as_ref().map(|r| r.port))
            .unwrap_or(0)
    }

    pub fn cache_cap_bytes(&self) -> u64 {
        self.state
            .lock()
            .ok()
            .and_then(|g| g.as_ref().map(|r| r.cache_cap_bytes))
            .unwrap_or_else(|| self.recommended_budget().0)
    }

    // NOT cancel-safe: starts Seedpipe engine and local HTTP listener; serialized by start_lock.
    pub async fn ensure_started(&self) -> Result<u16, String> {
        if let Ok(g) = self.state.lock()
            && let Some(r) = g.as_ref()
        {
            return Ok(r.port);
        }
        let _start_guard = self.start_lock.lock().await;
        if let Ok(g) = self.state.lock()
            && let Some(r) = g.as_ref()
        {
            return Ok(r.port);
        }

        let (cache_bytes, peer_target) = self.recommended_budget();
        let mut cfg = EngineConfig::tv();
        cfg.cache_bytes = cache_bytes;
        cfg.peer_target = peer_target;
        cfg.dial_concurrency = peer_target.min(24);
        cfg.hash_threads = Some(1);
        // Disable aggressive cache burst on 1 GB TV boxes so LMK never kills the player;
        // on 2+ GB devices allow a bounded 32 MiB burst for faster cold start & seeks
        // (cleared immediately on trim_memory).
        if self.is_low_ram || self.total_ram_mb <= 1280 {
            cfg.cache_burst_bytes = 0;
            cfg.burst_allowance = 0;
        } else {
            let burst = 32u64 << 20;
            cfg.cache_burst_bytes = cache_bytes.saturating_add(burst);
            cfg.burst_allowance = burst;
        }

        let dht_store = Arc::new(DhtOnlyStore::new(self.cache_dir.clone()));
        let engine = Engine::start_with_store(cfg, dht_store).await;

        let mut bound = None;
        for port in 7373u16..=7380 {
            if let Ok(l) = TcpListener::bind(("127.0.0.1", port)).await {
                bound = Some(l);
                break;
            }
        }
        let listener = match bound {
            Some(l) => l,
            None => TcpListener::bind("127.0.0.1:0")
                .await
                .map_err(|e| format!("bind seedpipe http: {e}"))?,
        };
        let port = listener.local_addr().map_err(|e| e.to_string())?.port();
        let relay_token = generate_relay_token()?;

        let relay_state = RelayState {
            net: self.net.clone(),
            token: relay_token.clone(),
            port,
        };
        let relay_router = Router::new()
            .route("/relay", get(relay_handler).head(relay_handler))
            .with_state(relay_state);

        let app = seedpipe_httpd::router(engine.clone()).merge(relay_router);
        let (stop_tx, stop_rx) = oneshot::channel::<()>();
        tokio::spawn(async move {
            let _ = axum::serve(listener, app)
                .with_graceful_shutdown(async move {
                    let _ = stop_rx.await;
                })
                .await;
        });

        if let Ok(mut g) = self.state.lock() {
            *g = Some(RunningSeedpipe {
                port,
                relay_token,
                engine,
                cache_cap_bytes: cache_bytes,
                stop_tx: Some(stop_tx),
            });
        }
        Ok(port)
    }

    pub async fn add_torrent(&self, link_str: &str) -> Result<(String, String, Vec<TorrentFileInfo>), String> {
        let port = self.ensure_started().await?;
        let engine = {
            let g = self.state.lock().map_err(|e| e.to_string())?;
            g.as_ref()
                .ok_or_else(|| "Seedpipe not started".to_string())?
                .engine
                .clone()
        };

        let link = if link_str.starts_with("http://") || link_str.starts_with("https://") {
            let opts = crate::net::HttpFetchOptions {
                block_private: true,
                ..Default::default()
            };
            let bytes = self
                .net
                .fetch_bytes_raw(link_str, &opts)
                .await?;
            Link::Torrent(bytes)
        } else if link_str.starts_with("magnet:")
            && let Some(xs_url) = extract_magnet_xs(link_str)
        {
            let opts = crate::net::HttpFetchOptions {
                timeout_ms: Some(6_000),
                block_private: true,
                ..Default::default()
            };
            match self.net.fetch_bytes_raw(&xs_url, &opts).await {
                Ok(bytes) if bytes.first() == Some(&b'd') => Link::Torrent(bytes),
                _ => Link::parse(link_str).map_err(|e| format!("Invalid magnet/torrent: {e}"))?,
            }
        } else {
            Link::parse(link_str).map_err(|e| format!("Invalid magnet/torrent: {e}"))?
        };

        let opts = AddOptions {
            temporary: true,
            ..Default::default()
        };
        let handle = tokio::time::timeout(
            std::time::Duration::from_secs(45),
            engine.add_link(&link, opts),
        )
        .await
        .map_err(|_| "Таймаут загрузки метаданных торрента (45 с)".to_string())?
        .map_err(|e| format!("Seedpipe add failed: {e}"))?;

        let meta = handle.meta();
        let ih_hex = hex::encode(handle.info_hash().0);
        let mut files = Vec::new();
        for (idx, f) in meta.files.iter().enumerate() {
            if f.padding {
                continue;
            }
            let path = f.path.join("/");
            let name = f.path.last().cloned().unwrap_or_else(|| path.clone());
            let lower = name.to_lowercase();
            let is_video = VIDEO_EXTS.iter().any(|ext| lower.ends_with(ext));
            let is_subtitle = SUB_EXTS.iter().any(|ext| lower.ends_with(ext));
            let encoded_name = crate::edge_proxy::url_encode(&name);
            let stream_url = format!("http://127.0.0.1:{port}/stream/{ih_hex}/{idx}/{encoded_name}");
            files.push(TorrentFileInfo {
                index: idx,
                name,
                path,
                size_bytes: f.len,
                is_video,
                is_subtitle,
                stream_url,
            });
        }
        // Sort video episodes naturally (e.g. S01E02 before S01E10)
        files.sort_by(|a, b| natural_cmp(&a.path, &b.path));
        Ok((ih_hex, meta.name.clone(), files))
    }

    pub fn get_status(&self, ih_str: Option<&str>) -> Vec<TorrentStatusInfo> {
        let Ok(g) = self.state.lock() else {
            return Vec::new();
        };
        let Some(run) = g.as_ref() else {
            return Vec::new();
        };
        let handles = if let Some(s) = ih_str
            && let Ok(ih) = Id20::from_str(s)
        {
            run.engine.get(&ih).into_iter().collect()
        } else {
            run.engine.list()
        };
        handles
            .into_iter()
            .map(|h| {
                let st = h.status();
                let counters = h.counters();
                let meta = h.meta();
                let piece_len = meta.geometry.piece_len() as u64;
                let cache_used = (st.pieces_resident as u64).saturating_mul(piece_len);
                let total_size: u64 = meta.files.iter().map(|f| f.len).sum();
                // Use Seedpipe's actual per-torrent 1-second payload counters (bytes/s).
                // Summing `st.streams[*].download_bps` was wrong because every StreamStatus holds the
                // SAME whole-torrent smoothed rate, inflating speed by N× when N Range streams are open
                // and reporting 0 when no HTTP reader is attached yet.
                let down_bps: u64 = if st.asleep {
                    0
                } else {
                    counters.download_bps.load(Ordering::Relaxed)
                };
                let up_bps: u64 = if st.asleep {
                    0
                } else {
                    counters.upload_bps.load(Ordering::Relaxed)
                };
                let buf_pct = if st.pieces_total > 0 {
                    (st.pieces_resident as f32 / st.pieces_total as f32) * 100.0
                } else {
                    0.0
                };
                TorrentStatusInfo {
                    info_hash: hex::encode(st.info_hash.0),
                    name: st.name,
                    state: if let Some(err) = st.error {
                        format!("error: {err}")
                    } else if st.asleep {
                        "idle".into()
                    } else {
                        "streaming".into()
                    },
                    download_speed_bps: down_bps,
                    upload_speed_bps: up_bps,
                    peers_connected: st.peers,
                    seeds: st.connected_seeders,
                    cache_used_bytes: cache_used.min(run.cache_cap_bytes),
                    cache_cap_bytes: run.cache_cap_bytes,
                    buffer_progress_pct: buf_pct.clamp(0.0, 100.0),
                    total_size_bytes: total_size,
                    downloaded_bytes: st.bytes_received,
                }
            })
            .collect()
    }

    pub async fn remove_torrent(&self, ih_str: &str) -> Result<(), String> {
        let ih = Id20::from_str(ih_str).map_err(|e| format!("bad info hash: {e}"))?;
        let engine = {
            let g = self.state.lock().map_err(|e| e.to_string())?;
            g.as_ref().map(|r| r.engine.clone())
        };
        if let Some(eng) = engine {
            eng.remove(&ih).await.map_err(|e| e.to_string())?;
        }
        Ok(())
    }

    pub fn trim_memory(&self) {
        if let Ok(g) = self.state.lock()
            && let Some(r) = g.as_ref()
        {
            r.engine.set_burst_allowance(0);
        }
    }

    pub async fn stop_all(&self) {
        let taken = self.state.lock().ok().and_then(|mut g| g.take());
        if let Some(mut r) = taken {
            if let Some(tx) = r.stop_tx.take() {
                let _ = tx.send(());
            }
            r.engine.shutdown().await;
        }
    }

    /// Ensures the loopback `/relay` endpoint is running for TLS 1.3 or custom-header media.
    pub async fn relay_url(&self, target_url: &str, headers: &HashMap<String, String>) -> String {
        match self.ensure_started().await {
            Ok(port) => {
                let token = self
                    .state
                    .lock()
                    .ok()
                    .and_then(|g| g.as_ref().map(|r| r.relay_token.clone()))
                    .unwrap_or_default();
                NetClient::build_relay_url(port, &token, target_url, headers)
            }
            Err(_) => target_url.to_string(),
        }
    }
}

#[derive(Deserialize)]
struct RelayQuery {
    url: String,
    h: Option<String>,
    t: Option<String>,
}

async fn relay_handler(
    State(st): State<RelayState>,
    req_headers: HeaderMap,
    Query(q): Query<RelayQuery>,
) -> Response {
    // Defense against DNS rebinding and unauthenticated local proxy abuse
    let Some(host_val) = req_headers.get(header::HOST).and_then(|v| v.to_str().ok()) else {
        return (StatusCode::FORBIDDEN, "Missing host header").into_response();
    };
    let host_lc = host_val.trim().to_lowercase();
    let ok_host = host_lc == format!("127.0.0.1:{}", st.port)
        || host_lc == format!("localhost:{}", st.port);
    if !ok_host {
        return (StatusCode::FORBIDDEN, "Forbidden host").into_response();
    }
    let provided = q.t.as_deref().unwrap_or("");
    if st.token.is_empty() || !ct_eq_relay_token(provided.as_bytes(), st.token.as_bytes()) {
        return (StatusCode::UNAUTHORIZED, "Invalid relay token").into_response();
    }
    if !(q.url.starts_with("http://") || q.url.starts_with("https://")) {
        return (StatusCode::BAD_REQUEST, "Invalid target URL").into_response();
    }
    if EdgeProxyManager::is_private_url_or_dns(&q.url).await {
        return (StatusCode::FORBIDDEN, "Private target blocked").into_response();
    }
    let custom_headers: HashMap<String, String> = q
        .h
        .as_deref()
        .and_then(|raw_h| serde_json::from_str::<HashMap<String, String>>(raw_h).ok())
        .unwrap_or_default();
    let origin_host = url::Url::parse(&q.url)
        .ok()
        .and_then(|u| u.host_str().map(|s| s.to_lowercase()));
    let client = st.net.no_redirect_client();
    let mut cur_url = q.url.clone();
    let mut crossed_origin = false;

    for _hop in 0..6usize {
        let mut builder = client.get(&cur_url);
        if let Some(range) = req_headers.get(header::RANGE) {
            builder = builder.header(header::RANGE, range.clone());
        }
        for (k, v) in &custom_headers {
            if k.eq_ignore_ascii_case("host") {
                continue;
            }
            if crossed_origin
                && (k.eq_ignore_ascii_case("authorization")
                    || k.eq_ignore_ascii_case("cookie")
                    || k.eq_ignore_ascii_case("proxy-authorization"))
            {
                continue;
            }
            builder = builder.header(k.as_str(), v.as_str());
        }
        match builder.send().await {
            Ok(upstream) => {
                let code = upstream.status().as_u16();
                if matches!(code, 301 | 302 | 303 | 307 | 308)
                    && let Some(loc) = upstream.headers().get(header::LOCATION).and_then(|v| v.to_str().ok())
                {
                    let next_url = if let Ok(base) = url::Url::parse(upstream.url().as_str()) {
                        base.join(loc).map(|u| u.to_string()).unwrap_or_else(|_| loc.to_string())
                    } else {
                        loc.to_string()
                    };
                    if EdgeProxyManager::is_private_url_or_dns(&next_url).await {
                        return (StatusCode::FORBIDDEN, "Redirect to private target blocked").into_response();
                    }
                    let next_host = url::Url::parse(&next_url)
                        .ok()
                        .and_then(|u| u.host_str().map(|s| s.to_lowercase()));
                    if next_host != origin_host {
                        crossed_origin = true;
                    }
                    cur_url = next_url;
                    continue;
                }
                let status = StatusCode::from_u16(code).unwrap_or(StatusCode::BAD_GATEWAY);
                let mut resp_builder = Response::builder()
                    .status(status)
                    .header(header::X_CONTENT_TYPE_OPTIONS, "nosniff")
                    .header(header::X_FRAME_OPTIONS, "DENY")
                    .header(header::REFERRER_POLICY, "no-referrer")
                    .header(header::CACHE_CONTROL, "no-store, max-age=0");
                for key in [
                    header::CONTENT_TYPE,
                    header::CONTENT_LENGTH,
                    header::CONTENT_RANGE,
                    header::ACCEPT_RANGES,
                ] {
                    if let Some(val) = upstream.headers().get(&key) {
                        resp_builder = resp_builder.header(key, val.clone());
                    }
                }
                let stream = upstream.bytes_stream().map(|res| {
                    res.map_err(std::io::Error::other)
                });
                return resp_builder
                    .body(Body::from_stream(stream))
                    .unwrap_or_else(|_| (StatusCode::INTERNAL_SERVER_ERROR, "Body error").into_response());
            }
            Err(e) => {
                tracing::error!("relay upstream error: {e}");
                return (StatusCode::BAD_GATEWAY, "Upstream relay error").into_response();
            }
        }
    }
    (StatusCode::BAD_GATEWAY, "Too many relay redirects").into_response()
}

fn extract_magnet_xs(magnet: &str) -> Option<String> {
    let parsed = url::Url::parse(magnet).ok()?;
    for (k, v) in parsed.query_pairs() {
        if k.eq_ignore_ascii_case("xs") {
            let trimmed = v.trim();
            if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
                return Some(trimmed.to_string());
            }
        }
    }
    None
}

fn natural_cmp(a: &str, b: &str) -> std::cmp::Ordering {
    let mut ia = a.chars().peekable();
    let mut ib = b.chars().peekable();
    loop {
        match (ia.peek().copied(), ib.peek().copied()) {
            (None, None) => return std::cmp::Ordering::Equal,
            (None, Some(_)) => return std::cmp::Ordering::Less,
            (Some(_), None) => return std::cmp::Ordering::Greater,
            (Some(ca), Some(cb)) if ca.is_ascii_digit() && cb.is_ascii_digit() => {
                let mut na = String::new();
                while let Some(&c) = ia.peek() {
                    if c.is_ascii_digit() {
                        na.push(c);
                        ia.next();
                    } else {
                        break;
                    }
                }
                let mut nb = String::new();
                while let Some(&c) = ib.peek() {
                    if c.is_ascii_digit() {
                        nb.push(c);
                        ib.next();
                    } else {
                        break;
                    }
                }
                let va = na.trim_start_matches('0');
                let vb = nb.trim_start_matches('0');
                let ord = va.len().cmp(&vb.len()).then_with(|| va.cmp(vb));
                if ord != std::cmp::Ordering::Equal {
                    return ord;
                }
                let len_ord = na.len().cmp(&nb.len());
                if len_ord != std::cmp::Ordering::Equal {
                    return len_ord;
                }
            }
            (Some(ca), Some(cb)) => {
                ia.next();
                ib.next();
                let la = ca.to_lowercase().next().unwrap_or(ca);
                let lb = cb.to_lowercase().next().unwrap_or(cb);
                if la != lb {
                    return la.cmp(&lb);
                }
            }
        }
    }
}
