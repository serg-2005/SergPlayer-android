use crate::edge_proxy::{EdgeProxyManager, hash_str, url_encode};
use crate::mirrors::MirrorManager;
use encoding_rs::Encoding;
use reqwest::header::{HeaderMap, HeaderName, HeaderValue};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

const DEFAULT_UA: &str =
    "Mozilla/5.0 (Linux; Android 9; TV Box) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
const MAX_POSTER_CACHE_BYTES: u64 = 40 * 1024 * 1024;
const MAX_RESPONSE_BYTES: usize = 12 * 1024 * 1024;

#[derive(Clone)]
pub struct NetClient {
    base_client: reqwest::Client,
    no_redirect_base_client: reqwest::Client,
    proxy_cache: Arc<Mutex<(String, reqwest::Client)>>,
    no_redirect_proxy_cache: Arc<Mutex<(String, reqwest::Client)>>,
    edge: EdgeProxyManager,
    mirrors: MirrorManager,
    poster_dir: PathBuf,
    timeout_sec: Arc<AtomicU64>,
}

pub struct RawFetchResponse {
    pub status: u16,
    pub headers: HashMap<String, String>,
    pub set_cookie: Vec<String>,
    pub body: Vec<u8>,
    pub url: String,
}

#[derive(Debug, Clone, Default)]
pub struct HttpFetchOptions {
    pub method: String,
    pub headers: HashMap<String, String>,
    pub body: Option<String>,
    pub timeout_ms: Option<u64>,
    pub with_cookies: bool,
    pub force_edge: bool,
    pub skip_mirrors: bool,
    pub max_bytes: Option<usize>,
    pub charset: Option<String>,
    /// Block SSRF targets (loopback, metadata 169.254.169.254, private LAN unless explicitly whitelisted).
    pub block_private: bool,
}

impl NetClient {
    pub fn new(edge: EdgeProxyManager, mirrors: MirrorManager, cache_dir: &Path) -> Self {
        seedpipe_engine::install_crypto_provider();
        let poster_dir = cache_dir.join("posters");
        std::fs::create_dir_all(&poster_dir).ok();
        let base_client = build_client(None, 25).unwrap_or_else(|e| {
            tracing::error!("build base http client failed: {e}");
            reqwest::Client::new()
        });
        let no_redirect_base_client =
            build_client_with_redirect(None, 25, reqwest::redirect::Policy::none()).unwrap_or_else(|e| {
                tracing::error!("build no-redirect http client failed: {e}");
                base_client.clone()
            });
        let init_proxy = edge.get_config().http_socks_proxy;
        let active_client = if init_proxy.is_empty() {
            base_client.clone()
        } else {
            build_client(Some(&init_proxy), 25).unwrap_or_else(|_| base_client.clone())
        };
        let active_nr_client = if init_proxy.is_empty() {
            no_redirect_base_client.clone()
        } else {
            build_client_with_redirect(Some(&init_proxy), 25, reqwest::redirect::Policy::none())
                .unwrap_or_else(|_| no_redirect_base_client.clone())
        };
        Self {
            base_client,
            no_redirect_base_client,
            proxy_cache: Arc::new(Mutex::new((init_proxy.clone(), active_client))),
            no_redirect_proxy_cache: Arc::new(Mutex::new((init_proxy, active_nr_client))),
            edge,
            mirrors,
            poster_dir,
            timeout_sec: Arc::new(AtomicU64::new(20)),
        }
    }

    pub fn set_timeout_sec(&self, sec: u64) {
        self.timeout_sec.store(sec.clamp(5, 90), Ordering::Relaxed);
    }

    pub fn client(&self) -> reqwest::Client {
        let desired = self.edge.get_config().http_socks_proxy;
        let mut guard = self.proxy_cache.lock().unwrap_or_else(|e| e.into_inner());
        if guard.0 != desired {
            guard.0 = desired.clone();
            guard.1 = if desired.trim().is_empty() {
                self.base_client.clone()
            } else {
                build_client(Some(desired.trim()), 25).unwrap_or_else(|_| self.base_client.clone())
            };
        }
        guard.1.clone()
    }

    pub(crate) fn no_redirect_client(&self) -> reqwest::Client {
        let desired = self.edge.get_config().http_socks_proxy;
        let mut guard = self
            .no_redirect_proxy_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if guard.0 != desired {
            guard.0 = desired.clone();
            guard.1 = if desired.trim().is_empty() {
                self.no_redirect_base_client.clone()
            } else {
                build_client_with_redirect(
                    Some(desired.trim()),
                    25,
                    reqwest::redirect::Policy::none(),
                )
                .unwrap_or_else(|_| self.no_redirect_base_client.clone())
            };
        }
        guard.1.clone()
    }

    pub fn plain_client(&self) -> reqwest::Client {
        self.base_client.clone()
    }

    async fn check_public_target(&self, url: &str) -> Result<(), String> {
        let has_proxy = !self.edge.get_config().http_socks_proxy.trim().is_empty();
        if has_proxy {
            if EdgeProxyManager::is_private_url_static(url) {
                return Err("Blocked private/local URL".to_string());
            }
            return Ok(());
        }
        EdgeProxyManager::check_public_url(url).await
    }

    pub async fn fetch_text(&self, raw_url: &str, opts: HttpFetchOptions) -> Result<String, String> {
        let (bytes, ct) = self.fetch_bytes_with_ct(raw_url, &opts).await?;
        Ok(decode_bytes_smart(&bytes, opts.charset.as_deref(), ct.as_deref()))
    }

    pub async fn fetch_bytes_raw(&self, raw_url: &str, opts: &HttpFetchOptions) -> Result<Vec<u8>, String> {
        self.fetch_bytes(raw_url, opts).await
    }

