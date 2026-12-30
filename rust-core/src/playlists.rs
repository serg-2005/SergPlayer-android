use crate::models::{MediaItem, PageResult, now_unix};
use std::collections::{HashMap, HashSet};

pub fn parse_m3u(text: &str, source_url: &str, udpxy_url: &str) -> PageResult {
    // Detect media HLS playlist (#EXT-X-TARGETDURATION / #EXT-X-STREAM-INF) -> single playable live stream
    let trimmed = text.trim();
    if trimmed.contains("#EXT-X-TARGETDURATION") || trimmed.contains("#EXT-X-STREAM-INF") {
        let stream_url = rewrite_udpxy(source_url, udpxy_url);
        let name = url_basename(&stream_url);
        return PageResult {
            url: source_url.to_string(),
            title: name.clone(),
            items: vec![MediaItem {
                id: format!("m3u:{:x}", simple_hash(&stream_url)),
                name,
                url: stream_url,
                kind: "live".into(),
                direct_play: Some(true),
                ..Default::default()
            }],
            fetched_at: now_unix(),
            ..Default::default()
        };
    }

    let mut items = Vec::new();
    let mut groups_set = HashSet::new();
    let mut groups = Vec::new();
    let mut epg_url: Option<String> = None;

    let mut pending_name = String::new();
    let mut pending_group = String::new();
    let mut pending_logo = String::new();
    let mut pending_tvg_id = String::new();
    let mut pending_chno: Option<i64> = None;
    let mut pending_catchup = String::new();
    let mut pending_catchup_source = String::new();
    let mut pending_headers: HashMap<String, String> = HashMap::new();
    let mut has_pending = false;

    for raw in text.lines() {
        let line = raw.trim().trim_start_matches('\u{feff}');
        if line.is_empty() {
            continue;
        }
        if line.starts_with("#EXTM3U") {
            let tvg = extract_attr(line, "url-tvg")
                .or_else(|| extract_attr(line, "x-tvg-url"))
                .or_else(|| extract_attr(line, "tvg-url"));
            if let Some(u) = tvg && !u.is_empty() {
                epg_url = Some(u);
            }
            continue;
        }
        if let Some(rest) = line.strip_prefix("#EXTINF:") {
            let (head, title) = split_extinf_comma(rest);
            pending_name = clean_label(title);
            if pending_name.is_empty() {
                pending_name = "Channel".to_string();
            }
            pending_group = extract_attr(head, "group-title").unwrap_or_default();
            pending_logo = extract_attr(head, "tvg-logo").unwrap_or_default();
            pending_tvg_id = extract_attr(head, "tvg-id")
                .or_else(|| extract_attr(head, "tvg-name"))
                .unwrap_or_default();
            pending_chno = extract_attr(head, "tvg-chno")
                .and_then(|s| s.trim().parse::<i64>().ok());
            pending_catchup = extract_attr(head, "catchup").unwrap_or_default();
            pending_catchup_source = extract_attr(head, "catchup-source").unwrap_or_default();
            pending_headers.clear();
            has_pending = true;
            continue;
        }
        if let Some(grp) = line.strip_prefix("#EXTGRP:") {
            let g = grp.trim();
            if !g.is_empty() {
                pending_group = g.to_string();
            }
            continue;
        }
        if let Some(opt) = line.strip_prefix("#EXTVLCOPT:") {
            if let Some((k, v)) = opt.split_once('=') {
                let key = k.trim();
                let val = v.trim();
                if key.eq_ignore_ascii_case("http-user-agent")
                    || key.eq_ignore_ascii_case("http-useragent")
                {
                    pending_headers.insert("User-Agent".to_string(), val.to_string());
                } else if key.eq_ignore_ascii_case("http-referrer")
                    || key.eq_ignore_ascii_case("http-referer")
                {
                    pending_headers.insert("Referer".to_string(), val.to_string());
                }
            }
            continue;
        }
        if let Some(http_json) = line.strip_prefix("#EXTHTTP:") {
            if let Ok(serde_json::Value::Object(map)) = serde_json::from_str::<serde_json::Value>(http_json.trim()) {
                for (k, v) in map {
                    if let Some(s) = v.as_str() {
                        pending_headers.insert(k, s.to_string());
                    }
                }
            }
            continue;
        }
        if line.starts_with('#') {
            continue;
        }

        // Resolve relative stream URLs against playlist URL if needed
        let resolved = resolve_relative_url(line, source_url);
        let stream_url = rewrite_udpxy(&resolved, udpxy_url);
        let item_name = if has_pending && !pending_name.is_empty() {
            pending_name.clone()
        } else {
            url_basename(&stream_url)
        };
        let group_name = if has_pending && !pending_group.is_empty() {
            pending_group.clone()
        } else {
            "Other".to_string()
        };
        if groups_set.insert(group_name.clone()) {
            groups.push(group_name.clone());
        }
        let is_vod = is_vod_url(&stream_url);
        let id = format!("m3u:{:x}", simple_hash(&stream_url));
        items.push(MediaItem {
            id,
            name: item_name,
            url: stream_url,
            kind: if is_vod { "movie".into() } else { "live".into() },
            group: Some(group_name),
            logo: if has_pending && !pending_logo.is_empty() {
                Some(pending_logo.clone())
            } else {
                None
            },
            tvg_id: if has_pending && !pending_tvg_id.is_empty() {
                Some(pending_tvg_id.clone())
            } else {
                None
            },
            number: if has_pending { pending_chno } else { None },
            catchup: if has_pending && !pending_catchup.is_empty() {
                Some(pending_catchup.clone())
            } else {
                None
            },
            catchup_source: if has_pending && !pending_catchup_source.is_empty() {
                Some(pending_catchup_source.clone())
            } else {
                None
            },
            headers: if has_pending { pending_headers.clone() } else { HashMap::new() },
            direct_play: Some(true),
            ..Default::default()
        });
        has_pending = false;
        pending_chno = None;
        pending_catchup.clear();
        pending_catchup_source.clear();
        pending_headers.clear();
    }

    PageResult {
        url: source_url.to_string(),
        title: "IPTV".to_string(),
        items,
        groups,
        fetched_at: now_unix(),
        epg_url,
        ..Default::default()
    }
}

