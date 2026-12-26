//! Smart episode number parser & ascending auto-next resolver (ported from webOS `episode-parse.ts`).
//! Ensures descending-order series releases (e.g. "10 серия, 9 серия, ..., 1 серия") still auto-advance
//! in chronological episode order (1 -> 2 -> 3 ...).

use crate::models::MediaItem;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct EpisodeInfo {
    pub season: Option<i32>,
    pub episode: i32,
}

/// Extract season & episode numbers from a title or filename (e.g., `S01E05`, `1x05`, `5 серия`, `Episode 12`, `05.mkv`).
pub fn parse_episode_info(raw: &str) -> Option<EpisodeInfo> {
    let s = raw.trim();
    if s.is_empty() {
        return None;
    }
    let lower = s.to_lowercase();
    let bytes = lower.as_bytes();

    // 1) S01E05 / S1.E5 / s02e14
    for i in 0..bytes.len() {
        if bytes[i] == b's' && (i == 0 || !bytes[i - 1].is_ascii_alphanumeric()) {
            let mut j = i + 1;
            let s_start = j;
            while j < bytes.len() && bytes[j].is_ascii_digit() {
                j += 1;
            }
            if j > s_start && j - s_start <= 2 {
                let season: i32 = lower[s_start..j].parse().ok()?;
                while j < bytes.len() && matches!(bytes[j], b'.' | b' ' | b'_' | b'-') {
                    j += 1;
                }
                if j < bytes.len() && bytes[j] == b'e' {
                    j += 1;
                    let e_start = j;
                    while j < bytes.len() && bytes[j].is_ascii_digit() {
                        j += 1;
                    }
                    if j > e_start && j - e_start <= 4 {
                        if let Ok(ep) = lower[e_start..j].parse::<i32>() {
                            return Some(EpisodeInfo {
                                season: Some(season),
                                episode: ep,
                            });
                        }
                    }
                }
            }
        }
    }

    // 2) 1x05 / 02x12
    for i in 0..bytes.len() {
        if bytes[i] == b'x' && i > 0 && bytes[i - 1].is_ascii_digit() {
            let mut s_start = i;
            while s_start > 0 && bytes[s_start - 1].is_ascii_digit() {
                s_start -= 1;
            }
            let mut e_end = i + 1;
            while e_end < bytes.len() && bytes[e_end].is_ascii_digit() {
                e_end += 1;
            }
            if i - s_start <= 2 && e_end > i + 1 && e_end - (i + 1) <= 4 {
                if s_start == 0 || !bytes[s_start - 1].is_ascii_alphanumeric() {
                    if let (Ok(season), Ok(ep)) = (
                        lower[s_start..i].parse::<i32>(),
                        lower[i + 1..e_end].parse::<i32>(),
                    ) {
                        // Exclude resolutions like 1920x1080 or 720x480
                        if season <= 50 && ep <= 2000 {
                            return Some(EpisodeInfo {
                                season: Some(season),
                                episode: ep,
                            });
                        }
                    }
                }
            }
        }
    }

    // Extract optional Russian/English season ("2 сезон" / "сезон 2" / "season 2")
    let season = extract_season_word(&lower);

    // 3) "5 серия" / "серия 5" / "выпуск 12" / "episode 5" / "ep 5" / "e05"
    if let Some(ep) = extract_episode_word(&lower) {
        return Some(EpisodeInfo { season, episode: ep });
    }

    // 4) Leading/standalone episode number like "05. Title" or "05 - Title"
    let trimmed_num = lower.trim_start_matches(|c: char| !c.is_ascii_digit());
    if !trimmed_num.is_empty() && lower.starts_with(trimmed_num.chars().next().unwrap_or(' ')) {
        let mut end = 0;
        for c in trimmed_num.chars() {
            if c.is_ascii_digit() {
                end += c.len_utf8();
            } else {
                break;
            }
        }
        if end > 0 && end <= 4 {
            let rest = &trimmed_num[end..];
            if rest.is_empty() || rest.starts_with('.') || rest.starts_with(' ') || rest.starts_with('-') || rest.starts_with('_') {
                if let Ok(num) = trimmed_num[..end].parse::<i32>() {
                    if (1..=1900).contains(&num) {
                        return Some(EpisodeInfo { season, episode: num });
                    }
                }
            }
        }
    }

    None
}

fn extract_season_word(lower: &str) -> Option<i32> {
    let tokens: Vec<&str> = lower
        .split(|c: char| !c.is_alphanumeric())
        .filter(|t| !t.is_empty())
        .collect();
    for i in 0..tokens.len() {
        let tok = tokens[i];
        if matches!(tok, "сезон" | "season" | "сез") {
            if i + 1 < tokens.len()
                && let Ok(n) = tokens[i + 1].parse::<i32>()
                && (1..=50).contains(&n)
            {
                return Some(n);
            }
            if i > 0
                && let Ok(n) = tokens[i - 1].parse::<i32>()
                && (1..=50).contains(&n)
            {
                return Some(n);
            }
        }
    }
    None
}

