use crate::db::Database;
use crate::models::{EpgProgram, now_unix};
use flate2::read::GzDecoder;
use quick_xml::Reader;
use quick_xml::events::Event;
use std::fs::File;
use std::io::{BufRead, BufReader, Cursor, Read};
use std::path::Path;

const BATCH_SIZE: usize = 1000;
/// Cap decompressed XMLTV stream to prevent gzip-bomb OOM/disk exhaustion.
const MAX_XMLTV_UNCOMPRESSED_BYTES: u64 = 256 * 1024 * 1024;
/// Keep programmes from 6 hours ago to 36 hours ahead (matches webOS epg-stream.ts).
const EPG_LOOKBACK_SEC: i64 = 6 * 3600;
const EPG_LOOKAHEAD_SEC: i64 = 36 * 3600;

/// Streams XMLTV (plain or gzip-compressed) from memory into SQLite with time-window filtering.
pub fn ingest_xmltv_bytes(db: &Database, bytes: &[u8]) -> Result<(usize, usize), String> {
    let now = now_unix();
    let window = Some((now - EPG_LOOKBACK_SEC, now + EPG_LOOKAHEAD_SEC));
    let is_gzip = bytes.len() >= 2 && bytes[0] == 0x1f && bytes[1] == 0x8b;
    if is_gzip {
        let dec = GzDecoder::new(Cursor::new(bytes)).take(MAX_XMLTV_UNCOMPRESSED_BYTES);
        let reader = BufReader::with_capacity(64 * 1024, dec);
        ingest_xmltv_reader(db, reader, window)
    } else {
        let reader = BufReader::with_capacity(
            64 * 1024,
            Cursor::new(bytes).take(MAX_XMLTV_UNCOMPRESSED_BYTES),
        );
        ingest_xmltv_reader(db, reader, window)
    }
}

/// Streams XMLTV (plain or gzip-compressed) from a disk file straight into SQLite with <2 MiB RAM.
pub fn ingest_xmltv_file(db: &Database, path: &Path) -> Result<(usize, usize), String> {
    let now = now_unix();
    let window = Some((now - EPG_LOOKBACK_SEC, now + EPG_LOOKAHEAD_SEC));
    let mut magic = [0u8; 2];
    let magic_len = {
        let mut f = File::open(path).map_err(|e| format!("open epg tmp: {e}"))?;
        f.read(&mut magic).map_err(|e| format!("read epg magic: {e}"))?
    };
    let f = File::open(path).map_err(|e| format!("open epg tmp: {e}"))?;
    let is_gzip = matches!(magic.get(..magic_len), Some([0x1f, 0x8b]));
    if is_gzip {
        let dec = GzDecoder::new(BufReader::with_capacity(64 * 1024, f))
            .take(MAX_XMLTV_UNCOMPRESSED_BYTES);
        let reader = BufReader::with_capacity(64 * 1024, dec);
        ingest_xmltv_reader(db, reader, window)
    } else {
        let reader = BufReader::with_capacity(64 * 1024, f.take(MAX_XMLTV_UNCOMPRESSED_BYTES));
        ingest_xmltv_reader(db, reader, window)
    }
}