pub fn parse_json_or_fxml(text: &str, source_url: &str) -> Result<PageResult, String> {
    let trimmed = text.trim().trim_start_matches('\u{feff}');
    if trimmed.starts_with('{') || trimmed.starts_with('[') {
        let v: serde_json::Value =
            serde_json::from_str(trimmed).map_err(|e| format!("JSON parse: {e}"))?;
        let mut items = Vec::new();
        let mut groups_set = HashSet::new();
        let mut groups = Vec::new();
        let title = v
            .get("title")
            .or_else(|| v.get("name"))
            .and_then(|x| x.as_str())
            .unwrap_or("Catalog")
            .to_string();
        let next_page_url = v
            .get("nextPageUrl")
            .or_else(|| v.get("next_page_url"))
            .and_then(|x| x.as_str())
            .filter(|s| !s.is_empty())
            .map(|s| resolve_relative_url(s, source_url));
        let force_list = v
            .get("forceList")
            .or_else(|| v.get("force_list"))
            .and_then(|x| x.as_bool())
            .unwrap_or(false);
        let epg_url = v
            .get("epgUrl")
            .or_else(|| v.get("epg_url"))
            .and_then(|x| x.as_str())
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string());

        walk_json_items(&v, None, source_url, &mut items, &mut groups_set, &mut groups, 0);

        return Ok(PageResult {
            url: source_url.to_string(),
            title,
            items,
            groups,
            next_page_url,
            force_list,
            epg_url,
            fetched_at: now_unix(),
            ..Default::default()
        });
    }

    parse_fxml_xml(trimmed, source_url)
}

