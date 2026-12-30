use crate::db::Database;
use crate::models::{ProbeResult, SourceMirror};
use std::time::Instant;
use url::Url;

pub fn default_mirrors() -> Vec<SourceMirror> {
    vec![
        mirror(
            "rutor",
            "rutor.info",
            "rutor.info",
            "https://rutor.info",
            &["https://rutor.is"],
        ),
        mirror(
            "torrentkino",
            "TorrentKino",
            "torrentkino.org",
            "https://torrentkino.org",
            &["https://kinoduo.org"],
        ),
        mirror(
            "filmix",
            "Filmix",
            "filmix.gg",
            "https://filmix.gg",
            &["https://filmix.fm", "https://filmix.my", "https://filmix.biz", "https://filmix.ac"],
        ),
        mirror(
            "seasonvar",
            "Seasonvar",
            "seasonvar.ru",
            "https://seasonvar.ru",
            &["https://www.seasonvar.ru"],
        ),
        mirror(
            "novinki",
            "Новинки (каталог)",
            "sergplayer-catalog.alconet.workers.dev",
            "https://sergplayer-catalog.alconet.workers.dev/",
            &["https://raw.githubusercontent.com/serg-2005/sergPlayer/catalog-mirror/"],
        ),
        mirror(
            "megapeer",
            "MegaPeer",
            "megapeer.vip",
            "https://megapeer.vip",
            &["https://megapeer.org", "https://megapeer.ru", "https://megapeer.to"],
        ),
        mirror(
            "nnmclub",
            "NNM-Club",
            "nnmclub.to",
            "https://nnmclub.to",
            &[],
        ),
        mirror(
            "liftw",
            "Lift",
            "liftw.ws",
            "https://api.liftw.ws",
            &[],
        ),
        mirror(
            "freetv",
            "Бесплатное ТВ",
            "raw.githubusercontent.com",
            "https://raw.githubusercontent.com/Dimonovich/TV/Dimonovich/FREE/TV",
            &[],
        ),
        mirror(
            "jacred",
            "JacRed",
            "jacred.xyz",
            "https://jacred.xyz",
            &[],
        ),
        mirror(
            "jackett",
            "Jackett (пользовательский)",
            "",
            "",
            &[],
        ),
        mirror(
            "balancers",
            "Онлайн-балансиры",
            "plapi.cdnvideohub.com",
            "https://plapi.cdnvideohub.com",
            &[],
        ),
    ]
}

fn mirror(
    source_id: &str,
    display_name: &str,
    canonical_host: &str,
    active_url: &str,
    fallbacks: &[&str],
) -> SourceMirror {
    SourceMirror {
        source_id: source_id.to_string(),
        display_name: display_name.to_string(),
        canonical_host: canonical_host.to_string(),
        active_url: active_url.to_string(),
        fallback_urls: fallbacks.iter().map(|s| (*s).to_string()).collect(),
        use_edge_proxy: "inherit".to_string(),
        default_url: active_url.to_string(),
        default_fallbacks: fallbacks.iter().map(|s| (*s).to_string()).collect(),
    }
}

#[derive(Clone)]
pub struct MirrorManager {
    db: Database,
}

impl MirrorManager {
    pub fn new(db: Database) -> Self {
        let mgr = Self { db };
        mgr.seed_defaults();
        mgr
    }

    fn seed_defaults(&self) {
        let existing: std::collections::HashSet<String> = self
            .db
            .list_mirrors()
            .into_iter()
            .map(|m| m.source_id)
            .collect();
        for def in default_mirrors() {
            if !existing.contains(&def.source_id) {
                self.db.upsert_mirror(&def).ok();
            }
        }
    }

    pub fn list(&self) -> Vec<SourceMirror> {
        let defs: std::collections::HashMap<String, SourceMirror> = default_mirrors()
            .into_iter()
            .map(|m| (m.source_id.clone(), m))
            .collect();
        let mut items = self.db.list_mirrors();
        for item in &mut items {
            if let Some(d) = defs.get(&item.source_id) {
                item.default_url = d.default_url.clone();
                item.default_fallbacks = d.default_fallbacks.clone();
            }
        }
        items
    }

    pub fn save(&self, m: &SourceMirror) -> Result<(), String> {
        let mut clean = m.clone();
        clean.active_url = clean.active_url.trim().trim_end_matches('/').to_string();
        clean.fallback_urls = clean
            .fallback_urls
            .into_iter()
            .map(|u| u.trim().trim_end_matches('/').to_string())
            .filter(|u| !u.is_empty())
            .collect();
        clean.use_edge_proxy = match clean.use_edge_proxy.as_str() {
            "force_on" | "force_off" | "inherit" => clean.use_edge_proxy,
            _ => "inherit".to_string(),
        };
        self.db.upsert_mirror(&clean)
    }

    pub fn reset(&self, source_id: Option<&str>) -> Result<Vec<SourceMirror>, String> {
        for def in default_mirrors() {
            if source_id.is_none() || source_id == Some(def.source_id.as_str()) {
                self.db.upsert_mirror(&def)?;
            }
        }
        Ok(self.list())
    }

