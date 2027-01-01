//! Cross-platform `sergplayer-sync-v1` engine (100% wire-compatible with webOS
//! `aSergPlayer4/app/src/data/profile-sync.ts` and `webdav-sync.ts`).
//!
//! Syncs all 4 personal data blocks per Family Profile:
//!   1. `favorites`  (with tombstones)
//!   2. `watch`      (`history` + `seriesProgress`, with tombstones, seconds <-> ms conversion)
//!   3. `skipRanges` (custom intro/preview timecodes, with tombstones)
//!   4. `trackPrefs` (remembered audio/subtitle tracks)

use crate::db::{DEFAULT_PROFILE_ID, Database};
use crate::models::{
    FamilyProfile, FavoriteRecord, HistoryRecord, MediaItem, SeriesProgressRecord, SeriesTrackPref,
    StoredSeriesSkipEntry, WebdavSyncConfig, item_key, now_millis,
};
use crate::watch_identity::{
    canonical_watch_id, clean_release_title, ensure_millis, ensure_seconds, extract_info_hash,
    is_badge_covered, normalize_card_id, normalize_episode_tag,
    normalize_series_key_canonical, pick_best_display_title,
};
use base64::Engine as _;
use reqwest::{Client, Method, header};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::io::{Cursor, Read, Write};
use std::net::IpAddr;
use url::Url;
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