fn walk_json_items(
    v: &serde_json::Value,
    inherited_group: Option<&str>,
    source_url: &str,
    items: &mut Vec<MediaItem>,
    groups_set: &mut HashSet<String>,
    groups: &mut Vec<String>,
    depth: usize,
) {
    if depth > 6 {
        return;
    }
    if let Some(arr) = v.as_array() {
        for (idx, entry) in arr.iter().enumerate() {
            if let Some(obj) = entry.as_object() {
                // Nested category container: { name/title, items/channels: [...] } without direct URL
                let has_url = obj.get("url")
                    .or_else(|| obj.get("stream_url"))
                    .or_else(|| obj.get("playlist_url"))
                    .and_then(|x| x.as_str())
                    .map(|s| !s.trim().is_empty())
                    .unwrap_or(false);
                if !has_url {
                    let grp = obj.get("title")
                        .or_else(|| obj.get("name"))
                        .and_then(|x| x.as_str())
                        .or(inherited_group);
                    if let Some(sub) = obj.get("items").or_else(|| obj.get("channels")).or_else(|| obj.get("categories")) {
                        walk_json_items(sub, grp, source_url, items, groups_set, groups, depth + 1);
                        continue;
                    }
                }
                if let Some(item) = json_obj_to_item(obj, inherited_group, source_url, idx) {
                    if let Some(ref g) = item.group
                        && groups_set.insert(g.clone())
                    {
                        groups.push(g.clone());
                    }
                    items.push(item);
                }
            }
        }
    } else if let Some(obj) = v.as_object() {
        for key in ["items", "channels", "categories", "list", "results"] {
            if let Some(sub) = obj.get(key) {
                walk_json_items(sub, inherited_group, source_url, items, groups_set, groups, depth + 1);
            }
        }
    }
}

fn json_obj_to_item(
    entry: &serde_json::Map<String, serde_json::Value>,
    inherited_group: Option<&str>,
    source_url: &str,
    idx: usize,
) -> Option<MediaItem> {
    let raw_url = entry
        .get("url")
        .or_else(|| entry.get("stream_url"))
        .or_else(|| entry.get("playlist_url"))
        .or_else(|| entry.get("link"))
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .trim();
    if raw_url.is_empty() {
        return None;
    }
    let url = resolve_relative_url(raw_url, source_url);
    let name = entry
        .get("name")
        .or_else(|| entry.get("title"))
        .and_then(|x| x.as_str())
        .unwrap_or("Untitled")
        .to_string();
    let group = entry
        .get("group")
        .or_else(|| entry.get("category"))
        .and_then(|x| x.as_str())
        .map(|s| s.to_string())
        .or_else(|| inherited_group.map(|s| s.to_string()));
    let kind = entry
        .get("kind")
        .and_then(|x| x.as_str())
        .map(|s| s.to_string())
        .unwrap_or_else(|| {
            if entry.get("playlist_url").is_some() && entry.get("stream_url").is_none() {
                "page".into()
            } else if is_vod_url(&url) {
                "movie".into()
            } else if url.ends_with(".xml") || url.ends_with(".json") {
                "page".into()
            } else {
                "live".into()
            }
        });
    Some(MediaItem {
        id: entry
            .get("id")
            .and_then(|x| x.as_str())
            .map(|s| s.to_string())
            .unwrap_or_else(|| format!("json:{idx}:{:x}", simple_hash(&url))),
        name,
        url,
        kind,
        group,
        logo: entry
            .get("logo")
            .or_else(|| entry.get("logo_30x30"))
            .or_else(|| entry.get("poster"))
            .and_then(|x| x.as_str())
            .filter(|s| !s.is_empty())
            .map(|s| resolve_relative_url(s, source_url)),
        description: entry
            .get("description")
            .and_then(|x| x.as_str())
            .map(|s| s.to_string()),
        tvg_id: entry
            .get("tvgId")
            .or_else(|| entry.get("tvg_id"))
            .and_then(|x| x.as_str())
            .map(|s| s.to_string()),
        search_on: entry
            .get("searchOn")
            .or_else(|| entry.get("search_on"))
            .and_then(|x| x.as_str())
            .map(|s| s.to_string()),
        direct_play: entry
            .get("directPlay")
            .or_else(|| entry.get("direct_play"))
            .and_then(|x| x.as_bool()),
        keep_in_list: entry
            .get("keepInList")
            .or_else(|| entry.get("keep_in_list"))
            .and_then(|x| x.as_bool()),
        ..Default::default()
    })
}