    /// Streams an HTTP download directly to a file on disk without buffering the full body in RAM
    /// (critical for 35+ MB `.xml.gz` EPG feeds on 1 GB RAM Android TV boxes).
    /// Validates initial URL and every redirect hop against SSRF rules.
    // NOT cancel-safe: cancels mid-stream; partial file may remain until overwritten.
    pub async fn download_to_file(
        &self,
        url: &str,
        dest: &std::path::Path,
        timeout_ms: u64,
        max_bytes: usize,
    ) -> Result<usize, String> {
        use futures::StreamExt;
        use tokio::io::AsyncWriteExt;

        let client = self.no_redirect_client();
        let mut cur_url = url.to_string();
        let mut final_resp = None;

        for _hop in 0..8usize {
            self.check_public_target(&cur_url).await?;
            let resp = client
                .get(&cur_url)
                .header(reqwest::header::USER_AGENT, DEFAULT_UA)
                .timeout(Duration::from_millis(timeout_ms))
                .send()
                .await
                .map_err(|e| if e.is_timeout() { "timeout".to_string() } else { e.to_string() })?;
            let status = resp.status();
            if matches!(status.as_u16(), 301 | 302 | 303 | 307 | 308)
                && let Some(loc) = resp.headers().get(reqwest::header::LOCATION).and_then(|v| v.to_str().ok())
            {
                cur_url = if let Ok(base) = reqwest::Url::parse(resp.url().as_str()) {
                    base.join(loc).map(|u| u.to_string()).unwrap_or_else(|_| loc.to_string())
                } else {
                    loc.to_string()
                };
                continue;
            }
            if !status.is_success() {
                return Err(format!("HTTP {}", status.as_u16()));
            }
            final_resp = Some(resp);
            break;
        }
        let resp = final_resp.ok_or_else(|| "Too many redirects".to_string())?;

        if let Some(parent) = dest.parent() {
            let _ = tokio::fs::create_dir_all(parent).await;
        }
        let mut file = tokio::fs::File::create(dest)
            .await
            .map_err(|e| format!("create tmp: {e}"))?;
        let mut total = 0usize;
        let mut stream = resp.bytes_stream();
        while let Some(chunk_res) = stream.next().await {
            let chunk = match chunk_res {
                Ok(c) => c,
                Err(e) => {
                    drop(file);
                    let _ = tokio::fs::remove_file(dest).await;
                    return Err(format!("read stream: {e}"));
                }
            };
            total = match total.checked_add(chunk.len()) {
                Some(t) if t <= max_bytes => t,
                _ => {
                    drop(file);
                    let _ = tokio::fs::remove_file(dest).await;
                    return Err("Response too large".to_string());
                }
            };
            if let Err(e) = file.write_all(&chunk).await {
                drop(file);
                let _ = tokio::fs::remove_file(dest).await;
                return Err(format!("write tmp: {e}"));
            }
        }
        if let Err(e) = file.flush().await {
            drop(file);
            let _ = tokio::fs::remove_file(dest).await;
            return Err(format!("flush tmp: {e}"));
        }
        Ok(total)
    }

    /// Raw fetch returning HTTP status, headers, Set-Cookie list, final URL and raw bytes
    /// (matches webOS loopback proxy JSON envelope used by `cookies: true` parsers like NNM-Club,
    /// Filmix auth/POST, and Rutor `.torrent` binary downloads, as well as global `fetch()`).
    pub async fn fetch_raw_envelope(&self, raw_url: &str, opts: &HttpFetchOptions) -> Result<RawFetchResponse, String> {
        if opts.block_private && EdgeProxyManager::is_private_url_static(raw_url) {
            return Err("Blocked private/local URL".to_string());
        }
        let (candidates, mirror_edge_policy) = if opts.skip_mirrors {
            (vec![raw_url.to_string()], "inherit".to_string())
        } else {
            self.mirrors.expand_candidates(raw_url)
        };
        let edge_cfg = self.edge.get_config();
        let raw_force_edge = opts.force_edge || mirror_edge_policy == "force_on";
        let disable_edge_policy = mirror_edge_policy == "force_off" && !opts.force_edge;
        let primary_target = candidates.first().map(|s| s.as_str()).unwrap_or(raw_url);
        let force_edge_policy = raw_force_edge && self.edge.is_candidate_url(primary_target, true);
        let default_timeout_ms = self.timeout_sec.load(Ordering::Relaxed).saturating_mul(1000);
        let timeout_ms = opts.timeout_ms.unwrap_or(default_timeout_ms).clamp(2000, 90_000);
        let max_bytes = opts.max_bytes.unwrap_or(MAX_RESPONSE_BYTES);
        let method = if opts.method.is_empty() { "GET" } else { opts.method.as_str() };
        let mut last_err = String::from("Network request failed");

        // 1) Custom proxy template if configured — NEVER route auth headers, cookies, POST bodies, or API keys!
        if edge_cfg.mode == "custom_proxy_template"
            && !disable_edge_policy
            && !has_sensitive_auth(primary_target, method, &opts.headers, opts.body.as_deref(), opts.with_cookies)
            && let Some(primary) = candidates.first()
            && let Some(proxied) = EdgeProxyManager::apply_template(&edge_cfg.custom_proxy_template, primary)
        {
            match self
                .do_single_fetch_raw(&proxied, method, &opts.headers, opts.body.as_deref(), timeout_ms, max_bytes, None, opts.with_cookies, opts.block_private)
                .await
            {
                Ok(r) => return Ok(r),
                Err(e) => last_err = e,
            }
        }

        // 2) Direct / mirror candidates (with redirect Set-Cookie accumulation when with_cookies)
        if !force_edge_policy {
            for cand in &candidates {
                let per_try_ms = if candidates.len() > 1 || self.edge.is_candidate_url(cand, false) {
                    timeout_ms.min(8000)
                } else {
                    timeout_ms
                };
                match self
                    .do_single_fetch_raw(cand, method, &opts.headers, opts.body.as_deref(), per_try_ms, max_bytes, None, opts.with_cookies, opts.block_private)
                    .await
                {
                    Ok(r) => return Ok(r),
                    Err(e) => last_err = e,
                }
            }
        }

        // 3) Edge Gateway cascade (send ONLY gateway key + Content-Type to gateway host; unwrap raw=1 JSON envelope!)
        if !disable_edge_policy
            && let Some(target) = candidates.first()
            && self.edge.is_candidate_url(target, force_edge_policy)
        {
            let ordered = self.edge.ordered_gateways(target, None);
            let mut gw_headers = HashMap::new();
            if method.eq_ignore_ascii_case("POST") {
                for (k, v) in &opts.headers {
                    if k.eq_ignore_ascii_case("content-type") {
                        gw_headers.insert("Content-Type".to_string(), v.clone());
                    }
                }
            }
            let mut all_dns_failed = !ordered.is_empty();
            for (i, gw) in ordered.iter().enumerate() {
                let gw_url = EdgeProxyManager::build_proxy_url(
                    &gw.url,
                    target,
                    if opts.headers.is_empty() { None } else { Some(&opts.headers) },
                    method,
                    true,
                );
                let gw_key = gw.gateway_key.as_deref().unwrap_or(&edge_cfg.gateway_key);
                let hop_ms = if i + 1 == ordered.len() { 10_000 } else { 4800 };
                match self
                    .do_single_fetch_raw(&gw_url, method, &gw_headers, opts.body.as_deref(), hop_ms, max_bytes, Some(gw_key), false, true)
                    .await
                {
                    Ok(r) => {
                        self.edge.mark_success(gw);
                        return Ok(unwrap_edge_raw_envelope(r, target));
                    }
                    Err(e) => {
                        if is_transient_dns_error(&e) {
                            // Local Android DnsManager/NetId flap: do not put healthy gateways into 5-min cooldown.
                            tokio::time::sleep(Duration::from_millis(550)).await;
                        } else {
                            all_dns_failed = false;
                            self.edge.mark_failed(gw);
                        }
                        last_err = format!("Edge {}: {e}", gw.name);
                    }
                }
            }
            if all_dns_failed {
                tokio::time::sleep(Duration::from_millis(900)).await;
                for gw in ordered.iter().take(2) {
                    let gw_url = EdgeProxyManager::build_proxy_url(
                        &gw.url,
                        target,
                        if opts.headers.is_empty() { None } else { Some(&opts.headers) },
                        method,
                        true,
                    );
                    let gw_key = gw.gateway_key.as_deref().unwrap_or(&edge_cfg.gateway_key);
                    if let Ok(r) = self
                        .do_single_fetch_raw(&gw_url, method, &gw_headers, opts.body.as_deref(), 8000, max_bytes, Some(gw_key), false, true)
                        .await
                    {
                        self.edge.mark_success(gw);
                        return Ok(unwrap_edge_raw_envelope(r, target));
                    }
                }
            }
        }
        Err(last_err)
    }

