use crate::db::Database;
use crate::models::{EdgeConfig, EdgeGatewayNode, ProbeResult, now_unix};
use std::collections::HashMap;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};
use url::Url;

const DNS_CACHE_TTL: Duration = Duration::from_secs(15 * 60);
const DNS_CACHE_MAX_ENTRIES: usize = 256;

const BUILTIN_EDGE_HOSTS: &[&str] = &[
    "sp-edge-gw1.sp-edge-net.workers.dev",
    "sp-edge-gw2.sp-edge-net.workers.dev",
    "sp-edge-gw-se.vercel.app",
    "sp-edge-gw-uk.vercel.app",
    "sp-edge-gw-nf.netlify.app",
    "sp-edge-gw-de.vercel.app",
];

static PUBLIC_DNS_CACHE: OnceLock<Mutex<HashMap<String, Instant>>> = OnceLock::new();

fn public_dns_cache() -> &'static Mutex<HashMap<String, Instant>> {
    PUBLIC_DNS_CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

pub const DEFAULT_GATEWAY_KEY: &str = "sp4gw_9f3c7a2e5b1d8046";
pub const CATALOG_PRIMARY_ORIGIN: &str = "https://sergplayer-catalog.alconet.workers.dev/";
pub const CATALOG_GITHUB_MIRROR: &str =
    "https://raw.githubusercontent.com/serg-2005/sergPlayer/catalog-mirror/";

const COOLDOWN_SEC: i64 = 5 * 60;

const STATIC_ALLOWED_HOSTS: &[&str] = &[
    "rutor.info",
    "rutor.is",
    "megapeer.vip",
    "megapeer.org",
    "megapeer.ru",
    "megapeer.to",
    "rutracker.org",
    "rutracker.ru",
    "rutracker.net",
    "kinozal.tv",
    "kinozal.me",
    "nnmclub.to",
    "nnmstatic.win",
    "seasonvar.ru",
    "svstat.net",
    "torrentkino.org",
    "kinoduo.org",
    "filmix.ac",
    "filmix.fm",
    "filmix.gg",
    "filmix.my",
    "filmix.biz",
    "filmixapp.cyou",
    "filmixapp.vip",
    "jacred.xyz",
    "kurolesya.link",
    "liftw.ws",
    // CDNVideoHub signs vkuser.net / okcdn.ru hlsUrl to the caller IP (`srcIp`); must stay direct from device.
    "apivb.com",
    "kodik-api.com",
    "kodikplayer.com",
    "zeflix.online",
    "anilibria.app",
    "linkpp.ink",
    "themoviedb.org",
    "tmdb.org",
    "kp.yandex.net",
    "mds.yandex.net",
    "github.com",
    "githubusercontent.com",
    "sergplayer-catalog.alconet.workers.dev",
    "fastpic.org",
    "fastpic.ru",
    "radikal.host",
    "radikal.ru",
    "imageban.ru",
    "ibb.co",
    "lostpic.net",
    "hostingkartinok.com",
    "kinopoisk.ru",
    "avatars.mds.yandex.net",
    "cdn.svstat.net",
    "thumbs.filmix.my",
    "img.filmix.ac",
    "i.imgur.com",
];

pub fn default_gateways() -> Vec<EdgeGatewayNode> {
    vec![
        EdgeGatewayNode {
            id: "gw1".into(),
            name: "Глобальный #1".into(),
            url: "https://sp-edge-gw1.sp-edge-net.workers.dev".into(),
            enabled: true,
            custom: false,
            gateway_key: None,
        },
        EdgeGatewayNode {
            id: "gw2".into(),
            name: "Глобальный #2".into(),
            url: "https://sp-edge-gw2.sp-edge-net.workers.dev".into(),
            enabled: true,
            custom: false,
            gateway_key: None,
        },
        EdgeGatewayNode {
            id: "gw_se".into(),
            name: "Стокгольм".into(),
            url: "https://sp-edge-gw-se.vercel.app".into(),
            enabled: true,
            custom: false,
            gateway_key: None,
        },
        EdgeGatewayNode {
            id: "gw_uk".into(),
            name: "Лондон".into(),
            url: "https://sp-edge-gw-uk.vercel.app".into(),
            enabled: true,
            custom: false,
            gateway_key: None,
        },
        EdgeGatewayNode {
            id: "gw_nf".into(),
            name: "Европа (Edge)".into(),
            url: "https://sp-edge-gw-nf.netlify.app".into(),
            enabled: true,
            custom: false,
            gateway_key: None,
        },
        EdgeGatewayNode {
            id: "gw_de".into(),
            name: "Франкфурт".into(),
            url: "https://sp-edge-gw-de.vercel.app".into(),
            enabled: true,
            custom: false,
            gateway_key: None,
        },
        EdgeGatewayNode {
            id: "gw_de2".into(),
            name: "Франкфурт #2".into(),
            url: "https://vbinsnzkrfnxursifxni.supabase.co/functions/v1/proxy".into(),
            enabled: true,
            custom: false,
            gateway_key: None,
        },
    ]
}