fn parse_fxml_xml(xml: &str, source_url: &str) -> Result<PageResult, String> {
    use quick_xml::Reader;
    use quick_xml::events::Event;

    let mut reader = Reader::from_str(xml);
    reader.config_mut().trim_text(true);
    let mut items = Vec::new();
    let mut groups_set = HashSet::new();
    let mut groups = Vec::new();
    let mut title = String::from("FXML");
    let mut next_page_url: Option<String> = None;
    let mut force_list = false;
    let mut epg_url: Option<String> = None;
    let mut cur_tag = String::new();
    let mut in_channel = false;
    let mut ch = MediaItem::default();

    let apply_text = |tag: &str,
                      val: String,
                      in_channel: bool,
                      title: &mut String,
                      next_page_url: &mut Option<String>,
                      force_list: &mut bool,
                      epg_url: &mut Option<String>,
                      ch: &mut MediaItem| {
        if val.is_empty() {
            return;
        }
        if !in_channel {
            match tag {
                "playlist_name" | "title" => *title = val,
                "next_page_url" => *next_page_url = Some(resolve_relative_url(&val, source_url)),
                "force_list" => *force_list = matches!(val.to_lowercase().as_str(), "1" | "true" | "yes"),
                "epg_url" | "url_tvg" => *epg_url = Some(val),
                _ => {}
            }
        } else {
            match tag {
                "title" | "name" => ch.name = clean_label(&val),
                "stream_url" | "url" | "link" | "href" => {
                    ch.url = resolve_relative_url(&val, source_url);
                    ch.kind = if is_vod_url(&ch.url) { "movie".into() } else { "live".into() };
                }
                "playlist_url" => {
                    if ch.url.is_empty() {
                        ch.url = resolve_relative_url(&val, source_url);
                        ch.kind = "page".into();
                    }
                }
                "logo_30x30" | "logo" | "poster" | "image" => {
                    ch.logo = Some(resolve_relative_url(&val, source_url));
                }
                "description" => {
                    if let Some(ref mut existing) = ch.description {
                        existing.push('\n');
                        existing.push_str(&val);
                    } else {
                        ch.description = Some(val);
                    }
                }
                "category" | "group" => ch.group = Some(val),
                "tvg_id" | "epg_id" => ch.tvg_id = Some(val),
                "search_on" => ch.search_on = Some(val),
                "direct_play" => ch.direct_play = Some(matches!(val.to_lowercase().as_str(), "1" | "true" | "yes")),
                "keep_in_list" => ch.keep_in_list = Some(matches!(val.to_lowercase().as_str(), "1" | "true" | "yes")),
                _ => {}
            }
        }
    };

    let mut buf = Vec::new();
    loop {
        match reader.read_event_into(&mut buf) {
            Ok(Event::Start(e)) => {
                let name = String::from_utf8_lossy(e.name().as_ref()).to_lowercase();
                if name == "channel" || name == "item" {
                    in_channel = true;
                    ch = MediaItem::default();
                    for attr in e.attributes().flatten() {
                        let ak = String::from_utf8_lossy(attr.key.as_ref()).to_lowercase();
                        let av = String::from_utf8_lossy(&attr.value).trim().to_string();
                        if av.is_empty() { continue; }
                        match ak.as_str() {
                            "title" | "name" => ch.name = clean_label(&av),
                            "url" | "stream_url" | "href" => {
                                ch.url = resolve_relative_url(&av, source_url);
                                ch.kind = if is_vod_url(&ch.url) { "movie".into() } else { "live".into() };
                            }
                            "playlist_url" => {
                                if ch.url.is_empty() {
                                    ch.url = resolve_relative_url(&av, source_url);
                                    ch.kind = "page".into();
                                }
                            }
                            "logo" | "poster" => ch.logo = Some(resolve_relative_url(&av, source_url)),
                            "group" | "category" => ch.group = Some(av),
                            _ => {}
                        }
                    }
                } else {
                    cur_tag = name;
                }
            }
            Ok(Event::Text(t)) => {
                let val = t.unescape().map(|s| s.into_owned()).unwrap_or_default().trim().to_string();
                apply_text(&cur_tag, val, in_channel, &mut title, &mut next_page_url, &mut force_list, &mut epg_url, &mut ch);
            }
            Ok(Event::CData(c)) => {
                let val = String::from_utf8_lossy(&c).trim().to_string();
                apply_text(&cur_tag, val, in_channel, &mut title, &mut next_page_url, &mut force_list, &mut epg_url, &mut ch);
            }
            Ok(Event::End(e)) => {
                let name = String::from_utf8_lossy(e.name().as_ref()).to_lowercase();
                if (name == "channel" || name == "item") && in_channel {
                    in_channel = false;
                    if !ch.url.is_empty() {
                        ch.id = format!("fxml:{:x}", simple_hash(&ch.url));
                        if ch.name.is_empty() {
                            ch.name = "Item".into();
                        }
                        if let Some(ref g) = ch.group
                            && groups_set.insert(g.clone())
                        {
                            groups.push(g.clone());
                        }
                        items.push(ch.clone());
                    }
                }
                cur_tag.clear();
            }
            Ok(Event::Eof) => break,
            Err(e) => return Err(format!("XML parse: {e}")),
            _ => {}
        }
        buf.clear();
    }
    Ok(PageResult {
        url: source_url.to_string(),
        title,
        items,
        groups,
        next_page_url,
        force_list,
        epg_url,
        fetched_at: now_unix(),
        ..Default::default()
    })
}