    async fn fetch_bytes(&self, raw_url: &str, opts: &HttpFetchOptions) -> Result<Vec<u8>, String> {
        let (bytes, _) = self.fetch_bytes_with_ct(raw_url, opts).await?;
        Ok(bytes)
    }

    async fn fetch_bytes_with_ct(&self, raw_url: &str, opts: &HttpFetchOptions) -> Result<(Vec<u8>, Option<String>), String> {
        if opts.block_private && EdgeProxyManager::is_private_url_static(raw_url) {
            return Err("Blocked private/local URL".to_string());
        }
        let (candidates, mirror_edge_policy) = if opts.skip_mirrors {
            (vec![raw_url.to_string()], "inherit".to_string())
        } else {
            self.mirrors.expand_candidates(raw_url)
        };

        let edge_cfg = self.edge.get_config();
        let raw_force_edge = opts.force_edge || mirror_edge_policy == "force_on";
        let disable_edge_policy = mirror_edge_policy == "force_off" && !opts.force_edge;
        let primary_target = candidates.first().map(|s| s.as_str()).unwrap_or(raw_url);
        let force_edge_policy = raw_force_edge && self.edge.is_candidate_url(primary_target, true);
        let default_timeout_ms = self.timeout_sec.load(Ordering::Relaxed).saturating_mul(1000);
        let timeout_ms = opts.timeout_ms.unwrap_or(default_timeout_ms).clamp(2000, 90_000);
        let max_bytes = opts.max_bytes.unwrap_or(MAX_RESPONSE_BYTES);
        let method = if opts.method.is_empty() {
            "GET"
        } else {
            opts.method.as_str()
        };

        let mut last_err = String::from("Network request failed");

        // 1) Try custom proxy template directly if user selected that mode — NEVER route auth/POST/cookies/keys!
        if edge_cfg.mode == "custom_proxy_template"
            && !disable_edge_policy
            && !has_sensitive_auth(primary_target, method, &opts.headers, opts.body.as_deref(), opts.with_cookies)
            && let Some(primary) = candidates.first()
            && let Some(proxied) = EdgeProxyManager::apply_template(&edge_cfg.custom_proxy_template, primary)
        {
            match self.do_single_fetch(&proxied, method, &opts.headers, opts.body.as_deref(), timeout_ms, max_bytes, None, opts.block_private).await {
                Ok(b) => return Ok(b),
                Err(e) => last_err = e,
            }
        }

        // 2) Try mirror candidates directly (unless edge is explicitly forced on for this source)
        if !force_edge_policy {
            for cand in &candidates {
                let per_try_ms = if candidates.len() > 1 || self.edge.is_candidate_url(cand, false) {
                    timeout_ms.min(8000)
                } else {
                    timeout_ms
                };
                match self
                    .do_single_fetch(cand, method, &opts.headers, opts.body.as_deref(), per_try_ms, max_bytes, None, opts.block_private)
                    .await
                {
                    Ok(b) => return Ok(b),
                    Err(e) => {
                        // Also fail over catalog primary -> GitHub catalog mirror immediately
                        if let Some(gh) = EdgeProxyManager::catalog_mirror_url(cand)
                            && let Ok(b) = self
                                .do_single_fetch(&gh, method, &opts.headers, opts.body.as_deref(), per_try_ms.max(12_000), max_bytes, None, opts.block_private)
                                .await
                        {
                            return Ok(b);
                        }
                        last_err = e;
                    }
                }
            }
        }

        // 3) Edge Gateway cascade failover (only send gateway key + Content-Type to gateway host!)
        if !disable_edge_policy
            && let Some(target) = candidates.first()
            && self.edge.is_candidate_url(target, force_edge_policy)
        {
            let ordered = self.edge.ordered_gateways(target, None);
            let mut gw_headers = HashMap::new();
            if method.eq_ignore_ascii_case("POST") {
                for (k, v) in &opts.headers {
                    if k.eq_ignore_ascii_case("content-type") {
                        gw_headers.insert("Content-Type".to_string(), v.clone());
                    }
                }
            }
            let mut all_dns_failed = !ordered.is_empty();
            for (i, gw) in ordered.iter().enumerate() {
                let gw_url = EdgeProxyManager::build_proxy_url(
                    &gw.url,
                    target,
                    if opts.headers.is_empty() { None } else { Some(&opts.headers) },
                    method,
                    opts.with_cookies,
                );
                let gw_key = gw
                    .gateway_key
                    .as_deref()
                    .unwrap_or(&edge_cfg.gateway_key);
                let hop_ms = if i + 1 == ordered.len() { 10_000 } else { 4800 };
                match self
                    .do_single_fetch(
                        &gw_url,
                        method,
                        &gw_headers,
                        opts.body.as_deref(),
                        hop_ms,
                        max_bytes,
                        Some(gw_key),
                        true,
                    )
                    .await
                {
                    Ok(b) => {
                        self.edge.mark_success(gw);
                        return Ok(b);
                    }
                    Err(e) => {
                        if is_transient_dns_error(&e) {
                            // Local Android DnsManager/NetId flap: do not put healthy gateways into 5-min cooldown.
                            tokio::time::sleep(Duration::from_millis(550)).await;
                        } else {
                            all_dns_failed = false;
                            self.edge.mark_failed(gw);
                        }
                        last_err = format!("Edge {}: {e}", gw.name);
                    }
                }
            }
            if all_dns_failed {
                tokio::time::sleep(Duration::from_millis(900)).await;
                for gw in ordered.iter().take(2) {
                    let gw_url = EdgeProxyManager::build_proxy_url(
                        &gw.url,
                        target,
                        if opts.headers.is_empty() { None } else { Some(&opts.headers) },
                        method,
                        opts.with_cookies,
                    );
                    let gw_key = gw.gateway_key.as_deref().unwrap_or(&edge_cfg.gateway_key);
                    if let Ok(b) = self
                        .do_single_fetch(
                            &gw_url,
                            method,
                            &gw_headers,
                            opts.body.as_deref(),
                            8000,
                            max_bytes,
                            Some(gw_key),
                            true,
                        )
                        .await
                    {
                        self.edge.mark_success(gw);
                        return Ok(b);
                    }
                }
            }
        }

        Err(last_err)
    }

