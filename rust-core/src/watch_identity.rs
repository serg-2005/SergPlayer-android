//! Cross-platform canonical watch identity, info-hash extraction, release-title
//! cleanup and RU↔LAT transliteration matching webOS `watch-identity.ts`.

use crate::episode_parse::parse_episode_info;
use regex::Regex;
use std::sync::OnceLock;

const BASE32_ALPHABET: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

fn re_generic() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)^(?:torrent|торрент|смотреть|watch|file|файл|stream|поток|video|видео)$").ok()
    })
    .as_ref()
}

fn re_hex40() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)^[0-9a-f]{40}$").ok())
        .as_ref()
}

fn re_base32() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)^[a-z2-7]{32}$").ok())
        .as_ref()
}

fn re_btih_uri() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)urn:btih:([0-9a-zA-Z]{32,40})").ok())
        .as_ref()
}

fn re_path_hash() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)/(?:stream|torrent|play)/([0-9a-f]{40})(?:/|\?|#|$)").ok())
        .as_ref()
}

fn re_query_hash() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)[?&](?:link|hash|info_hash)=([^&#]+)").ok())
        .as_ref()
}

fn re_inner_path_hash() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)/([0-9a-f]{40})(?:/|\?|#|$)").ok())
        .as_ref()
}

fn re_imdb() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)^tt\d{5,}$").ok())
        .as_ref()
}

fn re_file_ext() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)\.(?:mkv|mp4|avi|mov|wmv|ts|m2ts|webm|flv|mpg|mpeg|m4v)$").ok()
    })
    .as_ref()
}

fn re_release_token() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)(?:^|[\s._(\[-])(?:2160p|1080p|1080i|720p|576p|480p|4k|uhd|fhd|hd|web[\s._-]?dl|web[\s._-]?rip|bd[\s._-]?rip|bd[\s._-]?remux|blu[\s._-]?ray|hdtv|remux|hdr10\+?|hdr|dv|dovi|dolby[\s._-]?vision|hevc|h[\s._-]?264|h[\s._-]?265|x264|x265|av1|ddp?[\s._-]?5[\s._-]?1|dd5[\s._-]?1|ac3|aac|dts|atmos|truehd|nf|amzn|atvp|hmax|dsnp|rus|eng|sub|dub|multi)(?:$|[\s._)\]-])").ok()
    })
    .as_ref()
}

fn re_ep_tail() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)[\s._(\[-]+(?:s\d{1,3}\s*[._x-]?\s*e\d{1,4}(?:\s*-\s*e?\d{1,4})?|s\d{1,3}|\d{1,2}\s*[xх×]\s*\d{1,4}|(?:сезон|season)\s*\d+|(?:серия|сер\.?|эпизод|episode|ep\.?)\s*\d+)\b.*$").ok()
    })
    .as_ref()
}

fn re_year_tail() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"[\s._(\[-]+(?:19[5-9]\d|20[0-3]\d)(?:[\s._)\]-]+.*|$)").ok())
        .as_ref()
}

fn re_standalone_tech() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(?i)(?:^|[\s._(\[-])(?:2160p|1080p|1080i|720p|576p|480p|4k|uhd|fhd|web[\s._-]?dl|web[\s._-]?rip|bd[\s._-]?rip|bd[\s._-]?remux|blu[\s._-]?ray|hdtv|remux|hdr10\+?|hdr|dv|dovi|dolby[\s._-]?vision|hevc|h[\s._-]?264|h[\s._-]?265|x264|x265|av1|ddp?[\s._-]?5[\s._-]?1|dd5[\s._-]?1|ac3|aac|dts|atmos|truehd|nf|amzn|atvp|hmax|dsnp|rus|eng|sub|dub|multi)\b.*$").ok()
    })
    .as_ref()
}

fn re_brackets() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"\[[^\]]*\]").ok()).as_ref()
}