/// Xtream Codes API (`player_api.php`) loader for Live TV + optional VOD streams & XMLTV EPG URL.
pub fn parse_xtream_streams(
    origin: &str,
    username: &str,
    password: &str,
    live_cats_json: &str,
    live_streams_json: &str,
    vod_cats_json: Option<&str>,
    vod_streams_json: Option<&str>,
) -> PageResult {
    let base = origin.trim().trim_end_matches('/');
    let mut cat_map: HashMap<String, String> = HashMap::new();
    if let Ok(serde_json::Value::Array(arr)) = serde_json::from_str::<serde_json::Value>(live_cats_json) {
        for c in arr {
            if let (Some(cid), Some(cname)) = (
                c.get("category_id").and_then(|x| x.as_str().map(|s| s.to_string()).or_else(|| x.as_i64().map(|n| n.to_string()))),
                c.get("category_name").and_then(|x| x.as_str()),
            ) {
                cat_map.insert(format!("live:{cid}"), cname.trim().to_string());
            }
        }
    }
    if let Some(vc) = vod_cats_json
        && let Ok(serde_json::Value::Array(arr)) = serde_json::from_str::<serde_json::Value>(vc)
    {
        for c in arr {
            if let (Some(cid), Some(cname)) = (
                c.get("category_id").and_then(|x| x.as_str().map(|s| s.to_string()).or_else(|| x.as_i64().map(|n| n.to_string()))),
                c.get("category_name").and_then(|x| x.as_str()),
            ) {
                cat_map.insert(format!("vod:{cid}"), cname.trim().to_string());
            }
        }
    }

    let mut items = Vec::new();
    let mut groups_set = HashSet::new();
    let mut groups = Vec::new();

    if let Ok(serde_json::Value::Array(arr)) = serde_json::from_str::<serde_json::Value>(live_streams_json) {
        for s in arr {
            let sid = s.get("stream_id")
                .and_then(|x| x.as_i64().map(|n| n.to_string()).or_else(|| x.as_str().map(|v| v.to_string())))
                .unwrap_or_default();
            if sid.is_empty() { continue; }
            let name = s.get("name").and_then(|x| x.as_str()).unwrap_or("Channel").trim().to_string();
            let cid = s.get("category_id").and_then(|x| x.as_str().map(|v| v.to_string()).or_else(|| x.as_i64().map(|n| n.to_string()))).unwrap_or_default();
            let grp = cat_map.get(&format!("live:{cid}")).cloned().unwrap_or_else(|| "Live TV".into());
            if groups_set.insert(grp.clone()) { groups.push(grp.clone()); }
            let url = format!("{base}/live/{username}/{password}/{sid}.m3u8");
            let alt = format!("{base}/{username}/{password}/{sid}");
            items.push(MediaItem {
                id: format!("xtream:live:{sid}"),
                name,
                url,
                alt_urls: vec![alt],
                kind: "live".into(),
                group: Some(grp),
                logo: s.get("stream_icon").and_then(|x| x.as_str()).filter(|v| !v.is_empty()).map(|v| v.to_string()),
                tvg_id: s.get("epg_channel_id").and_then(|x| x.as_str()).filter(|v| !v.is_empty()).map(|v| v.to_string()),
                number: s.get("num").and_then(|x| x.as_i64()),
                direct_play: Some(true),
                ..Default::default()
            });
        }
    }

    if let Some(vs) = vod_streams_json
        && let Ok(serde_json::Value::Array(arr)) = serde_json::from_str::<serde_json::Value>(vs)
    {
        for s in arr {
            let sid = s.get("stream_id")
                .and_then(|x| x.as_i64().map(|n| n.to_string()).or_else(|| x.as_str().map(|v| v.to_string())))
                .unwrap_or_default();
            if sid.is_empty() { continue; }
            let name = s.get("name").and_then(|x| x.as_str()).unwrap_or("Movie").trim().to_string();
            let ext = s.get("container_extension").and_then(|x| x.as_str()).filter(|v| !v.is_empty()).unwrap_or("mp4");
            let cid = s.get("category_id").and_then(|x| x.as_str().map(|v| v.to_string()).or_else(|| x.as_i64().map(|n| n.to_string()))).unwrap_or_default();
            let grp = cat_map.get(&format!("vod:{cid}")).cloned().unwrap_or_else(|| "VOD".into());
            if groups_set.insert(grp.clone()) { groups.push(grp.clone()); }
            let url = format!("{base}/movie/{username}/{password}/{sid}.{ext}");
            items.push(MediaItem {
                id: format!("xtream:vod:{sid}"),
                name,
                url,
                kind: "movie".into(),
                group: Some(grp),
                logo: s.get("stream_icon").and_then(|x| x.as_str()).filter(|v| !v.is_empty()).map(|v| v.to_string()),
                rating: s.get("rating").and_then(|x| x.as_str()).filter(|v| !v.is_empty() && *v != "0").map(|v| v.to_string()),
                direct_play: Some(true),
                ..Default::default()
            });
        }
    }

    let epg_url = Some(format!("{base}/xmltv.php?username={username}&password={password}"));
    PageResult {
        url: format!("{base}/player_api.php?username={username}&password={password}"),
        title: "Xtream IPTV".to_string(),
        items,
        groups,
        epg_url,
        fetched_at: now_unix(),
        ..Default::default()
    }
}

