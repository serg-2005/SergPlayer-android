use crate::episode_parse::parse_episode_info;
use crate::models::{
    AppSettings, EdgeGatewayNode, EpgProgram, FamilyProfile, FavoriteRecord, HistoryRecord,
    ManualSkipRange, MediaItem, SeriesProgressRecord, SeriesTrackPref, SourceMirror, SourceRecord,
    StoredSeriesSkipEntry, UserParserRecord, favorite_name_key, item_key, now_millis, now_unix,
};
use crate::watch_identity::{
    canonical_watch_id, clean_release_title, ensure_millis, episode_ordinal, extract_info_hash,
    format_episode_badge, is_badge_covered, is_generic_watch_title, normalize_card_id,
    normalize_episode_tag, normalize_series_key_canonical, normalize_title_key,
    normalize_translit_candidate, pick_best_display_title, titles_compatible,
    transliterate_ru_to_lat_keys,
};
use rusqlite::{Connection, OptionalExtension, params};
use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::sync::{Arc, Mutex};

pub const DEFAULT_PROFILE_ID: &str = "default";
pub const PROFILE_COLORS: &[&str] = &[
    "#3b82f6", "#8b5cf6", "#10b981", "#f59e0b", "#ef4444", "#ec4899",
];
const CATALOG_SYNC_VERSION: i32 = 2;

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

        // Family Profiles & per-profile 4-block storage (favorites, watch, skip ranges, track prefs)
        conn.execute_batch(
            "
            CREATE TABLE IF NOT EXISTS profiles (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                color TEXT NOT NULL,
                kids INTEGER NOT NULL DEFAULT 0,
                pin TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                deleted_at INTEGER
            );
            CREATE TABLE IF NOT EXISTS favorites_v2 (
                profile_id TEXT NOT NULL,
                key TEXT NOT NULL,
                item_json TEXT NOT NULL,
                added_at INTEGER NOT NULL,
                PRIMARY KEY (profile_id, key)
            );
            CREATE TABLE IF NOT EXISTS history_v2 (
                profile_id TEXT NOT NULL,
                key TEXT NOT NULL,
                item_json TEXT NOT NULL,
                position_ms INTEGER NOT NULL DEFAULT 0,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                watched_at INTEGER NOT NULL,
                page_url TEXT,
                card_url TEXT,
                torrent_url TEXT,
                PRIMARY KEY (profile_id, key)
            );
            CREATE INDEX IF NOT EXISTS idx_history_v2_watched ON history_v2(profile_id, watched_at DESC);
            CREATE TABLE IF NOT EXISTS series_progress_v2 (
                profile_id TEXT NOT NULL,
                series_key TEXT NOT NULL,
                card_id TEXT,
                kp_id TEXT,
                imdb_id TEXT,
                btih TEXT,
                title TEXT NOT NULL,
                logo TEXT,
                watched_json TEXT NOT NULL,
                last_season INTEGER NOT NULL DEFAULT 0,
                last_episode INTEGER NOT NULL DEFAULT 0,
                total_episodes INTEGER NOT NULL DEFAULT 0,
                known_latest_num INTEGER NOT NULL DEFAULT 0,
                new_episode_label TEXT,
                sync_ver INTEGER NOT NULL DEFAULT 2,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (profile_id, series_key)
            );
            CREATE TABLE IF NOT EXISTS skip_ranges_v1 (
                profile_id TEXT NOT NULL,
                series_key TEXT NOT NULL,
                value_json TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (profile_id, series_key)
            );
            CREATE TABLE IF NOT EXISTS track_prefs_v1 (
                profile_id TEXT NOT NULL,
                series_key TEXT NOT NULL,
                value_json TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (profile_id, series_key)
            );
            CREATE TABLE IF NOT EXISTS sync_tombstones_v1 (
                profile_id TEXT NOT NULL,
                domain TEXT NOT NULL,
                key TEXT NOT NULL,
                deleted_at_ms INTEGER NOT NULL,
                PRIMARY KEY (profile_id, domain, key)
            );
            ",
        )
        .map_err(|e| format!("init profile schema: {e}"))?;

        ensure_default_profile_conn(&conn);
        migrate_legacy_to_v2_conn(&conn);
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

    // ─── Profiles ───────────────────────────────────────────────────

    pub fn list_profiles_all(&self) -> Vec<FamilyProfile> {
        let Ok(conn) = self.conn.lock() else {
            return vec![default_family_profile()];
        };
        list_profiles_conn(&conn)
    }

    pub fn list_profiles_active(&self) -> Vec<FamilyProfile> {
        self.list_profiles_all()
            .into_iter()
            .filter(|p| p.deleted_at.is_none())
            .collect()
    }

    pub fn active_profile_id(&self) -> String {
        let Ok(conn) = self.conn.lock() else {
            return DEFAULT_PROFILE_ID.to_string();
        };
        active_profile_id_conn(&conn)
    }

    pub fn ask_profile_on_start(&self) -> bool {
        self.get_kv_setting("profiles_ask_on_start")
            .is_some_and(|v| v == "1" || v.eq_ignore_ascii_case("true"))
    }

    pub fn set_ask_profile_on_start(&self, ask: bool) -> Result<(), String> {
        self.set_kv_setting("profiles_ask_on_start", if ask { "1" } else { "0" })
    }

    pub fn create_profile(
        &self,
        name: &str,
        color: Option<&str>,
        kids: bool,
        pin: Option<&str>,
    ) -> Result<FamilyProfile, String> {
        let existing = self.list_profiles_active();
        let used: HashSet<&str> = existing.iter().map(|p| p.color.as_str()).collect();
        let fallback_color = PROFILE_COLORS
            .iter()
            .copied()
            .find(|c| !used.contains(c))
            .unwrap_or(PROFILE_COLORS[existing.len() % PROFILE_COLORS.len()]);
        let picked_color = color
            .map(str::trim)
            .filter(|c| is_hex_color(c))
            .unwrap_or(fallback_color)
            .to_string();
        let clean_name = name.trim().chars().take(32).collect::<String>();
        let final_name = if clean_name.is_empty() {
            "Профиль".to_string()
        } else {
            clean_name
        };
        let clean_pin = sanitize_pin(pin);
        let now = now_millis();
        let id = format!("u_{:x}", now & 0xffff_ffff);
        let profile = FamilyProfile {
            id,
            name: final_name,
            color: picked_color,
            kids,
            pin: clean_pin,
            created_at: now,
            updated_at: now,
            deleted_at: None,
        };
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        upsert_profile_conn(&conn, &profile)?;
        Ok(profile)
    }

    pub fn update_profile(
        &self,
        id: &str,
        name: Option<&str>,
        color: Option<&str>,
        kids: Option<bool>,
        pin_patch: Option<Option<&str>>,
    ) -> Result<FamilyProfile, String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        let mut profile = list_profiles_conn(&conn)
            .into_iter()
            .find(|p| p.id == id && p.deleted_at.is_none())
            .ok_or_else(|| "Profile not found".to_string())?;
        if let Some(n) = name {
            let trimmed = n.trim().chars().take(32).collect::<String>();
            if !trimmed.is_empty() {
                profile.name = trimmed;
            }
        }
        if let Some(c) = color
            && is_hex_color(c.trim())
        {
            profile.color = c.trim().to_string();
        }
        if let Some(k) = kids {
            profile.kids = k;
        }
        if let Some(pp) = pin_patch {
            profile.pin = sanitize_pin(pp);
        }
        profile.updated_at = now_millis();
        upsert_profile_conn(&conn, &profile)?;
        Ok(profile)
    }

    pub fn upsert_profile_metadata(&self, incoming: &FamilyProfile) -> Result<FamilyProfile, String> {
        let clean_id = sanitize_profile_id(&incoming.id);
        if clean_id.is_empty() {
            return Err("Invalid profile id".into());
        }
        let clean = FamilyProfile {
            id: clean_id.clone(),
            name: if incoming.name.trim().is_empty() {
                if clean_id == DEFAULT_PROFILE_ID {
                    "Основной".into()
                } else {
                    clean_id.clone()
                }
            } else {
                incoming.name.trim().chars().take(32).collect()
            },
            color: if is_hex_color(&incoming.color) {
                incoming.color.clone()
            } else {
                PROFILE_COLORS[0].to_string()
            },
            kids: incoming.kids,
            pin: sanitize_pin(incoming.pin.as_deref()),
            created_at: ensure_millis(incoming.created_at),
            updated_at: ensure_millis(incoming.updated_at),
            deleted_at: if clean_id == DEFAULT_PROFILE_ID {
                None
            } else {
                incoming.deleted_at.map(ensure_millis).filter(|&t| t > 0)
            },
        };
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        let existing = list_profiles_conn(&conn).into_iter().find(|p| p.id == clean_id);
        if let Some(ex) = existing
            && clean.updated_at < ex.updated_at
        {
            return Ok(ex);
        }
        upsert_profile_conn(&conn, &clean)?;
        Ok(clean)
    }

    pub fn switch_profile(&self, id: &str) -> Result<FamilyProfile, String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        let target = list_profiles_conn(&conn)
            .into_iter()
            .find(|p| p.id == id && p.deleted_at.is_none())
            .ok_or_else(|| "Profile not found".to_string())?;
        conn.execute(
            "INSERT INTO settings(key, value) VALUES('active_profile_id', ?1)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![target.id],
        )
        .map_err(|e| e.to_string())?;
        Ok(target)
    }

    pub fn delete_profile(&self, id: &str) -> Result<String, String> {
        if id == DEFAULT_PROFILE_ID || id.trim().is_empty() {
            return Err("Cannot delete default profile".into());
        }
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        let all = list_profiles_conn(&conn);
        let alive_count = all.iter().filter(|p| p.deleted_at.is_none()).count();
        if alive_count <= 1 {
            return Err("Cannot delete last profile".into());
        }
        let Some(mut target) = all.into_iter().find(|p| p.id == id) else {
            return Err("Profile not found".into());
        };
        let now = now_millis();
        target.deleted_at = Some(now);
        target.updated_at = now;
        upsert_profile_conn(&conn, &target)?;
        for table in [
            "favorites_v2",
            "history_v2",
            "series_progress_v2",
            "skip_ranges_v1",
            "track_prefs_v1",
            "sync_tombstones_v1",
        ] {
            let sql = format!("DELETE FROM {table} WHERE profile_id = ?1");
            let _ = conn.execute(&sql, params![id]);
        }
        let current = active_profile_id_conn(&conn);
        if current == id {
            let _ = conn.execute(
                "INSERT INTO settings(key, value) VALUES('active_profile_id', ?1)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                params![DEFAULT_PROFILE_ID],
            );
            Ok(DEFAULT_PROFILE_ID.to_string())
        } else {
            Ok(current)
        }
    }

    // ─── Tombstones ─────────────────────────────────────────────────

    pub fn list_tombstones(&self, profile_id: &str, domain: &str) -> HashMap<String, i64> {
        let mut out = HashMap::new();
        let Ok(conn) = self.conn.lock() else {
            return out;
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT key, deleted_at_ms FROM sync_tombstones_v1 WHERE profile_id = ?1 AND domain = ?2",
        ) else {
            return out;
        };
        if let Ok(rows) = stmt.query_map(params![profile_id, domain], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?))
        }) {
            for (k, v) in rows.flatten() {
                if v > 0 {
                    out.insert(k, v);
                }
            }
        }
        out
    }

    pub fn replace_tombstones(
        &self,
        profile_id: &str,
        domain: &str,
        map: &HashMap<String, i64>,
    ) -> Result<(), String> {
        let mut conn = self.conn.lock().map_err(|e| e.to_string())?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM sync_tombstones_v1 WHERE profile_id = ?1 AND domain = ?2",
            params![profile_id, domain],
        )
        .map_err(|e| e.to_string())?;
        for (k, v) in map {
            if *v > 0 && !k.is_empty() {
                tx.execute(
                    "INSERT INTO sync_tombstones_v1(profile_id, domain, key, deleted_at_ms) VALUES(?1, ?2, ?3, ?4)",
                    params![profile_id, domain, k, ensure_millis(*v)],
                )
                .map_err(|e| e.to_string())?;
            }
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    // ─── Favorites ──────────────────────────────────────────────────

    pub fn favorite_keys(&self) -> HashSet<String> {
        let Ok(conn) = self.conn.lock() else {
            return HashSet::new();
        };
        let pid = active_profile_id_conn(&conn);
        let Ok(mut stmt) = conn.prepare("SELECT key FROM favorites_v2 WHERE profile_id = ?1") else {
            return HashSet::new();
        };
        stmt.query_map(params![pid], |r| r.get::<_, String>(0))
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
        let pid = self.active_profile_id();
        self.list_favorites_for_profile(&pid)
    }

    pub fn list_favorites_for_profile(&self, profile_id: &str) -> Vec<FavoriteRecord> {
        let Ok(conn) = self.conn.lock() else {
            return Vec::new();
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT key, item_json, added_at FROM favorites_v2 WHERE profile_id = ?1 ORDER BY added_at DESC",
        ) else {
            return Vec::new();
        };
        stmt.query_map(params![profile_id], |r| {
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

    pub fn replace_favorites_for_profile(
        &self,
        profile_id: &str,
        records: &[FavoriteRecord],
    ) -> Result<(), String> {
        let mut conn = self.conn.lock().map_err(|e| e.to_string())?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM favorites_v2 WHERE profile_id = ?1",
            params![profile_id],
        )
        .map_err(|e| e.to_string())?;
        for rec in records {
            let mut saved = rec.item.clone();
            saved.is_favorite = true;
            let raw = serde_json::to_string(&saved).map_err(|e| e.to_string())?;
            tx.execute(
                "INSERT INTO favorites_v2(profile_id, key, item_json, added_at) VALUES(?1, ?2, ?3, ?4)
                 ON CONFLICT(profile_id, key) DO UPDATE SET item_json = excluded.item_json, added_at = excluded.added_at",
                params![profile_id, rec.key, raw, rec.added_at],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn toggle_favorite(&self, item: &MediaItem) -> Result<bool, String> {
        let key = item_key(item);
        let nk = favorite_name_key(&item.name);
        let onk = item.orig_title.as_deref().map(favorite_name_key).unwrap_or_default();
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        let pid = active_profile_id_conn(&conn);
        let now_ms = now_millis();
        let norm_item_card_id = normalize_card_id(&item.id);
        let cid = canonical_watch_id(
            item.kp_id.as_deref(),
            item.imdb_id.as_deref(),
            Some(norm_item_card_id.as_str()).filter(|s| !s.is_empty()),
            Some(&item.url),
            item.card_url.as_deref(),
            Some(&item.name),
            &key,
        );
        let exists: Option<String> = conn
            .query_row(
                "SELECT key FROM favorites_v2 WHERE profile_id = ?1 AND key = ?2",
                params![pid, key],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if exists.is_some() {
            conn.execute(
                "DELETE FROM favorites_v2 WHERE profile_id = ?1 AND key = ?2",
                params![pid, key],
            )
            .map_err(|e| e.to_string())?;
            record_tombstone_conn(&conn, &pid, "favorites", &key, now_ms);
            record_tombstone_conn(&conn, &pid, "favorites", &cid, now_ms);
            return Ok(false);
        }
        // Also check cross-catalog match (e.g. favorited in Novinki, untoggled in Rutor)
        let mut matched_key: Option<String> = None;
        if (!nk.is_empty() || !onk.is_empty())
            && let Ok(mut stmt) = conn.prepare("SELECT key, item_json FROM favorites_v2 WHERE profile_id = ?1")
            && let Ok(rows) =
                stmt.query_map(params![pid], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))
        {
            for (ek, raw) in rows.flatten() {
                if let Ok(existing) = serde_json::from_str::<MediaItem>(&raw) {
                    let enk = favorite_name_key(&existing.name);
                    let eonk = existing
                        .orig_title
                        .as_deref()
                        .map(favorite_name_key)
                        .unwrap_or_default();
                    if (!nk.is_empty() && (enk == nk || eonk == nk))
                        || (!onk.is_empty() && (enk == onk || eonk == onk))
                    {
                        matched_key = Some(ek);
                        break;
                    }
                }
            }
        }
        if let Some(mk) = matched_key {
            conn.execute(
                "DELETE FROM favorites_v2 WHERE profile_id = ?1 AND key = ?2",
                params![pid, mk],
            )
            .map_err(|e| e.to_string())?;
            record_tombstone_conn(&conn, &pid, "favorites", &mk, now_ms);
            record_tombstone_conn(&conn, &pid, "favorites", &cid, now_ms);
            return Ok(false);
        }
        clear_tombstone_conn(&conn, &pid, "favorites", &key);
        clear_tombstone_conn(&conn, &pid, "favorites", &cid);
        let mut saved = item.clone();
        saved.is_favorite = true;
        let raw = serde_json::to_string(&saved).map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO favorites_v2(profile_id, key, item_json, added_at) VALUES(?1, ?2, ?3, ?4)",
            params![pid, key, raw, now_ms],
        )
        .map_err(|e| e.to_string())?;
        Ok(true)
    }

    // ─── History / Continue watching ────────────────────────────────

    pub fn list_history(&self, limit: usize) -> Vec<HistoryRecord> {
        let pid = self.active_profile_id();
        self.list_history_for_profile(&pid, limit, true)
    }

    pub fn list_history_for_profile(
        &self,
        profile_id: &str,
        limit: usize,
        mark_favorites: bool,
    ) -> Vec<HistoryRecord> {
        let favs = if mark_favorites {
            Some(self.favorite_matcher())
        } else {
            None
        };
        let Ok(conn) = self.conn.lock() else {
            return Vec::new();
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT key, item_json, position_ms, duration_ms, watched_at, page_url, card_url, torrent_url
             FROM history_v2 WHERE profile_id = ?1 ORDER BY watched_at DESC LIMIT ?2",
        ) else {
            return Vec::new();
        };
        stmt.query_map(params![profile_id, limit as i64], |r| {
            let key: String = r.get(0)?;
            let raw: String = r.get(1)?;
            let mut item: MediaItem = serde_json::from_str(&raw).unwrap_or_default();
            if let Some(ref fm) = favs {
                item.is_favorite = fm.matches_item(&item);
            }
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

    pub fn replace_history_for_profile(
        &self,
        profile_id: &str,
        records: &[HistoryRecord],
    ) -> Result<(), String> {
        let mut conn = self.conn.lock().map_err(|e| e.to_string())?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM history_v2 WHERE profile_id = ?1",
            params![profile_id],
        )
        .map_err(|e| e.to_string())?;
        for rec in records {
            let raw = serde_json::to_string(&rec.item).map_err(|e| e.to_string())?;
            tx.execute(
                "INSERT INTO history_v2(profile_id, key, item_json, position_ms, duration_ms, watched_at, page_url, card_url, torrent_url)
                 VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
                 ON CONFLICT(profile_id, key) DO UPDATE SET
                   item_json = excluded.item_json,
                   position_ms = excluded.position_ms,
                   duration_ms = excluded.duration_ms,
                   watched_at = excluded.watched_at,
                   page_url = excluded.page_url,
                   card_url = excluded.card_url,
                   torrent_url = excluded.torrent_url",
                params![
                    profile_id,
                    rec.key,
                    raw,
                    rec.position_ms.max(0),
                    rec.duration_ms.max(0),
                    rec.watched_at,
                    rec.page_url,
                    rec.card_url,
                    rec.torrent_url,
                ],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn get_history_position(&self, key: &str) -> Option<(i64, i64)> {
        let conn = self.conn.lock().ok()?;
        let pid = active_profile_id_conn(&conn);
        conn.query_row(
            "SELECT position_ms, duration_ms FROM history_v2 WHERE profile_id = ?1 AND key = ?2",
            params![pid, key],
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
        let pid = active_profile_id_conn(&conn);
        let now_s = now_unix();
        let norm_item_card_id = normalize_card_id(&item.id);
        let cid = canonical_watch_id(
            item.kp_id.as_deref(),
            item.imdb_id.as_deref(),
            Some(norm_item_card_id.as_str()).filter(|s| !s.is_empty()),
            Some(&item.url),
            card_url.or(page_url),
            Some(&item.name),
            &key,
        );
        clear_tombstone_conn(&conn, &pid, "watch", &key);
        clear_tombstone_conn(&conn, &pid, "watch", &cid);
        conn.execute(
            "INSERT INTO history_v2(profile_id, key, item_json, position_ms, duration_ms, watched_at, page_url, card_url, torrent_url)
             VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
             ON CONFLICT(profile_id, key) DO UPDATE SET
               item_json = excluded.item_json,
               position_ms = excluded.position_ms,
               duration_ms = excluded.duration_ms,
               watched_at = excluded.watched_at,
               page_url = COALESCE(excluded.page_url, history_v2.page_url),
               card_url = COALESCE(excluded.card_url, history_v2.card_url),
               torrent_url = COALESCE(excluded.torrent_url, history_v2.torrent_url)",
            params![
                pid,
                key,
                raw,
                position_ms.max(0),
                duration_ms.max(0),
                now_s,
                page_url.filter(|s| !s.is_empty()),
                card_url.filter(|s| !s.is_empty()),
                torrent_url.filter(|s| !s.is_empty())
            ],
        )
        .map_err(|e| e.to_string())?;
        // If playing an episode covers a pending newEpisodeLabel on series_progress_v2, clear it now.
        if let Some(ep) = parse_episode_info(&item.name) {
            let norm_cid = card_url
                .map(normalize_card_id)
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| normalize_card_id(&item.id));
            let ord = episode_ordinal(ep.season, ep.episode);
            let _ = clear_series_badge_if_covered_conn(
                &conn,
                &pid,
                &norm_cid,
                &item.name,
                ep.season.unwrap_or(0),
                ep.episode,
                ord,
            );
        }
        Ok(())
    }

    pub fn delete_history(&self, key: &str) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        let pid = active_profile_id_conn(&conn);
        let now_ms = now_millis();
        let row = conn
            .query_row(
                "SELECT item_json, page_url, card_url FROM history_v2 WHERE profile_id = ?1 AND key = ?2",
                params![pid, key],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, Option<String>>(1)?,
                        r.get::<_, Option<String>>(2)?,
                    ))
                },
            )
            .optional()
            .ok()
            .flatten();
        record_history_tombstone_conn(
            &conn,
            &pid,
            key,
            row.as_ref().map(|r| r.0.as_str()),
            row.as_ref().and_then(|r| r.1.as_deref()),
            row.as_ref().and_then(|r| r.2.as_deref()),
            now_ms,
        );
        conn.execute(
            "DELETE FROM history_v2 WHERE profile_id = ?1 AND key = ?2",
            params![pid, key],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn clear_history(&self) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        let pid = active_profile_id_conn(&conn);
        let now_ms = now_millis();
        if let Ok(mut stmt) = conn.prepare(
            "SELECT key, item_json, page_url, card_url FROM history_v2 WHERE profile_id = ?1",
        ) && let Ok(rows) = stmt.query_map(params![pid], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, Option<String>>(2)?,
                r.get::<_, Option<String>>(3)?,
            ))
        }) {
            for (k, raw, page_url, card_url) in rows.flatten() {
                record_history_tombstone_conn(
                    &conn,
                    &pid,
                    &k,
                    Some(&raw),
                    page_url.as_deref(),
                    card_url.as_deref(),
                    now_ms,
                );
            }
        }
        if let Ok(mut stmt) = conn.prepare(
            "SELECT series_key, card_id, kp_id, imdb_id, title FROM series_progress_v2 WHERE profile_id = ?1",
        ) && let Ok(rows) = stmt.query_map(params![pid], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, Option<String>>(1)?,
                r.get::<_, Option<String>>(2)?,
                r.get::<_, Option<String>>(3)?,
                r.get::<_, String>(4)?,
            ))
        }) {
            for (k, card_id, kp_id, imdb_id, title) in rows.flatten() {
                record_tombstone_conn(&conn, &pid, "watch", &k, now_ms);
                let norm_card = card_id.as_deref().map(normalize_card_id).unwrap_or_default();
                if !norm_card.is_empty() {
                    record_tombstone_conn(&conn, &pid, "watch", &format!("card:{norm_card}"), now_ms);
                }
                let cid = canonical_watch_id(
                    kp_id.as_deref(),
                    imdb_id.as_deref(),
                    card_id.as_deref(),
                    None,
                    None,
                    Some(&title),
                    &k,
                );
                record_tombstone_conn(&conn, &pid, "watch", &cid, now_ms);
            }
        }
        conn.execute("DELETE FROM history_v2 WHERE profile_id = ?1", params![pid])
            .map_err(|e| e.to_string())?;
        conn.execute("DELETE FROM series_progress_v2 WHERE profile_id = ?1", params![pid])
            .ok();
        Ok(())
    }

    // ─── Series Progress ────────────────────────────────────────────

    #[expect(
        clippy::too_many_arguments,
        reason = "SQLite upsert mirrors JSON-RPC series.saveProgress payload fields"
    )]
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
        self.save_series_progress_ext(
            series_key,
            card_id,
            None,
            None,
            None,
            title,
            None,
            episode_tag,
            season,
            episode,
            total_episodes,
        )
    }

    #[expect(
        clippy::too_many_arguments,
        reason = "SQLite upsert mirrors canonical cross-platform series progress fields"
    )]
    pub fn save_series_progress_ext(
        &self,
        series_key: &str,
        card_id: Option<&str>,
        kp_id: Option<&str>,
        imdb_id: Option<&str>,
        btih: Option<&str>,
        title: &str,
        logo: Option<&str>,
        episode_tag: &str,
        season: i32,
        episode: i32,
        total_episodes: i32,
    ) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        let pid = active_profile_id_conn(&conn);
        let clean_cid = card_id
            .map(normalize_card_id)
            .filter(|s| !s.is_empty());
        let clean_kp = kp_id.map(str::trim).filter(|s| !s.is_empty()).map(str::to_string);
        let clean_imdb = imdb_id
            .map(|s| s.trim().to_ascii_lowercase())
            .filter(|s| !s.is_empty());
        let clean_btih = btih
            .and_then(extract_info_hash)
            .or_else(|| btih.map(|s| s.trim().to_ascii_lowercase()).filter(|s| s.len() == 40));
        let clean_title = clean_release_title(title);
        let final_title = if clean_title.is_empty() { title.trim().to_string() } else { clean_title };
        let canonical_key = if let Some(ref c) = clean_cid {
            format!("card:{c}")
        } else if let Some(ref k) = clean_kp {
            let digits: String = k.chars().filter(|ch| ch.is_ascii_digit()).collect();
            if !digits.is_empty() { format!("kp:{digits}") } else { normalize_series_key_canonical(series_key) }
        } else if let Some(ref im) = clean_imdb {
            format!("imdb:{im}")
        } else if let Some(ref b) = clean_btih {
            format!("btih:{b}")
        } else {
            let nk = normalize_series_key_canonical(series_key);
            if !nk.is_empty() { nk } else {
                let tk = normalize_title_key(&final_title);
                if !tk.is_empty() { format!("title:{tk}") } else { series_key.to_string() }
            }
        };

        let existing_all = list_series_conn(&conn, &pid);
        let probe_norm = normalize_title_key(&final_title);
        let mut matched: Vec<SeriesProgressRecord> = Vec::new();
        for rec in existing_all {
            let same = rec.series_key == canonical_key
                || rec.series_key == series_key
                || (clean_cid.is_some() && rec.card_id.as_deref().map(normalize_card_id) == clean_cid)
                || (clean_kp.is_some() && rec.kp_id.as_deref() == clean_kp.as_deref())
                || (clean_btih.is_some() && rec.btih.as_deref() == clean_btih.as_deref())
                || (!probe_norm.is_empty()
                    && !is_generic_watch_title(&probe_norm)
                    && normalize_title_key(&rec.title) == probe_norm
                    && (clean_cid.is_none() || rec.card_id.is_none() || rec.card_id.as_deref().map(normalize_card_id) == clean_cid));
            if same {
                matched.push(rec);
            }
        }

        let mut watched: Vec<String> = Vec::new();
        let mut merged_cid = clean_cid.clone();
        let mut merged_kp = clean_kp.clone();
        let mut merged_imdb = clean_imdb.clone();
        let mut merged_btih = clean_btih.clone();
        let mut merged_logo = logo.filter(|s| !s.is_empty()).map(str::to_string);
        let mut merged_title = final_title.clone();
        let mut merged_total = total_episodes;
        let mut prev_known_latest = 0;
        let mut prev_badge: Option<String> = None;

        for m in &matched {
            for w in &m.watched_episodes {
                if !watched.contains(w) {
                    watched.push(w.clone());
                }
            }
            if merged_cid.is_none() { merged_cid = m.card_id.clone(); }
            if merged_kp.is_none() { merged_kp = m.kp_id.clone(); }
            if merged_imdb.is_none() { merged_imdb = m.imdb_id.clone(); }
            if merged_btih.is_none() { merged_btih = m.btih.clone(); }
            if merged_logo.is_none() { merged_logo = m.logo.clone(); }
            merged_title = pick_best_display_title(&[&merged_title, &m.title]);
            merged_total = merged_total.max(m.total_episodes);
            prev_known_latest = prev_known_latest.max(m.known_latest_num);
            if prev_badge.is_none() { prev_badge = m.new_episode_label.clone(); }
        }

        let norm_ep_tag = if episode > 0 {
            normalize_episode_tag(if season > 0 { Some(season) } else { None }, episode)
        } else {
            episode_tag.trim().to_string()
        };
        if !norm_ep_tag.is_empty() && !watched.iter().any(|x| x.eq_ignore_ascii_case(&norm_ep_tag)) {
            watched.push(norm_ep_tag);
        }
        let cur_ord = if episode > 0 { episode_ordinal(if season > 0 { Some(season) } else { None }, episode) } else { 0 };
        let known_latest = prev_known_latest.max(cur_ord);
        let next_badge = prev_badge.filter(|b| {
            cur_ord < prev_known_latest && !is_badge_covered(b, &watched, season, episode)
        });
        let w_json = serde_json::to_string(&watched).unwrap_or_else(|_| "[]".into());
        let now_ms = now_millis();

        for m in &matched {
            if m.series_key != canonical_key {
                let _ = conn.execute(
                    "DELETE FROM series_progress_v2 WHERE profile_id = ?1 AND series_key = ?2",
                    params![pid, m.series_key],
                );
            }
        }
        clear_tombstone_conn(&conn, &pid, "watch", &canonical_key);
        if let Some(ref c) = merged_cid {
            clear_tombstone_conn(&conn, &pid, "watch", &format!("card:{c}"));
        }

        conn.execute(
            "INSERT INTO series_progress_v2(profile_id, series_key, card_id, kp_id, imdb_id, btih, title, logo, watched_json, last_season, last_episode, total_episodes, known_latest_num, new_episode_label, sync_ver, updated_at)
             VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16)
             ON CONFLICT(profile_id, series_key) DO UPDATE SET
               card_id = COALESCE(excluded.card_id, series_progress_v2.card_id),
               kp_id = COALESCE(excluded.kp_id, series_progress_v2.kp_id),
               imdb_id = COALESCE(excluded.imdb_id, series_progress_v2.imdb_id),
               btih = COALESCE(excluded.btih, series_progress_v2.btih),
               title = excluded.title,
               logo = COALESCE(excluded.logo, series_progress_v2.logo),
               watched_json = excluded.watched_json,
               last_season = excluded.last_season,
               last_episode = excluded.last_episode,
               total_episodes = MAX(series_progress_v2.total_episodes, excluded.total_episodes),
               known_latest_num = MAX(series_progress_v2.known_latest_num, excluded.known_latest_num),
               new_episode_label = excluded.new_episode_label,
               sync_ver = excluded.sync_ver,
               updated_at = excluded.updated_at",
            params![
                pid,
                canonical_key,
                merged_cid,
                merged_kp,
                merged_imdb,
                merged_btih,
                merged_title,
                merged_logo,
                w_json,
                season,
                episode,
                merged_total,
                known_latest,
                next_badge,
                CATALOG_SYNC_VERSION,
                now_ms,
            ],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn list_series_progress(&self) -> Vec<SeriesProgressRecord> {
        let pid = self.active_profile_id();
        self.list_series_progress_for_profile(&pid)
    }

    pub fn list_series_progress_for_profile(&self, profile_id: &str) -> Vec<SeriesProgressRecord> {
        let Ok(conn) = self.conn.lock() else {
            return Vec::new();
        };
        list_series_conn(&conn, profile_id)
    }

    pub fn replace_series_progress_for_profile(
        &self,
        profile_id: &str,
        records: &[SeriesProgressRecord],
    ) -> Result<(), String> {
        let mut conn = self.conn.lock().map_err(|e| e.to_string())?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM series_progress_v2 WHERE profile_id = ?1",
            params![profile_id],
        )
        .map_err(|e| e.to_string())?;
        for r in records {
            let w_json = serde_json::to_string(&r.watched_episodes).unwrap_or_else(|_| "[]".into());
            tx.execute(
                "INSERT INTO series_progress_v2(profile_id, series_key, card_id, kp_id, imdb_id, btih, title, logo, watched_json, last_season, last_episode, total_episodes, known_latest_num, new_episode_label, sync_ver, updated_at)
                 VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16)
                 ON CONFLICT(profile_id, series_key) DO UPDATE SET
                   card_id = excluded.card_id,
                   kp_id = excluded.kp_id,
                   imdb_id = excluded.imdb_id,
                   btih = excluded.btih,
                   title = excluded.title,
                   logo = excluded.logo,
                   watched_json = excluded.watched_json,
                   last_season = excluded.last_season,
                   last_episode = excluded.last_episode,
                   total_episodes = excluded.total_episodes,
                   known_latest_num = excluded.known_latest_num,
                   new_episode_label = excluded.new_episode_label,
                   sync_ver = excluded.sync_ver,
                   updated_at = excluded.updated_at",
                params![
                    profile_id,
                    r.series_key,
                    r.card_id,
                    r.kp_id,
                    r.imdb_id,
                    r.btih,
                    r.title,
                    r.logo,
                    w_json,
                    r.last_season,
                    r.last_episode,
                    r.total_episodes,
                    r.known_latest_num,
                    r.new_episode_label,
                    if r.sync_ver > 0 { r.sync_ver } else { CATALOG_SYNC_VERSION },
                    ensure_millis(r.updated_at),
                ],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    // ─── Skip Ranges (per-profile) ──────────────────────────────────

    pub fn get_skip_ranges(&self, series_key: &str) -> Option<StoredSeriesSkipEntry> {
        let pid = self.active_profile_id();
        self.get_skip_ranges_for_profile(&pid, series_key)
    }

    pub fn get_skip_ranges_for_profile(
        &self,
        profile_id: &str,
        series_key: &str,
    ) -> Option<StoredSeriesSkipEntry> {
        let norm = normalize_series_key_canonical(series_key);
        let Ok(conn) = self.conn.lock() else {
            return None;
        };
        for candidate in [norm.as_str(), series_key.trim()] {
            if candidate.is_empty() {
                continue;
            }
            let raw: Option<String> = conn
                .query_row(
                    "SELECT value_json FROM skip_ranges_v1 WHERE profile_id = ?1 AND series_key = ?2",
                    params![profile_id, candidate],
                    |r| r.get(0),
                )
                .optional()
                .ok()
                .flatten();
            if let Some(s) = raw
                && let Ok(val) = serde_json::from_str::<StoredSeriesSkipEntry>(&s)
            {
                return Some(val);
            }
        }
        None
    }

    pub fn set_skip_ranges(
        &self,
        series_key: &str,
        intro: Option<ManualSkipRange>,
        preview: Option<ManualSkipRange>,
    ) -> Result<(), String> {
        let pid = self.active_profile_id();
        let norm = normalize_series_key_canonical(series_key);
        let key = if norm.is_empty() { series_key.trim() } else { &norm };
        if key.is_empty() {
            return Ok(());
        }
        let valid_intro = intro.filter(|r| r.start_sec >= 0 && r.end_sec > r.start_sec && (5..=300).contains(&(r.end_sec - r.start_sec)));
        let valid_preview = preview.filter(|r| r.start_sec >= 0 && r.end_sec > r.start_sec && (5..=300).contains(&(r.end_sec - r.start_sec)));
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        let now_ms = now_millis();
        if valid_intro.is_none() && valid_preview.is_none() {
            conn.execute(
                "DELETE FROM skip_ranges_v1 WHERE profile_id = ?1 AND (series_key = ?2 OR series_key = ?3)",
                params![pid, key, series_key.trim()],
            )
            .map_err(|e| e.to_string())?;
            record_tombstone_conn(&conn, &pid, "skip", key, now_ms);
            return Ok(());
        }
        clear_tombstone_conn(&conn, &pid, "skip", key);
        let entry = StoredSeriesSkipEntry {
            intro: valid_intro,
            preview: valid_preview,
            updated_at: now_ms,
        };
        let raw = serde_json::to_string(&entry).map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO skip_ranges_v1(profile_id, series_key, value_json, updated_at) VALUES(?1, ?2, ?3, ?4)
             ON CONFLICT(profile_id, series_key) DO UPDATE SET value_json = excluded.value_json, updated_at = excluded.updated_at",
            params![pid, key, raw, now_ms],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn list_skip_ranges_for_profile(
        &self,
        profile_id: &str,
    ) -> HashMap<String, StoredSeriesSkipEntry> {
        let mut out = HashMap::new();
        let Ok(conn) = self.conn.lock() else {
            return out;
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT series_key, value_json FROM skip_ranges_v1 WHERE profile_id = ?1",
        ) else {
            return out;
        };
        if let Ok(rows) = stmt.query_map(params![profile_id], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        }) {
            for (k, raw) in rows.flatten() {
                if let Ok(val) = serde_json::from_str::<StoredSeriesSkipEntry>(&raw) {
                    out.insert(k, val);
                }
            }
        }
        out
    }

    pub fn replace_skip_ranges_for_profile(
        &self,
        profile_id: &str,
        map: &HashMap<String, StoredSeriesSkipEntry>,
    ) -> Result<(), String> {
        let mut conn = self.conn.lock().map_err(|e| e.to_string())?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM skip_ranges_v1 WHERE profile_id = ?1",
            params![profile_id],
        )
        .map_err(|e| e.to_string())?;
        for (k, val) in map {
            if val.intro.is_none() && val.preview.is_none() {
                continue;
            }
            let raw = serde_json::to_string(val).map_err(|e| e.to_string())?;
            tx.execute(
                "INSERT INTO skip_ranges_v1(profile_id, series_key, value_json, updated_at) VALUES(?1, ?2, ?3, ?4)",
                params![profile_id, k, raw, ensure_millis(val.updated_at)],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn import_legacy_skip_prefs(&self, raw_json: &str) -> Result<(), String> {
        if self.get_kv_setting("skip_prefs_migrated_v1").as_deref() == Some("1") {
            return Ok(());
        }
        let Ok(root) = serde_json::from_str::<serde_json::Value>(raw_json) else {
            return Ok(());
        };
        let Some(obj) = root.as_object() else {
            return Ok(());
        };
        let now_ms = now_millis();
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        for (k, val) in obj {
            let key = normalize_series_key_canonical(k);
            if key.is_empty() {
                continue;
            }
            let parse_range = |v: Option<&serde_json::Value>| -> Option<ManualSkipRange> {
                let o = v?.as_object()?;
                let s = o.get("start").or_else(|| o.get("startSec"))?.as_i64()? as i32;
                let e = o.get("end").or_else(|| o.get("endSec"))?.as_i64()? as i32;
                if s >= 0 && e > s && (5..=300).contains(&(e - s)) {
                    Some(ManualSkipRange { start_sec: s, end_sec: e })
                } else {
                    None
                }
            };
            let intro = if val.get("intro").is_some() || val.get("preview").is_some() {
                parse_range(val.get("intro"))
            } else {
                parse_range(Some(val))
            };
            let preview = parse_range(val.get("preview"));
            if intro.is_none() && preview.is_none() {
                continue;
            }
            let entry = StoredSeriesSkipEntry {
                intro,
                preview,
                updated_at: now_ms,
            };
            if let Ok(raw) = serde_json::to_string(&entry) {
                let _ = conn.execute(
                    "INSERT OR IGNORE INTO skip_ranges_v1(profile_id, series_key, value_json, updated_at) VALUES(?1, ?2, ?3, ?4)",
                    params![DEFAULT_PROFILE_ID, key, raw, now_ms],
                );
            }
        }
        let _ = conn.execute(
            "INSERT INTO settings(key, value) VALUES('skip_prefs_migrated_v1', '1')
             ON CONFLICT(key) DO UPDATE SET value = '1'",
            [],
        );
        Ok(())
    }

    // ─── Track Prefs (per-profile) ──────────────────────────────────

    pub fn get_track_pref(&self, series_key: &str) -> Option<SeriesTrackPref> {
        let pid = self.active_profile_id();
        self.get_track_pref_for_profile(&pid, series_key)
    }

    pub fn get_track_pref_for_profile(
        &self,
        profile_id: &str,
        series_key: &str,
    ) -> Option<SeriesTrackPref> {
        let norm = normalize_series_key_canonical(series_key);
        let Ok(conn) = self.conn.lock() else {
            return None;
        };
        for candidate in [norm.as_str(), series_key.trim()] {
            if candidate.is_empty() {
                continue;
            }
            let raw: Option<String> = conn
                .query_row(
                    "SELECT value_json FROM track_prefs_v1 WHERE profile_id = ?1 AND series_key = ?2",
                    params![profile_id, candidate],
                    |r| r.get(0),
                )
                .optional()
                .ok()
                .flatten();
            if let Some(s) = raw
                && let Ok(val) = serde_json::from_str::<SeriesTrackPref>(&s)
            {
                return Some(val);
            }
        }
        None
    }

    pub fn set_track_pref(&self, series_key: &str, pref: &SeriesTrackPref) -> Result<(), String> {
        let pid = self.active_profile_id();
        let norm = normalize_series_key_canonical(series_key);
        let key = if norm.is_empty() { series_key.trim() } else { &norm };
        if key.is_empty() {
            return Ok(());
        }
        let conn = self.conn.lock().map_err(|e| e.to_string())?;
        let existing: Option<SeriesTrackPref> = conn
            .query_row(
                "SELECT value_json FROM track_prefs_v1 WHERE profile_id = ?1 AND series_key = ?2",
                params![pid, key],
                |r| r.get::<_, String>(0),
            )
            .optional()
            .ok()
            .flatten()
            .and_then(|s| serde_json::from_str(&s).ok());
        let merged = SeriesTrackPref {
            audio: pref.audio.clone().or_else(|| existing.as_ref().and_then(|e| e.audio.clone())),
            subtitle: pref.subtitle.clone().or_else(|| existing.as_ref().and_then(|e| e.subtitle.clone())),
            updated_at: now_millis(),
        };
        let raw = serde_json::to_string(&merged).map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO track_prefs_v1(profile_id, series_key, value_json, updated_at) VALUES(?1, ?2, ?3, ?4)
             ON CONFLICT(profile_id, series_key) DO UPDATE SET value_json = excluded.value_json, updated_at = excluded.updated_at",
            params![pid, key, raw, merged.updated_at],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn list_track_prefs_for_profile(
        &self,
        profile_id: &str,
    ) -> HashMap<String, SeriesTrackPref> {
        let mut out = HashMap::new();
        let Ok(conn) = self.conn.lock() else {
            return out;
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT series_key, value_json FROM track_prefs_v1 WHERE profile_id = ?1",
        ) else {
            return out;
        };
        if let Ok(rows) = stmt.query_map(params![profile_id], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        }) {
            for (k, raw) in rows.flatten() {
                if let Ok(val) = serde_json::from_str::<SeriesTrackPref>(&raw) {
                    out.insert(k, val);
                }
            }
        }
        out
    }

    pub fn replace_track_prefs_for_profile(
        &self,
        profile_id: &str,
        map: &HashMap<String, SeriesTrackPref>,
    ) -> Result<(), String> {
        let mut conn = self.conn.lock().map_err(|e| e.to_string())?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM track_prefs_v1 WHERE profile_id = ?1",
            params![profile_id],
        )
        .map_err(|e| e.to_string())?;
        for (k, val) in map {
            let raw = serde_json::to_string(val).map_err(|e| e.to_string())?;
            tx.execute(
                "INSERT INTO track_prefs_v1(profile_id, series_key, value_json, updated_at) VALUES(?1, ?2, ?3, ?4)",
                params![profile_id, k, raw, ensure_millis(val.updated_at)],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    /// Backfills missing posters, Russian titles and newEpisodeLabel against loaded vitrine JSON.
    pub fn sync_catalog_updates(&self, vitrine_json: &serde_json::Value) {
        #[derive(Clone)]
        struct CatMeta {
            id: String,
            kind: String,
            title: String,
            orig_title: String,
            kp_id: String,
            imdb_id: String,
            poster: String,
            badge: String,
            last_season: i32,
            last_episode: i32,
            total_episodes: i32,
        }

        let mut all_items: Vec<CatMeta> = Vec::new();
        let mut collect = |arr: &Vec<serde_json::Value>| {
            for it in arr {
                let Some(obj) = it.as_object() else { continue };
                let id = obj.get("id").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
                let title = obj.get("title").and_then(|v| v.as_str()).unwrap_or("").trim().to_string();
                if id.is_empty() || title.is_empty() {
                    continue;
                }
                all_items.push(CatMeta {
                    id,
                    kind: obj.get("kind").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                    title,
                    orig_title: obj.get("origTitle").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                    kp_id: obj.get("kpId").map(|v| match v {
                        serde_json::Value::String(s) => s.clone(),
                        serde_json::Value::Number(n) => n.to_string(),
                        _ => String::new(),
                    }).unwrap_or_default(),
                    imdb_id: obj.get("imdbId").and_then(|v| v.as_str()).unwrap_or("").to_lowercase(),
                    poster: obj.get("poster").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                    badge: obj.get("badge").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                    last_season: obj.get("lastSeason").and_then(|v| v.as_i64()).unwrap_or(0) as i32,
                    last_episode: obj.get("lastEpisode").and_then(|v| v.as_i64()).unwrap_or(0) as i32,
                    total_episodes: obj.get("totalEpisodes").and_then(|v| v.as_i64()).unwrap_or(0) as i32,
                });
            }
        };
        if let Some(rows) = vitrine_json.get("rows").and_then(|v| v.as_array()) {
            for r in rows {
                if let Some(items) = r.get("items").and_then(|v| v.as_array()) {
                    collect(items);
                }
            }
        }
        if let Some(items) = vitrine_json.get("items").and_then(|v| v.as_array()) {
            collect(items);
        }
        if all_items.is_empty() {
            return;
        }

        let mut by_id: HashMap<String, usize> = HashMap::new();
        let mut by_kp: HashMap<String, usize> = HashMap::new();
        let mut by_imdb: HashMap<String, usize> = HashMap::new();
        let mut by_title: HashMap<String, usize> = HashMap::new();
        let mut by_translit: HashMap<String, usize> = HashMap::new();
        for (idx, m) in all_items.iter().enumerate() {
            by_id.entry(normalize_card_id(&m.id)).or_insert(idx);
            if !m.kp_id.is_empty() { by_kp.entry(m.kp_id.clone()).or_insert(idx); }
            if !m.imdb_id.is_empty() { by_imdb.entry(m.imdb_id.clone()).or_insert(idx); }
            let nt = normalize_title_key(&m.title);
            if !nt.is_empty() { by_title.entry(nt).or_insert(idx); }
            if !m.orig_title.is_empty() {
                let ot = normalize_title_key(&m.orig_title);
                if !ot.is_empty() { by_title.entry(ot).or_insert(idx); }
                let otr = normalize_translit_candidate(&m.orig_title);
                if otr.len() >= 3 { by_translit.entry(otr).or_insert(idx); }
            }
            for tk in transliterate_ru_to_lat_keys(&m.title) {
                let n = normalize_translit_candidate(&tk);
                if n.len() >= 3 { by_translit.entry(n).or_insert(idx); }
            }
        }

        let Ok(conn) = self.conn.lock() else { return };
        let pid = active_profile_id_conn(&conn);
        let series_list = list_series_conn(&conn, &pid);
        for mut rec in series_list {
            let cid_norm = rec.card_id.as_deref().map(normalize_card_id).unwrap_or_default();
            let title_norm = normalize_title_key(&rec.title);
            let trans_norm = normalize_translit_candidate(&clean_release_title(&rec.title));
            let matched_idx = (!cid_norm.is_empty()).then(|| by_id.get(&cid_norm)).flatten()
                .or_else(|| rec.kp_id.as_deref().and_then(|k| by_kp.get(k)))
                .or_else(|| rec.imdb_id.as_deref().and_then(|im| by_imdb.get(&im.to_lowercase())))
                .or_else(|| by_title.get(&title_norm))
                .or_else(|| if trans_norm.len() >= 3 { by_translit.get(&trans_norm) } else { None })
                .copied();
            let Some(mi) = matched_idx else { continue };
            let m = &all_items[mi];
            if m.kind != "series" && m.kind != "tvshow" && !m.kind.is_empty() {
                continue;
            }
            if !titles_compatible(&rec.title, &m.title) && !titles_compatible(&rec.title, &m.orig_title) {
                continue;
            }
            let mut changed = false;
            let best_title = pick_best_display_title(&[&rec.title, &m.title]);
            if !best_title.is_empty() && best_title != rec.title {
                rec.title = best_title;
                changed = true;
            }
            if rec.card_id.is_none() {
                rec.card_id = Some(normalize_card_id(&m.id));
                changed = true;
            }
            if rec.kp_id.is_none() && !m.kp_id.is_empty() {
                rec.kp_id = Some(m.kp_id.clone());
                changed = true;
            }
            if rec.imdb_id.is_none() && !m.imdb_id.is_empty() {
                rec.imdb_id = Some(m.imdb_id.clone());
                changed = true;
            }
            if rec.logo.is_none() && !m.poster.is_empty() {
                rec.logo = Some(m.poster.clone());
                changed = true;
            }
            if m.total_episodes > rec.total_episodes {
                rec.total_episodes = m.total_episodes;
                changed = true;
            }
            let parsed_b = parse_episode_info(&m.badge);
            let latest_s = if m.last_season > 0 { Some(m.last_season) } else { parsed_b.as_ref().and_then(|p| p.season) };
            let latest_e = if m.last_episode > 0 { m.last_episode } else { parsed_b.as_ref().map(|p| p.episode).unwrap_or(0) };
            let cat_ord = if latest_e > 0 { episode_ordinal(latest_s, latest_e) } else { 0 };
            if rec.sync_ver < CATALOG_SYNC_VERSION {
                rec.sync_ver = CATALOG_SYNC_VERSION;
                rec.known_latest_num = rec.known_latest_num.max(cat_ord);
                rec.new_episode_label = None;
                changed = true;
            } else {
                if let Some(ref b) = rec.new_episode_label
                    && is_badge_covered(b, &rec.watched_episodes, rec.last_season, rec.last_episode)
                {
                    rec.new_episode_label = None;
                    changed = true;
                }
                if latest_e > 0 {
                    let lbl = format_episode_badge(latest_s, latest_e);
                    let covered = is_badge_covered(&lbl, &rec.watched_episodes, rec.last_season, rec.last_episode);
                    if cat_ord > rec.known_latest_num && !covered {
                        rec.known_latest_num = cat_ord;
                        rec.new_episode_label = Some(lbl);
                        changed = true;
                    } else if covered && cat_ord > rec.known_latest_num {
                        rec.known_latest_num = cat_ord;
                        changed = true;
                    }
                }
            }
            if changed {
                let _ = conn.execute(
                    "UPDATE series_progress_v2 SET card_id=?3, kp_id=?4, imdb_id=?5, title=?6, logo=?7, total_episodes=?8, known_latest_num=?9, new_episode_label=?10, sync_ver=?11 WHERE profile_id=?1 AND series_key=?2",
                    params![
                        pid, rec.series_key, rec.card_id, rec.kp_id, rec.imdb_id,
                        rec.title, rec.logo, rec.total_episodes, rec.known_latest_num,
                        rec.new_episode_label, rec.sync_ver,
                    ],
                );
            }
        }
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
        let mut direct_ids: HashSet<String> = HashSet::new();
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
                direct_ids.insert(cid.clone());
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
                if direct_ids.contains(tvg_id) {
                    cid = Some(tvg_id.to_string());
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
        !onk.is_empty() && self.name_keys.contains(&onk)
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

fn default_family_profile() -> FamilyProfile {
    let now = now_millis();
    FamilyProfile {
        id: DEFAULT_PROFILE_ID.to_string(),
        name: "Основной".to_string(),
        color: PROFILE_COLORS[0].to_string(),
        kids: false,
        pin: None,
        created_at: now,
        updated_at: now,
        deleted_at: None,
    }
}

fn is_hex_color(s: &str) -> bool {
    let bytes = s.as_bytes();
    bytes.len() == 7 && bytes[0] == b'#' && bytes[1..].iter().all(|b| b.is_ascii_hexdigit())
}

fn sanitize_profile_id(raw: &str) -> String {
    raw.trim()
        .to_ascii_lowercase()
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
        .take(32)
        .collect()
}

fn sanitize_pin(raw: Option<&str>) -> Option<String> {
    let s = raw?;
    let digits: String = s.chars().filter(|c| c.is_ascii_digit()).take(4).collect();
    if digits.len() == 4 { Some(digits) } else { None }
}

fn ensure_default_profile_conn(conn: &Connection) {
    let exists: Option<String> = conn
        .query_row(
            "SELECT id FROM profiles WHERE id = ?1",
            params![DEFAULT_PROFILE_ID],
            |r| r.get(0),
        )
        .optional()
        .ok()
        .flatten();
    if exists.is_none() {
        let p = default_family_profile();
        let _ = upsert_profile_conn(conn, &p);
    }
}

fn upsert_profile_conn(conn: &Connection, p: &FamilyProfile) -> Result<(), String> {
    conn.execute(
        "INSERT INTO profiles(id, name, color, kids, pin, created_at, updated_at, deleted_at)
         VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
         ON CONFLICT(id) DO UPDATE SET
           name = excluded.name,
           color = excluded.color,
           kids = excluded.kids,
           pin = excluded.pin,
           updated_at = excluded.updated_at,
           deleted_at = excluded.deleted_at",
        params![
            p.id,
            p.name,
            p.color,
            if p.kids { 1 } else { 0 },
            p.pin,
            p.created_at,
            p.updated_at,
            p.deleted_at,
        ],
    )
    .map_err(|e| e.to_string())?;
    Ok(())
}

fn list_profiles_conn(conn: &Connection) -> Vec<FamilyProfile> {
    let Ok(mut stmt) = conn.prepare(
        "SELECT id, name, color, kids, pin, created_at, updated_at, deleted_at FROM profiles ORDER BY created_at ASC",
    ) else {
        return vec![default_family_profile()];
    };
    let mut list: Vec<FamilyProfile> = stmt
        .query_map([], |r| {
            Ok(FamilyProfile {
                id: r.get(0)?,
                name: r.get(1)?,
                color: r.get(2)?,
                kids: r.get::<_, i64>(3)? != 0,
                pin: r.get(4)?,
                created_at: r.get(5)?,
                updated_at: r.get(6)?,
                deleted_at: r.get(7)?,
            })
        })
        .ok()
        .map(|rows| rows.flatten().collect())
        .unwrap_or_default();
    if !list.iter().any(|p| p.id == DEFAULT_PROFILE_ID) {
        list.insert(0, default_family_profile());
    }
    list
}

fn active_profile_id_conn(conn: &Connection) -> String {
    let raw: Option<String> = conn
        .query_row(
            "SELECT value FROM settings WHERE key = 'active_profile_id'",
            [],
            |r| r.get(0),
        )
        .optional()
        .ok()
        .flatten();
    if let Some(id) = raw
        && list_profiles_conn(conn)
            .iter()
            .any(|p| p.id == id && p.deleted_at.is_none())
    {
        return id;
    }
    DEFAULT_PROFILE_ID.to_string()
}

fn record_tombstone_conn(conn: &Connection, profile_id: &str, domain: &str, key: &str, ts_ms: i64) {
    if key.trim().is_empty() {
        return;
    }
    let _ = conn.execute(
        "INSERT INTO sync_tombstones_v1(profile_id, domain, key, deleted_at_ms) VALUES(?1, ?2, ?3, ?4)
         ON CONFLICT(profile_id, domain, key) DO UPDATE SET deleted_at_ms = MAX(sync_tombstones_v1.deleted_at_ms, excluded.deleted_at_ms)",
        params![profile_id, domain, key, ensure_millis(ts_ms)],
    );
}

/// Records tombstone keys that sync_v1's merge checks: the raw key, the
/// canonical watch id, and card/kp variants (webOS writes the same set).
fn record_history_tombstone_conn(
    conn: &Connection,
    profile_id: &str,
    key: &str,
    item_json: Option<&str>,
    page_url: Option<&str>,
    card_url: Option<&str>,
    ts_ms: i64,
) {
    record_tombstone_conn(conn, profile_id, "watch", key, ts_ms);
    let item: MediaItem = item_json
        .and_then(|raw| serde_json::from_str::<MediaItem>(raw).ok())
        .unwrap_or_default();
    let norm_card = normalize_card_id(&item.id);
    let cid = canonical_watch_id(
        item.kp_id.as_deref(),
        item.imdb_id.as_deref(),
        Some(norm_card.as_str()).filter(|s| !s.is_empty()),
        Some(&item.url),
        card_url.or(page_url),
        Some(&item.name),
        key,
    );
    record_tombstone_conn(conn, profile_id, "watch", &cid, ts_ms);
    if !norm_card.is_empty() {
        record_tombstone_conn(conn, profile_id, "watch", &format!("card:{norm_card}"), ts_ms);
    }
    if let Some(kp) = item.kp_id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        record_tombstone_conn(conn, profile_id, "watch", &format!("kp:{kp}"), ts_ms);
    }
}

fn clear_tombstone_conn(conn: &Connection, profile_id: &str, domain: &str, key: &str) {
    if key.trim().is_empty() {
        return;
    }
    let _ = conn.execute(
        "DELETE FROM sync_tombstones_v1 WHERE profile_id = ?1 AND domain = ?2 AND key = ?3",
        params![profile_id, domain, key],
    );
}

fn list_series_conn(conn: &Connection, profile_id: &str) -> Vec<SeriesProgressRecord> {
    let Ok(mut stmt) = conn.prepare(
        "SELECT series_key, card_id, kp_id, imdb_id, btih, title, logo, watched_json, last_season, last_episode, total_episodes, known_latest_num, new_episode_label, sync_ver, updated_at
         FROM series_progress_v2 WHERE profile_id = ?1 ORDER BY updated_at DESC",
    ) else {
        return Vec::new();
    };
    stmt.query_map(params![profile_id], |r| {
        let w_raw: String = r.get(7)?;
        Ok(SeriesProgressRecord {
            series_key: r.get(0)?,
            card_id: r.get(1)?,
            kp_id: r.get(2)?,
            imdb_id: r.get(3)?,
            btih: r.get(4)?,
            title: r.get(5)?,
            logo: r.get(6)?,
            watched_episodes: serde_json::from_str(&w_raw).unwrap_or_default(),
            last_season: r.get(8)?,
            last_episode: r.get(9)?,
            total_episodes: r.get(10)?,
            known_latest_num: r.get(11)?,
            new_episode_label: r.get(12)?,
            sync_ver: r.get(13)?,
            updated_at: r.get(14)?,
        })
    })
    .ok()
    .map(|rows| rows.flatten().collect())
    .unwrap_or_default()
}

fn clear_series_badge_if_covered_conn(
    conn: &Connection,
    profile_id: &str,
    card_id: &str,
    title: &str,
    season: i32,
    episode: i32,
    ord: i32,
) -> Result<(), String> {
    let list = list_series_conn(conn, profile_id);
    let tn = normalize_title_key(title);
    for rec in list {
        let Some(ref badge) = rec.new_episode_label else {
            continue;
        };
        let same_card = !card_id.is_empty() && rec.card_id.as_deref().map(normalize_card_id).as_deref() == Some(card_id);
        let same_title = !tn.is_empty() && normalize_title_key(&rec.title) == tn;
        if (same_card || same_title)
            && (ord >= rec.known_latest_num || is_badge_covered(badge, &rec.watched_episodes, season, episode))
        {
            let _ = conn.execute(
                "UPDATE series_progress_v2 SET new_episode_label = NULL, known_latest_num = MAX(known_latest_num, ?3) WHERE profile_id = ?1 AND series_key = ?2",
                params![profile_id, rec.series_key, ord],
            );
        }
    }
    Ok(())
}

fn migrate_legacy_to_v2_conn(conn: &Connection) {
    let already: Option<String> = conn
        .query_row(
            "SELECT value FROM settings WHERE key = 'profile_schema_v2_migrated'",
            [],
            |r| r.get(0),
        )
        .optional()
        .ok()
        .flatten();
    if already.as_deref() == Some("1") {
        return;
    }
    let _ = conn.execute(
        "INSERT OR IGNORE INTO favorites_v2(profile_id, key, item_json, added_at)
         SELECT 'default', key, item_json, added_at FROM favorites",
        [],
    );
    let _ = conn.execute(
        "INSERT OR IGNORE INTO history_v2(profile_id, key, item_json, position_ms, duration_ms, watched_at, page_url, card_url, torrent_url)
         SELECT 'default', key, item_json, position_ms, duration_ms, watched_at, page_url, card_url, torrent_url FROM history",
        [],
    );
    if let Ok(mut stmt) = conn.prepare(
        "SELECT series_key, card_id, title, watched_json, last_season, last_episode, total_episodes, updated_at FROM series_progress",
    ) && let Ok(rows) = stmt.query_map([], |r| {
        Ok((
            r.get::<_, String>(0)?,
            r.get::<_, Option<String>>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, String>(3)?,
            r.get::<_, i32>(4)?,
            r.get::<_, i32>(5)?,
            r.get::<_, i32>(6)?,
            r.get::<_, i64>(7)?,
        ))
    }) {
        for (skey, cid, title, wjson, ls, le, tot, upd) in rows.flatten() {
            let clean_cid = cid.as_deref().map(normalize_card_id).filter(|s| !s.is_empty());
            let clean_key = if let Some(ref c) = clean_cid {
                format!("card:{c}")
            } else {
                normalize_series_key_canonical(&skey)
            };
            let clean_title = clean_release_title(&title);
            let known = if le > 0 { episode_ordinal(if ls > 0 { Some(ls) } else { None }, le) } else { 0 };
            let _ = conn.execute(
                "INSERT OR IGNORE INTO series_progress_v2(profile_id, series_key, card_id, title, watched_json, last_season, last_episode, total_episodes, known_latest_num, sync_ver, updated_at)
                 VALUES('default', ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
                params![
                    clean_key,
                    clean_cid,
                    if clean_title.is_empty() { title } else { clean_title },
                    wjson,
                    ls,
                    le,
                    tot,
                    known,
                    CATALOG_SYNC_VERSION,
                    ensure_millis(upd),
                ],
            );
        }
    }
    let _ = conn.execute(
        "INSERT INTO settings(key, value) VALUES('profile_schema_v2_migrated', '1')
         ON CONFLICT(key) DO UPDATE SET value = '1'",
        [],
    );
}