fn re_se_short() -> Option<&'static Regex> {
    static RE: OnceLock<Option<Regex>> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)\bS\d{1,2}\s*[._-]?\s*E\d{1,3}\b").ok())
        .as_ref()
}

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && i + 2 < bytes.len()
            && let (Some(hi), Some(lo)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2]))
        {
            out.push((hi << 4) | lo);
            i += 3;
            continue;
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8(out).unwrap_or_else(|_| input.to_string())
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn base32_to_hex(input: &str) -> Option<String> {
    let clean = input.trim().trim_end_matches('=').to_ascii_uppercase();
    if clean.len() != 32 {
        return None;
    }
    let mut bits: u32 = 0;
    let mut value: u32 = 0;
    let mut out = Vec::with_capacity(20);
    for b in clean.bytes() {
        let pos = BASE32_ALPHABET.iter().position(|&c| c == b)? as u32;
        value = (value << 5) | pos;
        bits += 5;
        if bits >= 8 {
            bits -= 8;
            out.push(((value >> bits) & 0xff) as u8);
        }
    }
    if out.len() == 20 {
        Some(hex::encode(out))
    } else {
        None
    }
}

fn normalize_btih_candidate(raw: &str) -> Option<String> {
    let t = raw.trim();
    if re_hex40().is_some_and(|r| r.is_match(t)) {
        return Some(t.to_ascii_lowercase());
    }
    if re_base32().is_some_and(|r| r.is_match(t)) {
        return base32_to_hex(t);
    }
    if let Some(caps) = re_btih_uri().and_then(|r| r.captures(t))
        && let Some(m) = caps.get(1)
    {
        let c = m.as_str();
        if re_hex40().is_some_and(|r| r.is_match(c)) {
            return Some(c.to_ascii_lowercase());
        }
        if re_base32().is_some_and(|r| r.is_match(c)) {
            return base32_to_hex(c);
        }
    }
    None
}

/// Extracts lowercase 40-char hex `btih` from magnet, `/stream/<hash>/...`,
/// or URL-encoded `?link=`/`?hash=`/`?info_hash=` query parameters.
pub fn extract_info_hash(raw_url: &str) -> Option<String> {
    let mut current = raw_url.trim().to_string();
    if current.is_empty() {
        return None;
    }
    for _ in 0..3 {
        if let Some(h) = normalize_btih_candidate(&current) {
            return Some(h);
        }
        if let Some(caps) = re_path_hash().and_then(|r| r.captures(&current))
            && let Some(m) = caps.get(1)
        {
            return Some(m.as_str().to_ascii_lowercase());
        }
        if let Some(caps) = re_query_hash().and_then(|r| r.captures(&current))
            && let Some(m) = caps.get(1)
        {
            let inner = percent_decode(&percent_decode(m.as_str()));
            if let Some(h) = normalize_btih_candidate(&inner) {
                return Some(h);
            }
            if let Some(pcaps) = re_inner_path_hash().and_then(|r| r.captures(&inner))
                && let Some(pm) = pcaps.get(1)
            {
                return Some(pm.as_str().to_ascii_lowercase());
            }
        }
        let decoded = percent_decode(&current);
        if decoded == current {
            break;
        }
        current = decoded;
    }
    None
}

pub fn has_cyrillic(s: &str) -> bool {
    s.chars().any(|c| matches!(c, 'а'..='я' | 'А'..='Я' | 'ё' | 'Ё'))
}

pub fn is_generic_watch_title(s: &str) -> bool {
    let t = s.trim();
    t.is_empty() || re_generic().is_some_and(|r| r.is_match(t))
}

pub fn looks_like_release_name(raw: &str) -> bool {
    let s = raw.trim();
    if s.is_empty() {
        return false;
    }
    if re_file_ext().is_some_and(|r| r.is_match(s)) {
        return true;
    }
    if re_release_token().is_some_and(|r| r.is_match(s)) {
        return true;
    }
    let dots = s.bytes().filter(|&b| b == b'.').count();
    let underscores = s.bytes().filter(|&b| b == b'_').count();
    if dots >= 2 || underscores >= 2 {
        return true;
    }
    if re_se_short().is_some_and(|r| r.is_match(s)) {
        return true;
    }
    if (dots >= 1 || underscores >= 1)
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'_' || b == b'-')
    {
        return true;
    }
    false
}

/// Cleans release filenames while leaving clean human titles intact
/// (e.g. `"Миссия: Крест 2"` stays `"Миссия: Крест 2"`).
pub fn clean_release_title(raw: &str) -> String {
    let original = raw.trim();
    if original.is_empty() {
        return String::new();
    }
    if !looks_like_release_name(original) {
        return original.split_whitespace().collect::<Vec<_>>().join(" ");
    }
    let mut text = original.to_string();
    if let Some(re) = re_file_ext() {
        text = re.replace(&text, "").into_owned();
    }
    if let Some(re) = re_brackets() {
        text = re.replace_all(&text, " ").into_owned();
    }
    if let Some(re) = re_ep_tail() {
        text = re.replace(&text, "").into_owned();
    }
    if let Some(re) = re_year_tail() {
        text = re.replace(&text, "").into_owned();
    }
    if let Some(re) = re_standalone_tech() {
        text = re.replace(&text, "").into_owned();
    }
    let cleaned = text
        .replace(['.', '_'], " ")
        .replace("()", " ")
        .trim_end_matches([' ', '-', '–', '—', ':', '|', '•', '(', '['])
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    if cleaned.is_empty() {
        let fallback = if let Some(re) = re_file_ext() {
            re.replace(original, "").into_owned()
        } else {
            original.to_string()
        };
        fallback
            .replace(['.', '_'], " ")
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
    } else {
        cleaned
    }
}

