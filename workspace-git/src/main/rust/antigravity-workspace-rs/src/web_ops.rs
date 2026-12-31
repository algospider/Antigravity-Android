use dom_query::Document;
use dom_smoothie::{Config as ReadabilityConfig, Readability};
use htmd::HtmlToMarkdown;
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use url::Url;

const RRF_K: f64 = 60.0;

const TRACKING_PARAMS: &[&str] = &[
    "utm_source",
    "utm_medium",
    "utm_campaign",
    "utm_term",
    "utm_content",
    "fbclid",
    "gclid",
    "msclkid",
    "yclid",
    "ref",
    "source",
];

const INDEX_FILES: &[&str] = &["index.html", "index.htm", "index.php"];

const ISO_639_1: &[&str] = &[
    "aa", "ab", "ae", "af", "ak", "am", "an", "ar", "as", "av", "ay", "az", "ba", "be", "bg", "bh",
    "bi", "bm", "bn", "bo", "br", "bs", "ca", "ce", "ch", "co", "cr", "cs", "cu", "cv", "cy", "da",
    "de", "dv", "dz", "ee", "el", "en", "eo", "es", "et", "eu", "fa", "ff", "fi", "fj", "fo", "fr",
    "fy", "ga", "gd", "gl", "gn", "gu", "gv", "ha", "he", "hi", "ho", "hr", "ht", "hu", "hy", "hz",
    "ia", "id", "ie", "ig", "ii", "ik", "io", "is", "it", "iu", "ja", "jv", "ka", "kg", "ki", "kj",
    "kk", "kl", "km", "kn", "ko", "kr", "ks", "ku", "kv", "kw", "ky", "la", "lb", "lg", "li", "ln",
    "lo", "lt", "lu", "lv", "mg", "mh", "mi", "mk", "ml", "mn", "mr", "ms", "mt", "my", "na", "nb",
    "nd", "ne", "ng", "nl", "nn", "no", "nr", "nv", "ny", "oc", "oj", "om", "or", "os", "pa", "pi",
    "pl", "ps", "pt", "qu", "rm", "rn", "ro", "ru", "rw", "sa", "sc", "sd", "se", "sg", "si", "sk",
    "sl", "sm", "sn", "so", "sq", "sr", "ss", "st", "su", "sv", "sw", "ta", "te", "tg", "th", "ti",
    "tk", "tl", "tn", "to", "tr", "ts", "tt", "tw", "ty", "ug", "uk", "ur", "uz", "ve", "vi", "vo",
    "wa", "wo", "xh", "yi", "yo", "za", "zh", "zu",
];