#[derive(Clone)]
pub struct EdgeProxyManager {
    db: Database,
    cooldowns: Arc<Mutex<HashMap<String, i64>>>,
    rr_counter: Arc<AtomicUsize>,
}

impl EdgeProxyManager {
    pub fn new(db: Database) -> Self {
        let mgr = Self {
            db,
            cooldowns: Arc::new(Mutex::new(HashMap::new())),
            rr_counter: Arc::new(AtomicUsize::new(0)),
        };
        if mgr.db.list_edge_gateways().is_empty() {
            mgr.db.replace_edge_gateways(&default_gateways()).ok();
        }
        mgr
    }

    pub fn get_config(&self) -> EdgeConfig {
        let mode = self
            .db
            .get_kv_setting("edge_mode")
            .unwrap_or_else(|| "auto_cascade".to_string());
        let custom_proxy_template = self
            .db
            .get_kv_setting("edge_custom_template")
            .unwrap_or_default();
        let http_socks_proxy = self
            .db
            .get_kv_setting("edge_http_socks_proxy")
            .unwrap_or_default();
        let gateway_key = self
            .db
            .get_kv_setting("edge_gateway_key")
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| DEFAULT_GATEWAY_KEY.to_string());
        let last_used_gateway = self
            .db
            .get_kv_setting("edge_last_used")
            .unwrap_or_else(|| "—".to_string());
        let mut gateways = self.db.list_edge_gateways();
        if gateways.is_empty() {
            gateways = default_gateways();
        }
        EdgeConfig {
            mode,
            custom_proxy_template,
            http_socks_proxy,
            gateway_key,
            gateways,
            last_used_gateway,
        }
    }

    pub fn save_config(&self, cfg: &EdgeConfig) -> Result<(), String> {
        let mode = match cfg.mode.as_str() {
            "disabled" | "auto_cascade" | "non_workers_first" | "custom_proxy_template" => {
                cfg.mode.as_str()
            }
            _ => "auto_cascade",
        };
        self.db.set_kv_setting("edge_mode", mode)?;
        self.db
            .set_kv_setting("edge_custom_template", cfg.custom_proxy_template.trim())?;
        self.db
            .set_kv_setting("edge_http_socks_proxy", cfg.http_socks_proxy.trim())?;
        let key = if cfg.gateway_key.trim().is_empty() {
            DEFAULT_GATEWAY_KEY
        } else {
            cfg.gateway_key.trim()
        };
        self.db.set_kv_setting("edge_gateway_key", key)?;
        if !cfg.gateways.is_empty() {
            self.db.replace_edge_gateways(&cfg.gateways)?;
        }
        Ok(())
    }

    pub fn reset_defaults(&self) -> Result<EdgeConfig, String> {
        let def = default_gateways();
        self.db.replace_edge_gateways(&def)?;
        self.db.set_kv_setting("edge_mode", "auto_cascade")?;
        self.db.set_kv_setting("edge_custom_template", "")?;
        self.db.set_kv_setting("edge_http_socks_proxy", "")?;
        self.db
            .set_kv_setting("edge_gateway_key", DEFAULT_GATEWAY_KEY)?;
        if let Ok(mut cd) = self.cooldowns.lock() {
            cd.clear();
        }
        Ok(self.get_config())
    }

    pub fn catalog_mirror_url(raw_url: &str) -> Option<String> {
        raw_url
            .strip_prefix(CATALOG_PRIMARY_ORIGIN)
            .map(|rest| format!("{CATALOG_GITHUB_MIRROR}{rest}"))
    }

    pub fn is_private_ip(ip: std::net::IpAddr) -> bool {
        match ip {
            std::net::IpAddr::V4(v4) => {
                let o = v4.octets();
                v4.is_private()
                    || v4.is_loopback()
                    || v4.is_link_local()
                    || v4.is_broadcast()
                    || v4.is_documentation()
                    || v4.is_unspecified()
                    || v4.is_multicast()
                    // CGNAT 100.64.0.0/10
                    || (o[0] == 100 && (64..=127).contains(&o[1]))
                    // Reserved / benchmark 198.18.0.0/15, 0.0.0.0/8, 240.0.0.0/4
                    || o[0] == 0
                    || (o[0] == 198 && (o[1] == 18 || o[1] == 19))
                    || o[0] >= 240
            }
            std::net::IpAddr::V6(v6) => {
                if let Some(v4) = v6.to_ipv4_mapped() {
                    return Self::is_private_ip(std::net::IpAddr::V4(v4));
                }
                let segs = v6.segments();
                v6.is_loopback()
                    || v6.is_unspecified()
                    || v6.is_multicast()
                    // Unique local fc00::/7
                    || (segs[0] & 0xfe00) == 0xfc00
                    // Link-local fe80::/10
                    || (segs[0] & 0xffc0) == 0xfe80
            }
        }
    }

    fn strip_bracketed_host(host: &str) -> Option<&str> {
        let trimmed = host.trim();
        if trimmed.starts_with('[') || trimmed.ends_with(']') {
            trimmed.strip_prefix('[').and_then(|s| s.strip_suffix(']'))
        } else {
            Some(trimmed)
        }
    }

    pub fn is_private_host(host: &str) -> bool {
        let Some(trimmed) = Self::strip_bracketed_host(host) else {
            return true;
        };
        let h = trimmed.to_lowercase();
        if h.is_empty()
            || h == "localhost"
            || h.ends_with(".localhost")
            || h.ends_with(".local")
            || h.ends_with(".internal")
            || h == "metadata.google.internal"
        {
            return true;
        }
        if let Ok(ip) = h.parse::<std::net::IpAddr>() {
            return Self::is_private_ip(ip);
        }
        // Catch numeric-only IPv4 shorthands (e.g. 2130706433, 0x7f000001, 0177.0.0.1)
        h.starts_with("0x") || h.chars().all(|c| c.is_ascii_digit())
    }

    /// Static SSRF check (scheme + hostname/IP literal rules) without DNS lookup.
    pub fn is_private_url_static(raw_url: &str) -> bool {
        let Ok(parsed) = Url::parse(raw_url) else {
            return true;
        };
        if parsed.scheme() != "http" && parsed.scheme() != "https" {
            return true;
        }
        let Some(host) = parsed.host_str() else {
            return true;
        };
        Self::is_private_host(host)
    }

    pub fn is_loopback_or_metadata_ip(ip: std::net::IpAddr) -> bool {
        match ip {
            std::net::IpAddr::V4(v4) => {
                let o = v4.octets();
                v4.is_loopback()
                    || v4.is_link_local()
                    || v4.is_unspecified()
                    || v4.is_broadcast()
                    || v4.is_multicast()
                    || o[0] == 0
            }
            std::net::IpAddr::V6(v6) => {
                if let Some(v4) = v6.to_ipv4_mapped() {
                    return Self::is_loopback_or_metadata_ip(std::net::IpAddr::V4(v4));
                }
                let segs = v6.segments();
                v6.is_loopback()
                    || v6.is_unspecified()
                    || v6.is_multicast()
                    || (segs[0] & 0xffc0) == 0xfe80
            }
        }
    }

    /// Validates that `raw_url` uses `http`/`https`, is not statically private/local,
    /// and resolves via DNS exclusively to public IP addresses (fail-closed).
    /// Distinguishes genuine SSRF blocks from transient DNS errors and caches verified
    /// public hostnames for 60s to avoid Bionic `getaddrinfo` storms on Android TV.
    pub async fn check_public_url(raw_url: &str) -> Result<(), String> {
        let Ok(parsed) = Url::parse(raw_url) else {
            return Err("Blocked private/local URL".to_string());
        };
        if parsed.scheme() != "http" && parsed.scheme() != "https" {
            return Err("Blocked private/local URL".to_string());
        }
        let Some(host) = parsed.host_str() else {
            return Err("Blocked private/local URL".to_string());
        };
        if Self::is_private_host(host) {
            tracing::warn!("SSRF check blocked static private host={host}");
            return Err("Blocked private/local URL".to_string());
        }
        let Some(clean_host) = Self::strip_bracketed_host(host) else {
            return Err("Blocked private/local URL".to_string());
        };
        // Literal public IPs need no DNS lookup
        if clean_host.parse::<std::net::IpAddr>().is_ok() {
            return Ok(());
        }

        let cache_key = clean_host.to_ascii_lowercase();
        // Hardcoded public Edge gateway hosts are statically trusted; avoid redundant pre-flight
        // Bionic `getaddrinfo` lookups when Android `DnsManager` briefly flaps NetId.
        if BUILTIN_EDGE_HOSTS.contains(&cache_key.as_str()) {
            return Ok(());
        }
        let now = Instant::now();
        if let Ok(cache) = public_dns_cache().lock()
            && let Some(&ts) = cache.get(&cache_key)
            && now.saturating_duration_since(ts) < DNS_CACHE_TTL
        {
            return Ok(());
        }

        let port = parsed.port_or_known_default().unwrap_or(80);
        let mut last_dns_err = String::new();
        let mut resolved_addrs: Option<Vec<std::net::SocketAddr>> = None;
        let retry_delays_ms = [250u64, 650u64];
        for attempt in 0..3usize {
            match tokio::time::timeout(
                Duration::from_secs(4),
                tokio::net::lookup_host((clean_host, port)),
            )
            .await
            {
                Ok(Ok(addrs)) => {
                    resolved_addrs = Some(addrs.collect());
                    break;
                }
                Ok(Err(e)) => {
                    last_dns_err = e.to_string();
                }
                Err(_) => {
                    last_dns_err = "DNS timeout".to_string();
                }
            }
            if let Some(&delay_ms) = retry_delays_ms.get(attempt) {
                tokio::time::sleep(Duration::from_millis(delay_ms)).await;
            }
        }

        let Some(addrs) = resolved_addrs else {
            tracing::warn!("DNS lookup failed for host={clean_host}: {last_dns_err}");
            return Err(format!("DNS lookup failed: {last_dns_err}"));
        };
        if addrs.is_empty() {
            tracing::warn!("DNS lookup returned no addresses for host={clean_host}");
            return Err("DNS lookup returned no addresses".to_string());
        }
        for addr in &addrs {
            if Self::is_private_ip(addr.ip()) {
                tracing::warn!(
                    "SSRF check blocked host={clean_host} resolved to private ip={}",
                    addr.ip()
                );
                return Err("Blocked private/local URL".to_string());
            }
        }
        if let Ok(mut cache) = public_dns_cache().lock() {
            if cache.len() >= DNS_CACHE_MAX_ENTRIES {
                cache.retain(|_, ts| now.saturating_duration_since(*ts) < DNS_CACHE_TTL);
                if cache.len() >= DNS_CACHE_MAX_ENTRIES {
                    cache.clear();
                }
            }
            cache.insert(cache_key, now);
        }
        Ok(())
    }

    /// Checks static host rules AND DNS resolution (fail-closed) to block SSRF to loopback,
    /// link-local metadata (169.254.169.254), and RFC1918/ULA private ranges.
    pub async fn is_private_url_or_dns(raw_url: &str) -> bool {
        Self::check_public_url(raw_url).await.is_err()
    }

    pub fn is_candidate_url(&self, raw_url: &str, force: bool) -> bool {
        let cfg = self.get_config();
        if cfg.mode == "disabled" {
            return false;
        }
        let Ok(parsed) = Url::parse(raw_url) else {
            return false;
        };
        if parsed.scheme() != "http" && parsed.scheme() != "https" {
            return false;
        }
        let host = parsed.host_str().unwrap_or("").to_lowercase();
        if Self::is_private_host(&host) {
            return false;
        }
        // CDNVideoHub signs vkuser.net/okcdn.ru HLS URLs to caller IP (`srcIp`); remote Edge breaks playback with HTTP 400.
        if host == "cdnvideohub.com" || host.ends_with(".cdnvideohub.com") {
            return false;
        }
        for gw in &cfg.gateways {
            if raw_url.starts_with(&gw.url) {
                return false;
            }
        }
        if force {
            return true;
        }
        STATIC_ALLOWED_HOSTS
            .iter()
            .any(|allowed| host == *allowed || host.ends_with(&format!(".{allowed}")))
    }

    pub fn ordered_gateways(&self, target_url: &str, start_hint: Option<usize>) -> Vec<EdgeGatewayNode> {
        let cfg = self.get_config();
        let enabled: Vec<EdgeGatewayNode> =
            cfg.gateways.into_iter().filter(|g| g.enabled && !g.url.trim().is_empty()).collect();
        if enabled.is_empty() {
            return Vec::new();
        }
        let n = enabled.len();
        let start = start_hint.unwrap_or_else(|| {
            self.rr_counter.fetch_add(1, Ordering::Relaxed)
        }) % n;
        let now = now_unix();
        let prefer_non_workers = cfg.mode == "non_workers_first"
            || target_url.to_lowercase().contains(".workers.dev");
        let cd = self.cooldowns.lock().unwrap_or_else(|e| e.into_inner());

        let mut primary = Vec::new();
        let mut secondary = Vec::new();
        let mut cooling = Vec::new();
        for offset in 0..n {
            let g = enabled[(start + offset) % n].clone();
            let is_workers = g.url.to_lowercase().contains(".workers.dev");
            let until = cd.get(&g.id).copied().unwrap_or(0);
            if until <= now {
                if prefer_non_workers && is_workers {
                    secondary.push(g);
                } else {
                    primary.push(g);
                }
            } else {
                cooling.push(g);
            }
        }
        primary.extend(secondary);
        primary.extend(cooling);
        primary
    }

    pub fn mark_success(&self, node: &EdgeGatewayNode) {
        if let Ok(mut cd) = self.cooldowns.lock() {
            cd.remove(&node.id);
        }
        let _ = self.db.set_kv_setting("edge_last_used", &node.name);
    }

    pub fn mark_failed(&self, node: &EdgeGatewayNode) {
        if let Ok(mut cd) = self.cooldowns.lock() {
            cd.insert(node.id.clone(), now_unix() + COOLDOWN_SEC);
        }
    }

    pub fn build_proxy_url(
        gw_base: &str,
        target_url: &str,
        headers: Option<&HashMap<String, String>>,
        method: &str,
        with_cookies: bool,
    ) -> String {
        let base = gw_base.trim_end_matches('/');
        let mut params = vec![format!("url={}", url_encode(target_url))];
        if let Some(h) = headers
            && !h.is_empty()
            && let Ok(h_json) = serde_json::to_string(h)
        {
            params.push(format!("headers={}", url_encode(&h_json)));
        }
        if method.eq_ignore_ascii_case("POST") {
            params.push("method=POST".to_string());
        }
        if with_cookies {
            params.push("raw=1".to_string());
        }
        format!("{base}/proxy?{}", params.join("&"))
    }

    pub fn build_img_url(gw_base: &str, gateway_key: &str, raw_url: &str) -> String {
        let base = gw_base.trim_end_matches('/');
        format!(
            "{base}/img?k={}&url={}",
            url_encode(gateway_key),
            url_encode(raw_url)
        )
    }

    pub fn apply_template(template: &str, target_url: &str) -> Option<String> {
        let t = template.trim();
        if t.is_empty() || !t.starts_with("http") {
            return None;
        }
        let encoded = url_encode(target_url);
        if t.contains("{url}") {
            Some(t.replace("{url}", &encoded))
        } else if t.contains('?') {
            Some(format!("{t}&url={encoded}"))
        } else {
            Some(format!("{t}?url={encoded}"))
        }
    }

    pub fn active_proxy_template(&self) -> String {
        let cfg = self.get_config();
        match cfg.mode.as_str() {
            "disabled" => String::new(),
            "custom_proxy_template" => cfg.custom_proxy_template,
            _ => {
                let ordered = self.ordered_gateways("", Some(0));
                if let Some(gw) = ordered.first() {
                    let key = gw
                        .gateway_key
                        .as_deref()
                        .unwrap_or(&cfg.gateway_key);
                    format!(
                        "{}/proxy?k={}&url={{url}}",
                        gw.url.trim_end_matches('/'),
                        url_encode(key)
                    )
                } else {
                    String::new()
                }
            }
        }
    }

    pub async fn probe_gateways(&self, client: &reqwest::Client) -> Vec<ProbeResult> {
        let cfg = self.get_config();
        let mut futs = Vec::new();
        for gw in cfg.gateways {
            let c = client.clone();
            let cd = Arc::clone(&self.cooldowns);
            futs.push(async move {
                let health_url = format!("{}/health", gw.url.trim_end_matches('/'));
                let t0 = Instant::now();
                let res = tokio::time::timeout(
                    std::time::Duration::from_millis(5000),
                    c.get(&health_url).send(),
                )
                .await;
                let ms = t0.elapsed().as_millis() as u64;
                match res {
                    Ok(Ok(resp)) if resp.status().is_success() => {
                        let txt = resp.text().await.unwrap_or_default();
                        let ok = serde_json::from_str::<serde_json::Value>(&txt)
                            .ok()
                            .and_then(|v| v.get("ok").and_then(|b| b.as_bool()))
                            .unwrap_or(false);
                        if ok {
                            if let Ok(mut map) = cd.lock() {
                                map.remove(&gw.id);
                            }
                            ProbeResult {
                                name: gw.name,
                                url: gw.url,
                                ok: true,
                                latency_ms: ms,
                                error: None,
                            }
                        } else {
                            ProbeResult {
                                name: gw.name,
                                url: gw.url,
                                ok: false,
                                latency_ms: ms,
                                error: Some("Invalid JSON response".into()),
                            }
                        }
                    }
                    Ok(Ok(resp)) => ProbeResult {
                        name: gw.name,
                        url: gw.url,
                        ok: false,
                        latency_ms: ms,
                        error: Some(format!("HTTP {}", resp.status().as_u16())),
                    },
                    Ok(Err(e)) => ProbeResult {
                        name: gw.name,
                        url: gw.url,
                        ok: false,
                        latency_ms: ms,
                        error: Some(e.to_string().chars().take(60).collect()),
                    },
                    Err(_) => ProbeResult {
                        name: gw.name,
                        url: gw.url,
                        ok: false,
                        latency_ms: ms,
                        error: Some("timeout".into()),
                    },
                }
            });
        }
        futures::future::join_all(futs).await
    }
}