/// Split `#EXTINF:` line on the LAST comma outside single/double quotes (handles `group-title="News, Sport"`).
fn split_extinf_comma(rest: &str) -> (&str, &str) {
    let mut in_double = false;
    let mut in_single = false;
    let mut last_comma = None;
    for (idx, ch) in rest.char_indices() {
        match ch {
            '"' if !in_single => in_double = !in_double,
            '\'' if !in_double => in_single = !in_single,
            ',' if !in_double && !in_single => last_comma = Some(idx),
            _ => {}
        }
    }
    match last_comma {
        Some(idx) => (&rest[..idx], rest[idx + 1..].trim()),
        None => (rest, ""),
    }
}

/// Extract attribute value supporting double quotes, single quotes, and unquoted tokens.
/// Scans ASCII attribute names directly on UTF-8 bytes so multi-byte characters (e.g. `İ`, Cyrillic)
/// never cause byte-offset drift or panics.
fn extract_attr(head: &str, key: &str) -> Option<String> {
    let needle_bytes = format!("{}=", key).into_bytes();
    let hb = head.as_bytes();
    if needle_bytes.is_empty() || hb.len() < needle_bytes.len() {
        return None;
    }
    let mut i = 0;
    while i + needle_bytes.len() <= hb.len() {
        let boundary_ok =
            i == 0 || hb[i - 1].is_ascii_whitespace() || matches!(hb[i - 1], b',' | b':');
        if boundary_ok && hb[i..i + needle_bytes.len()].eq_ignore_ascii_case(&needle_bytes) {
            let start = i + needle_bytes.len();
            if start < hb.len() && head.is_char_boundary(start) {
                let rest = &head[start..];
                if let Some(after_q) = rest.strip_prefix('"') {
                    if let Some(end) = after_q.find('"') {
                        return Some(after_q[..end].trim().to_string());
                    }
                } else if let Some(after_q) = rest.strip_prefix('\'') {
                    if let Some(end) = after_q.find('\'') {
                        return Some(after_q[..end].trim().to_string());
                    }
                } else {
                    let end = rest
                        .find(|c: char| c.is_whitespace() || c == ',')
                        .unwrap_or(rest.len());
                    return Some(rest[..end].trim().to_string());
                }
            }
            i = start;
            continue;
        }
        i += 1;
    }
    None
}

fn resolve_relative_url(raw: &str, base: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.starts_with("http://")
        || trimmed.starts_with("https://")
        || trimmed.starts_with("udp://")
        || trimmed.starts_with("rtp://")
        || trimmed.starts_with("rtsp://")
        || trimmed.starts_with("magnet:")
    {
        return trimmed.to_string();
    }
    if let Ok(b) = url::Url::parse(base)
        && let Ok(joined) = b.join(trimmed)
    {
        return joined.to_string();
    }
    trimmed.to_string()
}

