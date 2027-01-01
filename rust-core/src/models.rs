use serde::{Deserialize, Serialize};
use std::collections::HashMap;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct MediaItem {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub url: String,
    #[serde(default = "default_kind")]
    pub kind: String, // "page" | "movie" | "live" | "item"
    #[serde(skip_serializing_if = "Option::is_none")]
    pub group: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub logo: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub description_html: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub size: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub seeds: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub leeches: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub year: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub quality: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub kp_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub imdb_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tvg_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub source_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub source_name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub direct_play: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub force_list: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub keep_in_list: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub standalone: Option<bool>,
    #[serde(default, skip_serializing_if = "HashMap::is_empty")]
    pub headers: HashMap<String, String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub subtitles: Vec<SubtitleItem>,
    #[serde(default)]
    pub is_favorite: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub keep_torrent_meta: Option<bool>, // Humor & TV shows keep original torrent poster/desc
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tag: Option<String>, // e.g. "· торрент" or "· live"
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub orig_title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rating: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rating_imdb: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub badge: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub country: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub genres: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub duration_min: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub translation: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub actors: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub actor_profiles: Vec<serde_json::Value>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub directors: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub detail_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parser_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub search_on: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub number: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub catchup: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub catchup_source: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub card_url: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub alt_urls: Vec<String>,
}

