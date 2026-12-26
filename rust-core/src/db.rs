use crate::models::{
    AppSettings, EdgeGatewayNode, EpgProgram, FavoriteRecord, HistoryRecord, MediaItem,
    SeriesProgressRecord, SourceMirror, SourceRecord, UserParserRecord, favorite_name_key,
    item_key, now_unix,
};
use rusqlite::{Connection, OptionalExtension, params};
use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::sync::{Arc, Mutex};

#[derive(Clone)]
pub struct Database {
    conn: Arc<Mutex<Connection>>,
}

impl Database {
    pub fn open(path: &Path) -> Result<Self, String> {
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent).map_err(|e| format!("mkdir db: {e}"))?;
        }
        let conn = Connection::open(path).map_err(|e| format!("open sqlite: {e}"))?;
        conn.pragma_update(None, "journal_mode", "WAL").ok();
        conn.pragma_update(None, "synchronous", "NORMAL").ok();
        conn.pragma_update(None, "cache_size", "-2000").ok(); // 2 MiB max page cache
        conn.pragma_update(None, "temp_store", "FILE").ok();
        let db = Self {
            conn: Arc::new(Mutex::new(conn)),
        };
        db.init_schema()?;
        Ok(db)
    }

    #[cfg(test)]
    pub fn open_memory() -> Result<Self, String> {
        let conn = Connection::open_in_memory().map_err(|e| e.to_string())?;
        let db = Self {
            conn: Arc::new(Mutex::new(conn)),
        };
        db.init_schema()?;
        Ok(db)
    }

    fn init_schema(&self) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute_batch(
            "
            CREATE TABLE IF NOT EXISTS settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS source_mirrors (
                source_id TEXT PRIMARY KEY,
                display_name TEXT NOT NULL,
                canonical_host TEXT NOT NULL,
                active_url TEXT NOT NULL,
                fallback_urls_json TEXT NOT NULL,
                use_edge_proxy TEXT NOT NULL DEFAULT 'inherit'
            );
            CREATE TABLE IF NOT EXISTS edge_gateways (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                url TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                custom INTEGER NOT NULL DEFAULT 0,
                gateway_key TEXT
            );
            CREATE TABLE IF NOT EXISTS sources (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                url TEXT NOT NULL,
                type TEXT NOT NULL,
                parser_id TEXT,
                enabled INTEGER NOT NULL DEFAULT 1,
                builtin INTEGER NOT NULL DEFAULT 0,
                sort_order INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE IF NOT EXISTS user_parsers (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                version TEXT NOT NULL,
                kind TEXT NOT NULL,
                format TEXT NOT NULL,
                manifest_json TEXT NOT NULL,
                code TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                installed_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS module_settings (
                module_id TEXT NOT NULL,
                key TEXT NOT NULL,
                value_json TEXT NOT NULL,
                PRIMARY KEY (module_id, key)
            );
            CREATE TABLE IF NOT EXISTS module_kv (
                module_id TEXT NOT NULL,
                key TEXT NOT NULL,
                value_json TEXT NOT NULL,
                PRIMARY KEY (module_id, key)
            );
            CREATE TABLE IF NOT EXISTS favorites (
                key TEXT PRIMARY KEY,
                item_json TEXT NOT NULL,
                added_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS history (
                key TEXT PRIMARY KEY,
                item_json TEXT NOT NULL,
                position_ms INTEGER NOT NULL DEFAULT 0,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                watched_at INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_history_watched ON history(watched_at DESC);
            CREATE TABLE IF NOT EXISTS epg_channels (
                channel_id TEXT PRIMARY KEY,
                display_name TEXT NOT NULL,
                icon_url TEXT
            );
            CREATE TABLE IF NOT EXISTS epg_programs (
                channel_id TEXT NOT NULL,
                start_ts INTEGER NOT NULL,
                stop_ts INTEGER NOT NULL,
                title TEXT NOT NULL,
                description TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_epg_chan_start ON epg_programs(channel_id, start_ts);
            CREATE TABLE IF NOT EXISTS page_cache (
                key TEXT PRIMARY KEY,
                value_json TEXT NOT NULL,
                expires_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS series_progress (
                series_key TEXT PRIMARY KEY,
                card_id TEXT,
                title TEXT NOT NULL,
                watched_json TEXT NOT NULL,
                last_season INTEGER NOT NULL DEFAULT 0,
                last_episode INTEGER NOT NULL DEFAULT 0,
                total_episodes INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS search_history (
                query TEXT PRIMARY KEY,
                searched_at INTEGER NOT NULL
            );
            ",
        )
        .map_err(|e| format!("init schema: {e}"))?;
        // Safe additive column migrations for existing DBs
        let _ = conn.execute("ALTER TABLE sources ADD COLUMN epg_url TEXT", []);
        let _ = conn.execute("ALTER TABLE sources ADD COLUMN username TEXT", []);
        let _ = conn.execute("ALTER TABLE sources ADD COLUMN password TEXT", []);
        let _ = conn.execute("ALTER TABLE history ADD COLUMN page_url TEXT", []);
        let _ = conn.execute("ALTER TABLE history ADD COLUMN card_url TEXT", []);
        let _ = conn.execute("ALTER TABLE history ADD COLUMN torrent_url TEXT", []);
        Ok(())
    }

    // ─── App settings ───────────────────────────────────────────────

    pub fn get_settings(&self) -> AppSettings {
        let Ok(conn) = self.conn.lock() else {
            return AppSettings::default();
        };
        let raw: Option<String> = conn
            .query_row(
                "SELECT value FROM settings WHERE key = 'app_settings_v5'",
                [],
                |r| r.get(0),
            )
            .optional()
            .unwrap_or(None);
        raw.and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default()
    }

    pub fn save_settings(&self, s: &AppSettings) -> Result<(), String> {
        let json = serde_json::to_string(s).map_err(|e| e.to_string())?;
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO settings(key, value) VALUES('app_settings_v5', ?1)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![json],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn get_kv_setting(&self, key: &str) -> Option<String> {
        let conn = self.conn.lock().ok()?;
        conn.query_row(
            "SELECT value FROM settings WHERE key = ?1",
            params![key],
            |r| r.get(0),
        )
        .optional()
        .ok()?
    }

    pub fn set_kv_setting(&self, key: &str, value: &str) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO settings(key, value) VALUES(?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![key, value],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    // ─── Module settings / storage ──────────────────────────────────

    pub fn get_module_setting(&self, module_id: &str, key: &str) -> Option<serde_json::Value> {
        let conn = self.conn.lock().ok()?;
        let s: String = conn
            .query_row(
                "SELECT value_json FROM module_settings WHERE module_id = ?1 AND key = ?2",
                params![module_id, key],
                |r| r.get(0),
            )
            .optional()
            .ok()??;
        serde_json::from_str(&s).ok()
    }

    pub fn set_module_setting(
        &self,
        module_id: &str,
        key: &str,
        value: &serde_json::Value,
    ) -> Result<(), String> {
        let s = serde_json::to_string(value).map_err(|e| e.to_string())?;
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO module_settings(module_id, key, value_json) VALUES(?1, ?2, ?3)
             ON CONFLICT(module_id, key) DO UPDATE SET value_json = excluded.value_json",
            params![module_id, key, s],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn get_all_module_settings(&self, module_id: &str) -> serde_json::Map<String, serde_json::Value> {
        let mut out = serde_json::Map::new();
        let Ok(conn) = self.conn.lock() else { return out };
        let Ok(mut stmt) = conn.prepare(
            "SELECT key, value_json FROM module_settings WHERE module_id = ?1",
        ) else {
            return out;
        };
        let Ok(rows) = stmt.query_map(params![module_id], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        }) else {
            return out;
        };
        for row in rows.flatten() {
            if let Ok(v) = serde_json::from_str(&row.1) {
                out.insert(row.0, v);
            }
        }
        out
    }

    pub fn get_module_kv(&self, module_id: &str, key: &str) -> Option<serde_json::Value> {
        let conn = self.conn.lock().ok()?;
        let s: String = conn
            .query_row(
                "SELECT value_json FROM module_kv WHERE module_id = ?1 AND key = ?2",
                params![module_id, key],
                |r| r.get(0),
            )
            .optional()
            .ok()??;
        serde_json::from_str(&s).ok()
    }

    pub fn set_module_kv(
        &self,
        module_id: &str,
        key: &str,
        value: &serde_json::Value,
    ) -> Result<(), String> {
        let s = serde_json::to_string(value).map_err(|e| e.to_string())?;
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO module_kv(module_id, key, value_json) VALUES(?1, ?2, ?3)
             ON CONFLICT(module_id, key) DO UPDATE SET value_json = excluded.value_json",
            params![module_id, key, s],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn remove_module_kv(&self, module_id: &str, key: &str) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "DELETE FROM module_kv WHERE module_id = ?1 AND key = ?2",
            params![module_id, key],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    // ─── Source mirrors ─────────────────────────────────────────────

    pub fn list_mirrors(&self) -> Vec<SourceMirror> {
        let Ok(conn) = self.conn.lock() else {
            return Vec::new();
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT source_id, display_name, canonical_host, active_url, fallback_urls_json, use_edge_proxy
             FROM source_mirrors ORDER BY source_id",
        ) else {
            return Vec::new();
        };
        stmt.query_map([], |r| {
            let fallbacks_raw: String = r.get(4)?;
            let fallbacks: Vec<String> = serde_json::from_str(&fallbacks_raw).unwrap_or_default();
            Ok(SourceMirror {
                source_id: r.get(0)?,
                display_name: r.get(1)?,
                canonical_host: r.get(2)?,
                active_url: r.get(3)?,
                fallback_urls: fallbacks,
                use_edge_proxy: r.get(5)?,
                default_url: String::new(),
                default_fallbacks: Vec::new(),
            })
        })
        .ok()
        .map(|rows| rows.flatten().collect())
        .unwrap_or_default()
    }

    pub fn upsert_mirror(&self, m: &SourceMirror) -> Result<(), String> {
        let fallbacks = serde_json::to_string(&m.fallback_urls).map_err(|e| e.to_string())?;
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO source_mirrors(source_id, display_name, canonical_host, active_url, fallback_urls_json, use_edge_proxy)
             VALUES(?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT(source_id) DO UPDATE SET
               active_url = excluded.active_url,
               fallback_urls_json = excluded.fallback_urls_json,
               use_edge_proxy = excluded.use_edge_proxy",
            params![
                m.source_id,
                m.display_name,
                m.canonical_host,
                m.active_url,
                fallbacks,
                m.use_edge_proxy
            ],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    // ─── Edge gateways ──────────────────────────────────────────────

    pub fn list_edge_gateways(&self) -> Vec<EdgeGatewayNode> {
        let Ok(conn) = self.conn.lock() else {
            return Vec::new();
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT id, name, url, enabled, custom, gateway_key FROM edge_gateways ORDER BY rowid",
        ) else {
            return Vec::new();
        };
        stmt.query_map([], |r| {
            Ok(EdgeGatewayNode {
                id: r.get(0)?,
                name: r.get(1)?,
                url: r.get(2)?,
                enabled: r.get::<_, i64>(3)? != 0,
                custom: r.get::<_, i64>(4)? != 0,
                gateway_key: r.get(5)?,
            })
        })
        .ok()
        .map(|rows| rows.flatten().collect())
        .unwrap_or_default()
    }

    pub fn replace_edge_gateways(&self, nodes: &[EdgeGatewayNode]) -> Result<(), String> {
        let mut conn = self.conn.lock().map_err(|e| e.to_string())?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        tx.execute("DELETE FROM edge_gateways", [])
            .map_err(|e| e.to_string())?;
        for n in nodes {
            tx.execute(
                "INSERT INTO edge_gateways(id, name, url, enabled, custom, gateway_key) VALUES(?1, ?2, ?3, ?4, ?5, ?6)",
                params![n.id, n.name, n.url, if n.enabled { 1 } else { 0 }, if n.custom { 1 } else { 0 }, n.gateway_key],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    // ─── Sources (built-in + user playlists) ────────────────────────

    pub fn list_sources(&self) -> Vec<SourceRecord> {
        let Ok(conn) = self.conn.lock() else {
            return Vec::new();
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT id, name, url, type, parser_id, enabled, builtin, sort_order, epg_url, username, password
             FROM sources ORDER BY sort_order, name",
        ) else {
            return Vec::new();
        };
        stmt.query_map([], |r| {
            Ok(SourceRecord {
                id: r.get(0)?,
                name: r.get(1)?,
                url: r.get(2)?,
                source_type: r.get(3)?,
                parser_id: r.get(4)?,
                enabled: r.get::<_, i64>(5)? != 0,
                builtin: r.get::<_, i64>(6)? != 0,
                sort_order: r.get(7)?,
                epg_url: r.get(8).ok().flatten(),
                username: r.get(9).ok().flatten(),
                password: r.get(10).ok().flatten(),
            })
        })
        .ok()
        .map(|rows| rows.flatten().collect())
        .unwrap_or_default()
    }

    pub fn upsert_source(&self, s: &SourceRecord) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO sources(id, name, url, type, parser_id, enabled, builtin, sort_order, epg_url, username, password)
             VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
             ON CONFLICT(id) DO UPDATE SET
               name = excluded.name,
               url = excluded.url,
               type = excluded.type,
               parser_id = excluded.parser_id,
               enabled = excluded.enabled,
               sort_order = excluded.sort_order,
               epg_url = excluded.epg_url,
               username = excluded.username,
               password = excluded.password",
            params![
                s.id,
                s.name,
                s.url,
                s.source_type,
                s.parser_id,
                if s.enabled { 1 } else { 0 },
                if s.builtin { 1 } else { 0 },
                s.sort_order,
                s.epg_url,
                s.username,
                s.password
            ],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn reorder_sources(&self, ordered_ids: &[String]) -> Result<(), String> {
        let mut conn = self.conn.lock().map_err(|e| e.to_string())?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        for (idx, id) in ordered_ids.iter().enumerate() {
            tx.execute(
                "UPDATE sources SET sort_order = ?2 WHERE id = ?1",
                params![id, (idx as i32) * 10],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn disabled_builtin_modules(&self) -> HashSet<String> {
        let raw = self.get_kv_setting("disabled_builtin_modules").unwrap_or_default();
        serde_json::from_str::<Vec<String>>(&raw)
            .unwrap_or_default()
            .into_iter()
            .collect()
    }

    pub fn set_builtin_module_enabled(&self, module_id: &str, enabled: bool) -> Result<(), String> {
        let mut set = self.disabled_builtin_modules();
        if enabled {
            set.remove(module_id);
        } else {
            set.insert(module_id.to_string());
        }
        let list: Vec<String> = set.into_iter().collect();
        let raw = serde_json::to_string(&list).map_err(|e| e.to_string())?;
        self.set_kv_setting("disabled_builtin_modules", &raw)
    }

    pub fn delete_source(&self, id: &str) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute("DELETE FROM sources WHERE id = ?1 AND builtin = 0", params![id])
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn set_source_enabled(&self, id: &str, enabled: bool) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "UPDATE sources SET enabled = ?2 WHERE id = ?1",
            params![id, if enabled { 1 } else { 0 }],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    // ─── User parsers ───────────────────────────────────────────────

    pub fn list_user_parsers(&self) -> Vec<(UserParserRecord, String)> {
        let Ok(conn) = self.conn.lock() else {
            return Vec::new();
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT id, name, version, kind, format, manifest_json, code, enabled, installed_at
             FROM user_parsers ORDER BY name",
        ) else {
            return Vec::new();
        };
        stmt.query_map([], |r| {
            Ok((
                UserParserRecord {
                    id: r.get(0)?,
                    name: r.get(1)?,
                    version: r.get(2)?,
                    kind: r.get(3)?,
                    format: r.get(4)?,
                    manifest_json: r.get(5)?,
                    enabled: r.get::<_, i64>(7)? != 0,
                    builtin: false,
                    installed_at: r.get(8)?,
                },
                r.get::<_, String>(6)?,
            ))
        })
        .ok()
        .map(|rows| rows.flatten().collect())
        .unwrap_or_default()
    }

    pub fn upsert_user_parser(&self, rec: &UserParserRecord, code: &str) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO user_parsers(id, name, version, kind, format, manifest_json, code, enabled, installed_at)
             VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
             ON CONFLICT(id) DO UPDATE SET
               name = excluded.name,
               version = excluded.version,
               kind = excluded.kind,
               format = excluded.format,
               manifest_json = excluded.manifest_json,
               code = excluded.code,
               enabled = excluded.enabled,
               installed_at = excluded.installed_at",
            params![
                rec.id,
                rec.name,
                rec.version,
                rec.kind,
                rec.format,
                rec.manifest_json,
                code,
                if rec.enabled { 1 } else { 0 },
                rec.installed_at
            ],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn delete_user_parser(&self, id: &str) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute("DELETE FROM user_parsers WHERE id = ?1", params![id])
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn set_user_parser_enabled(&self, id: &str, enabled: bool) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "UPDATE user_parsers SET enabled = ?2 WHERE id = ?1",
            params![id, if enabled { 1 } else { 0 }],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    // ─── Favorites ──────────────────────────────────────────────────

    pub fn favorite_keys(&self) -> HashSet<String> {
        let Ok(conn) = self.conn.lock() else {
            return HashSet::new();
        };
        let Ok(mut stmt) = conn.prepare("SELECT key FROM favorites") else {
            return HashSet::new();
        };
        stmt.query_map([], |r| r.get::<_, String>(0))
            .ok()
            .map(|rows| rows.flatten().collect())
            .unwrap_or_default()
    }

    /// Cross-catalog favorite matcher: exact keys, item IDs, URLs, AND normalized title/origTitle fingerprints.
    pub fn favorite_matcher(&self) -> FavoriteMatcher {
        let favs = self.list_favorites();
        let mut keys = HashSet::new();
        let mut name_keys = HashSet::new();
        for f in favs {
            keys.insert(f.key);
            if !f.item.id.is_empty() {
                keys.insert(f.item.id.clone());
                if let Some(stripped) = f.item.id.strip_prefix("novinki:") {
                    keys.insert(stripped.to_string());
                }
                if let Some(stripped) = f.item.id.strip_prefix("novinki:card:") {
                    keys.insert(stripped.to_string());
                    keys.insert(format!("novinki:{stripped}"));
                }
            }
            if !f.item.url.is_empty() {
                keys.insert(f.item.url.clone());
            }
            let nk = favorite_name_key(&f.item.name);
            if !nk.is_empty() {
                name_keys.insert(nk);
            }
            if let Some(ref orig) = f.item.orig_title {
                let onk = favorite_name_key(orig);
                if !onk.is_empty() {
                    name_keys.insert(onk);
                }
            }
        }
        FavoriteMatcher { keys, name_keys }
    }

    pub fn list_favorites(&self) -> Vec<FavoriteRecord> {
        let Ok(conn) = self.conn.lock() else {
            return Vec::new();
        };
        let Ok(mut stmt) =
            conn.prepare("SELECT key, item_json, added_at FROM favorites ORDER BY added_at DESC")
        else {
            return Vec::new();
        };
        stmt.query_map([], |r| {
            let key: String = r.get(0)?;
            let raw: String = r.get(1)?;
            let added_at: i64 = r.get(2)?;
            let mut item: MediaItem = serde_json::from_str(&raw).unwrap_or_default();
            item.is_favorite = true;
            Ok(FavoriteRecord {
                key,
                item,
                added_at,
            })
        })
        .ok()
        .map(|rows| rows.flatten().collect())
        .unwrap_or_default()
    }

    pub fn toggle_favorite(&self, item: &MediaItem) -> Result<bool, String> {
        let key = item_key(item);
        let nk = favorite_name_key(&item.name);
        let onk = item.orig_title.as_deref().map(favorite_name_key).unwrap_or_default();
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        let exists: Option<String> = conn
            .query_row("SELECT key FROM favorites WHERE key = ?1", params![key], |r| r.get(0))
            .optional()
            .map_err(|e| e.to_string())?;
        if exists.is_some() {
            conn.execute("DELETE FROM favorites WHERE key = ?1", params![key])
                .map_err(|e| e.to_string())?;
            return Ok(false);
        }
        // Also check cross-catalog match (e.g. favorited in Novinki, untoggled in Rutor)
        let mut matched_key: Option<String> = None;
        if !nk.is_empty() || !onk.is_empty() {
            if let Ok(mut stmt) = conn.prepare("SELECT key, item_json FROM favorites") {
                if let Ok(rows) = stmt.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))) {
                    for (ek, raw) in rows.flatten() {
                        if let Ok(existing) = serde_json::from_str::<MediaItem>(&raw) {
                            let enk = favorite_name_key(&existing.name);
                            let eonk = existing.orig_title.as_deref().map(favorite_name_key).unwrap_or_default();
                            if (!nk.is_empty() && (enk == nk || eonk == nk))
                                || (!onk.is_empty() && (enk == onk || eonk == onk))
                            {
                                matched_key = Some(ek);
                                break;
                            }
                        }
                    }
                }
            }
        }
        if let Some(mk) = matched_key {
            conn.execute("DELETE FROM favorites WHERE key = ?1", params![mk])
                .map_err(|e| e.to_string())?;
            return Ok(false);
        }
        let mut saved = item.clone();
        saved.is_favorite = true;
        let raw = serde_json::to_string(&saved).map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO favorites(key, item_json, added_at) VALUES(?1, ?2, ?3)",
            params![key, raw, now_unix()],
        )
        .map_err(|e| e.to_string())?;
        Ok(true)
    }

    // ─── History / Continue watching ────────────────────────────────

    pub fn list_history(&self, limit: usize) -> Vec<HistoryRecord> {
        let favs = self.favorite_matcher();
        let Ok(conn) = self.conn.lock() else {
            return Vec::new();
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT key, item_json, position_ms, duration_ms, watched_at, page_url, card_url, torrent_url
             FROM history ORDER BY watched_at DESC LIMIT ?1",
        ) else {
            return Vec::new();
        };
        stmt.query_map(params![limit as i64], |r| {
            let key: String = r.get(0)?;
            let raw: String = r.get(1)?;
            let mut item: MediaItem = serde_json::from_str(&raw).unwrap_or_default();
            item.is_favorite = favs.matches_item(&item);
            Ok(HistoryRecord {
                key,
                item,
                position_ms: r.get(2)?,
                duration_ms: r.get(3)?,
                watched_at: r.get(4)?,
                page_url: r.get(5).ok().flatten(),
                card_url: r.get(6).ok().flatten(),
                torrent_url: r.get(7).ok().flatten(),
            })
        })
        .ok()
        .map(|rows| rows.flatten().collect())
        .unwrap_or_default()
    }

    pub fn get_history_position(&self, key: &str) -> Option<(i64, i64)> {
        let conn = self.conn.lock().ok()?;
        conn.query_row(
            "SELECT position_ms, duration_ms FROM history WHERE key = ?1",
            params![key],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()
        .ok()?
    }

    pub fn save_history(
        &self,
        item: &MediaItem,
        position_ms: i64,
        duration_ms: i64,
        page_url: Option<&str>,
        card_url: Option<&str>,
        torrent_url: Option<&str>,
    ) -> Result<(), String> {
        let key = item_key(item);
        let raw = serde_json::to_string(item).map_err(|e| e.to_string())?;
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO history(key, item_json, position_ms, duration_ms, watched_at, page_url, card_url, torrent_url)
             VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(key) DO UPDATE SET
               item_json = excluded.item_json,
               position_ms = excluded.position_ms,
               duration_ms = excluded.duration_ms,
               watched_at = excluded.watched_at,
               page_url = COALESCE(excluded.page_url, history.page_url),
               card_url = COALESCE(excluded.card_url, history.card_url),
               torrent_url = COALESCE(excluded.torrent_url, history.torrent_url)",
            params![
                key,
                raw,
                position_ms.max(0),
                duration_ms.max(0),
                now_unix(),
                page_url.filter(|s| !s.is_empty()),
                card_url.filter(|s| !s.is_empty()),
                torrent_url.filter(|s| !s.is_empty())
            ],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn delete_history(&self, key: &str) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute("DELETE FROM history WHERE key = ?1", params![key])
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn clear_history(&self) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute("DELETE FROM history", []).map_err(|e| e.to_string())?;
        conn.execute("DELETE FROM series_progress", []).ok();
        Ok(())
    }

    // ─── Series Progress ────────────────────────────────────────────

    pub fn save_series_progress(
        &self,
        series_key: &str,
        card_id: Option<&str>,
        title: &str,
        episode_tag: &str,
        season: i32,
        episode: i32,
        total_episodes: i32,
    ) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        let existing_raw: Option<String> = conn
            .query_row(
                "SELECT watched_json FROM series_progress WHERE series_key = ?1",
                params![series_key],
                |r| r.get(0),
            )
            .optional()
            .unwrap_or(None);
        let mut watched: Vec<String> = existing_raw
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        if !episode_tag.is_empty() && !watched.iter().any(|x| x == episode_tag) {
            watched.push(episode_tag.to_string());
        }
        let w_json = serde_json::to_string(&watched).unwrap_or_else(|_| "[]".into());
        conn.execute(
            "INSERT INTO series_progress(series_key, card_id, title, watched_json, last_season, last_episode, total_episodes, updated_at)
             VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(series_key) DO UPDATE SET
               card_id = COALESCE(excluded.card_id, series_progress.card_id),
               title = excluded.title,
               watched_json = excluded.watched_json,
               last_season = excluded.last_season,
               last_episode = excluded.last_episode,
               total_episodes = MAX(series_progress.total_episodes, excluded.total_episodes),
               updated_at = excluded.updated_at",
            params![series_key, card_id, title, w_json, season, episode, total_episodes, now_unix()],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn list_series_progress(&self) -> Vec<SeriesProgressRecord> {
        let Ok(conn) = self.conn.lock() else { return Vec::new() };
        let Ok(mut stmt) = conn.prepare(
            "SELECT series_key, card_id, title, watched_json, last_season, last_episode, total_episodes, updated_at
             FROM series_progress ORDER BY updated_at DESC LIMIT 200",
        ) else { return Vec::new() };
        stmt.query_map([], |r| {
            let w_raw: String = r.get(3)?;
            Ok(SeriesProgressRecord {
                series_key: r.get(0)?,
                card_id: r.get(1)?,
                title: r.get(2)?,
                watched_episodes: serde_json::from_str(&w_raw).unwrap_or_default(),
                last_season: r.get(4)?,
                last_episode: r.get(5)?,
                total_episodes: r.get(6)?,
                updated_at: r.get(7)?,
            })
        })
        .ok()
        .map(|rows| rows.flatten().collect())
        .unwrap_or_default()
    }

    // ─── Search History ─────────────────────────────────────────────

    pub fn list_search_history(&self, limit: usize) -> Vec<String> {
        let Ok(conn) = self.conn.lock() else { return Vec::new() };
        let Ok(mut stmt) = conn.prepare(
            "SELECT query FROM search_history ORDER BY searched_at DESC LIMIT ?1",
        ) else { return Vec::new() };
        stmt.query_map(params![limit as i64], |r| r.get::<_, String>(0))
            .ok()
            .map(|rows| rows.flatten().collect())
            .unwrap_or_default()
    }

    pub fn add_search_history(&self, query: &str) -> Result<(), String> {
        let q = query.trim();
        if q.is_empty() { return Ok(()); }
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO search_history(query, searched_at) VALUES(?1, ?2)
             ON CONFLICT(query) DO UPDATE SET searched_at = excluded.searched_at",
            params![q, now_unix()],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn delete_search_history(&self, query: &str) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute("DELETE FROM search_history WHERE query = ?1", params![query])
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn clear_search_history(&self) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute("DELETE FROM search_history", []).map_err(|e| e.to_string())?;
        Ok(())
    }

    // ─── EPG (streaming SQLite index) ───────────────────────────────

    pub fn clear_epg(&self) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute_batch("DELETE FROM epg_programs; DELETE FROM epg_channels;")
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn insert_epg_batch(
        &self,
        channels: &[(String, String, String)],
        programs: &[EpgProgram],
    ) -> Result<(), String> {
        let mut conn = self.conn.lock().map_err(|e| e.to_string())?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        if !channels.is_empty() {
            let mut stmt = tx
                .prepare(
                    "INSERT INTO epg_channels(channel_id, display_name, icon_url) VALUES(?1, ?2, ?3)
                     ON CONFLICT(channel_id) DO UPDATE SET
                       display_name = CASE
                         WHEN excluded.display_name != '' AND instr(epg_channels.display_name, excluded.display_name) = 0
                         THEN CASE WHEN epg_channels.display_name = '' THEN excluded.display_name ELSE epg_channels.display_name || char(9) || excluded.display_name END
                         ELSE epg_channels.display_name
                       END,
                       icon_url = CASE
                         WHEN epg_channels.icon_url IS NOT NULL AND epg_channels.icon_url != ''
                         THEN epg_channels.icon_url
                         ELSE excluded.icon_url
                       END",
                )
                .map_err(|e| e.to_string())?;
            for (id, name, icon) in channels {
                stmt.execute(params![id, name, icon])
                    .map_err(|e| e.to_string())?;
            }
        }
        if !programs.is_empty() {
            let mut stmt = tx
                .prepare(
                    "INSERT INTO epg_programs(channel_id, start_ts, stop_ts, title, description) VALUES(?1, ?2, ?3, ?4, ?5)",
                )
                .map_err(|e| e.to_string())?;
            for p in programs {
                stmt.execute(params![p.channel_id, p.start_ts, p.stop_ts, p.title, p.description])
                    .map_err(|e| e.to_string())?;
            }
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn query_epg_now_next(&self, channel_id: &str, now_ts: i64) -> Vec<EpgProgram> {
        self.query_epg_now_next_smart(channel_id, None, now_ts)
    }

    pub fn query_epg_now_next_smart(
        &self,
        channel_id: &str,
        channel_name: Option<&str>,
        now_ts: i64,
    ) -> Vec<EpgProgram> {
        let Ok(conn) = self.conn.lock() else {
            return Vec::new();
        };
        let resolved_id = resolve_epg_channel_id(&conn, channel_id, channel_name);
        let Some(cid) = resolved_id else {
            return Vec::new();
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT channel_id, start_ts, stop_ts, title, description
             FROM epg_programs
             WHERE channel_id = ?1 AND stop_ts > ?2
             ORDER BY start_ts ASC
             LIMIT 5",
        ) else {
            return Vec::new();
        };
        stmt.query_map(params![cid, now_ts], |r| {
            Ok(EpgProgram {
                channel_id: r.get(0)?,
                start_ts: r.get(1)?,
                stop_ts: r.get(2)?,
                title: r.get(3)?,
                description: r.get(4)?,
            })
        })
        .ok()
        .map(|rows| rows.flatten().collect())
        .unwrap_or_default()
    }

    pub fn batch_epg_now_next(
        &self,
        channels: &[(String, String, String)], // (key, tvg_id, name)
        now_ts: i64,
    ) -> HashMap<String, Vec<EpgProgram>> {
        self.batch_epg_live(channels, now_ts)
            .into_iter()
            .filter_map(|(k, v)| if v.programs.is_empty() { None } else { Some((k, v.programs)) })
            .collect()
    }

    /// Returns BOTH resolved XMLTV `<icon src>` and up to 3 upcoming programmes (now + next)
    /// for every channel in a single SQLite pass (exact webOS `channelEpgId` + `icon` fallback).
    pub fn batch_epg_live(
        &self,
        channels: &[(String, String, String)], // (key, tvg_id, name)
        now_ts: i64,
    ) -> HashMap<String, EpgLiveChannelInfo> {
        let mut out = HashMap::new();
        let Ok(conn) = self.conn.lock() else {
            return out;
        };
        let mut exact_map: HashMap<String, String> = HashMap::new();
        let mut stripped_map: HashMap<String, String> = HashMap::new();
        let mut icon_map: HashMap<String, String> = HashMap::new();
        if let Ok(mut stmt) = conn.prepare("SELECT channel_id, display_name, icon_url FROM epg_channels")
            && let Ok(rows) = stmt.query_map([], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Option<String>>(2)?.unwrap_or_default(),
                ))
            })
        {
            for (cid, dname, icon) in rows.flatten() {
                if !icon.is_empty() {
                    icon_map.entry(cid.clone()).or_insert(icon);
                }
                let id_exact = norm_epg_exact(&cid);
                if !id_exact.is_empty() {
                    exact_map.entry(id_exact).or_insert_with(|| cid.clone());
                }
                for alias in dname.split('\t') {
                    let ex = norm_epg_exact(alias);
                    if !ex.is_empty() {
                        exact_map.entry(ex).or_insert_with(|| cid.clone());
                    }
                    let st = norm_epg_name(alias);
                    if !st.is_empty() {
                        stripped_map.entry(st).or_insert_with(|| cid.clone());
                    }
                }
            }
        }
        let Ok(mut prog_stmt) = conn.prepare(
            "SELECT channel_id, start_ts, stop_ts, title, description
             FROM epg_programs
             WHERE channel_id = ?1 AND stop_ts > ?2
             ORDER BY start_ts ASC
             LIMIT 3",
        ) else {
            return out;
        };
        for (key, tvg_id, name) in channels {
            let mut cid: Option<String> = None;
            if !tvg_id.is_empty() {
                if icon_map.contains_key(tvg_id) || exact_map.contains_key(&norm_epg_exact(tvg_id)) {
                    cid = conn
                        .query_row(
                            "SELECT channel_id FROM epg_channels WHERE channel_id = ?1 LIMIT 1",
                            params![tvg_id],
                            |r| r.get::<_, String>(0),
                        )
                        .optional()
                        .unwrap_or(None);
                }
                if cid.is_none() {
                    let ex_id = norm_epg_exact(tvg_id);
                    let st_id = norm_epg_name(tvg_id);
                    cid = exact_map.get(&ex_id).or_else(|| stripped_map.get(&st_id)).cloned();
                }
            }
            if cid.is_none() && !name.is_empty() {
                let ex_nm = norm_epg_exact(name);
                let st_nm = norm_epg_name(name);
                cid = exact_map
                    .get(&ex_nm)
                    .or_else(|| stripped_map.get(&st_nm))
                    .or_else(|| stripped_map.get(&ex_nm))
                    .cloned();
            }
            if let Some(c) = cid {
                let icon = icon_map.get(&c).cloned().unwrap_or_default();
                let progs: Vec<EpgProgram> = prog_stmt
                    .query_map(params![c, now_ts], |r| {
                        Ok(EpgProgram {
                            channel_id: r.get(0)?,
                            start_ts: r.get(1)?,
                            stop_ts: r.get(2)?,
                            title: r.get(3)?,
                            description: r.get(4)?,
                        })
                    })
                    .ok()
                    .map(|rows| rows.flatten().collect())
                    .unwrap_or_default();
                if !icon.is_empty() || !progs.is_empty() {
                    out.insert(key.clone(), EpgLiveChannelInfo { icon, programs: progs });
                }
            }
        }
        out
    }

    pub fn query_epg_schedule(&self, channel_id: &str, from_ts: i64, to_ts: i64) -> Vec<EpgProgram> {
        let Ok(conn) = self.conn.lock() else {
            return Vec::new();
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT channel_id, start_ts, stop_ts, title, description
             FROM epg_programs
             WHERE channel_id = ?1 AND stop_ts > ?2 AND start_ts < ?3
             ORDER BY start_ts ASC
             LIMIT 120",
        ) else {
            return Vec::new();
        };
        stmt.query_map(params![channel_id, from_ts, to_ts], |r| {
            Ok(EpgProgram {
                channel_id: r.get(0)?,
                start_ts: r.get(1)?,
                stop_ts: r.get(2)?,
                title: r.get(3)?,
                description: r.get(4)?,
            })
        })
        .ok()
        .map(|rows| rows.flatten().collect())
        .unwrap_or_default()
    }

    pub fn epg_stats(&self) -> (i64, i64) {
        let Ok(conn) = self.conn.lock() else {
            return (0, 0);
        };
        let chans: i64 = conn
            .query_row("SELECT COUNT(*) FROM epg_channels", [], |r| r.get(0))
            .unwrap_or(0);
        let progs: i64 = conn
            .query_row("SELECT COUNT(*) FROM epg_programs", [], |r| r.get(0))
            .unwrap_or(0);
        (chans, progs)
    }

    // ─── Page cache ─────────────────────────────────────────────────

    pub fn get_page_cache(&self, key: &str) -> Option<String> {
        let now = now_unix();
        let conn = self.conn.lock().ok()?;
        conn.query_row(
            "SELECT value_json FROM page_cache WHERE key = ?1 AND expires_at > ?2",
            params![key, now],
            |r| r.get(0),
        )
        .optional()
        .ok()?
    }

    pub fn set_page_cache(&self, key: &str, value_json: &str, ttl_sec: i64) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO page_cache(key, value_json, expires_at) VALUES(?1, ?2, ?3)
             ON CONFLICT(key) DO UPDATE SET value_json = excluded.value_json, expires_at = excluded.expires_at",
            params![key, value_json, now_unix() + ttl_sec],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn clear_page_cache(&self) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        conn.execute("DELETE FROM page_cache", [])
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn prune_expired_cache(&self) {
        if let Ok(conn) = self.conn.lock() {
            conn.execute("DELETE FROM page_cache WHERE expires_at <= ?1", params![now_unix()])
                .ok();
        }
    }
}

pub struct FavoriteMatcher {
    pub keys: HashSet<String>,
    pub name_keys: HashSet<String>,
}

impl FavoriteMatcher {
    pub fn matches_item(&self, item: &MediaItem) -> bool {
        let key = item_key(item);
        if self.keys.contains(&key)
            || (!item.id.is_empty() && self.keys.contains(&item.id))
            || (!item.url.is_empty() && self.keys.contains(&item.url))
        {
            return true;
        }
        let nk = favorite_name_key(&item.name);
        if !nk.is_empty() && self.name_keys.contains(&nk) {
            return true;
        }
        if let Some(ref orig) = item.orig_title {
            let onk = favorite_name_key(orig);
            if !onk.is_empty() && self.name_keys.contains(&onk) {
                return true;
            }
        }
        false
    }

    pub fn matches_raw(&self, id: &str, url: &str, title: &str, orig_title: &str) -> bool {
        if !id.is_empty() {
            if self.keys.contains(id) || self.keys.contains(&format!("novinki:{id}")) {
                return true;
            }
            if let Some(stripped) = id.strip_prefix("novinki:")
                && self.keys.contains(stripped)
            {
                return true;
            }
            if let Some(stripped) = id.strip_prefix("novinki:card:")
                && (self.keys.contains(stripped) || self.keys.contains(&format!("novinki:{stripped}")))
            {
                return true;
            }
        }
        if !url.is_empty() && self.keys.contains(url) {
            return true;
        }
        let nk = favorite_name_key(title);
        if !nk.is_empty() && self.name_keys.contains(&nk) {
            return true;
        }
        let onk = favorite_name_key(orig_title);
        if !onk.is_empty() && self.name_keys.contains(&onk) {
            return true;
        }
        false
    }
}

#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct EpgLiveChannelInfo {
    pub icon: String,
    pub programs: Vec<EpgProgram>,
}

fn norm_epg_exact(raw: &str) -> String {
    raw.trim()
        .to_lowercase()
        .replace('ё', "е")
        .chars()
        .filter(|c| c.is_alphanumeric())
        .collect()
}

/// Strips parenthetical/bracketed tags like `(+4)`, `(FHD)`, `[RU]` and trailing quality markers
/// (`HD`, `FHD`, `UHD`, `4K`, `SD`, `Orig`, `50`, `HEVC`) matching webOS `channelEpgId`.
fn norm_epg_name(raw: &str) -> String {
    let lower = raw.trim().to_lowercase().replace('ё', "е");
    let mut no_brackets = String::with_capacity(lower.len());
    let mut p_depth: i32 = 0;
    let mut b_depth: i32 = 0;
    for ch in lower.chars() {
        match ch {
            '(' => p_depth += 1,
            ')' => p_depth = (p_depth - 1).max(0),
            '[' => b_depth += 1,
            ']' => b_depth = (b_depth - 1).max(0),
            _ if p_depth == 0 && b_depth == 0 => no_brackets.push(ch),
            _ => {}
        }
    }
    let mut words: Vec<String> = Vec::new();
    let mut cur = String::new();
    for ch in no_brackets.chars() {
        if ch.is_alphanumeric() {
            cur.push(ch);
        } else if !cur.is_empty() {
            words.push(std::mem::take(&mut cur));
        }
    }
    if !cur.is_empty() {
        words.push(cur);
    }
    const SUFFIX_NOISE: &[&str] = &[
        "hd", "fhd", "uhd", "4k", "sd", "orig", "original", "50", "50fps", "hevc", "h265", "ru", "ua", "by", "kz",
    ];
    while words.len() > 1 {
        if let Some(last) = words.last()
            && SUFFIX_NOISE.contains(&last.as_str())
        {
            words.pop();
        } else {
            break;
        }
    }
    words.concat()
}

fn resolve_epg_channel_id(
    conn: &Connection,
    channel_id: &str,
    channel_name: Option<&str>,
) -> Option<String> {
    if !channel_id.is_empty() {
        let direct: Option<String> = conn
            .query_row(
                "SELECT channel_id FROM epg_programs WHERE channel_id = ?1 LIMIT 1",
                params![channel_id],
                |r| r.get(0),
            )
            .optional()
            .unwrap_or(None);
        if direct.is_some() {
            return direct;
        }
    }
    let want_id_ex = norm_epg_exact(channel_id);
    let want_id_st = norm_epg_name(channel_id);
    let want_nm_ex = channel_name.map(norm_epg_exact).unwrap_or_default();
    let want_nm_st = channel_name.map(norm_epg_name).unwrap_or_default();
    if want_id_ex.is_empty() && want_nm_ex.is_empty() {
        return None;
    }
    let mut stmt = conn
        .prepare("SELECT channel_id, display_name FROM epg_channels")
        .ok()?;
    let rows = stmt
        .query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))
        .ok()?;
    let mut fallback_cid: Option<String> = None;
    for (cid, dname) in rows.flatten() {
        for alias in dname.split('\t') {
            let ex = norm_epg_exact(alias);
            if (!want_nm_ex.is_empty() && ex == want_nm_ex) || (!want_id_ex.is_empty() && ex == want_id_ex) {
                return Some(cid);
            }
            if fallback_cid.is_none() {
                let st = norm_epg_name(alias);
                if (!want_nm_st.is_empty() && st == want_nm_st) || (!want_id_st.is_empty() && st == want_id_st) {
                    fallback_cid = Some(cid.clone());
                }
            }
        }
    }
    fallback_cid
}