pub fn normalize_title_key(raw: &str) -> String {
    let cleaned = clean_release_title(raw);
    let mut out = String::new();
    for ch in cleaned.to_lowercase().replace('ё', "е").chars() {
        if ch.is_alphanumeric() {
            out.push(ch);
        }
    }
    out
}

fn map_ru_to_lat(input: &str, h_str: &str, y_str: &str, yu_str: &str, ya_str: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.to_lowercase().replace('ё', "е").chars() {
        match ch {
            'а' => out.push('a'),
            'б' => out.push('b'),
            'в' => out.push('v'),
            'г' => out.push('g'),
            'д' => out.push('d'),
            'е' | 'э' => out.push('e'),
            'ж' => out.push_str("zh"),
            'з' => out.push('z'),
            'и' | 'й' => out.push('i'),
            'к' => out.push('k'),
            'л' => out.push('l'),
            'м' => out.push('m'),
            'н' => out.push('n'),
            'о' => out.push('o'),
            'п' => out.push('p'),
            'р' => out.push('r'),
            'с' => out.push('s'),
            'т' => out.push('t'),
            'у' => out.push('u'),
            'ф' => out.push('f'),
            'х' => out.push_str(h_str),
            'ц' => out.push_str("ts"),
            'ч' => out.push_str("ch"),
            'ш' => out.push_str("sh"),
            'щ' => out.push_str("shch"),
            'ъ' | 'ь' => {}
            'ы' => out.push_str(y_str),
            'ю' => out.push_str(yu_str),
            'я' => out.push_str(ya_str),
            c if c.is_ascii_alphanumeric() => out.push(c),
            _ => {}
        }
    }
    out
}

pub fn transliterate_ru_to_lat_keys(value: &str) -> Vec<String> {
    let t = value.trim();
    if t.is_empty() {
        return Vec::new();
    }
    let variants = [
        map_ru_to_lat(t, "h", "i", "yu", "ia"),
        map_ru_to_lat(t, "kh", "y", "u", "ya"),
        map_ru_to_lat(t, "h", "i", "yu", "ya"),
        map_ru_to_lat(t, "kh", "y", "u", "ia"),
    ];
    let mut out = Vec::new();
    for v in variants {
        if v.len() >= 2 && !out.contains(&v) {
            out.push(v);
        }
    }
    out
}

pub fn normalize_translit_candidate(value: &str) -> String {
    let base: String = value
        .to_lowercase()
        .chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .collect();
    base.replace("ya", "ia").replace("kh", "h").replace('y', "i")
}

pub fn pick_best_display_title(candidates: &[&str]) -> String {
    let mut best = String::new();
    let mut best_score: i32 = -1;
    for raw in candidates {
        let trimmed = raw.trim();
        if trimmed.is_empty() || is_generic_watch_title(trimmed) {
            continue;
        }
        let is_rel = looks_like_release_name(trimmed);
        let cleaned = if is_rel {
            clean_release_title(trimmed)
        } else {
            trimmed.split_whitespace().collect::<Vec<_>>().join(" ")
        };
        if cleaned.is_empty() || is_generic_watch_title(&cleaned) {
            continue;
        }
        let mut score = 0;
        if has_cyrillic(&cleaned) {
            score += 100;
        }
        if !is_rel {
            score += 50;
        }
        if cleaned.chars().count() >= 2 {
            score += 5;
        }
        if score > best_score {
            best_score = score;
            best = cleaned;
        }
    }
    best
}

pub fn titles_compatible(a: &str, b: &str) -> bool {
    let na = normalize_title_key(a);
    let nb = normalize_title_key(b);
    if na.is_empty() || nb.is_empty() {
        return true;
    }
    if na == nb || na.contains(&nb) || nb.contains(&na) {
        return true;
    }
    let a_lat = normalize_translit_candidate(&clean_release_title(a));
    let b_lat = normalize_translit_candidate(&clean_release_title(b));
    let a_trans = transliterate_ru_to_lat_keys(&clean_release_title(a));
    let b_trans = transliterate_ru_to_lat_keys(&clean_release_title(b));
    if !a_lat.is_empty()
        && b_trans
            .iter()
            .any(|k| k == &a_lat || k.contains(&a_lat) || a_lat.contains(k.as_str()))
    {
        return true;
    }
    if !b_lat.is_empty()
        && a_trans
            .iter()
            .any(|k| k == &b_lat || k.contains(&b_lat) || b_lat.contains(k.as_str()))
    {
        return true;
    }
    false
}