    #[expect(clippy::too_many_arguments, reason = "internal HTTP transport helper; refactored in Stage 3")]
    async fn do_single_fetch(
        &self,
        url: &str,
        method: &str,
        headers: &HashMap<String, String>,
        body: Option<&str>,
        timeout_ms: u64,
        max_bytes: usize,
        gateway_key: Option<&str>,
        block_private: bool,
    ) -> Result<(Vec<u8>, Option<String>), String> {
        if block_private {
            self.check_public_target(url).await?;
        }
        let client = self.no_redirect_client();
        let origin_host = reqwest::Url::parse(url)
            .ok()
            .and_then(|u| u.host_str().map(|s| s.to_lowercase()));
        let mut cur_url = url.to_string();
        let mut cur_method = method.to_string();
        let mut cur_body = body.map(|s| s.to_string());
        let mut crossed_origin = false;

        for hop in 0..8usize {
            let mut hmap = HeaderMap::new();
            hmap.insert(
                reqwest::header::USER_AGENT,
                HeaderValue::from_static(DEFAULT_UA),
            );
            for (k, v) in headers {
                if hop > 0 && k.eq_ignore_ascii_case("content-type") && !cur_method.eq_ignore_ascii_case("POST") {
                    continue;
                }
                if crossed_origin
                    && (k.eq_ignore_ascii_case("authorization")
                        || k.eq_ignore_ascii_case("cookie")
                        || k.eq_ignore_ascii_case("proxy-authorization")
                        || k.eq_ignore_ascii_case("dle-api-token"))
                {
                    continue;
                }
                if let (Ok(name), Ok(val)) = (
                    HeaderName::from_bytes(k.as_bytes()),
                    HeaderValue::from_str(v),
                ) {
                    hmap.insert(name, val);
                }
            }
            if !crossed_origin
                && let Some(gk) = gateway_key
                && let Ok(val) = HeaderValue::from_str(gk)
            {
                hmap.insert(HeaderName::from_static("x-sp-gateway-key"), val);
            }

            let mut req = if cur_method.eq_ignore_ascii_case("POST") {
                let mut r = client.post(&cur_url).headers(hmap);
                if let Some(ref b) = cur_body {
                    r = r.body(b.clone());
                }
                r
            } else if cur_method.eq_ignore_ascii_case("HEAD") {
                client.head(&cur_url).headers(hmap)
            } else {
                client.get(&cur_url).headers(hmap)
            };
            req = req.timeout(Duration::from_millis(timeout_ms));

            let resp = req.send().await.map_err(|e| {
                if e.is_timeout() {
                    "timeout".to_string()
                } else {
                    e.to_string()
                }
            })?;
            let status = resp.status();
            if matches!(status.as_u16(), 301 | 302 | 303 | 307 | 308)
                && let Some(loc) = resp.headers().get(reqwest::header::LOCATION).and_then(|v| v.to_str().ok())
            {
                let next_url = if let Ok(base) = reqwest::Url::parse(resp.url().as_str()) {
                    base.join(loc).map(|u| u.to_string()).unwrap_or_else(|_| loc.to_string())
                } else {
                    loc.to_string()
                };
                if block_private {
                    self.check_public_target(&next_url).await?;
                }
                let next_host = reqwest::Url::parse(&next_url)
                    .ok()
                    .and_then(|u| u.host_str().map(|s| s.to_lowercase()));
                if next_host != origin_host {
                    crossed_origin = true;
                }
                cur_url = next_url;
                if matches!(status.as_u16(), 301..=303) {
                    cur_method = "GET".to_string();
                    cur_body = None;
                }
                continue;
            }

            let content_type = resp
                .headers()
                .get(reqwest::header::CONTENT_TYPE)
                .and_then(|v| v.to_str().ok())
                .map(|s| s.to_string());
            if !status.is_success() {
                return Err(format!("HTTP {}", status.as_u16()));
            }
            let bytes = read_response_limited(resp, max_bytes).await?;
            return Ok((bytes, content_type));
        }
        Err("Too many redirects".to_string())
    }

