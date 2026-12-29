//! Declarative JSON/CSS parser runner (zero QuickJS memory overhead).
//! Format matches a lightweight CSS-selector schema:
//! {
//!   "id": "custom.example",
//!   "name": "Example Site",
//!   "baseUrl": "https://example.com",
//!   "rootUrl": "https://example.com/movies/",
//!   "searchUrl": "https://example.com/search?q={query}",
//!   "itemSelector": ".card",
//!   "titleSelector": ".title",
//!   "urlSelector": "a",
//!   "logoSelector": "img",
//!   "descriptionSelector": ".desc",
//!   "nextPageSelector": "a.next",
//!   "kind": "page"
//! }

use crate::models::{MediaItem, PageResult, now_unix};
use crate::net::{HttpFetchOptions, NetClient};
use scraper::{Html, Selector};
use serde::{Deserialize, Serialize};
use url::Url;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct JsonParserSpec {
    pub id: String,
    pub name: String,
    pub base_url: String,
    pub root_url: String,
    #[serde(default)]
    pub search_url: Option<String>,
    pub item_selector: String,
    #[serde(default)]
    pub title_selector: Option<String>,
    #[serde(default)]
    pub url_selector: Option<String>,
    #[serde(default)]
    pub logo_selector: Option<String>,
    #[serde(default)]
    pub description_selector: Option<String>,
    #[serde(default)]
    pub next_page_selector: Option<String>,
    #[serde(default = "default_page_kind")]
    pub kind: String,
    #[serde(default)]
    pub charset: Option<String>,
}

fn default_page_kind() -> String {
    "page".to_string()
}

pub async fn run_json_parser(
    spec: &JsonParserSpec,
    target_url: &str,
    net: &NetClient,
) -> Result<PageResult, String> {
    let html = net
        .fetch_text(
            target_url,
            HttpFetchOptions {
                charset: spec.charset.clone(),
                block_private: true,
                ..Default::default()
            },
        )
        .await?;
    parse_html_with_spec(spec, target_url, &html)
}

pub fn parse_html_with_spec(
    spec: &JsonParserSpec,
    page_url: &str,
    html: &str,
) -> Result<PageResult, String> {
    let doc = Html::parse_document(html);
    let base = Url::parse(page_url).or_else(|_| Url::parse(&spec.base_url)).ok();
    let item_sel = Selector::parse(&spec.item_selector)
        .map_err(|e| format!("Invalid itemSelector: {e:?}"))?;
    let title_sel = spec.title_selector.as_deref().and_then(|s| Selector::parse(s).ok());
    let url_sel = spec.url_selector.as_deref().and_then(|s| Selector::parse(s).ok());
    let logo_sel = spec.logo_selector.as_deref().and_then(|s| Selector::parse(s).ok());
    let desc_sel = spec.description_selector.as_deref().and_then(|s| Selector::parse(s).ok());

    let mut items = Vec::new();
    for (idx, el) in doc.select(&item_sel).enumerate() {
        let name = title_sel
            .as_ref()
            .and_then(|s| el.select(s).next())
            .map(|n| n.text().collect::<String>().trim().to_string())
            .unwrap_or_default();
        let raw_href = url_sel
            .as_ref()
            .and_then(|s| el.select(s).next())
            .and_then(|n| n.value().attr("href").or_else(|| n.value().attr("src")))
            .or_else(|| el.value().attr("href"))
            .unwrap_or("")
            .trim();
        if raw_href.is_empty() {
            continue;
        }
        let abs_url = resolve(base.as_ref(), raw_href);
        let logo = logo_sel
            .as_ref()
            .and_then(|s| el.select(s).next())
            .and_then(|n| {
                n.value()
                    .attr("data-src")
                    .or_else(|| n.value().attr("src"))
            })
            .map(|u| resolve(base.as_ref(), u));
        let description = desc_sel
            .as_ref()
            .and_then(|s| el.select(s).next())
            .map(|n| n.text().collect::<String>().trim().to_string())
            .filter(|s| !s.is_empty());

        let item_kind = if abs_url.starts_with("magnet:") || is_video_url(&abs_url) {
            "movie".to_string()
        } else {
            spec.kind.clone()
        };
        items.push(MediaItem {
            id: format!("{}:{idx}", spec.id),
            name: if name.is_empty() {
                format!("Item {}", idx + 1)
            } else {
                name
            },
            url: abs_url,
            kind: item_kind,
            logo,
            description,
            source_id: Some(spec.id.clone()),
            source_name: Some(spec.name.clone()),
            ..Default::default()
        });
    }

    let next_page_url = spec
        .next_page_selector
        .as_deref()
        .and_then(|s| Selector::parse(s).ok())
        .and_then(|sel| doc.select(&sel).next())
        .and_then(|n| n.value().attr("href"))
        .map(|h| resolve(base.as_ref(), h));

    Ok(PageResult {
        url: page_url.to_string(),
        title: spec.name.clone(),
        items,
        next_page_url,
        fetched_at: now_unix(),
        parser_id: Some(spec.id.clone()),
        ..Default::default()
    })
}

fn resolve(base: Option<&Url>, href: &str) -> String {
    if href.starts_with("http://") || href.starts_with("https://") || href.starts_with("magnet:") {
        return href.to_string();
    }
    if let Some(b) = base
        && let Ok(joined) = b.join(href)
    {
        return joined.to_string();
    }
    href.to_string()
}

fn is_video_url(u: &str) -> bool {
    let p = u.split('?').next().unwrap_or(u).to_lowercase();
    [".mp4", ".mkv", ".m3u8", ".ts", ".avi", ".webm"]
        .iter()
        .any(|e| p.ends_with(e))
}