    /// Expands a target URL into ordered candidate URLs using the configured mirror
    /// and fallback list for its matching source. Also returns per-source edge-proxy override.
    pub fn expand_candidates(&self, raw_url: &str) -> (Vec<String>, String) {
        let Ok(parsed) = Url::parse(raw_url) else {
            return (vec![raw_url.to_string()], "inherit".to_string());
        };
        let host = parsed.host_str().unwrap_or("").to_lowercase();
        if host.is_empty() {
            return (vec![raw_url.to_string()], "inherit".to_string());
        }

        let mirrors = self.db.list_mirrors();
        for m in mirrors {
            let canon = m.canonical_host.to_lowercase();
            let active_host = Url::parse(&m.active_url)
                .ok()
                .and_then(|u| u.host_str().map(|h| h.to_lowercase()))
                .unwrap_or_default();
            let matches_canon = !canon.is_empty()
                && (host == canon || host.ends_with(&format!(".{canon}")));
            let matches_active = !active_host.is_empty()
                && (host == active_host || host.ends_with(&format!(".{active_host}")));
            let matches_fallback = m.fallback_urls.iter().any(|fb| {
                Url::parse(fb)
                    .ok()
                    .and_then(|u| u.host_str().map(|h| h.to_lowercase()))
                    .map(|fh| host == fh)
                    .unwrap_or(false)
            });

            if matches_canon || matches_active || matches_fallback {
                let mut candidates = Vec::new();
                if let Some(rewritten) = replace_origin(raw_url, &m.active_url) {
                    candidates.push(rewritten);
                }
                for fb in &m.fallback_urls {
                    if let Some(rewritten) = replace_origin(raw_url, fb)
                        && !candidates.contains(&rewritten)
                    {
                        candidates.push(rewritten);
                    }
                }
                if !candidates.contains(&raw_url.to_string()) {
                    candidates.push(raw_url.to_string());
                }
                return (candidates, m.use_edge_proxy);
            }
        }
        (vec![raw_url.to_string()], "inherit".to_string())
    }

    pub async fn probe_source(
        &self,
        source_id: &str,
        client: &reqwest::Client,
    ) -> Vec<ProbeResult> {
        let Some(m) = self.list().into_iter().find(|x| x.source_id == source_id) else {
            return Vec::new();
        };
        let mut urls = Vec::new();
        if !m.active_url.is_empty() {
            urls.push(("Основное зеркало".to_string(), m.active_url));
        }
        for (i, u) in m.fallback_urls.into_iter().enumerate() {
            if !u.is_empty() {
                urls.push((format!("Резерв #{}", i + 1), u));
            }
        }
        let mut futs = Vec::new();
        for (label, url) in urls {
            let c = client.clone();
            futs.push(async move {
                let t0 = Instant::now();
                let res = tokio::time::timeout(
                    std::time::Duration::from_millis(6000),
                    c.get(&url).send(),
                )
                .await;
                let ms = t0.elapsed().as_millis() as u64;
                match res {
                    Ok(Ok(resp)) => {
                        let status = resp.status().as_u16();
                        let ok = status < 500 && status != 403;
                        ProbeResult {
                            name: label,
                            url,
                            ok,
                            latency_ms: ms,
                            error: if ok {
                                None
                            } else {
                                Some(format!("HTTP {status}"))
                            },
                        }
                    }
                    Ok(Err(e)) => ProbeResult {
                        name: label,
                        url,
                        ok: false,
                        latency_ms: ms,
                        error: Some(e.to_string().chars().take(60).collect()),
                    },
                    Err(_) => ProbeResult {
                        name: label,
                        url,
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

fn replace_origin(raw_url: &str, mirror_base: &str) -> Option<String> {
    let base = mirror_base.trim();
    if base.is_empty() {
        return None;
    }
    let src = Url::parse(raw_url).ok()?;
    let target = Url::parse(base).ok()?;
    // Preserve special catalog mirror prefix path if rewriting novinki
    if base.contains("catalog-mirror") && raw_url.contains("sergplayer-catalog.alconet.workers.dev") {
        let path_part = src.path().trim_start_matches('/');
        let mut out = format!("{}{}", base.trim_end_matches('/'), if path_part.is_empty() { "".into() } else { format!("/{path_part}") });
        if let Some(q) = src.query() {
            out.push('?');
            out.push_str(q);
        }
        return Some(out);
    }
    let mut out = format!("{}://{}", target.scheme(), target.host_str()?);
    if let Some(port) = target.port() {
        out.push(':');
        out.push_str(&port.to_string());
    }
    out.push_str(src.path());
    if let Some(q) = src.query() {
        out.push('?');
        out.push_str(q);
    }
    Some(out)
}

#[cfg(test)]
#[expect(clippy::unwrap_used, reason = "unit test assertions")]
mod tests {
    use super::*;

    #[test]
    fn mirror_rewrite_and_fallback_order() {
        let db = Database::open_memory().unwrap();
        let mgr = MirrorManager::new(db);
        let mut rutor = mgr
            .list()
            .into_iter()
            .find(|m| m.source_id == "rutor")
            .unwrap();
        rutor.active_url = "https://rutor.is".into();
        rutor.fallback_urls = vec!["https://my-rutor-mirror.example".into()];
        mgr.save(&rutor).unwrap();

        let (candidates, _) = mgr.expand_candidates("https://rutor.info/browse/0/1/0/0");
        assert_eq!(candidates[0], "https://rutor.is/browse/0/1/0/0");
        assert_eq!(candidates[1], "https://my-rutor-mirror.example/browse/0/1/0/0");
        assert!(candidates.contains(&"https://rutor.info/browse/0/1/0/0".to_string()));
    }
}