fn default_kind() -> String {
    "movie".to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubtitleItem {
    pub url: String,
    #[serde(default)]
    pub label: String,
    #[serde(default)]
    pub lang: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct PageResult {
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub items: Vec<MediaItem>,
    #[serde(default)]
    pub groups: Vec<String>,
    #[serde(default)]
    pub warnings: Vec<String>,
    #[serde(default)]
    pub fetched_at: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub next_page_url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub description_html: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub logo: Option<String>,
    #[serde(default)]
    pub force_list: bool,
    #[serde(default)]
    pub controls: Vec<serde_json::Value>,
    #[serde(default)]
    pub source_filters: Vec<SourceFilterOption>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parser_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub card: Option<serde_json::Value>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub sorts: Vec<serde_json::Value>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sort: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sort_param: Option<String>,
    #[serde(default)]
    pub sort_toggle: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub epg_url: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceFilterOption {
    pub id: String,
    pub label: String,
    pub count: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceRecord {
    pub id: String,
    pub name: String,
    pub url: String,
    #[serde(rename = "type")]
    pub source_type: String, // "parser" | "m3u" | "fxml" | "json"
    #[serde(default)]
    pub parser_id: Option<String>,
    #[serde(default = "yes")]
    pub enabled: bool,
    #[serde(default)]
    pub builtin: bool,
    #[serde(default)]
    pub sort_order: i32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub epg_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub username: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub password: Option<String>,
}

fn yes() -> bool {
    true
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FavoriteRecord {
    pub key: String,
    pub item: MediaItem,
    pub added_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HistoryRecord {
    pub key: String,
    pub item: MediaItem,
    pub position_ms: i64,
    pub duration_ms: i64,
    pub watched_at: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub page_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub card_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub torrent_url: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SeriesProgressRecord {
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
    pub watched_episodes: Vec<String>,
    #[serde(default)]
    pub last_season: i32,
    #[serde(default)]
    pub last_episode: i32,
    #[serde(default)]
    pub total_episodes: i32,
    #[serde(default)]
    pub known_latest_num: i32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub new_episode_label: Option<String>,
    #[serde(default)]
    pub sync_ver: i32,
    #[serde(default)]
    pub updated_at: i64,
}

fn is_false(b: &bool) -> bool {
    !*b
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FamilyProfile {
    pub id: String,
    pub name: String,
    pub color: String,
    #[serde(default, skip_serializing_if = "is_false")]
    pub kids: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pin: Option<String>,
    #[serde(default)]
    pub created_at: i64,
    #[serde(default)]
    pub updated_at: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub deleted_at: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ManualSkipRange {
    pub start_sec: i32,
    pub end_sec: i32,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct StoredSeriesSkipEntry {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub intro: Option<ManualSkipRange>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub preview: Option<ManualSkipRange>,
    #[serde(default)]
    pub updated_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SavedAudioPref {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub lang: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub index: Option<i32>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SavedSubtitlePref {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub off: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub lang: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub index: Option<i32>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SeriesTrackPref {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub audio: Option<SavedAudioPref>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subtitle: Option<SavedSubtitlePref>,
    #[serde(default)]
    pub updated_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct WebdavSyncConfig {
    pub enabled: bool,
    pub url: String,
    pub username: String,
    pub password: String,
    pub auto_sync: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_sync_at: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_error: Option<String>,
}

impl Default for WebdavSyncConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            url: String::new(),
            username: String::new(),
            password: String::new(),
            auto_sync: true,
            last_sync_at: None,
            last_error: None,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceMirror {
    pub source_id: String,
    pub display_name: String,
    pub canonical_host: String,
    pub active_url: String,
    pub fallback_urls: Vec<String>,
    pub use_edge_proxy: String, // "inherit" | "force_on" | "force_off"
    #[serde(default)]
    pub default_url: String,
    #[serde(default)]
    pub default_fallbacks: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EdgeGatewayNode {
    pub id: String,
    pub name: String,
    pub url: String,
    #[serde(default = "yes")]
    pub enabled: bool,
    #[serde(default)]
    pub custom: bool,
    #[serde(default)]
    pub gateway_key: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EdgeConfig {
    pub mode: String, // "disabled" | "auto_cascade" | "non_workers_first" | "custom_proxy_template"
    pub custom_proxy_template: String,
    pub http_socks_proxy: String,
    pub gateway_key: String,
    pub gateways: Vec<EdgeGatewayNode>,
    pub last_used_gateway: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProbeResult {
    pub name: String,
    pub url: String,
    pub ok: bool,
    pub latency_ms: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EpgProgram {
    pub channel_id: String,
    pub title: String,
    pub description: String,
    pub start_ts: i64,
    pub stop_ts: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UserParserRecord {
    pub id: String,
    pub name: String,
    pub version: String,
    pub kind: String,        // "parser" | "plugin" | "json-parser"
    pub format: String,      // "js" | "json"
    pub manifest_json: String,
    pub enabled: bool,
    pub builtin: bool,
    pub installed_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct AppSettings {
    pub language: String,               // "ru" | "en"
    pub player_mode: String,            // "internal" | "vimu" | "justplayer" | "system"
    pub catalog_mode: String,           // "grid" | "list"
    pub seedpipe_cache_mb: i64,         // 0 = auto
    pub seedpipe_max_peers: i64,        // 0 = auto
    pub torrserve_url: String,          // optional external TorrServe
    pub timeout_sec: u64,
    pub quality: String,                // "auto" | "1080" | "720" | "480"
    pub autoplay: bool,
    pub catalog_font_scale: i32,
    pub description_font_scale: i32,
    pub epg_font_scale: i32,
    pub tile_scale: i32,
    pub timezone_offset: i32,
    pub epg_url: String,
    pub udpxy_url: String,
    pub subtitle_font_scale: i32,
    pub subtitle_line_height: i32,
    pub subtitle_bottom_pct: i32,
    pub subtitle_delay_sec: f32,
    pub subtitle_bg_opacity: i32,
    pub subtitle_color: String,         // "white" | "yellow" | "cyan" | "green"
    pub hidden_countries: Vec<String>,
    pub default_source_id: String,
    pub include_vod: bool,
    pub skin: String,
    pub custom_skins_json: String,
    pub home_view: String,              // "grid" | "list"
    pub home_tile_scale: i32,
    pub home_font_scale: i32,
    pub description_poster_scale: i32,
    pub home_categories_json: String,
    pub playback_rate: f32,
    pub aspect_mode: String,            // "fit" | "fill" | "zoom" | "16:9" | "4:3"
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            language: "ru".to_string(),
            player_mode: "internal".to_string(),
            catalog_mode: "grid".to_string(),
            seedpipe_cache_mb: 0,
            seedpipe_max_peers: 0,
            torrserve_url: String::new(),
            timeout_sec: 20,
            quality: "auto".to_string(),
            autoplay: true,
            catalog_font_scale: 100,
            description_font_scale: 100,
            epg_font_scale: 100,
            tile_scale: 100,
            timezone_offset: 0,
            epg_url: "http://epg.one/epg2.xml, http://epg.one/edem.xml.gz".to_string(),
            udpxy_url: String::new(),
            subtitle_font_scale: 100,
            subtitle_line_height: 130,
            subtitle_bottom_pct: 6,
            subtitle_delay_sec: 0.0,
            subtitle_bg_opacity: 60,
            subtitle_color: "white".to_string(),
            hidden_countries: Vec::new(),
            default_source_id: String::new(),
            include_vod: true,
            skin: "default".to_string(),
            custom_skins_json: "[]".to_string(),
            home_view: "grid".to_string(),
            home_tile_scale: 100,
            home_font_scale: 100,
            description_poster_scale: 100,
            home_categories_json: String::new(),
            playback_rate: 1.0,
            aspect_mode: "fit".to_string(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TorrentFileInfo {
    pub index: usize,
    pub name: String,
    pub path: String,
    pub size_bytes: u64,
    pub is_video: bool,
    pub is_subtitle: bool,
    pub stream_url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TorrentStatusInfo {
    pub info_hash: String,
    pub name: String,
    pub state: String,
    pub download_speed_bps: u64,
    pub upload_speed_bps: u64,
    pub peers_connected: usize,
    pub seeds: usize,
    pub cache_used_bytes: u64,
    pub cache_cap_bytes: u64,
    pub buffer_progress_pct: f32,
    pub total_size_bytes: u64,
    pub downloaded_bytes: u64,
}

pub fn now_unix() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

pub fn now_millis() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

pub fn item_key(item: &MediaItem) -> String {
    if !item.id.is_empty() {
        item.id.clone()
    } else {
        item.url.clone()
    }
}

/// Cross-catalog title fingerprint matching webOS `favorites.ts::favoriteNameKey`.
/// Strips parenthetical/bracketed suffixes, years, quality/season noise, normalizes `ё`->`е`,
/// and keeps alphanumeric words so favoriting a movie in one source marks it with ★ in all catalogs.
pub fn favorite_name_key(raw: &str) -> String {
    let mut s = raw.trim().to_lowercase().replace('ё', "е");
    if s.is_empty() {
        return String::new();
    }
    // Split on common release-title separators (" / ", " | ") and keep primary title before metadata noise
    if let Some(idx) = s.find(" / ") {
        let left = s[..idx].trim();
        if left.chars().count() >= 3 {
            s = left.to_string();
        }
    }
    // Strip (...) and [...] blocks (years, quality, audio, release tags)
    let mut cleaned = String::with_capacity(s.len());
    let mut paren_depth: i32 = 0;
    let mut bracket_depth: i32 = 0;
    for ch in s.chars() {
        match ch {
            '(' => paren_depth += 1,
            ')' => paren_depth = (paren_depth - 1).max(0),
            '[' => bracket_depth += 1,
            ']' => bracket_depth = (bracket_depth - 1).max(0),
            _ if paren_depth == 0 && bracket_depth == 0 => cleaned.push(ch),
            _ => {}
        }
    }
    // Keep letters and digits, collapse punctuation/spaces
    let mut words: Vec<String> = Vec::new();
    let mut cur = String::new();
    for ch in cleaned.chars() {
        if ch.is_alphanumeric() {
            cur.push(ch);
        } else if !cur.is_empty() {
            words.push(std::mem::take(&mut cur));
        }
    }
    if !cur.is_empty() {
        words.push(cur);
    }
    // Trim trailing 4-digit year or quality tokens
    while let Some(last) = words.last() {
        let is_year = last.len() == 4
            && last.bytes().all(|b| b.is_ascii_digit())
            && (last.starts_with("19") || last.starts_with("20"));
        let is_noise = matches!(
            last.as_str(),
            "1080p" | "720p" | "2160p" | "4k" | "uhd" | "hdr" | "web" | "dl" | "webdl" | "webrip"
                | "bdrip" | "hdrip" | "dvdrip" | "ts" | "cam" | "camrip" | "telesync" | "tvrip"
                | "торрент" | "live" | "hd" | "fullhd" | "сезон" | "серии" | "серия"
        );
        if is_year || is_noise {
            words.pop();
        } else {
            break;
        }
    }
    let out = words.join(" ");
    if out.chars().count() < 2 {
        String::new()
    } else {
        out
    }
}

pub fn is_humor_or_tvshow(title: &str, group: Option<&str>) -> bool {
    let hay = format!("{} {}", title, group.unwrap_or("")).to_lowercase();
    const KEYWORDS: &[&str] = &[
        "юмор", "стендап", "stand-up", "standup", "камеди", "comedy club", "квн",
        "шоу", "телешоу", "ток-шоу", "реалити", "выпуск", "передача", "программа",
        "уральские пельмени", "что было дальше", "импровизация",
    ];
    KEYWORDS.iter().any(|kw| hay.contains(kw))
}

pub fn is_humor_or_tvshow_ext(
    title: &str,
    group: Option<&str>,
    kind: Option<&str>,
    feed: Option<&str>,
) -> bool {
    if matches!(kind, Some("humor") | Some("tvshow"))
        || matches!(feed, Some("humor") | Some("tvshows"))
    {
        return true;
    }
    is_humor_or_tvshow(title, group)
}