    #[expect(clippy::too_many_arguments, reason = "internal raw HTTP transport helper; refactored in Stage 3")]
    async fn do_single_fetch_raw(
        &self,
        url: &str,
        method: &str,
        headers: &HashMap<String, String>,
        body: Option<&str>,
        timeout_ms: u64,
        max_bytes: usize,
        gateway_key: Option<&str>,
        collect_redirect_cookies: bool,
        block_private: bool,
    ) -> Result<RawFetchResponse, String> {
        if block_private {
            self.check_public_target(url).await?;
        }
        // Always use Policy::none() so every redirect hop is SSRF-checked and strips cross-host auth
        let client = self.no_redirect_client();

        let origin_host = reqwest::Url::parse(url)
            .ok()
            .and_then(|u| u.host_str().map(|s| s.to_lowercase()));
        let mut cur_url = url.to_string();
        let mut cur_method = method.to_string();
        let mut cur_body = body.map(|s| s.to_string());
        let mut all_set_cookies: Vec<String> = Vec::new();
        let mut crossed_origin = false;
        let max_hops = 6usize;

        for hop in 0..max_hops {
            let mut hmap = HeaderMap::new();
            hmap.insert(
                reqwest::header::USER_AGENT,
                HeaderValue::from_static(DEFAULT_UA),
            );
            for (k, v) in headers {
                if hop > 0 && k.eq_ignore_ascii_case("content-type") && !cur_method.eq_ignore_ascii_case("POST") {
                    continue;
                }
                if crossed_origin
                    && (k.eq_ignore_ascii_case("authorization")
                        || k.eq_ignore_ascii_case("cookie")
                        || k.eq_ignore_ascii_case("proxy-authorization")
                        || k.eq_ignore_ascii_case("dle-api-token"))
                {
                    continue;
                }
                if let (Ok(name), Ok(val)) = (
                    HeaderName::from_bytes(k.as_bytes()),
                    HeaderValue::from_str(v),
                ) {
                    hmap.insert(name, val);
                }
            }
            // Merge any newly acquired cookies from previous 302 hops into Cookie header (same-host only)
            if collect_redirect_cookies && !crossed_origin && !all_set_cookies.is_empty() {
                let mut pairs: Vec<String> = Vec::new();
                if let Some(existing) = hmap.get(reqwest::header::COOKIE).and_then(|v| v.to_str().ok()) {
                    for part in existing.split(';') {
                        let p = part.trim();
                        if !p.is_empty() {
                            pairs.push(p.to_string());
                        }
                    }
                }
                for sc in &all_set_cookies {
                    if let Some(kv) = sc.split(';').next() {
                        let kv = kv.trim();
                        if !kv.is_empty() {
                            pairs.push(kv.to_string());
                        }
                    }
                }
                if let Ok(val) = HeaderValue::from_str(&pairs.join("; ")) {
                    hmap.insert(reqwest::header::COOKIE, val);
                }
            }
            if !crossed_origin
                && let Some(gk) = gateway_key
                && let Ok(val) = HeaderValue::from_str(gk)
            {
                hmap.insert(HeaderName::from_static("x-sp-gateway-key"), val);
            }

            let mut req = if cur_method.eq_ignore_ascii_case("POST") {
                let mut r = client.post(&cur_url).headers(hmap);
                if let Some(ref b) = cur_body {
                    r = r.body(b.clone());
                }
                r
            } else if cur_method.eq_ignore_ascii_case("HEAD") {
                client.head(&cur_url).headers(hmap)
            } else {
                client.get(&cur_url).headers(hmap)
            };
            req = req.timeout(Duration::from_millis(timeout_ms));

            let resp = req.send().await.map_err(|e| {
                if e.is_timeout() { "timeout".to_string() } else { e.to_string() }
            })?;
            let status = resp.status().as_u16();
            let final_url = resp.url().to_string();
            let mut resp_headers = HashMap::new();
            for (k, v) in resp.headers() {
                let key = k.as_str().to_lowercase();
                if let Ok(s) = v.to_str() {
                    if key == "set-cookie" {
                        all_set_cookies.push(s.to_string());
                    } else {
                        resp_headers.insert(key, s.to_string());
                    }
                }
            }

            if matches!(status, 301 | 302 | 303 | 307 | 308)
                && hop + 1 < max_hops
                && let Some(loc) = resp_headers.get("location")
            {
                let next_url = if let Ok(base) = reqwest::Url::parse(&final_url) {
                    base.join(loc).map(|u| u.to_string()).unwrap_or_else(|_| loc.clone())
                } else {
                    loc.clone()
                };
                if block_private {
                    self.check_public_target(&next_url).await?;
                }
                let next_host = reqwest::Url::parse(&next_url)
                    .ok()
                    .and_then(|u| u.host_str().map(|s| s.to_lowercase()));
                if next_host != origin_host {
                    crossed_origin = true;
                }
                cur_url = next_url;
                if matches!(status, 301..=303) {
                    cur_method = "GET".to_string();
                    cur_body = None;
                }
                continue;
            }

            let bytes = read_response_limited(resp, max_bytes).await?;
            return Ok(RawFetchResponse {
                status,
                headers: resp_headers,
                set_cookie: all_set_cookies,
                body: bytes,
                url: final_url,
            });
        }
        Err("Too many redirects".to_string())
    }