/// Normalizes card IDs across Android (`novinki:series:триггер:2026`, `novinki://item/series/series%3A...`)
/// and webOS (`series:триггер:2026`, `card:series:триггер:2026`).
pub fn normalize_card_id(raw: &str) -> String {
    let mut s = raw.trim().to_string();
    if s.is_empty() {
        return String::new();
    }
    if s.to_lowercase().starts_with("novinki://item/") {
        let tail = s
            .rsplit('/')
            .next()
            .unwrap_or("")
            .split('?')
            .next()
            .unwrap_or("");
        s = percent_decode(tail);
    }
    if let Some(rest) = s.strip_prefix("card:") {
        s = rest.to_string();
    }
    if let Some(rest) = s.strip_prefix("novinki:card:") {
        s = rest.to_string();
    } else if let Some(rest) = s.strip_prefix("novinki:") {
        // Keep torrent file IDs intact; strip only vitrine card wrapper
        if rest.starts_with("series:")
            || rest.starts_with("movie:")
            || rest.starts_with("cartoon:")
            || rest.starts_with("anime:")
            || rest.starts_with("tvshow:")
            || rest.starts_with("humor:")
        {
            s = rest.to_string();
        }
    }
    s.trim().to_string()
}

pub fn normalize_series_key_canonical(raw: &str) -> String {
    let s = raw.trim();
    if s.is_empty() {
        return String::new();
    }
    for prefix in ["kp:", "imdb:", "btih:"] {
        if let Some(rest) = s.strip_prefix(prefix) {
            return format!("{prefix}{}", rest.trim().to_lowercase());
        }
    }
    if let Some(rest) = s.strip_prefix("card:") {
        let clean = normalize_card_id(rest);
        return if clean.is_empty() {
            String::new()
        } else {
            format!("card:{clean}")
        };
    }
    if let Some(rest) = s.strip_prefix("novinki:") {
        let clean = normalize_card_id(rest);
        if clean.starts_with("series:")
            || clean.starts_with("movie:")
            || clean.starts_with("cartoon:")
            || clean.starts_with("anime:")
            || clean.starts_with("tvshow:")
            || clean.starts_with("humor:")
        {
            return format!("card:{clean}");
        }
    }
    s.to_string()
}

pub fn canonical_watch_id(
    kp_id: Option<&str>,
    imdb_id: Option<&str>,
    card_id: Option<&str>,
    url: Option<&str>,
    page_url: Option<&str>,
    title: Option<&str>,
    fallback_key: &str,
) -> String {
    if let Some(kp) = kp_id {
        let digits: String = kp.chars().filter(|c| c.is_ascii_digit()).collect();
        if !digits.is_empty() {
            return format!("kp:{digits}");
        }
    }
    if let Some(imdb) = imdb_id {
        let clean = imdb.trim().to_ascii_lowercase();
        if re_imdb().is_some_and(|r| r.is_match(&clean)) {
            return format!("imdb:{clean}");
        }
    }
    if let Some(cid) = card_id {
        let clean = normalize_card_id(cid);
        if !clean.is_empty() {
            return format!("card:{clean}");
        }
    }
    if let Some(u) = url
        && let Some(h) = extract_info_hash(u)
    {
        return format!("btih:{h}");
    }
    if let Some(pu) = page_url
        && let Some(h) = extract_info_hash(pu)
    {
        return format!("btih:{h}");
    }
    if let Some(t) = title {
        let nt = normalize_title_key(t);
        if !nt.is_empty() && !is_generic_watch_title(&nt) {
            return format!("title:{nt}");
        }
    }
    format!("item:{fallback_key}")
}

pub fn episode_ordinal(season: Option<i32>, episode: i32) -> i32 {
    let s = season.unwrap_or(0);
    if s > 0 { s * 10_000 + episode } else { episode }
}

pub fn format_episode_badge(season: Option<i32>, episode: i32) -> String {
    if episode <= 0 {
        return String::new();
    }
    match season {
        Some(s) if s > 0 => format!("S{s:02}E{episode:02}"),
        _ => format!("E{episode:02}"),
    }
}