fn extract_episode_word(lower: &str) -> Option<i32> {
    let tokens: Vec<&str> = lower
        .split(|c: char| !c.is_alphanumeric())
        .filter(|t| !t.is_empty())
        .collect();
    for i in 0..tokens.len() {
        let tok = tokens[i];
        if matches!(
            tok,
            "серия" | "серии" | "сер" | "episode" | "ep" | "выпуск" | "эпизод" | "часть"
        ) {
            if i + 1 < tokens.len()
                && let Ok(n) = tokens[i + 1].parse::<i32>()
                && (0..=3000).contains(&n)
            {
                return Some(n);
            }
            if i > 0
                && let Ok(n) = tokens[i - 1].parse::<i32>()
                && (0..=3000).contains(&n)
            {
                return Some(n);
            }
        }
        // e05 / ep05 glued form
        if let Some(rest) = tok.strip_prefix("ep").or_else(|| tok.strip_prefix('e'))
            && !rest.is_empty()
            && rest.len() <= 4
            && rest.bytes().all(|b| b.is_ascii_digit())
            && let Ok(n) = rest.parse::<i32>()
        {
            return Some(n);
        }
    }
    None
}

/// Resolve the next chronological episode index when playback finishes `current_idx`.
/// Handles both ascending (`1, 2, 3`) and descending (`10, 9, 8`) episode lists.
pub fn resolve_next_auto_index(items: &[MediaItem], current_idx: usize) -> Option<usize> {
    if items.len() <= 1 || current_idx >= items.len() {
        return None;
    }

    let parsed: Vec<Option<EpisodeInfo>> = items
        .iter()
        .map(|it| {
            if let Some(n) = it.number {
                if n > 0 {
                    return Some(EpisodeInfo {
                        season: None,
                        episode: n as i32,
                    });
                }
            }
            parse_episode_info(&it.name)
        })
        .collect();

    if let Some(cur) = &parsed[current_idx] {
        // 1) Look for exact next episode (same season, episode + 1)
        let mut best_same_season: Option<(i32, usize)> = None;
        let mut best_next_season: Option<(i32, i32, usize)> = None;

        for (idx, info_opt) in parsed.iter().enumerate() {
            if idx == current_idx {
                continue;
            }
            let Some(info) = info_opt else { continue };
            if info.season == cur.season {
                if info.episode > cur.episode {
                    match best_same_season {
                        None => best_same_season = Some((info.episode, idx)),
                        Some((best_ep, _)) if info.episode < best_ep => {
                            best_same_season = Some((info.episode, idx));
                        }
                        _ => {}
                    }
                }
            } else if let (Some(cs), Some(ns)) = (cur.season, info.season) {
                if ns > cs {
                    match best_next_season {
                        None => best_next_season = Some((ns, info.episode, idx)),
                        Some((bs, be, _)) if (ns, info.episode) < (bs, be) => {
                            best_next_season = Some((ns, info.episode, idx));
                        }
                        _ => {}
                    }
                }
            }
        }
        if let Some((_, idx)) = best_same_season {
            return Some(idx);
        }
        if let Some((_, _, idx)) = best_next_season {
            return Some(idx);
        }
        // If current episode is the highest parsed episode in a numbered list, stop instead of going backwards!
        let parsed_count = parsed.iter().filter(|p| p.is_some()).count();
        if parsed_count >= 2 {
            return None;
        }
    }

    // Fallback for unnumbered playlists: check if list is descending by date or simple index+1
    if current_idx + 1 < items.len() {
        Some(current_idx + 1)
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_sxxexx_and_russian_episodes() {
        assert_eq!(
            parse_episode_info("Show.S02E05.1080p.mkv"),
            Some(EpisodeInfo { season: Some(2), episode: 5 })
        );
        assert_eq!(
            parse_episode_info("Сезон 3 - 12 серия (LostFilm)"),
            Some(EpisodeInfo { season: Some(3), episode: 12 })
        );
        assert_eq!(
            parse_episode_info("04. Episode Four"),
            Some(EpisodeInfo { season: None, episode: 4 })
        );
    }

    #[test]
    fn resolves_descending_season_in_ascending_order() {
        let items: Vec<MediaItem> = ["3 серия", "2 серия", "1 серия"]
            .iter()
            .enumerate()
            .map(|(i, n)| MediaItem {
                id: format!("{i}"),
                name: (*n).into(),
                url: format!("http://ex/{i}.mp4"),
                ..Default::default()
            })
            .collect();
        // Currently on "1 серия" (index 2) -> next should be "2 серия" (index 1)
        assert_eq!(resolve_next_auto_index(&items, 2), Some(1));
        // Currently on "2 серия" (index 1) -> next should be "3 серия" (index 0)
        assert_eq!(resolve_next_auto_index(&items, 1), Some(0));
        // Currently on "3 серия" (index 0) -> end of season (None, not backwards!)
        assert_eq!(resolve_next_auto_index(&items, 0), None);
    }
}