    // cancel-safe: reads/writes cached poster via tokio::fs; cancellation leaves no corrupted cache.
    pub async fn fetch_image_cached(&self, raw_url: &str) -> Result<Vec<u8>, String> {
        let mut trimmed = raw_url.trim().to_string();
        if trimmed.starts_with("//") {
            trimmed = format!("https:{trimmed}");
        }
        if trimmed.is_empty() || !(trimmed.starts_with("http://") || trimmed.starts_with("https://")) {
            return Err("Invalid image URL".into());
        }
        if EdgeProxyManager::is_private_url_static(&trimmed) {
            return Err("Blocked private/local image URL".into());
        }
        let cache_key = format!("{:016x}", hash64(&trimmed));
        let path = self.poster_dir.join(cache_key);
        if let Ok(bytes) = tokio::fs::read(&path).await
            && is_valid_image_bytes(&bytes)
        {
            return Ok(bytes);
        }

        let mut base_headers = HashMap::new();
        base_headers.insert(
            "Accept".to_string(),
            "image/avif,image/webp,image/apng,image/*,*/*;q=0.8".to_string(),
        );
        let opts = HttpFetchOptions {
            timeout_ms: Some(8000),
            max_bytes: Some(4 * 1024 * 1024),
            headers: base_headers.clone(),
            ..Default::default()
        };

        let (mut candidates, _) = self.mirrors.expand_candidates(&trimmed);
        // Also try scheme flip (http:// <-> https://) for Russian image hosts (lostpic, fastpic, imageban)
        if let Some(rest) = trimmed.strip_prefix("http://") {
            let alt = format!("https://{rest}");
            if !candidates.contains(&alt) {
                candidates.push(alt);
            }
        } else if let Some(rest) = trimmed.strip_prefix("https://") {
            let alt = format!("http://{rest}");
            if !candidates.contains(&alt) {
                candidates.push(alt);
            }
        }

        let mut fetched: Result<Vec<u8>, String> = Err("No image candidates".into());
        for cand in &candidates {
            match self.fetch_bytes_direct_img(cand, &opts).await {
                Ok(b) if is_valid_image_bytes(&b) => {
                    fetched = Ok(b);
                    break;
                }
                Ok(_) => fetched = Err("Not an image".into()),
                Err(e) => fetched = Err(e),
            }
        }
        // Retry primary candidate once with own-origin Referer (passes hotlink checks on fastpic/imageban)
        if fetched.is_err()
            && let Ok(parsed) = reqwest::Url::parse(&trimmed)
            && let Some(host) = parsed.host_str()
        {
            let mut ref_opts = opts.clone();
            ref_opts.headers.insert(
                "Referer".to_string(),
                format!("{}://{host}/", parsed.scheme()),
            );
            if let Ok(b) = self.fetch_bytes_direct_img(&trimmed, &ref_opts).await
                && is_valid_image_bytes(&b)
            {
                fetched = Ok(b);
            }
        }
        if fetched.is_err()
            && let Some(gh) = EdgeProxyManager::catalog_mirror_url(&trimmed)
            && let Ok(b) = self.fetch_bytes_direct_img(&gh, &opts).await
            && is_valid_image_bytes(&b)
        {
            fetched = Ok(b);
        }
        if fetched.is_err() && self.edge.get_config().mode != "disabled" {
            let cfg = self.edge.get_config();
            let ordered = self.edge.ordered_gateways(&trimmed, Some(hash_str(&trimmed)));
            for gw in ordered.iter().take(3) {
                let gw_key = gw.gateway_key.as_deref().unwrap_or(&cfg.gateway_key);
                let img_url = EdgeProxyManager::build_img_url(&gw.url, gw_key, &trimmed);
                if let Ok(b) = self.fetch_bytes_direct_img(&img_url, &opts).await
                    && is_valid_image_bytes(&b)
                {
                    self.edge.mark_success(gw);
                    fetched = Ok(b);
                    break;
                } else {
                    self.edge.mark_failed(gw);
                }
            }
        }

        let bytes = fetched?;
        if is_valid_image_bytes(&bytes) {
            let _ = tokio::fs::write(&path, &bytes).await;
            self.prune_poster_cache_if_needed().await;
        }
        Ok(bytes)
    }

    async fn fetch_bytes_direct_img(
        &self,
        url: &str,
        opts: &HttpFetchOptions,
    ) -> Result<Vec<u8>, String> {
        self.check_public_target(url).await?;
        self.do_single_fetch(
            url,
            "GET",
            &opts.headers,
            None,
            opts.timeout_ms.unwrap_or(7000),
            opts.max_bytes.unwrap_or(3 * 1024 * 1024),
            None,
            true,
        )
        .await
        .map(|(b, _)| b)
    }

    pub fn clear_poster_cache(&self) {
        if let Ok(entries) = std::fs::read_dir(&self.poster_dir) {
            for e in entries.flatten() {
                let _ = std::fs::remove_file(e.path());
            }
        }
    }

    async fn prune_poster_cache_if_needed(&self) {
        let Ok(mut entries) = tokio::fs::read_dir(&self.poster_dir).await else {
            return;
        };
        let mut files: Vec<(PathBuf, u64, std::time::SystemTime)> = Vec::new();
        let mut total: u64 = 0;
        while let Ok(Some(e)) = entries.next_entry().await {
            if let Ok(meta) = e.metadata().await
                && meta.is_file()
            {
                let len = meta.len();
                let mtime = meta.modified().unwrap_or(std::time::UNIX_EPOCH);
                total = total.saturating_add(len);
                files.push((e.path(), len, mtime));
            }
        }
        if total <= MAX_POSTER_CACHE_BYTES {
            return;
        }
        files.sort_by_key(|f| f.2);
        for (p, len, _) in files {
            if total <= MAX_POSTER_CACHE_BYTES / 2 {
                break;
            }
            if tokio::fs::remove_file(&p).await.is_ok() {
                total = total.saturating_sub(len);
            }
        }
    }