fn url_basename(url: &str) -> String {
    let clean = url.split('?').next().unwrap_or(url).trim_end_matches('/');
    clean
        .rsplit('/')
        .next()
        .filter(|s| !s.is_empty())
        .unwrap_or("Stream")
        .to_string()
}

fn rewrite_udpxy(url: &str, udpxy_url: &str) -> String {
    let u = udpxy_url.trim().trim_end_matches('/');
    if u.is_empty() {
        return url.to_string();
    }
    if let Some(rest) = url.strip_prefix("udp://@") {
        return format!("{u}/udp/{rest}");
    }
    if let Some(rest) = url.strip_prefix("udp://") {
        return format!("{u}/udp/{rest}");
    }
    if let Some(rest) = url.strip_prefix("rtp://@") {
        return format!("{u}/rtp/{rest}");
    }
    if let Some(rest) = url.strip_prefix("rtp://") {
        return format!("{u}/rtp/{rest}");
    }
    url.to_string()
}

fn is_vod_url(url: &str) -> bool {
    let path = url.split('?').next().unwrap_or(url).to_lowercase();
    [".mp4", ".mkv", ".avi", ".mov", ".webm", ".m4v", ".mpg", ".mpeg"]
        .iter()
        .any(|ext| path.ends_with(ext))
}

pub fn clean_label(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut prev_space = false;
    for ch in input.trim().chars() {
        let c = if ch == '\u{00a0}' || ch.is_control() { ' ' } else { ch };
        if c.is_whitespace() {
            if !prev_space {
                out.push(' ');
                prev_space = true;
            }
        } else {
            out.push(c);
            prev_space = false;
        }
    }
    out.trim().to_string()
}

fn simple_hash(s: &str) -> u64 {
    let mut h: u64 = 0xcbf29ce484222325;
    for b in s.bytes() {
        h ^= b as u64;
        h = h.wrapping_mul(0x100000001b3);
    }
    h
}

#[cfg(test)]
#[expect(clippy::unwrap_used, reason = "unit test assertions")]
mod tests {
    use super::*;

    #[test]
    fn parses_m3u_commas_single_quotes_and_url_tvg() {
        let m3u = "#EXTM3U url-tvg=\"http://epg.ex/tv.xml.gz\"\n\
                   #EXTINF:-1 tvg-id='ch1' tvg-chno='12' group-title=\"News, Sport\" catchup=\"default\",Channel One\n\
                   #EXTVLCOPT:http-useragent=CustomUA\n\
                   http://stream.ex/1.m3u8\n\
                   http://stream.ex/bare.mp4\n";
        let page = parse_m3u(m3u, "http://ex/list.m3u", "");
        assert_eq!(page.epg_url.as_deref(), Some("http://epg.ex/tv.xml.gz"));
        assert_eq!(page.items.len(), 2);
        assert_eq!(page.items[0].group.as_deref(), Some("News, Sport"));
        assert_eq!(page.items[0].name, "Channel One");
        assert_eq!(page.items[0].tvg_id.as_deref(), Some("ch1"));
        assert_eq!(page.items[0].number, Some(12));
        assert_eq!(page.items[0].headers.get("User-Agent").map(|s| s.as_str()), Some("CustomUA"));
        assert_eq!(page.items[1].name, "bare.mp4");
        assert_eq!(page.items[1].kind, "movie");
    }

    #[test]
    fn parses_fxml_cdata() {
        let xml = "<items><playlist_name><![CDATA[My Portal]]></playlist_name>\
                   <channel><title><![CDATA[Movie 1]]></title><stream_url><![CDATA[http://ex/m.mp4]]></stream_url>\
                   <description><![CDATA[Great <b>movie</b>]]></description></channel></items>";
        let page = parse_json_or_fxml(xml, "http://ex/p.xml").unwrap();
        assert_eq!(page.title, "My Portal");
        assert_eq!(page.items.len(), 1);
        assert_eq!(page.items[0].name, "Movie 1");
        assert_eq!(page.items[0].description.as_deref(), Some("Great <b>movie</b>"));
    }
}