pub fn ingest_xmltv_reader<R: BufRead>(
    db: &Database,
    reader: R,
    window: Option<(i64, i64)>,
) -> Result<(usize, usize), String> {
    let mut xml = Reader::from_reader(reader);
    xml.config_mut().trim_text(true);

    let mut channels_batch: Vec<(String, String, String)> = Vec::with_capacity(256);
    let mut progs_batch: Vec<EpgProgram> = Vec::with_capacity(BATCH_SIZE);
    let mut total_channels = 0usize;
    let mut total_programs = 0usize;

    let mut in_channel = false;
    let mut ch_id = String::new();
    let mut ch_names: Vec<String> = Vec::new();
    let mut ch_icon = String::new();

    let mut in_prog = false;
    let mut cur_prog = EpgProgram {
        channel_id: String::new(),
        title: String::new(),
        description: String::new(),
        start_ts: 0,
        stop_ts: 0,
    };
    let mut prog_in_window = true;
    let mut cur_tag = String::new();

    let mut buf = Vec::with_capacity(4096);
    loop {
        match xml.read_event_into(&mut buf) {
            Ok(Event::Start(e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_lowercase();
                if tag == "channel" {
                    in_channel = true;
                    ch_id.clear();
                    ch_names.clear();
                    ch_icon.clear();
                    for a in e.attributes().flatten() {
                        if a.key.as_ref() == b"id" {
                            ch_id = String::from_utf8_lossy(&a.value).trim().to_string();
                        }
                    }
                } else if tag == "programme" {
                    in_prog = true;
                    cur_prog = EpgProgram {
                        channel_id: String::new(),
                        title: String::new(),
                        description: String::new(),
                        start_ts: 0,
                        stop_ts: 0,
                    };
                    for a in e.attributes().flatten() {
                        let k = a.key.as_ref();
                        let v = String::from_utf8_lossy(&a.value);
                        if k == b"channel" {
                            cur_prog.channel_id = v.trim().to_string();
                        } else if k == b"start" {
                            cur_prog.start_ts = parse_xmltv_time(&v);
                        } else if k == b"stop" {
                            cur_prog.stop_ts = parse_xmltv_time(&v);
                        }
                    }
                    prog_in_window = match window {
                        Some((win_from, win_to)) => {
                            cur_prog.stop_ts > win_from && cur_prog.start_ts < win_to
                        }
                        None => true,
                    };
                } else if tag == "icon" && in_channel && ch_icon.is_empty() {
                    for a in e.attributes().flatten() {
                        if a.key.as_ref() == b"src" {
                            ch_icon = String::from_utf8_lossy(&a.value).trim().to_string();
                        }
                    }
                } else {
                    cur_tag = tag;
                }
            }
            Ok(Event::Empty(e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_lowercase();
                if tag == "icon" && in_channel && ch_icon.is_empty() {
                    for a in e.attributes().flatten() {
                        if a.key.as_ref() == b"src" {
                            ch_icon = String::from_utf8_lossy(&a.value).trim().to_string();
                        }
                    }
                }
            }
            Ok(Event::Text(t)) => {
                if in_channel && cur_tag == "display-name" {
                    let txt = t.unescape().map(|s| s.into_owned()).unwrap_or_default();
                    let trimmed = txt.trim();
                    if !trimmed.is_empty() && ch_names.len() < 8 && !ch_names.iter().any(|x| x == trimmed) {
                        ch_names.push(trimmed.to_string());
                    }
                } else if in_prog && prog_in_window {
                    if cur_tag == "title" && cur_prog.title.is_empty() {
                        cur_prog.title = t.unescape().map(|s| s.into_owned()).unwrap_or_default();
                    } else if cur_tag == "desc" && cur_prog.description.is_empty() {
                        cur_prog.description = t.unescape().map(|s| s.into_owned()).unwrap_or_default();
                    }
                }
            }
            Ok(Event::End(e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_lowercase();
                if tag == "channel" && in_channel {
                    in_channel = false;
                    if !ch_id.is_empty() {
                        let joined = ch_names.join("\t");
                        channels_batch.push((ch_id.clone(), joined, ch_icon.clone()));
                        total_channels += 1;
                    }
                } else if tag == "programme" && in_prog {
                    in_prog = false;
                    if prog_in_window
                        && !cur_prog.channel_id.is_empty()
                        && cur_prog.stop_ts > cur_prog.start_ts
                    {
                        progs_batch.push(cur_prog.clone());
                        total_programs += 1;
                    }
                }
                if channels_batch.len() >= 256 || progs_batch.len() >= BATCH_SIZE {
                    db.insert_epg_batch(&channels_batch, &progs_batch)?;
                    channels_batch.clear();
                    progs_batch.clear();
                }
                cur_tag.clear();
            }
            Ok(Event::Eof) => break,
            Err(e) => return Err(format!("XMLTV parse: {e}")),
            _ => {}
        }
        buf.clear();
    }
    if !channels_batch.is_empty() || !progs_batch.is_empty() {
        db.insert_epg_batch(&channels_batch, &progs_batch)?;
    }
    Ok((total_channels, total_programs))
}

/// Parses XMLTV timestamps like `20261224183000 +0300` into Unix epoch seconds.
/// Strictly operates on verified ASCII digit bytes so malformed / non-ASCII input can never panic.
pub fn parse_xmltv_time(raw: &str) -> i64 {
    fn parse_ascii_digits(b: &[u8]) -> Option<i64> {
        if b.is_empty() || !b.iter().all(|c| c.is_ascii_digit()) {
            return None;
        }
        let mut acc: i64 = 0;
        for &c in b {
            acc = acc * 10 + (c - b'0') as i64;
        }
        Some(acc)
    }

    let b = raw.trim().as_bytes();
    if b.len() < 14 {
        return 0;
    }
    let (Some(y), Some(mo), Some(d), Some(h), Some(mi), Some(sec)) = (
        parse_ascii_digits(&b[0..4]),
        parse_ascii_digits(&b[4..6]),
        parse_ascii_digits(&b[6..8]),
        parse_ascii_digits(&b[8..10]),
        parse_ascii_digits(&b[10..12]),
        parse_ascii_digits(&b[12..14]),
    ) else {
        return 0;
    };
    if !(1..=12).contains(&mo) || !(1..=31).contains(&d) || h > 23 || mi > 59 || sec > 60 {
        return 0;
    }
    let days = days_from_civil(y, mo, d);
    let mut ts = days * 86_400 + h * 3600 + mi * 60 + sec;

    let tail = &b[14..];
    if let Some(tz_pos) = tail.iter().position(|&c| c == b'+' || c == b'-') {
        let tz = &tail[tz_pos..];
        if tz.len() >= 5 {
            let sign = if tz[0] == b'-' { -1i64 } else { 1i64 };
            if let (Some(tzh), Some(tzm)) = (
                parse_ascii_digits(&tz[1..3]),
                parse_ascii_digits(&tz[3..5]),
            ) {
                ts -= sign * (tzh * 3600 + tzm * 60);
            }
        }
    }
    ts
}

fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = if m > 2 { m - 3 } else { m + 9 };
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146097 + doe - 719468
}

#[cfg(test)]
#[expect(
    clippy::unwrap_used,
    clippy::expect_used,
    reason = "unit test assertions"
)]
mod tests {
    use super::*;