    /// Builds an authenticated localhost relay URL for media players on Android 5.0 (TLS 1.3 or custom headers).
    pub fn build_relay_url(
        port: u16,
        token: &str,
        target_url: &str,
        headers: &HashMap<String, String>,
    ) -> String {
        if port == 0 {
            return target_url.to_string();
        }
        let h_json = serde_json::to_string(headers).unwrap_or_else(|_| "{}".to_string());
        format!(
            "http://127.0.0.1:{port}/relay?t={}&url={}&h={}",
            url_encode(token),
            url_encode(target_url),
            url_encode(&h_json)
        )
    }
}

/// Detects transient local DNS resolver failures (e.g. Android `DnsManager` NetId flaps
/// returning `EAI_NODATA` / "No address associated with hostname").
fn is_transient_dns_error(err: &str) -> bool {
    let low = err.to_ascii_lowercase();
    low.contains("dns lookup")
        || low.contains("dns timeout")
        || low.contains("dns error")
        || low.contains("no address associated with hostname")
        || low.contains("temporary failure in name resolution")
        || low.contains("failed to lookup address")
}

/// Detects requests carrying credentials, auth tokens, cookies, or POST bodies so they are
/// never forwarded through a third-party `custom_proxy_template`.
fn has_sensitive_auth(
    url: &str,
    method: &str,
    headers: &HashMap<String, String>,
    body: Option<&str>,
    with_cookies: bool,
) -> bool {
    if with_cookies || !method.eq_ignore_ascii_case("GET") && !method.eq_ignore_ascii_case("HEAD") {
        return true;
    }
    if body.is_some_and(|b| !b.is_empty()) {
        return true;
    }
    for k in headers.keys() {
        let kl = k.to_ascii_lowercase();
        if matches!(
            kl.as_str(),
            "authorization" | "cookie" | "proxy-authorization" | "dle-api-token" | "x-api-key" | "x-auth-token"
        ) {
            return true;
        }
    }
    if let Ok(u) = reqwest::Url::parse(url) {
        if !u.username().is_empty() || u.password().is_some() {
            return true;
        }
        for (k, _) in u.query_pairs() {
            let kl = k.to_ascii_lowercase();
            if matches!(
                kl.as_str(),
                "apikey" | "api_key" | "token" | "password" | "pass" | "secret" | "auth"
            ) {
                return true;
            }
        }
    }
    false
}

/// Streams response body in chunks, aborting immediately if `max_bytes` is exceeded (prevents OOM on 1 GB TV boxes).
async fn read_response_limited(mut resp: reqwest::Response, max_bytes: usize) -> Result<Vec<u8>, String> {
    if let Some(len) = resp.content_length()
        && len > max_bytes as u64
    {
        return Err("Response too large".to_string());
    }
    let initial_cap = resp
        .content_length()
        .map(|l| (l as usize).min(max_bytes).min(256 * 1024))
        .unwrap_or(8 * 1024);
    let mut out = Vec::with_capacity(initial_cap);
    while let Some(chunk) = resp.chunk().await.map_err(|e| format!("read body: {e}"))? {
        if out.len().saturating_add(chunk.len()) > max_bytes {
            return Err("Response too large".to_string());
        }
        out.extend_from_slice(&chunk);
    }
    Ok(out)
}

fn build_client(proxy_url: Option<&str>, timeout_sec: u64) -> Result<reqwest::Client, String> {
    build_client_with_redirect(proxy_url, timeout_sec, reqwest::redirect::Policy::limited(8))
}

fn build_client_with_redirect(
    proxy_url: Option<&str>,
    timeout_sec: u64,
    redirect_policy: reqwest::redirect::Policy,
) -> Result<reqwest::Client, String> {
    let mut root_store = rustls::RootCertStore::empty();
    root_store.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    #[expect(deprecated, reason = "rustls 0.23 builder_with_provider needed for explicit ring provider")]
    let tls_cfg = rustls::ClientConfig::builder_with_provider(
        std::sync::Arc::new(rustls::crypto::ring::default_provider()),
    )
    .with_safe_default_protocol_versions()
    .map_err(|e| format!("rustls config: {e}"))?
    .with_root_certificates(root_store)
    .with_no_client_auth();
    let mut builder = reqwest::Client::builder()
        .use_preconfigured_tls(tls_cfg)
        .timeout(Duration::from_secs(timeout_sec))
        .connect_timeout(Duration::from_secs(10))
        .pool_max_idle_per_host(4)
        .redirect(redirect_policy);
    if let Some(p) = proxy_url
        && !p.trim().is_empty()
        && let Ok(proxy) = reqwest::Proxy::all(p.trim())
    {
        builder = builder.proxy(proxy);
    }
    builder.build().map_err(|e| format!("reqwest client build: {e}"))
}