pub fn normalize_episode_tag(season: Option<i32>, episode: i32) -> String {
    if episode <= 0 {
        return String::new();
    }
    match season {
        Some(s) if s > 0 => format!("s{s}e{episode}"),
        _ => format!("e{episode}"),
    }
}

pub fn is_badge_covered(
    badge_label: &str,
    watched_episodes: &[String],
    last_season: i32,
    last_episode: i32,
) -> bool {
    let trimmed = badge_label.trim();
    if trimmed.is_empty() {
        return false;
    }
    let Some(parsed) = parse_episode_info(trimmed) else {
        return false;
    };
    let ep_key = normalize_episode_tag(parsed.season, parsed.episode);
    let ep_key_lower = ep_key.to_lowercase();
    if watched_episodes
        .iter()
        .any(|w| w.trim().to_lowercase() == ep_key_lower)
    {
        return true;
    }
    if last_season <= 0
        && watched_episodes
            .iter()
            .any(|w| w.trim().to_lowercase() == format!("e{}", parsed.episode))
    {
        return true;
    }
    let badge_ord = episode_ordinal(parsed.season, parsed.episode);
    if last_episode > 0 {
        if last_season > 0 && parsed.season.unwrap_or(0) > 0 {
            if episode_ordinal(Some(last_season), last_episode) >= badge_ord {
                return true;
            }
        } else if last_episode >= parsed.episode
            && (last_season <= 0 || parsed.season.unwrap_or(0) <= 0 || last_season == parsed.season.unwrap_or(0))
        {
            return true;
        }
    }
    for w in watched_episodes {
        let Some(wp) = parse_episode_info(w) else {
            continue;
        };
        if parsed.season.unwrap_or(0) > 0 && wp.season.unwrap_or(0) > 0 {
            if episode_ordinal(wp.season, wp.episode) >= badge_ord {
                return true;
            }
        } else if parsed.season.unwrap_or(0) <= 0 && wp.episode >= parsed.episode {
            return true;
        }
    }
    false
}

/// Converts unix seconds or milliseconds into milliseconds cleanly.
pub fn ensure_millis(ts: i64) -> i64 {
    if ts <= 0 {
        0
    } else if ts < 10_000_000_000 {
        ts * 1000
    } else {
        ts
    }
}

/// Converts unix seconds or milliseconds into unix seconds cleanly.
pub fn ensure_seconds(ts: i64) -> i64 {
    if ts <= 0 {
        0
    } else if ts >= 10_000_000_000 {
        ts / 1000
    } else {
        ts
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const HASH_A: &str = "0123456789abcdef0123456789abcdef01234567";

    #[test]
    fn extracts_infohash_from_magnet_query_and_stream_url() {
        assert_eq!(
            extract_info_hash(&format!("magnet:?xt=urn:btih:{}&dn=Test", HASH_A.to_uppercase())),
            Some(HASH_A.to_string())
        );
        assert_eq!(
            extract_info_hash(&format!(
                "http://192.168.1.98:8977/torrent/stream/movie.mkv?link=magnet%3A%3Fxt%3Durn%3Abtih%3A{HASH_A}&index=0&room=abc"
            )),
            Some(HASH_A.to_string())
        );
        assert_eq!(
            extract_info_hash(&format!("http://127.0.0.1:8090/stream/{HASH_A}/0")),
            Some(HASH_A.to_string())
        );
        assert_eq!(extract_info_hash("https://example.com/video.mp4"), None);
    }

    #[test]
    fn cleans_release_titles_and_matches_transliteration() {
        assert_eq!(
            clean_release_title("Mission.Cross.2.2026.1080p.NF.WEB-DL.H.264.mkv"),
            "Mission Cross 2"
        );
        assert_eq!(
            clean_release_title("Lilia.S01.2026.WEB-DL.1080p.mkv"),
            "Lilia"
        );
        assert_eq!(clean_release_title("Миссия: Крест 2"), "Миссия: Крест 2");
        assert!(transliterate_ru_to_lat_keys("Лиля").iter().any(|k| k == "lilia"));
        assert!(titles_compatible("Лиля", "Lilia.S01.2026.WEB-DL.1080p.mkv"));
    }

    #[test]
    fn normalizes_android_card_ids_to_webos_format() {
        assert_eq!(
            normalize_card_id("novinki:series:триггер:2026"),
            "series:триггер:2026"
        );
        assert_eq!(
            normalize_card_id("novinki://item/series/series%3A%D1%82%D1%80%D0%B8%D0%B3%D0%B3%D0%B5%D1%80%3A2026"),
            "series:триггер:2026"
        );
    }
}