pub fn hash_str(s: &str) -> usize {
    let mut h: i32 = 0;
    for b in s.bytes() {
        h = h.wrapping_mul(31).wrapping_add(b as i32);
    }
    h.unsigned_abs() as usize
}

pub fn url_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 16);
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push('%');
            out.push_str(&format!("{b:02X}"));
        }
    }
    out
}

#[cfg(test)]
#[expect(clippy::unwrap_used, reason = "unit test assertions")]
mod tests {
    use super::*;

    #[test]
    fn edge_cooldown_and_non_workers_first() {
        let db = Database::open_memory().unwrap();
        let mgr = EdgeProxyManager::new(db);
        let order = mgr.ordered_gateways("https://sergplayer-catalog.alconet.workers.dev/a", Some(0));
        assert!(!order.is_empty());
        assert!(
            !order[0].url.contains(".workers.dev"),
            "non-workers gateway must come first for workers.dev targets"
        );
        let first_id = order[0].id.clone();
        mgr.mark_failed(&order[0]);
        let order2 = mgr.ordered_gateways("https://sergplayer-catalog.alconet.workers.dev/a", Some(0));
        assert_ne!(order2[0].id, first_id, "cooled-down gateway must move to end");
    }

    #[test]
    fn catalog_mirror_rewrite() {
        let m = EdgeProxyManager::catalog_mirror_url(
            "https://sergplayer-catalog.alconet.workers.dev/img/123.jpg",
        );
        assert_eq!(
            m.as_deref(),
            Some("https://raw.githubusercontent.com/serg-2005/sergPlayer/catalog-mirror/img/123.jpg")
        );
    }

    #[test]
    fn ssrf_private_host_blocks_metadata_and_ipv6_mapped() {
        assert!(EdgeProxyManager::is_private_host("169.254.169.254"));
        assert!(EdgeProxyManager::is_private_host("0.0.0.0"));
        assert!(EdgeProxyManager::is_private_host("100.64.0.1"));
        assert!(EdgeProxyManager::is_private_host("[::ffff:127.0.0.1]"));
        assert!(EdgeProxyManager::is_private_host("[::ffff:169.254.169.254]"));
        assert!(EdgeProxyManager::is_private_host("[fc00::1]"));
        assert!(EdgeProxyManager::is_private_host("[fe80::1]"));
        assert!(EdgeProxyManager::is_private_host("2130706433"));
        assert!(!EdgeProxyManager::is_private_host("rutor.info"));
        assert!(!EdgeProxyManager::is_private_host("1.1.1.1"));
    }
}