    #[test]
    fn streams_xmltv_into_sqlite() {
        let db = Database::open_memory().unwrap();
        let xml = r#"<tv>
            <channel id="ch1">
                <display-name>Первый канал</display-name>
                <display-name>Первый</display-name>
                <icon src="http://x/1.png"/>
            </channel>
            <programme start="20261224180000 +0000" stop="20261224190000 +0000" channel="ch1">
                <title>Новости</title><desc>Вечерний выпуск</desc>
            </programme>
        </tv>"#;
        let reader = BufReader::new(Cursor::new(xml.as_bytes()));
        let (c, p) = ingest_xmltv_reader(&db, reader, None).unwrap();
        assert_eq!((c, p), (1, 1));
        let now = parse_xmltv_time("20261224183000 +0000");
        let list = db.query_epg_now_next("ch1", now);
        assert_eq!(list.len(), 1);
        assert_eq!(list[0].title, "Новости");
        // Verify alias & quality-suffix stripping + icon resolution
        let batch = db.batch_epg_live(
            &[("k1".into(), "".into(), "Первый HD (+2)".into())],
            now,
        );
        let entry = batch.get("k1").expect("matched by normalized alias");
        assert_eq!(entry.icon, "http://x/1.png");
        assert_eq!(entry.programs.len(), 1);
        assert_eq!(entry.programs[0].title, "Новости");
    }

    #[test]
    fn parse_xmltv_time_handles_non_ascii_without_panic() {
        assert_eq!(parse_xmltv_time("2026г12м24д18ч00 +0300"), 0);
        assert_eq!(parse_xmltv_time("🎉🎊🎈🎁🎂🎃🎄🎅🎆🎇"), 0);
        assert_eq!(parse_xmltv_time("20261224180000 +03юю"), parse_xmltv_time("20261224180000 +0000"));
        assert!(parse_xmltv_time("20261224180000 +0300") < parse_xmltv_time("20261224180000 +0000"));
    }
}