/// Unwrap Edge Gateway `raw=1` JSON envelope so `js_runtime.rs` never double-wraps it.
fn unwrap_edge_raw_envelope(resp: RawFetchResponse, target_url: &str) -> RawFetchResponse {
    use base64::Engine;
    if let Ok(text) = std::str::from_utf8(&resp.body) {
        let trimmed = text.trim();
        if trimmed.starts_with('{')
            && let Ok(v) = serde_json::from_str::<serde_json::Value>(trimmed)
            && v.get("bodyBase64").and_then(|x| x.as_str()).is_some()
        {
            let inner_status = v
                .get("status")
                .and_then(|x| x.as_u64())
                .and_then(|s| u16::try_from(s).ok())
                .unwrap_or(resp.status);
            let inner_b64 = v.get("bodyBase64").and_then(|x| x.as_str()).unwrap_or("");
            let inner_body = base64::engine::general_purpose::STANDARD
                .decode(inner_b64)
                .unwrap_or_default();
            let mut inner_headers = HashMap::new();
            if let Some(hobj) = v.get("headers").and_then(|x| x.as_object()) {
                for (k, hv) in hobj {
                    if let Some(s) = hv.as_str() {
                        inner_headers.insert(k.to_lowercase(), s.to_string());
                    }
                }
            }
            let inner_cookies = v
                .get("setCookie")
                .and_then(|x| x.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|c| c.as_str().map(|s| s.to_string()))
                        .collect::<Vec<_>>()
                })
                .unwrap_or_default();
            let inner_url = v
                .get("url")
                .and_then(|x| x.as_str())
                .unwrap_or(target_url)
                .to_string();
            return RawFetchResponse {
                status: inner_status,
                headers: inner_headers,
                set_cookie: inner_cookies,
                body: inner_body,
                url: inner_url,
            };
        }
    }
    resp
}

pub fn decode_bytes(bytes: &[u8], charset: Option<&str>) -> String {
    decode_bytes_smart(bytes, charset, None)
}

pub fn decode_bytes_smart(bytes: &[u8], explicit_charset: Option<&str>, content_type: Option<&str>) -> String {
    // 1) Explicit charset from caller
    if let Some(cs) = explicit_charset
        && let Some(enc) = Encoding::for_label(cs.trim().as_bytes())
    {
        let (cow, _, _) = enc.decode(bytes);
        return cow.into_owned();
    }
    // 2) BOM detection (UTF-8, UTF-16LE, UTF-16BE)
    if bytes.starts_with(&[0xEF, 0xBB, 0xBF]) {
        return String::from_utf8_lossy(&bytes[3..]).into_owned();
    }
    if bytes.starts_with(&[0xFF, 0xFE]) {
        let (cow, _, _) = encoding_rs::UTF_16LE.decode(&bytes[2..]);
        return cow.into_owned();
    }
    if bytes.starts_with(&[0xFE, 0xFF]) {
        let (cow, _, _) = encoding_rs::UTF_16BE.decode(&bytes[2..]);
        return cow.into_owned();
    }
    // 3) HTTP Content-Type charset=...
    if let Some(ct) = content_type
        && let Some(cs) = extract_charset_param(ct)
        && let Some(enc) = Encoding::for_label(cs.as_bytes())
    {
        let (cow, _, _) = enc.decode(bytes);
        return cow.into_owned();
    }
    // 4) Sniff XML encoding="..." or HTML <meta charset=...> in first 2048 bytes
    let sniff_len = bytes.len().min(2048);
    let head = String::from_utf8_lossy(&bytes[..sniff_len]);
    if let Some(cs) = sniff_markup_charset(&head)
        && let Some(enc) = Encoding::for_label(cs.as_bytes())
    {
        let (cow, _, _) = enc.decode(bytes);
        return cow.into_owned();
    }
    // 5) Valid UTF-8 -> UTF-8, otherwise fallback to WINDOWS_1251
    match std::str::from_utf8(bytes) {
        Ok(s) => s.to_string(),
        Err(_) => {
            let (cow, _, _) = encoding_rs::WINDOWS_1251.decode(bytes);
            cow.into_owned()
        }
    }
}

fn extract_charset_param(s: &str) -> Option<String> {
    let lower = s.to_lowercase();
    let idx = lower.find("charset=")?;
    let rest = &lower[idx + 8..];
    let trimmed = rest.trim_start_matches(['"', '\'', ' ']);
    let end = trimmed
        .find(|c: char| c == ';' || c == '"' || c == '\'' || c.is_whitespace() || c == '>')
        .unwrap_or(trimmed.len());
    let cs = trimmed[..end].trim();
    if cs.is_empty() { None } else { Some(cs.to_string()) }
}

fn sniff_markup_charset(head: &str) -> Option<String> {
    let lower = head.to_lowercase();
    if let Some(pos) = lower.find("<?xml")
        && let Some(end) = lower[pos..].find("?>")
    {
        let decl = &lower[pos..pos + end];
        if let Some(epos) = decl.find("encoding=")
            && let Some(after) = decl.get(epos + 9..)
        {
            let rest = after.trim_start_matches(['"', '\'', ' ']);
            let end_q = rest.find(['"', '\'', ' ', '?']).unwrap_or(rest.len());
            if let Some(raw_cs) = rest.get(..end_q) {
                let cs = raw_cs.trim();
                if !cs.is_empty() {
                    return Some(cs.to_string());
                }
            }
        }
    }
    if let Some(pos) = lower.find("<meta") {
        let end = lower.floor_char_boundary(lower.len().min(pos.saturating_add(1500)));
        if let Some(slice) = lower.get(pos..end)
            && let Some(cs) = extract_charset_param(slice)
        {
            return Some(cs);
        }
    }
    None
}

/// Checks image magic bytes so HTML 403/hotlink/Cloudflare error pages are never cached or passed to BitmapFactory.
fn is_valid_image_bytes(bytes: &[u8]) -> bool {
    if bytes.len() < 32 {
        return false;
    }
    // JPEG: FF D8 FF
    if bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF {
        return true;
    }
    // PNG: 89 50 4E 47 0D 0A 1A 0A
    if bytes.starts_with(&[0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A]) {
        return true;
    }
    // WebP: RIFF....WEBP
    if bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return true;
    }
    // GIF: GIF87a / GIF89a
    if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
        return true;
    }
    // BMP: BM
    if bytes.starts_with(b"BM") {
        return true;
    }
    // AVIF / HEIF: ....ftyp
    if bytes.len() >= 12 && &bytes[4..8] == b"ftyp" {
        return true;
    }
    false
}

fn hash64(s: &str) -> u64 {
    let mut h: u64 = 0xcbf29ce484222325;
    for b in s.bytes() {
        h ^= b as u64;
        h = h.wrapping_mul(0x100000001b3);
    }
    h
}