pub const SYNC_SCHEMA: &str = "sergplayer-sync-v1";
pub const MULTI_SYNC_SCHEMA: &str = "sergplayer-profiles-v1";
pub const WEBDAV_CONFIG_KEY: &str = "webdav_sync_config_v1";
const SYNC_MAX_UNPACKED: u64 = 20 * 1024 * 1024;
const SYNC_MAX_ENTRIES: usize = 64;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SyncListContext {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub page_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub page_title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub item_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub index: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub card_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kp_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub imdb_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub series_title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub total_episodes: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub poster: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub catalog_latest_num: Option<i32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SyncFavoriteEntry {
    pub key: String,
    #[serde(default = "default_fav_category")]
    pub category: String,
    #[serde(default)]
    pub source_id: String,
    #[serde(default)]
    pub source_name: String,
    pub item: MediaItem,
    #[serde(default)]
    pub added_at: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub list: Option<SyncListContext>,
}

fn default_fav_category() -> String {
    "parsers".to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SyncFavoriteRecord {
    pub canonical_id: String,
    pub entry: SyncFavoriteEntry,
    #[serde(default)]
    pub updated_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SyncFavoritesBlock {
    #[serde(default)]
    pub items: Vec<SyncFavoriteRecord>,
    #[serde(default)]
    pub raw_keys: Vec<String>,
    #[serde(default)]
    pub tombstones: HashMap<String, i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SyncHistoryEntry {
    pub key: String,
    #[serde(default)]
    pub source_id: String,
    #[serde(default)]
    pub item_id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub url: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub logo: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub group: Option<String>,
    #[serde(default = "default_movie_kind")]
    pub kind: String,
    /// Seconds (webOS wire unit). Converted from/to `position_ms` on Android SQLite boundary.
    #[serde(default)]
    pub position: f64,
    /// Seconds (webOS wire unit). Converted from/to `duration_ms` on Android SQLite boundary.
    #[serde(default)]
    pub duration: f64,
    /// Unix milliseconds (webOS wire unit).
    #[serde(default)]
    pub updated_at: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub list: Option<SyncListContext>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub card_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kp_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub imdb_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub btih: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub series_key: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub series_title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub season: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub episode: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub total_episodes: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub watched: Option<bool>,
}

fn default_movie_kind() -> String {
    "movie".to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SyncSeriesWatchRecord {
    pub series_key: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub card_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kp_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub imdb_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub btih: Option<String>,
    #[serde(default)]
    pub title: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub logo: Option<String>,
    #[serde(default)]
    pub source_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub page_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_entry_key: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_item_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_item_name: Option<String>,
    #[serde(default)]
    pub last_position: f64,
    #[serde(default)]
    pub last_duration: f64,
    #[serde(default)]
    pub watched_episodes: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_season: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_episode: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub total_episodes: Option<i32>,
    #[serde(default)]
    pub known_latest_num: i32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub new_episode_label: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sync_ver: Option<i32>,
    #[serde(default)]
    pub updated_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SyncWatchBlock {
    #[serde(default)]
    pub history: Vec<SyncHistoryEntry>,
    #[serde(default)]
    pub series_progress: Vec<SyncSeriesWatchRecord>,
    #[serde(default)]
    pub tombstones: HashMap<String, i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SyncSkipRangesBlock {
    #[serde(default)]
    pub entries: HashMap<String, StoredSeriesSkipEntry>,
    #[serde(default)]
    pub tombstones: HashMap<String, i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProfileSyncPayload {
    pub schema: String,
    pub exported_at: i64,
    pub profile: FamilyProfile,
    #[serde(default)]
    pub favorites: SyncFavoritesBlock,
    #[serde(default)]
    pub watch: SyncWatchBlock,
    #[serde(default)]
    pub skip_ranges: SyncSkipRangesBlock,
    #[serde(default)]
    pub track_prefs: HashMap<String, SeriesTrackPref>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MultiProfileSyncArchive {
    pub schema: String,
    pub exported_at: i64,
    pub profiles: Vec<ProfileSyncPayload>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RemoteProfilesManifest {
    schema: u32,
    updated_at: i64,
    profiles: Vec<FamilyProfile>,
}

fn infer_source_id(item: &MediaItem) -> String {
    if let Some(ref sid) = item.source_id
        && !sid.trim().is_empty()
    {
        return sid.trim().to_string();
    }
    if item.url.starts_with("novinki://") || item.id.starts_with("novinki:") {
        return "novinki".to_string();
    }
    "android".to_string()
}

fn hist_canonical_id(e: &SyncHistoryEntry) -> String {
    let base = canonical_watch_id(
        e.kp_id.as_deref(),
        e.imdb_id.as_deref(),
        e.card_id.as_deref(),
        Some(&e.url),
        e.list.as_ref().and_then(|l| l.page_url.as_deref()),
        e.series_title.as_deref().or(Some(&e.name)),
        &e.key,
    );
    let ep = match (e.season, e.episode) {
        (Some(s), Some(ep)) if s > 0 && ep > 0 => format!("s{s}e{ep}"),
        (_, Some(ep)) if ep > 0 => format!("e{ep}"),
        _ => String::new(),
    };
    if ep.is_empty() { base } else { format!("{base}:{ep}") }
}

fn series_canonical_id(r: &SyncSeriesWatchRecord) -> String {
    canonical_watch_id(
        r.kp_id.as_deref(),
        r.imdb_id.as_deref(),
        r.card_id.as_deref(),
        r.last_item_url.as_deref(),
        r.page_url.as_deref(),
        Some(&r.title),
        &r.series_key,
    )
}

fn merge_tombstones(a: &HashMap<String, i64>, b: &HashMap<String, i64>) -> HashMap<String, i64> {
    let mut out = HashMap::new();
    for map in [a, b] {
        for (k, v) in map {
            let ms = ensure_millis(*v);
            if ms <= 0 || k.is_empty() {
                continue;
            }
            out.entry(k.clone())
                .and_modify(|cur| {
                    if ms > *cur {
                        *cur = ms;
                    }
                })
                .or_insert(ms);
        }
    }
    out
}

pub fn export_profile_payload(db: &Database, profile_id: &str) -> ProfileSyncPayload {
    let profile = db
        .list_profiles_all()
        .into_iter()
        .find(|p| p.id == profile_id)
        .unwrap_or_else(|| FamilyProfile {
            id: profile_id.to_string(),
            name: if profile_id == DEFAULT_PROFILE_ID {
                "Основной".to_string()
            } else {
                profile_id.to_string()
            },
            color: "#3b82f6".to_string(),
            kids: false,
            pin: None,
            created_at: now_millis(),
            updated_at: now_millis(),
            deleted_at: None,
        });

    let fav_records = db.list_favorites_for_profile(profile_id);
    let mut fav_items = Vec::with_capacity(fav_records.len());
    let mut raw_keys = Vec::with_capacity(fav_records.len());
    for fr in fav_records {
        let sid = infer_source_id(&fr.item);
        let iid = if fr.item.id.trim().is_empty() {
            fr.key.clone()
        } else {
            fr.item.id.clone()
        };
        let wire_key = if fr.key.contains('|') {
            fr.key.clone()
        } else {
            format!("{sid}|{iid}")
        };
        let ts = ensure_millis(fr.added_at);
        let clean_cid = normalize_card_id(&iid);
        let list = fr.item.card_url.as_ref().map(|cu| SyncListContext {
            page_url: Some(cu.clone()),
            item_id: Some(iid.clone()),
            card_id: if clean_cid.is_empty() { None } else { Some(clean_cid.clone()) },
            kp_id: fr.item.kp_id.clone(),
            imdb_id: fr.item.imdb_id.clone(),
            poster: fr.item.logo.clone(),
            ..Default::default()
        });
        let cid = canonical_watch_id(
            fr.item.kp_id.as_deref(),
            fr.item.imdb_id.as_deref(),
            if clean_cid.is_empty() { None } else { Some(&clean_cid) },
            Some(&fr.item.url),
            fr.item.card_url.as_deref(),
            Some(&fr.item.name),
            &wire_key,
        );
        let category = if fr.item.kind == "live" { "playlists" } else { "parsers" }.to_string();
        raw_keys.push(wire_key.clone());
        fav_items.push(SyncFavoriteRecord {
            canonical_id: cid,
            entry: SyncFavoriteEntry {
                key: wire_key,
                category,
                source_id: sid,
                source_name: fr.item.source_name.clone().unwrap_or_default(),
                item: fr.item,
                added_at: ts,
                list,
            },
            updated_at: ts,
        });
    }

    // All rows: apply_profile_payload replaces the profile's rows, so a sync
    // must not drop local entries past the UI's 100-item window.
    let hist_records = db.list_history_for_profile(profile_id, i64::MAX as usize, false);
    let mut history_out = Vec::with_capacity(hist_records.len());
    for hr in hist_records {
        let sid = infer_source_id(&hr.item);
        let iid = if hr.item.id.trim().is_empty() {
            hr.key.clone()
        } else {
            hr.item.id.clone()
        };
        let wire_key = if hr.key.contains('|') {
            hr.key.clone()
        } else {
            format!("{sid}|{iid}")
        };
        let ep = crate::episode_parse::parse_episode_info(&hr.item.name);
        let card_id_raw = hr
            .card_url
            .as_deref()
            .map(normalize_card_id)
            .filter(|s| !s.is_empty())
            .or_else(|| {
                let c = normalize_card_id(&hr.item.id);
                if c.starts_with("series:") || c.starts_with("movie:") || c.starts_with("cartoon:") || c.starts_with("anime:") {
                    Some(c)
                } else {
                    None
                }
            });
        let btih = hr
            .torrent_url
            .as_deref()
            .and_then(extract_info_hash)
            .or_else(|| extract_info_hash(&hr.item.url));
        let duration_s = (hr.duration_ms.max(0) as f64) / 1000.0;
        let position_s = (hr.position_ms.max(0) as f64) / 1000.0;
        let watched = if duration_s > 10.0 && (position_s / duration_s) >= 0.85 {
            Some(true)
        } else {
            None
        };
        let page_url = hr.page_url.clone().or_else(|| hr.card_url.clone());
        let list = page_url.as_ref().map(|pu| SyncListContext {
            page_url: Some(pu.clone()),
            page_title: Some(clean_release_title(&hr.item.name)),
            item_id: Some(iid.clone()),
            card_id: card_id_raw.clone(),
            kp_id: hr.item.kp_id.clone(),
            imdb_id: hr.item.imdb_id.clone(),
            poster: hr.item.logo.clone(),
            ..Default::default()
        });
        let series_key = if ep.is_some() {
            card_id_raw
                .as_ref()
                .map(|c| format!("card:{c}"))
                .or_else(|| btih.as_ref().map(|h| format!("btih:{h}")))
        } else {
            None
        };
        history_out.push(SyncHistoryEntry {
            key: wire_key,
            source_id: sid,
            item_id: iid,
            name: hr.item.name.clone(),
            url: hr.item.url.clone(),
            logo: hr.item.logo.clone(),
            group: hr.item.group.clone(),
            kind: if hr.item.kind.is_empty() { "movie".into() } else { hr.item.kind.clone() },
            position: position_s,
            duration: duration_s,
            updated_at: ensure_millis(hr.watched_at),
            list,
            card_id: card_id_raw,
            kp_id: hr.item.kp_id.clone(),
            imdb_id: hr.item.imdb_id.clone(),
            btih,
            series_key,
            series_title: Some(clean_release_title(&hr.item.name)).filter(|s| !s.is_empty()),
            season: ep.as_ref().and_then(|p| p.season),
            episode: ep.as_ref().map(|p| p.episode),
            total_episodes: None,
            watched,
        });
    }

    let series_records = db.list_series_progress_for_profile(profile_id);
    let series_out = series_records
        .into_iter()
        .map(|r| SyncSeriesWatchRecord {
            series_key: r.series_key,
            card_id: r.card_id,
            kp_id: r.kp_id,
            imdb_id: r.imdb_id,
            btih: r.btih,
            title: r.title,
            logo: r.logo,
            source_id: "android".to_string(),
            page_url: None,
            last_entry_key: None,
            last_item_url: None,
            last_item_name: None,
            last_position: 0.0,
            last_duration: 0.0,
            watched_episodes: r.watched_episodes,
            last_season: if r.last_season > 0 { Some(r.last_season) } else { None },
            last_episode: if r.last_episode > 0 { Some(r.last_episode) } else { None },
            total_episodes: if r.total_episodes > 0 { Some(r.total_episodes) } else { None },
            known_latest_num: r.known_latest_num,
            new_episode_label: r.new_episode_label,
            sync_ver: Some(if r.sync_ver > 0 { r.sync_ver } else { 2 }),
            updated_at: ensure_millis(r.updated_at),
        })
        .collect();

    let skip_entries = db.list_skip_ranges_for_profile(profile_id);
    let skip_tombs = db.list_tombstones(profile_id, "skip");
    let track_prefs = db.list_track_prefs_for_profile(profile_id);

    ProfileSyncPayload {
        schema: SYNC_SCHEMA.to_string(),
        exported_at: now_millis(),
        profile,
        favorites: SyncFavoritesBlock {
            items: fav_items,
            raw_keys,
            tombstones: db.list_tombstones(profile_id, "favorites"),
        },
        watch: SyncWatchBlock {
            history: history_out,
            series_progress: series_out,
            tombstones: db.list_tombstones(profile_id, "watch"),
        },
        skip_ranges: SyncSkipRangesBlock {
            entries: skip_entries,
            tombstones: skip_tombs,
        },
        track_prefs,
    }
}

pub fn export_all_profiles_archive(db: &Database) -> MultiProfileSyncArchive {
    let profiles = db
        .list_profiles_active()
        .into_iter()
        .map(|p| export_profile_payload(db, &p.id))
        .collect();
    MultiProfileSyncArchive {
        schema: MULTI_SYNC_SCHEMA.to_string(),
        exported_at: now_millis(),
        profiles,
    }
}

pub fn merge_profile_payload(
    local: &ProfileSyncPayload,
    remote: &ProfileSyncPayload,
) -> ProfileSyncPayload {
    let mut merged_profile = if ensure_millis(remote.profile.updated_at) > ensure_millis(local.profile.updated_at) {
        remote.profile.clone()
    } else {
        local.profile.clone()
    };
    if merged_profile.id == DEFAULT_PROFILE_ID {
        merged_profile.deleted_at = None;
    }

    // 1. Favorites merge with tombstones
    let fav_tombs = merge_tombstones(&local.favorites.tombstones, &remote.favorites.tombstones);
    let mut fav_by_cid: HashMap<String, SyncFavoriteRecord> = HashMap::new();
    for src in [&local.favorites.items, &remote.favorites.items] {
        for rec in src {
            let ts = ensure_millis(rec.updated_at.max(rec.entry.added_at));
            let cid = if rec.canonical_id.is_empty() {
                canonical_watch_id(
                    rec.entry.item.kp_id.as_deref(),
                    rec.entry.item.imdb_id.as_deref(),
                    rec.entry.list.as_ref().and_then(|l| l.card_id.as_deref()),
                    Some(&rec.entry.item.url),
                    rec.entry.list.as_ref().and_then(|l| l.page_url.as_deref()),
                    Some(&rec.entry.item.name),
                    &rec.entry.key,
                )
            } else {
                rec.canonical_id.clone()
            };
            let tomb_at = fav_tombs
                .get(&rec.entry.key)
                .copied()
                .unwrap_or(0)
                .max(fav_tombs.get(&cid).copied().unwrap_or(0));
            if tomb_at > 0 && tomb_at >= ts {
                continue;
            }
            if let Some(ex) = fav_by_cid.get(&cid) {
                let (mut newer, older) = if ts >= ensure_millis(ex.updated_at) {
                    (rec.clone(), ex)
                } else {
                    (ex.clone(), rec)
                };
                if newer.entry.item.logo.is_none() {
                    newer.entry.item.logo = older.entry.item.logo.clone();
                }
                if newer.entry.item.description.is_none() {
                    newer.entry.item.description = older.entry.item.description.clone();
                }
                newer.canonical_id = cid.clone();
                newer.updated_at = ts.max(ensure_millis(ex.updated_at));
                fav_by_cid.insert(cid, newer);
            } else {
                let mut cloned = rec.clone();
                cloned.canonical_id = cid.clone();
                cloned.updated_at = ts;
                fav_by_cid.insert(cid, cloned);
            }
        }
    }
    let mut fav_items: Vec<SyncFavoriteRecord> = fav_by_cid.into_values().collect();
    fav_items.sort_by_key(|a| std::cmp::Reverse(a.updated_at));
    let mut raw_key_set: HashSet<String> = fav_items.iter().map(|i| i.entry.key.clone()).collect();
    for k in local
        .favorites
        .raw_keys
        .iter()
        .chain(remote.favorites.raw_keys.iter())
    {
        if !k.is_empty() && !fav_tombs.contains_key(k) {
            raw_key_set.insert(k.clone());
        }
    }

    // 2. Watch merge (history + seriesProgress) with tombstones
    let watch_tombs = merge_tombstones(&local.watch.tombstones, &remote.watch.tombstones);
    let mut hist_by_cid: HashMap<String, SyncHistoryEntry> = HashMap::new();
    for src in [&local.watch.history, &remote.watch.history] {
        for e in src {
            let upd = ensure_millis(e.updated_at);
            let cid = hist_canonical_id(e);
            let tomb_at = watch_tombs
                .get(&e.key)
                .copied()
                .unwrap_or(0)
                .max(watch_tombs.get(&cid).copied().unwrap_or(0))
                .max(e.series_key.as_deref().and_then(|k| watch_tombs.get(k).copied()).unwrap_or(0))
                .max(e.card_id.as_deref().and_then(|k| watch_tombs.get(&format!("card:{k}")).copied()).unwrap_or(0));
            if tomb_at > 0 && tomb_at >= upd {
                continue;
            }
            let mut normalized = e.clone();
            normalized.updated_at = upd;
            if normalized.btih.is_none() {
                normalized.btih = extract_info_hash(&normalized.url);
            }
            if let Some(ex) = hist_by_cid.get(&cid) {
                let (mut newer, older) = if upd >= ex.updated_at {
                    (normalized, ex)
                } else {
                    (ex.clone(), &normalized)
                };
                if newer.logo.is_none() { newer.logo = older.logo.clone(); }
                if newer.card_id.is_none() { newer.card_id = older.card_id.clone(); }
                if newer.kp_id.is_none() { newer.kp_id = older.kp_id.clone(); }
                if newer.imdb_id.is_none() { newer.imdb_id = older.imdb_id.clone(); }
                if newer.btih.is_none() { newer.btih = older.btih.clone(); }
                if newer.list.is_none() { newer.list = older.list.clone(); }
                let best_title = pick_best_display_title(&[
                    newer.series_title.as_deref().unwrap_or(""),
                    older.series_title.as_deref().unwrap_or(""),
                ]);
                if !best_title.is_empty() {
                    newer.series_title = Some(best_title);
                }
                if newer.position <= 0.0 && older.position > 0.0 {
                    newer.position = older.position;
                }
                newer.duration = newer.duration.max(older.duration);
                if older.watched.unwrap_or(false) || newer.watched.unwrap_or(false) {
                    newer.watched = Some(true);
                }
                hist_by_cid.insert(cid, newer);
            } else {
                hist_by_cid.insert(cid, normalized);
            }
        }
    }
    let mut history_out: Vec<SyncHistoryEntry> = hist_by_cid.into_values().collect();
    history_out.sort_by_key(|a| std::cmp::Reverse(a.updated_at));

    let mut series_by_cid: HashMap<String, SyncSeriesWatchRecord> = HashMap::new();
    for src in [&local.watch.series_progress, &remote.watch.series_progress] {
        for r in src {
            let upd = ensure_millis(r.updated_at);
            let cid = series_canonical_id(r);
            let tomb_at = watch_tombs
                .get(&r.series_key)
                .copied()
                .unwrap_or(0)
                .max(watch_tombs.get(&cid).copied().unwrap_or(0))
                .max(r.card_id.as_deref().and_then(|k| watch_tombs.get(&format!("card:{k}")).copied()).unwrap_or(0));
            if tomb_at > 0 && tomb_at >= upd {
                continue;
            }
            let mut normalized = r.clone();
            normalized.updated_at = upd;
            normalized.title = clean_release_title(&normalized.title);
            normalized.series_key = normalize_series_key_canonical(&normalized.series_key);
            if let Some(ex) = series_by_cid.get(&cid) {
                let (mut newer, older) = if upd >= ex.updated_at {
                    (normalized, ex)
                } else {
                    (ex.clone(), &normalized)
                };
                let mut watched: Vec<String> = Vec::new();
                for ep in ex.watched_episodes.iter().chain(r.watched_episodes.iter()) {
                    let clean_ep = ep.trim().to_lowercase();
                    if !clean_ep.is_empty() && !watched.iter().any(|w| w.to_lowercase() == clean_ep) {
                        watched.push(clean_ep);
                    }
                }
                newer.watched_episodes = watched;
                newer.known_latest_num = ex.known_latest_num.max(r.known_latest_num);
                newer.total_episodes = ex
                    .total_episodes
                    .unwrap_or(0)
                    .max(r.total_episodes.unwrap_or(0))
                    .max(newer.watched_episodes.len() as i32)
                    .into();
                if newer.total_episodes == Some(0) {
                    newer.total_episodes = None;
                }
                if newer.logo.is_none() { newer.logo = older.logo.clone(); }
                if newer.card_id.is_none() { newer.card_id = older.card_id.clone(); }
                if newer.kp_id.is_none() { newer.kp_id = older.kp_id.clone(); }
                if newer.imdb_id.is_none() { newer.imdb_id = older.imdb_id.clone(); }
                if newer.btih.is_none() { newer.btih = older.btih.clone(); }
                let best_t = pick_best_display_title(&[&newer.title, &older.title]);
                if !best_t.is_empty() {
                    newer.title = best_t;
                }
                let ls = newer.last_season.unwrap_or(0);
                let le = newer.last_episode.unwrap_or(0);
                if let Some(ref b) = newer.new_episode_label
                    && is_badge_covered(b, &newer.watched_episodes, ls, le)
                {
                    newer.new_episode_label = None;
                }
                series_by_cid.insert(cid, newer);
            } else {
                let ls = normalized.last_season.unwrap_or(0);
                let le = normalized.last_episode.unwrap_or(0);
                if let Some(ref b) = normalized.new_episode_label
                    && is_badge_covered(b, &normalized.watched_episodes, ls, le)
                {
                    normalized.new_episode_label = None;
                }
                series_by_cid.insert(cid, normalized);
            }
        }
    }
    let mut series_out: Vec<SyncSeriesWatchRecord> = series_by_cid.into_values().collect();
    series_out.sort_by_key(|a| std::cmp::Reverse(a.updated_at));

    // 3. Skip ranges merge with tombstones (newer updatedAt wins)
    let skip_tombs = merge_tombstones(&local.skip_ranges.tombstones, &remote.skip_ranges.tombstones);
    let mut skip_entries: HashMap<String, StoredSeriesSkipEntry> = HashMap::new();
    let skip_keys: HashSet<&String> = local
        .skip_ranges
        .entries
        .keys()
        .chain(remote.skip_ranges.entries.keys())
        .collect();
    for k in skip_keys {
        let a = local.skip_ranges.entries.get(k);
        let b = remote.skip_ranges.entries.get(k);
        let chosen = match (a, b) {
            (Some(la), Some(rb)) => {
                if ensure_millis(rb.updated_at) >= ensure_millis(la.updated_at) {
                    rb
                } else {
                    la
                }
            }
            (Some(la), None) => la,
            (None, Some(rb)) => rb,
            (None, None) => continue,
        };
        let ts = ensure_millis(chosen.updated_at);
        let tomb_at = skip_tombs.get(k).copied().unwrap_or(0);
        if tomb_at > 0 && tomb_at >= ts {
            continue;
        }
        let mut copy = chosen.clone();
        copy.updated_at = ts;
        skip_entries.insert(k.clone(), copy);
    }

    // 4. Track preferences merge (newer updatedAt wins)
    let mut track_prefs: HashMap<String, SeriesTrackPref> = HashMap::new();
    let track_keys: HashSet<&String> = local
        .track_prefs
        .keys()
        .chain(remote.track_prefs.keys())
        .collect();
    for k in track_keys {
        let a = local.track_prefs.get(k);
        let b = remote.track_prefs.get(k);
        let chosen = match (a, b) {
            (Some(la), Some(rb)) => {
                if ensure_millis(rb.updated_at) >= ensure_millis(la.updated_at) {
                    rb
                } else {
                    la
                }
            }
            (Some(la), None) => la,
            (None, Some(rb)) => rb,
            (None, None) => continue,
        };
        let mut copy = chosen.clone();
        copy.updated_at = ensure_millis(copy.updated_at);
        track_prefs.insert(k.clone(), copy);
    }

    ProfileSyncPayload {
        schema: SYNC_SCHEMA.to_string(),
        exported_at: now_millis(),
        profile: merged_profile,
        favorites: SyncFavoritesBlock {
            items: fav_items,
            raw_keys: raw_key_set.into_iter().collect(),
            tombstones: fav_tombs,
        },
        watch: SyncWatchBlock {
            history: history_out,
            series_progress: series_out,
            tombstones: watch_tombs,
        },
        skip_ranges: SyncSkipRangesBlock {
            entries: skip_entries,
            tombstones: skip_tombs,
        },
        track_prefs,
    }
}

pub fn apply_profile_payload(
    db: &Database,
    payload: &ProfileSyncPayload,
    merge_with_local: bool,
) -> Result<FamilyProfile, String> {
    let meta = db.upsert_profile_metadata(&payload.profile)?;
    let pid = meta.id.clone();
    let effective = if merge_with_local {
        let local = export_profile_payload(db, &pid);
        merge_profile_payload(&local, payload)
    } else {
        payload.clone()
    };

    // 1. Write favorites
    let mut fav_records = Vec::with_capacity(effective.favorites.items.len());
    for rec in &effective.favorites.items {
        let mut item = rec.entry.item.clone();
        if item.source_id.is_none() && !rec.entry.source_id.is_empty() {
            item.source_id = Some(rec.entry.source_id.clone());
        }
        if item.source_name.is_none() && !rec.entry.source_name.is_empty() {
            item.source_name = Some(rec.entry.source_name.clone());
        }
        if item.card_url.is_none()
            && let Some(ref l) = rec.entry.list
        {
            item.card_url = l.page_url.clone();
        }
        if item.url.starts_with("novinki://item/") && !item.id.starts_with("novinki:") {
            let cid = normalize_card_id(&item.url);
            if !cid.is_empty() {
                item.id = format!("novinki:{cid}");
            }
        }
        let db_key = item_key(&item);
        fav_records.push(FavoriteRecord {
            key: db_key,
            item,
            added_at: ensure_millis(rec.updated_at.max(rec.entry.added_at)),
        });
    }
    db.replace_favorites_for_profile(&pid, &fav_records)?;
    db.replace_tombstones(&pid, "favorites", &effective.favorites.tombstones)?;

    // 2. Write watch history & series progress
    let mut hist_records = Vec::with_capacity(effective.watch.history.len());
    for h in &effective.watch.history {
        let title = if !h.name.is_empty() {
            h.name.clone()
        } else {
            h.series_title.clone().unwrap_or_default()
        };
        let item = MediaItem {
            id: if h.item_id.is_empty() { h.key.clone() } else { h.item_id.clone() },
            name: title,
            url: h.url.clone(),
            kind: if h.kind.is_empty() { "movie".into() } else { h.kind.clone() },
            group: h.group.clone(),
            logo: h.logo.clone().or_else(|| h.list.as_ref().and_then(|l| l.poster.clone())),
            kp_id: h.kp_id.clone().or_else(|| h.list.as_ref().and_then(|l| l.kp_id.clone())),
            imdb_id: h.imdb_id.clone().or_else(|| h.list.as_ref().and_then(|l| l.imdb_id.clone())),
            source_id: if h.source_id.is_empty() { None } else { Some(h.source_id.clone()) },
            card_url: h.list.as_ref().and_then(|l| l.page_url.clone()),
            ..Default::default()
        };
        let db_key = item_key(&item);
        hist_records.push(HistoryRecord {
            key: db_key,
            item,
            position_ms: (h.position.max(0.0) * 1000.0).round() as i64,
            duration_ms: (h.duration.max(0.0) * 1000.0).round() as i64,
            watched_at: ensure_seconds(h.updated_at),
            page_url: h.list.as_ref().and_then(|l| l.page_url.clone()),
            card_url: h.card_id.as_ref().map(|c| format!("novinki://item/series/{}", normalize_card_id(c))),
            torrent_url: h.btih.as_ref().map(|b| format!("magnet:?xt=urn:btih:{b}")),
        });
    }
    db.replace_history_for_profile(&pid, &hist_records)?;

    let series_records: Vec<SeriesProgressRecord> = effective
        .watch
        .series_progress
        .iter()
        .map(|s| {
            let watched: Vec<String> = s
                .watched_episodes
                .iter()
                .map(|w| w.trim().to_lowercase())
                .filter(|w| !w.is_empty())
                .collect();
            let ls = s.last_season.unwrap_or(0);
            let le = s.last_episode.unwrap_or(0);
            let clean_cid = s.card_id.as_deref().map(normalize_card_id).filter(|x| !x.is_empty());
            let clean_key = if let Some(ref c) = clean_cid {
                format!("card:{c}")
            } else {
                normalize_series_key_canonical(&s.series_key)
            };
            SeriesProgressRecord {
                series_key: clean_key,
                card_id: clean_cid,
                kp_id: s.kp_id.clone(),
                imdb_id: s.imdb_id.clone(),
                btih: s.btih.clone(),
                title: clean_release_title(&s.title),
                logo: s.logo.clone(),
                watched_episodes: watched,
                last_season: ls,
                last_episode: le,
                total_episodes: s.total_episodes.unwrap_or(0),
                known_latest_num: s.known_latest_num,
                new_episode_label: s.new_episode_label.clone(),
                sync_ver: s.sync_ver.unwrap_or(2),
                updated_at: ensure_millis(s.updated_at),
            }
        })
        .collect();
    db.replace_series_progress_for_profile(&pid, &series_records)?;
    db.replace_tombstones(&pid, "watch", &effective.watch.tombstones)?;

    // 3. Write skip ranges + tombstones
    db.replace_skip_ranges_for_profile(&pid, &effective.skip_ranges.entries)?;
    db.replace_tombstones(&pid, "skip", &effective.skip_ranges.tombstones)?;

    // 4. Write track preferences
    db.replace_track_prefs_for_profile(&pid, &effective.track_prefs)?;

    Ok(meta)
}

pub fn encode_sync_zip(archive: &MultiProfileSyncArchive) -> Result<Vec<u8>, String> {
    let json = serde_json::to_vec(archive).map_err(|e| format!("sync serialize: {e}"))?;
    let mut cursor = Cursor::new(Vec::new());
    {
        let mut writer = ZipWriter::new(&mut cursor);
        let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
        writer
            .start_file("profiles-sync.json", opts)
            .map_err(|e| format!("zip start: {e}"))?;
        writer
            .write_all(&json)
            .map_err(|e| format!("zip write: {e}"))?;
        writer.finish().map_err(|e| format!("zip finish: {e}"))?;
    }
    Ok(cursor.into_inner())
}

pub fn encode_sync_zip_base64(archive: &MultiProfileSyncArchive) -> Result<String, String> {
    let bytes = encode_sync_zip(archive)?;
    Ok(base64::engine::general_purpose::STANDARD.encode(bytes))
}

pub enum ParsedSyncData {
    Single(Box<ProfileSyncPayload>),
    Multi(MultiProfileSyncArchive),
}

pub fn parse_sync_bytes(bytes: &[u8]) -> Result<ParsedSyncData, String> {
    if bytes.is_empty() {
        return Err("Пустой файл синхронизации".into());
    }
    let json_bytes = if bytes[0] == b'{' {
        bytes.to_vec()
    } else {
        let reader = Cursor::new(bytes);
        let mut archive = ZipArchive::new(reader).map_err(|e| format!("zip open: {e}"))?;
        if archive.len() > SYNC_MAX_ENTRIES {
            return Err("Архив синхронизации содержит слишком много файлов".into());
        }
        let mut found: Option<Vec<u8>> = None;
        for name in ["profiles-sync.json", "profile-sync.json"] {
            if let Ok(file) = archive.by_name(name) {
                let mut out = Vec::new();
                file.take(SYNC_MAX_UNPACKED + 1)
                    .read_to_end(&mut out)
                    .map_err(|e| format!("zip read: {e}"))?;
                if out.len() as u64 > SYNC_MAX_UNPACKED {
                    return Err("Архив синхронизации слишком большой".into());
                }
                found = Some(out);
                break;
            }
        }
        found.ok_or_else(|| "В архиве не найден файл profiles-sync.json / profile-sync.json".to_string())?
    };

    let val: serde_json::Value =
        serde_json::from_slice(&json_bytes).map_err(|e| format!("JSON parse: {e}"))?;
    let schema = val.get("schema").and_then(|v| v.as_str()).unwrap_or("");
    if schema == SYNC_SCHEMA {
        let payload: ProfileSyncPayload =
            serde_json::from_value(val).map_err(|e| format!("sync-v1 parse: {e}"))?;
        Ok(ParsedSyncData::Single(Box::new(payload)))
    } else if schema == MULTI_SYNC_SCHEMA {
        let multi: MultiProfileSyncArchive =
            serde_json::from_value(val).map_err(|e| format!("profiles-v1 parse: {e}"))?;
        Ok(ParsedSyncData::Multi(multi))
    } else {
        Err("Неверный формат файла синхронизации".into())
    }
}

pub fn import_sync_bytes(db: &Database, bytes: &[u8]) -> Result<usize, String> {
    match parse_sync_bytes(bytes)? {
        ParsedSyncData::Single(single) => {
            apply_profile_payload(db, &single, true)?;
            Ok(1)
        }
        ParsedSyncData::Multi(multi) => {
            let mut count = 0usize;
            for p in &multi.profiles {
                if p.schema != SYNC_SCHEMA {
                    continue;
                }
                apply_profile_payload(db, p, true)?;
                count += 1;
            }
            Ok(count)
        }
    }
}

// ─── WebDAV Config & Sync ────────────────────────────────────────────────────

pub fn get_webdav_config(db: &Database) -> WebdavSyncConfig {
    db.get_kv_setting(WEBDAV_CONFIG_KEY)
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

pub fn save_webdav_config(db: &Database, mut cfg: WebdavSyncConfig) -> Result<(), String> {
    cfg.url = cfg.url.trim().to_string();
    cfg.username = cfg.username.trim().to_string();
    let json = serde_json::to_string(&cfg).map_err(|e| e.to_string())?;
    db.set_kv_setting(WEBDAV_CONFIG_KEY, &json)
}

fn validate_webdav_folder(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    let parsed = Url::parse(trimmed).map_err(|_| "Укажите корректный адрес папки WebDAV (http/https)".to_string())?;
    if parsed.scheme() != "http" && parsed.scheme() != "https" {
        return Err("Поддерживаются только http:// и https:// WebDAV URL".into());
    }
    let host = parsed.host_str().unwrap_or("").to_ascii_lowercase();
    if host.is_empty() || host == "localhost" || host == "::1" || host == "0.0.0.0" {
        return Err("Указанный хост WebDAV недопустим".into());
    }
    if let Ok(ip) = host.parse::<IpAddr>() {
        let blocked = match ip {
            IpAddr::V4(v4) => v4.is_loopback() || v4.is_link_local() || v4.is_unspecified(),
            IpAddr::V6(v6) => v6.is_loopback() || v6.is_unspecified(),
        };
        if blocked {
            return Err("Указанный IP WebDAV недопустим".into());
        }
    }
    let s = parsed.to_string();
    Ok(if s.ends_with('/') { s } else { format!("{s}/") })
}

fn basic_auth_value(cfg: &WebdavSyncConfig) -> Option<String> {
    if cfg.username.is_empty() && cfg.password.is_empty() {
        return None;
    }
    let creds = format!("{}:{}", cfg.username, cfg.password);
    let b64 = base64::engine::general_purpose::STANDARD.encode(creds.as_bytes());
    Some(format!("Basic {b64}"))
}

fn apply_auth(req: reqwest::RequestBuilder, auth: Option<&str>) -> reqwest::RequestBuilder {
    if let Some(a) = auth {
        req.header(header::AUTHORIZATION, a)
    } else {
        req
    }
}

pub async fn sync_all_profiles_webdav(db: &Database, client: &Client) -> Result<usize, String> {
    let mut cfg = get_webdav_config(db);
    let res = sync_webdav_inner(db, client, &cfg).await;
    match &res {
        Ok(_) => {
            cfg.last_sync_at = Some(now_millis());
            cfg.last_error = None;
            let _ = save_webdav_config(db, cfg);
        }
        Err(err) => {
            cfg.last_error = Some(err.clone());
            let _ = save_webdav_config(db, cfg);
        }
    }
    res
}

async fn sync_webdav_inner(
    db: &Database,
    client: &Client,
    cfg: &WebdavSyncConfig,
) -> Result<usize, String> {
    let folder = validate_webdav_folder(&cfg.url)?;
    let auth = basic_auth_value(cfg);
    let mkcol = Method::from_bytes(b"MKCOL").map_err(|e| e.to_string())?;

    // 1. Ensure folder exists
    let mk_resp = apply_auth(client.request(mkcol, &folder), auth.as_deref())
        .send()
        .await
        .map_err(|e| format!("WebDAV unreachable: {e}"))?;
    let mk_code = mk_resp.status().as_u16();
    if mk_code == 401 || mk_code == 403 {
        return Err("Ошибка авторизации WebDAV (401/403)".into());
    }

    // 2. Pull & merge profiles.json manifest
    let manifest_url = format!("{folder}profiles.json");
    let man_resp = apply_auth(client.get(&manifest_url), auth.as_deref())
        .send()
        .await
        .map_err(|e| format!("WebDAV manifest GET: {e}"))?;
    let man_code = man_resp.status().as_u16();
    if man_code == 401 || man_code == 403 {
        return Err("Ошибка авторизации WebDAV (401/403)".into());
    }
    if (200..300).contains(&man_code)
        && let Ok(text) = man_resp.text().await
        && let Ok(manifest) = serde_json::from_str::<RemoteProfilesManifest>(&text)
    {
        for p in &manifest.profiles {
            let _ = db.upsert_profile_metadata(p);
        }
    }

    // 3. Sync each alive profile independently (`profile_<id>.json`)
    let alive = db.list_profiles_active();
    let mut synced = 0usize;
    for profile in &alive {
        let file_url = format!("{folder}profile_{}.json", profile.id);
        let local_payload = export_profile_payload(db, &profile.id);
        let get_resp = apply_auth(client.get(&file_url), auth.as_deref())
            .send()
            .await
            .map_err(|e| format!("WebDAV GET {}: {e}", profile.id))?;
        let get_code = get_resp.status().as_u16();
        let final_payload = if (200..300).contains(&get_code) {
            let text = get_resp.text().await.unwrap_or_default();
            if let Ok(remote_payload) = serde_json::from_str::<ProfileSyncPayload>(&text)
                && remote_payload.schema == SYNC_SCHEMA
            {
                let merged = merge_profile_payload(&local_payload, &remote_payload);
                apply_profile_payload(db, &merged, false)?;
                merged
            } else {
                local_payload
            }
        } else if get_code == 401 || get_code == 403 {
            return Err("Ошибка авторизации WebDAV (401/403)".into());
        } else {
            local_payload
        };

        let body = serde_json::to_string(&final_payload).map_err(|e| e.to_string())?;
        let put_resp = apply_auth(
            client
                .put(&file_url)
                .header(header::CONTENT_TYPE, "application/json; charset=utf-8")
                .body(body),
            auth.as_deref(),
        )
        .send()
        .await
        .map_err(|e| format!("WebDAV PUT {}: {e}", profile.id))?;
        if !put_resp.status().is_success() {
            return Err(format!("WebDAV PUT HTTP {}", put_resp.status().as_u16()));
        }
        synced += 1;
    }

    // 4. Write updated profiles.json manifest
    let next_manifest = RemoteProfilesManifest {
        schema: 1,
        updated_at: now_millis(),
        profiles: db.list_profiles_all(),
    };
    let man_body = serde_json::to_string(&next_manifest).map_err(|e| e.to_string())?;
    let put_man = apply_auth(
        client
            .put(&manifest_url)
            .header(header::CONTENT_TYPE, "application/json; charset=utf-8")
            .body(man_body),
        auth.as_deref(),
    )
    .send()
    .await
    .map_err(|e| format!("WebDAV manifest PUT: {e}"))?;
    if !put_man.status().is_success() {
        return Err(format!("WebDAV manifest PUT HTTP {}", put_man.status().as_u16()));
    }

    Ok(synced)
}

pub fn ensure_episode_tag_lower(season: Option<i32>, episode: i32) -> String {
    normalize_episode_tag(season, episode)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::{ManualSkipRange, SavedAudioPref};

    #[test]
    fn isolates_profiles_and_roundtrips_webos_sync_v1_payload() {
        let Ok(db) = Database::open_memory() else {
            return;
        };
        let _ = db.toggle_favorite(&MediaItem {
            id: "keep".into(),
            name: "Keep Movie".into(),
            url: "http://x/keep".into(),
            kind: "movie".into(),
            ..Default::default()
        });
        let _ = db.set_skip_ranges(
            "card:show",
            Some(ManualSkipRange { start_sec: 10, end_sec: 70 }),
            None,
        );
        let _ = db.set_track_pref(
            "card:show",
            &SeriesTrackPref {
                audio: Some(SavedAudioPref {
                    name: Some("LostFilm".into()),
                    lang: Some("ru".into()),
                    index: Some(0),
                }),
                subtitle: None,
                updated_at: 1_700_000_000_500,
            },
        );

        let Ok(kids) = db.create_profile("Дети", None, true, Some("1234")) else {
            return;
        };
        let _ = db.switch_profile(&kids.id);
        assert!(db.list_favorites().is_empty());
        assert!(db.get_skip_ranges("card:show").is_none());
        assert!(db.get_track_pref("card:show").is_none());

        let _ = db.switch_profile(DEFAULT_PROFILE_ID);
        assert_eq!(db.list_favorites().len(), 1);
        assert!(db.get_skip_ranges("card:show").is_some());

        // Simulate incoming webOS `sergplayer-sync-v1` JSON payload (seconds for position/duration!)
        let webos_json = r##"{
          "schema": "sergplayer-sync-v1",
          "exportedAt": 1700000002000,
          "profile": {
            "id": "default",
            "name": "Основной",
            "color": "#3b82f6",
            "createdAt": 1700000000000,
            "updatedAt": 1700000001000
          },
          "favorites": {
            "items": [{
              "canonicalId": "card:remote_fav",
              "updatedAt": 1700000001500,
              "entry": {
                "key": "novinki|remote_fav",
                "category": "parsers",
                "sourceId": "novinki",
                "sourceName": "Novinki",
                "addedAt": 1700000001500,
                "item": {
                  "id": "remote_fav",
                  "name": "Избранный с webOS",
                  "url": "novinki://item/movies/remote_fav",
                  "kind": "page"
                }
              }
            }],
            "rawKeys": ["novinki|remote_fav"],
            "tombstones": {}
          },
          "watch": {
            "history": [{
              "key": "src|ep2",
              "sourceId": "src",
              "itemId": "ep2",
              "name": "Show S01E02.mkv",
              "url": "http://cdn/ep2.mkv",
              "kind": "movie",
              "position": 125.5,
              "duration": 1800.0,
              "updatedAt": 1700000001900,
              "cardId": "series:show",
              "seriesTitle": "Шоу",
              "season": 1,
              "episode": 2
            }],
            "seriesProgress": [{
              "seriesKey": "card:series:show",
              "cardId": "series:show",
              "title": "Шоу",
              "sourceId": "src",
              "lastPosition": 125.5,
              "lastDuration": 1800.0,
              "watchedEpisodes": ["s1e2"],
              "lastSeason": 1,
              "lastEpisode": 2,
              "knownLatestNum": 10002,
              "newEpisodeLabel": "S01E02",
              "updatedAt": 1700000001900
            }],
            "tombstones": {}
          },
          "skipRanges": {
            "entries": {
              "card:show": {
                "intro": { "startSec": 20, "endSec": 90 },
                "updatedAt": 1900000000000
              }
            },
            "tombstones": {}
          },
          "trackPrefs": {
            "card:show": {
              "audio": { "name": "Дубляж", "lang": "ru", "index": 1 },
              "updatedAt": 1900000000000
            }
          }
        }"##;

        let Ok(merged_count) = import_sync_bytes(&db, webos_json.as_bytes()) else {
            return;
        };
        assert_eq!(merged_count, 1);
        assert_eq!(db.list_favorites().len(), 2);
        let hist = db.list_history(10);
        assert_eq!(hist.len(), 1);
        assert_eq!(hist[0].position_ms, 125_500);
        let sp = db.list_series_progress();
        assert_eq!(sp.len(), 1);
        assert!(sp[0].new_episode_label.is_none());
        assert_eq!(
            db.get_skip_ranges("card:show").and_then(|s| s.intro).map(|i| (i.start_sec, i.end_sec)),
            Some((20, 90))
        );
        assert_eq!(
            db.get_track_pref("card:show").and_then(|t| t.audio).and_then(|a| a.name),
            Some("Дубляж".to_string())
        );

        let zip_bytes = encode_sync_zip(&export_all_profiles_archive(&db));
        assert!(zip_bytes.as_ref().is_ok_and(|b| b.starts_with(b"PK")));
    }

    #[test]
    fn sync_roundtrip_keeps_history_beyond_the_ui_window() {
        let Ok(db) = Database::open_memory() else {
            return;
        };
        for i in 0..130 {
            let item = MediaItem {
                id: format!("m{i}"),
                name: format!("Movie {i}"),
                url: format!("http://cdn/m{i}"),
                kind: "movie".into(),
                ..Default::default()
            };
            let _ = db.save_history(&item, 60_000, 3_600_000, None, None, None);
        }
        let payload = export_profile_payload(&db, DEFAULT_PROFILE_ID);
        assert_eq!(payload.watch.history.len(), 130);
        let Ok(json) = serde_json::to_vec(&payload) else {
            return;
        };
        let _ = import_sync_bytes(&db, &json);
        assert_eq!(db.list_history_for_profile(DEFAULT_PROFILE_ID, 1000, false).len(), 130);
    }

    #[test]
    fn deleting_history_leaves_tombstone_for_canonical_id() {
        let Ok(db) = Database::open_memory() else {
            return;
        };
        let item = MediaItem {
            id: "m1".into(),
            name: "Inception".into(),
            url: "http://cdn/m1".into(),
            kind: "movie".into(),
            ..Default::default()
        };
        let _ = db.save_history(&item, 60_000, 3_600_000, None, None, None);
        let _ = db.delete_history("m1");
        let tombs = db.list_tombstones(DEFAULT_PROFILE_ID, "watch");
        assert!(tombs.contains_key("m1"));
        assert!(tombs.contains_key("card:m1"));
    }
}