const CHALLENGE_MARKERS: &[&str] = &[
    "anubis_challenge",
    "anubis_version",
    "/cdn-cgi/challenge-platform/",
    "verifying you are human",
    "captcha-delivery.com",
    "please complete the captcha",
    "unusual traffic from your computer",
];

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct WebLinkDto {
    pub text: String,
    pub url: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReadableWebPage {
    pub ok: bool,
    pub title: String,
    pub byline: Option<String>,
    pub site_name: Option<String>,
    pub excerpt: Option<String>,
    pub markdown: String,
    pub text_length: usize,
    pub links: Vec<WebLinkDto>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SerpHitDto {
    pub title: String,
    pub url: String,
    pub snippet: Option<String>,
    pub engine: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SerpParseResponse {
    pub ok: bool,
    pub blocked: bool,
    pub blocked_reason: Option<String>,
    pub hits: Vec<SerpHitDto>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FusedSearchBatchInput {
    pub engine: String,
    pub hits: Vec<SerpHitDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FusedSearchHitDto {
    pub title: String,
    pub url: String,
    pub canonical_url: String,
    pub snippet: Option<String>,
    pub engines: Vec<String>,
    pub score: f64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FusedSearchResponse {
    pub ok: bool,
    pub results: Vec<FusedSearchHitDto>,
}

fn is_locale_segment(s: &str) -> bool {
    let b = s.as_bytes();
    match b.len() {
        2 => ISO_639_1.binary_search(&s).is_ok(),
        5 => {
            b[0].is_ascii_alphabetic()
                && b[1].is_ascii_alphabetic()
                && (b[2] == b'-' || b[2] == b'_')
                && b[3].is_ascii_alphabetic()
                && b[4].is_ascii_alphabetic()
                && ISO_639_1.binary_search(&&s[..2]).is_ok()
        }
        _ => false,
    }
}

fn strip_locale_prefix(path: &str) -> &str {
    let Some(rest) = path.strip_prefix('/') else {
        return path;
    };
    let Some((segment, remainder)) = rest.find('/').map(|i| (&rest[..i], &rest[i..])) else {
        return path;
    };
    if is_locale_segment(segment) {
        remainder
    } else {
        path
    }
}

fn strip_index_file(path: &str) -> &str {
    for index in INDEX_FILES {
        if let Some(dir) = path.strip_suffix(index)
            && dir.ends_with('/')
        {
            return dir;
        }
    }
    path
}

/// Canonical URL normalizer matching `metasearch-rust`: removes tracking params and fragments,
/// strips locale segments and index filenames, and lowercases scheme/host while preserving case-sensitive paths.
pub fn normalize_url(raw: &str) -> Option<String> {
    let mut url = Url::parse(raw.trim()).ok()?;
    if url.scheme() != "http" && url.scheme() != "https" {
        return None;
    }
    url.set_fragment(None);

    let mut clean: Vec<(String, String)> = url
        .query_pairs()
        .filter(|(k, _)| !TRACKING_PARAMS.contains(&k.as_ref()))
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();
    if clean.is_empty() {
        url.set_query(None);
    } else {
        clean.sort_by(|a, b| a.0.cmp(&b.0));
        url.query_pairs_mut().clear().extend_pairs(clean);
    }

    let path_owned = url.path().to_string();
    let stripped = strip_index_file(strip_locale_prefix(&path_owned));
    let final_path = if stripped.len() > 1 && stripped.ends_with('/') {
        stripped.trim_end_matches('/').to_string()
    } else {
        stripped.to_string()
    };
    url.set_path(&final_path);
    Some(url.to_string())
}

fn truncate_utf8_chars(s: &str, max_chars: usize) -> String {
    if max_chars == 0 {
        return String::new();
    }
    let count = s.chars().count();
    if count <= max_chars {
        return s.to_string();
    }
    let end_byte = s
        .char_indices()
        .nth(max_chars)
        .map(|(idx, _)| idx)
        .unwrap_or(s.len());
    format!("{}\n\n... [truncated]", &s[..end_byte])
}

fn clean_markdown_spacing(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut empty_run = 0usize;
    for line in raw.lines() {
        let trimmed_end = line.trim_end();
        if trimmed_end.is_empty() {
            empty_run += 1;
            if empty_run <= 1 && !out.is_empty() {
                out.push('\n');
            }
        } else {
            empty_run = 0;
            if !out.is_empty() {
                out.push('\n');
            }
            out.push_str(trimmed_end);
        }
    }
    out.trim().to_string()
}

fn collect_links(html: &str, base: Option<&Url>, limit: usize) -> Vec<WebLinkDto> {
    if limit == 0 {
        return Vec::new();
    }
    let doc = Document::from(html);
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for el in doc.select("a[href]").iter() {
        if out.len() >= limit {
            break;
        }
        let Some(href) = el.attr("href") else {
            continue;
        };
        let href_trim = href.trim();
        if href_trim.is_empty()
            || href_trim.starts_with('#')
            || href_trim.starts_with("javascript:")
            || href_trim.starts_with("mailto:")
        {
            continue;
        }
        let resolved = match base {
            Some(b) => b.join(href_trim).ok(),
            None => Url::parse(href_trim).ok(),
        };
        let Some(abs_url) = resolved else {
            continue;
        };
        if abs_url.scheme() != "http" && abs_url.scheme() != "https" {
            continue;
        }
        let url_str = abs_url.to_string();
        let canonical = normalize_url(&url_str).unwrap_or_else(|| url_str.clone());
        if !seen.insert(canonical) {
            continue;
        }
        let text: String = el
            .text()
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
            .chars()
            .take(110)
            .collect();
        if text.is_empty() {
            continue;
        }
        out.push(WebLinkDto { text, url: url_str });
    }
    out
}

pub fn extract_readable_markdown(url: &str, html: &str, max_chars: usize) -> ReadableWebPage {
    if html.trim().is_empty() {
        return ReadableWebPage {
            ok: false,
            title: String::new(),
            byline: None,
            site_name: None,
            excerpt: None,
            markdown: String::new(),
            text_length: 0,
            links: Vec::new(),
            error: Some("Empty HTML input".to_string()),
        };
    }

    let valid_base = Url::parse(url.trim())
        .ok()
        .filter(|u| u.scheme() == "http" || u.scheme() == "https");
    let url_hint = valid_base.as_ref().map(|u| u.as_str());

    let cfg = ReadabilityConfig {
        max_elements_to_parse: 15_000,
        ..Default::default()
    };

    let converter = HtmlToMarkdown::builder()
        .skip_tags(vec![
            "script", "style", "noscript", "svg", "template", "iframe",
        ])
        .build();

    let mut chosen_title = String::new();
    let mut byline = None;
    let mut site_name = None;
    let mut excerpt = None;
    let mut article_links = Vec::new();
    let mut markdown = String::new();

    if let Ok(mut reader) = Readability::new(html, url_hint, Some(cfg))
        && let Ok(article) = reader.parse()
    {
        chosen_title = article.title.trim().to_string();
        byline = article
            .byline
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        site_name = article
            .site_name
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        excerpt = article
            .excerpt
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());

        if article.text_content.trim().chars().count() >= 120 {
            let content_html = article.content.as_ref();
            article_links = collect_links(content_html, valid_base.as_ref(), 24);
            if let Ok(md) = converter.convert(content_html) {
                markdown = clean_markdown_spacing(&md);
            }
        }
    }

    if markdown.trim().chars().count() < 80 {
        let doc = Document::from(html);
        if chosen_title.is_empty() {
            chosen_title = doc.select("title").first().text().trim().to_string();
        }
        doc.select("script, style, noscript, iframe, svg, template")
            .remove();
        let main_html = {
            let main_sel = doc.select("main, article");
            if main_sel.length() > 0 {
                let mut combined = String::new();
                for node in main_sel.iter().take(4) {
                    combined.push_str(node.html().as_ref());
                    combined.push('\n');
                }
                combined
            } else {
                doc.select("nav, footer, aside").remove();
                let body_sel = doc.select("body");
                if body_sel.length() > 0 {
                    body_sel.first().html().to_string()
                } else {
                    doc.html().to_string()
                }
            }
        };
        if article_links.is_empty() {
            article_links = collect_links(&main_html, valid_base.as_ref(), 24);
        }
        if let Ok(md) = converter.convert(&main_html) {
            let cleaned = clean_markdown_spacing(&md);
            if cleaned.chars().count() > markdown.chars().count() {
                markdown = cleaned;
            }
        }
    }

    if article_links.is_empty() {
        article_links = collect_links(html, valid_base.as_ref(), 24);
    }

    let capped = truncate_utf8_chars(&markdown, max_chars);
    let len = capped.chars().count();
    ReadableWebPage {
        ok: true,
        title: chosen_title,
        byline,
        site_name,
        excerpt,
        markdown: capped,
        text_length: len,
        links: article_links,
        error: None,
    }
}

fn decode_base64url_utf8(raw: &str) -> Option<String> {
    let mut bytes = Vec::with_capacity((raw.len() * 3) / 4);
    let mut buf: u32 = 0;
    let mut bits: u8 = 0;
    for b in raw.bytes() {
        if b == b'=' {
            break;
        }
        let val = match b {
            b'A'..=b'Z' => b - b'A',
            b'a'..=b'z' => b - b'a' + 26,
            b'0'..=b'9' => b - b'0' + 52,
            b'-' | b'+' => 62,
            b'_' | b'/' => 63,
            _ => return None,
        };
        buf = (buf << 6) | (val as u32);
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            bytes.push(((buf >> bits) & 0xFF) as u8);
        }
    }
    String::from_utf8(bytes).ok()
}

fn unwrap_engine_redirect(engine: &str, base_url: &str, href: &str) -> Option<String> {
    let trimmed = href.trim();
    if trimmed.is_empty() {
        return None;
    }
    let resolved = if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        Url::parse(trimmed).ok()?
    } else if trimmed.starts_with("//") {
        Url::parse(&format!("https:{trimmed}")).ok()?
    } else {
        let base = Url::parse(base_url).ok()?;
        base.join(trimmed).ok()?
    };

    if engine.starts_with("duckduckgo") {
        if let Some((_, dest)) = resolved.query_pairs().find(|(k, _)| k == "uddg")
            && (dest.starts_with("http://") || dest.starts_with("https://"))
        {
            return Some(dest.into_owned());
        }
    } else if engine == "bing"
        && resolved.host_str().is_some_and(|h| h.ends_with("bing.com"))
        && resolved.path().starts_with("/ck/a")
        && let Some((_, u)) = resolved.query_pairs().find(|(k, _)| k == "u")
        && let Some(b64) = u.strip_prefix("a1")
        && let Some(decoded) = decode_base64url_utf8(b64)
        && (decoded.starts_with("http://") || decoded.starts_with("https://"))
    {
        return Some(decoded);
    }

    let url_str = resolved.to_string();
    if url_str.starts_with("http://") || url_str.starts_with("https://") {
        Some(url_str)
    } else {
        None
    }
}

fn normalize_ws(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

pub fn parse_serp_html(
    engine: &str,
    base_url: &str,
    html: &str,
    max_results: usize,
) -> SerpParseResponse {
    if max_results == 0 || html.trim().is_empty() {
        return SerpParseResponse {
            ok: true,
            blocked: false,
            blocked_reason: None,
            hits: Vec::new(),
            error: None,
        };
    }

    let doc = Document::from(html);
    let mut hits = Vec::new();
    let engine_key = engine.to_ascii_lowercase();

    match engine_key.as_str() {
        "duckduckgo" => {
            for el in doc.select("div.result").iter() {
                if hits.len() >= max_results {
                    break;
                }
                let link = el.select("a.result__a").first();
                if link.length() == 0 {
                    continue;
                }
                let title = normalize_ws(&link.text());
                let href = link.attr("href").unwrap_or_default();
                let Some(url) = unwrap_engine_redirect("duckduckgo", base_url, &href) else {
                    continue;
                };
                if title.is_empty() {
                    continue;
                }
                let snippet = {
                    let s = normalize_ws(
                        &el.select("a.result__snippet, .result__snippet")
                            .first()
                            .text(),
                    );
                    if s.is_empty() { None } else { Some(s) }
                };
                hits.push(SerpHitDto {
                    title,
                    url,
                    snippet,
                    engine: engine_key.clone(),
                });
            }
        }
        "duckduckgo_lite" => {
            let links: Vec<_> = doc.select("a.result-link").iter().collect();
            let snippets: Vec<_> = doc.select("td.result-snippet").iter().collect();
            for (idx, link) in links.into_iter().enumerate() {
                if hits.len() >= max_results {
                    break;
                }
                let title = normalize_ws(&link.text());
                let href = link.attr("href").unwrap_or_default();
                let Some(url) = unwrap_engine_redirect("duckduckgo_lite", base_url, &href) else {
                    continue;
                };
                if title.is_empty() {
                    continue;
                }
                let snippet = snippets.get(idx).and_then(|s| {
                    let t = normalize_ws(&s.text());
                    if t.is_empty() { None } else { Some(t) }
                });
                hits.push(SerpHitDto {
                    title,
                    url,
                    snippet,
                    engine: "duckduckgo".to_string(),
                });
            }
        }
        "bing" => {
            for el in doc.select("li.b_algo").iter() {
                if hits.len() >= max_results {
                    break;
                }
                let link = el.select("h2 a").first();
                if link.length() == 0 {
                    continue;
                }
                let title = normalize_ws(&link.text());
                let href = link.attr("href").unwrap_or_default();
                let Some(url) = unwrap_engine_redirect("bing", base_url, &href) else {
                    continue;
                };
                if title.is_empty() {
                    continue;
                }
                let snippet = {
                    let s = normalize_ws(
                        &el.select(".b_caption p, p.b_lineclamp2, p.b_lineclamp3, p.b_lineclamp4")
                            .first()
                            .text(),
                    );
                    if s.is_empty() { None } else { Some(s) }
                };
                hits.push(SerpHitDto {
                    title,
                    url,
                    snippet,
                    engine: "bing".to_string(),
                });
            }
        }
        "brave" => {
            for el in doc.select("div[data-type='web']").iter() {
                if hits.len() >= max_results {
                    break;
                }
                let link = el.select("a.l1, a[href^='http']").first();
                if link.length() == 0 {
                    continue;
                }
                let href = link.attr("href").unwrap_or_default();
                let Some(url) = unwrap_engine_redirect("brave", base_url, &href) else {
                    continue;
                };
                let title = {
                    let t =
                        normalize_ws(&el.select("div.search-snippet-title, .title").first().text());
                    if t.is_empty() {
                        normalize_ws(&link.text())
                    } else {
                        t
                    }
                };
                if title.is_empty() {
                    continue;
                }
                let snippet = {
                    let s = normalize_ws(
                        &el.select("div.generic-snippet, .snippet-description")
                            .first()
                            .text(),
                    );
                    if s.is_empty() { None } else { Some(s) }
                };
                hits.push(SerpHitDto {
                    title,
                    url,
                    snippet,
                    engine: "brave".to_string(),
                });
            }
        }
        "startpage" => {
            for el in doc.select("div.result").iter() {
                if hits.len() >= max_results {
                    break;
                }
                let link = el.select("a.result-title").first();
                if link.length() == 0 {
                    continue;
                }
                let href = link.attr("href").unwrap_or_default();
                let Some(url) = unwrap_engine_redirect("startpage", base_url, &href) else {
                    continue;
                };
                let title = {
                    let t = normalize_ws(&el.select("h2.wgl-title, h3").first().text());
                    if t.is_empty() {
                        normalize_ws(&link.text())
                    } else {
                        t
                    }
                };
                if title.is_empty() {
                    continue;
                }
                let snippet = {
                    let s = normalize_ws(&el.select("p.description").first().text());
                    if s.is_empty() { None } else { Some(s) }
                };
                hits.push(SerpHitDto {
                    title,
                    url,
                    snippet,
                    engine: "startpage".to_string(),
                });
            }
        }
        "searxng" | "searxng_html" => {
            for el in doc.select("article.result").iter() {
                if hits.len() >= max_results {
                    break;
                }
                let link = el.select("h3 a, a.url_header").first();
                if link.length() == 0 {
                    continue;
                }
                let title = normalize_ws(&link.text());
                let href = link.attr("href").unwrap_or_default();
                let Some(url) = unwrap_engine_redirect("searxng", base_url, &href) else {
                    continue;
                };
                if title.is_empty() {
                    continue;
                }
                let snippet = {
                    let s = normalize_ws(&el.select("p.content").first().text());
                    if s.is_empty() { None } else { Some(s) }
                };
                hits.push(SerpHitDto {
                    title,
                    url,
                    snippet,
                    engine: "searxng".to_string(),
                });
            }
        }
        _ => {
            return SerpParseResponse {
                ok: false,
                blocked: false,
                blocked_reason: None,
                hits: Vec::new(),
                error: Some(format!("Unsupported SERP parser engine: {engine}")),
            };
        }
    }

    if hits.is_empty() {
        let low = html.to_ascii_lowercase();
        if let Some(marker) = CHALLENGE_MARKERS.iter().find(|m| low.contains(**m)) {
            return SerpParseResponse {
                ok: true,
                blocked: true,
                blocked_reason: Some(format!("Bot verification gate ({marker})")),
                hits: Vec::new(),
                error: None,
            };
        }
    }

    SerpParseResponse {
        ok: true,
        blocked: false,
        blocked_reason: None,
        hits,
        error: None,
    }
}

pub fn fuse_search_results(
    batches: Vec<FusedSearchBatchInput>,
    max_results: usize,
) -> FusedSearchResponse {
    if max_results == 0 || batches.is_empty() {
        return FusedSearchResponse {
            ok: true,
            results: Vec::new(),
        };
    }

    let mut map: HashMap<String, FusedSearchHitDto> = HashMap::new();
    for batch in batches {
        let engine_label = batch.engine.trim().to_string();
        let mut rank = 0usize;
        for hit in batch.hits {
            let Some(canon) = normalize_url(&hit.url) else {
                continue;
            };
            rank += 1;
            let rrf_score = 1.0 / (RRF_K + rank as f64);
            let source = if hit.engine.trim().is_empty() {
                engine_label.clone()
            } else {
                hit.engine.trim().to_string()
            };

            match map.get_mut(&canon) {
                Some(existing) => {
                    existing.score += rrf_score;
                    if !source.is_empty() && !existing.engines.contains(&source) {
                        existing.engines.push(source);
                    }
                    let incoming_len = hit.snippet.as_ref().map(|s| s.len()).unwrap_or(0);
                    let existing_len = existing.snippet.as_ref().map(|s| s.len()).unwrap_or(0);
                    if incoming_len > existing_len {
                        existing.snippet = hit.snippet;
                    }
                }
                None => {
                    let engines = if source.is_empty() {
                        Vec::new()
                    } else {
                        vec![source]
                    };
                    map.insert(
                        canon.clone(),
                        FusedSearchHitDto {
                            title: hit.title,
                            url: hit.url,
                            canonical_url: canon,
                            snippet: hit.snippet,
                            engines,
                            score: rrf_score,
                        },
                    );
                }
            }
        }
    }

    let mut ranked: Vec<FusedSearchHitDto> = map.into_values().collect();
    ranked.sort_unstable_by(|a, b| {
        b.score
            .partial_cmp(&a.score)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then_with(|| a.title.cmp(&b.title))
    });
    ranked.truncate(max_results);
    FusedSearchResponse {
        ok: true,
        results: ranked,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn readability_and_htmd_extract_article_strip_boilerplate_and_keep_code() {
        let html = r#"
        <!DOCTYPE html>
        <html>
          <head><title>Rust Android Guide | Docs</title></head>
          <body>
            <header><nav><a href="/home">Home</a><a href="/pricing">Pricing</a></nav></header>
            <script>window.__secretTracker = 1;</script>
            <main>
              <article>
                <h1>Building Clean Research Pipelines</h1>
                <p>Modern coding agents extract primary technical documentation cleanly instead of ingesting raw navigation chrome, footer boilerplate, or inline JavaScript bundles. Readability scoring isolates dense prose paragraphs and code examples accurately.</p>
                <p>See the <a href="/docs/api">API Guide</a> for full details and benchmarks across Android ARM64 builds.</p>
                <pre><code class="language-rust">fn extract() -> usize { 42 }</code></pre>
              </article>
            </main>
            <footer>Copyright 2026</footer>
          </body>
        </html>"#;

        let out = extract_readable_markdown("https://example.org/blog/post", html, 8_000);
        assert!(out.ok);
        assert!(out.markdown.contains("Building Clean Research Pipelines"));
        assert!(out.markdown.contains("fn extract()"));
        assert!(!out.markdown.contains("__secretTracker"));
        assert!(!out.markdown.contains("Copyright 2026"));
        assert!(
            out.links
                .iter()
                .any(|l| l.url == "https://example.org/docs/api")
        );
    }

    #[test]
    fn serp_parsers_and_rrf_fusion_normalize_and_deduplicate() {
        let ddg_html = r#"
            <div class="result">
                <a class="result__a" href="/l/?uddg=https%3A%2F%2Fdocs.rs%2Fdom_smoothie%3Futm_source%3Dddg">dom_smoothie - Docs.rs</a>
                <a class="result__snippet">Readability extractor for Rust.</a>
            </div>
            <div class="result">
                <a class="result__a" href="https://github.com/niklak/dom_smoothie">niklak/dom_smoothie</a>
            </div>
        "#;
        let bing_html = r#"
            <li class="b_algo">
                <h2><a href="https://docs.rs/dom_smoothie/index.html#top">dom_smoothie crate docs</a></h2>
                <div class="b_caption"><p>Detailed Rust HTML readability documentation and examples.</p></div>
            </li>
            <li class="b_algo">
                <h2><a href="https://crates.io/crates/htmd">htmd - crates.io</a></h2>
            </li>
        "#;

        let ddg = parse_serp_html(
            "duckduckgo",
            "https://html.duckduckgo.com/html/",
            ddg_html,
            10,
        );
        assert!(ddg.ok && !ddg.blocked);
        assert_eq!(ddg.hits.len(), 2);
        assert_eq!(
            ddg.hits[0].url,
            "https://docs.rs/dom_smoothie?utm_source=ddg"
        );

        let bing = parse_serp_html("bing", "https://www.bing.com/search", bing_html, 10);
        assert_eq!(bing.hits.len(), 2);

        let fused = fuse_search_results(
            vec![
                FusedSearchBatchInput {
                    engine: "duckduckgo".into(),
                    hits: ddg.hits,
                },
                FusedSearchBatchInput {
                    engine: "bing".into(),
                    hits: bing.hits,
                },
            ],
            10,
        );
        // docs.rs/dom_smoothie appears #1 in both engines -> deduplicated to 3 total unique URLs and ranked #1
        assert_eq!(fused.results.len(), 3);
        assert_eq!(
            fused.results[0].canonical_url,
            "https://docs.rs/dom_smoothie"
        );
        assert_eq!(
            fused.results[0].engines,
            vec!["duckduckgo".to_string(), "bing".to_string()]
        );
        assert!(
            fused.results[0]
                .snippet
                .as_deref()
                .unwrap_or("")
                .contains("Detailed")
        );
    }

    #[test]
    fn serp_parser_flags_bot_challenge_when_no_organic_results() {
        let html = "<html><body><div>Verifying you are human before continuing</div></body></html>";
        let res = parse_serp_html("duckduckgo", "https://html.duckduckgo.com/html/", html, 10);
        assert!(res.ok);
        assert!(res.blocked);
        assert!(res.hits.is_empty());
    }
}
