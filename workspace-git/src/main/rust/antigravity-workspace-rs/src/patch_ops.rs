use serde::{Deserialize, Serialize};
use similar::TextDiff;
use std::sync::LazyLock;
use tree_sitter::{Parser, Query, QueryCursor, StreamingIterator};
use tree_sitter_bash::LANGUAGE as BASH;

use crate::shell_ast::parse_literal_shell_word;

const BEGIN_PATCH_MARKER: &str = "*** Begin Patch";
const END_PATCH_MARKER: &str = "*** End Patch";
const ENVIRONMENT_ID_MARKER: &str = "*** Environment ID:";
const ADD_FILE_MARKER: &str = "*** Add File: ";
const DELETE_FILE_MARKER: &str = "*** Delete File: ";
const UPDATE_FILE_MARKER: &str = "*** Update File: ";
const MOVE_TO_MARKER: &str = "*** Move to: ";
const EOF_MARKER: &str = "*** End of File";
const CHANGE_CONTEXT_MARKER: &str = "@@ ";
const EMPTY_CHANGE_CONTEXT_MARKER: &str = "@@";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PatchChunkInput {
    pub change_context: Option<String>,
    pub old_lines: Vec<String>,
    pub new_lines: Vec<String>,
    pub context_line_indices: Vec<(usize, usize)>,
    pub is_end_of_file: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum PatchOperationDto {
    Add {
        path: String,
        contents: String,
    },
    Delete {
        path: String,
    },
    Update {
        path: String,
        move_to: Option<String>,
        chunks: Vec<PatchChunkInput>,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ParsedPatchResult {
    pub ok: bool,
    pub workdir: Option<String>,
    pub environment_id: Option<String>,
    pub operations: Vec<PatchOperationDto>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct AppliedChunksResult {
    pub ok: bool,
    pub content: String,
    pub unified_diff: String,
    pub added_lines: usize,
    pub removed_lines: usize,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct UnifiedDiffResult {
    pub unified_diff: String,
    pub added_lines: usize,
    pub removed_lines: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ShellPatchExtractionResult {
    pub found: bool,
    pub workdir: Option<String>,
    pub patch_body: Option<String>,
    pub error: Option<String>,
}

/// 4-pass context matcher: exact -> trim_end -> trim -> Unicode dashes/quotes/NBSP normalization.
/// Respects `eof` by checking the end of the file first before scanning forward from `start`.
pub fn seek_sequence(
    lines: &[String],
    pattern: &[String],
    start: usize,
    eof: bool,
) -> Option<usize> {
    if pattern.is_empty() {
        return Some(start.min(lines.len()));
    }
    if pattern.len() > lines.len() {
        return None;
    }

    let search_start = if eof && lines.len() >= pattern.len() {
        let eof_start = lines.len() - pattern.len();
        eof_start.max(start)
    } else {
        start
    };
    let max_start = lines.len().saturating_sub(pattern.len());
    if search_start > max_start {
        return None;
    }

    // Pass 1: exact match.
    for i in search_start..=max_start {
        if lines[i..i + pattern.len()] == *pattern {
            return Some(i);
        }
    }

    // Pass 2: trailing-whitespace-insensitive match.
    for i in search_start..=max_start {
        if pattern
            .iter()
            .enumerate()
            .all(|(off, pat)| lines[i + off].trim_end() == pat.trim_end())
        {
            return Some(i);
        }
    }

    // Pass 3: leading-and-trailing-whitespace-insensitive match.
    for i in search_start..=max_start {
        if pattern
            .iter()
            .enumerate()
            .all(|(off, pat)| lines[i + off].trim() == pat.trim())
        {
            return Some(i);
        }
    }

    // Pass 4: Unicode dash/quote/NBSP normalization.
    for i in search_start..=max_start {
        if pattern.iter().enumerate().all(|(off, pat)| {
            normalise_unicode_punct(&lines[i + off]) == normalise_unicode_punct(pat)
        }) {
            return Some(i);
        }
    }

    None
}

fn normalise_unicode_punct(s: &str) -> String {
    s.trim()
        .chars()
        .map(|c| match c {
            '\u{2010}' | '\u{2011}' | '\u{2012}' | '\u{2013}' | '\u{2014}' | '\u{2015}'
            | '\u{2212}' => '-',
            '\u{2018}' | '\u{2019}' | '\u{201A}' | '\u{201B}' => '\'',
            '\u{201C}' | '\u{201D}' | '\u{201E}' | '\u{201F}' => '"',
            '\u{00A0}' | '\u{2002}' | '\u{2003}' | '\u{2004}' | '\u{2005}' | '\u{2006}'
            | '\u{2007}' | '\u{2008}' | '\u{2009}' | '\u{200A}' | '\u{202F}' | '\u{205F}'
            | '\u{3000}' => ' ',
            other => other,
        })
        .collect()
}

#[derive(Clone, Copy)]
enum LineEnding {
    Lf,
    CrLf,
    Cr,
}

impl LineEnding {
    fn as_str(self) -> &'static str {
        match self {
            Self::Lf => "\n",
            Self::CrLf => "\r\n",
            Self::Cr => "\r",
        }
    }
}

struct SourceLine {
    text: String,
    ending: Option<LineEnding>,
}

/// Retains per-line endings (including mixed LF/CRLF/CR files and EOF terminator presence).
struct SourceFile {
    lines: Vec<SourceLine>,
    preferred_ending: LineEnding,
    ended_with_newline: bool,
}

impl SourceFile {
    fn parse(contents: &str) -> Self {
        let mut lines = Vec::new();
        let mut preferred_ending = None;
        let mut line_start = 0;
        let mut cursor = 0;
        let bytes = contents.as_bytes();

        while cursor < contents.len() {
            let (ending, ending_len) = match bytes[cursor] {
                b'\r' if bytes.get(cursor + 1) == Some(&b'\n') => (LineEnding::CrLf, 2),
                b'\r' => (LineEnding::Cr, 1),
                b'\n' => (LineEnding::Lf, 1),
                _ => {
                    cursor += 1;
                    continue;
                }
            };
            preferred_ending.get_or_insert(ending);
            lines.push(SourceLine {
                text: contents[line_start..cursor].to_string(),
                ending: Some(ending),
            });
            cursor += ending_len;
            line_start = cursor;
        }

        let ended_with_newline = line_start == contents.len() && !lines.is_empty();
        if line_start < contents.len() {
            lines.push(SourceLine {
                text: contents[line_start..].to_string(),
                ending: None,
            });
        }

        Self {
            lines,
            preferred_ending: preferred_ending.unwrap_or(LineEnding::Lf),
            ended_with_newline,
        }
    }

    fn line_texts(&self) -> Vec<String> {
        self.lines.iter().map(|line| line.text.clone()).collect()
    }

    fn apply_replacements(&mut self, replacements: &[(usize, usize, Vec<String>)]) {
        let mut source_lines = std::mem::take(&mut self.lines).into_iter();
        let mut new_lines = Vec::new();
        let mut source_index = 0;

        for (start_idx, old_len, new_segment) in replacements {
            for line in source_lines.by_ref().take(*start_idx - source_index) {
                new_lines.push(line);
            }
            for _ in source_lines.by_ref().take(*old_len) {}
            new_lines.extend(new_segment.iter().map(|text| SourceLine {
                text: text.clone(),
                ending: Some(self.preferred_ending),
            }));
            source_index = start_idx + old_len;
        }
        new_lines.extend(source_lines);
        self.lines = new_lines;
    }

    fn into_contents(self) -> String {
        let mut out = String::new();
        let total = self.lines.len();
        for (idx, line) in self.lines.into_iter().enumerate() {
            out.push_str(&line.text);
            let is_last = idx + 1 == total;
            if let Some(ending) = line.ending {
                if !is_last || self.ended_with_newline {
                    out.push_str(ending.as_str());
                }
            } else if !is_last {
                out.push_str(self.preferred_ending.as_str());
            }
        }
        out
    }
}

pub fn apply_chunks_to_text(
    original: &str,
    path: &str,
    chunks: &[PatchChunkInput],
    context_radius: usize,
) -> AppliedChunksResult {
    let mut source_file = SourceFile::parse(original);
    let original_lines = source_file.line_texts();
    let mut replacements: Vec<(usize, usize, Vec<String>)> = Vec::new();
    let mut line_index: usize = 0;

    for chunk in chunks {
        if let Some(ctx_line) = &chunk.change_context {
            if let Some(idx) = seek_sequence(
                &original_lines,
                std::slice::from_ref(ctx_line),
                line_index,
                false,
            ) {
                line_index = idx + 1;
            } else if let Some(rel_idx) = original_lines[line_index..]
                .iter()
                .position(|line| line.contains(ctx_line.as_str()))
            {
                line_index = line_index + rel_idx + 1;
            } else if line_index > 0
                && let Some(idx) = original_lines
                    .iter()
                    .position(|line| line.contains(ctx_line.as_str()))
            {
                line_index = idx + 1;
            } else {
                return AppliedChunksResult {
                    ok: false,
                    content: String::new(),
                    unified_diff: String::new(),
                    added_lines: 0,
                    removed_lines: 0,
                    error: Some(format!("Failed to find context '{ctx_line}' in {path}")),
                };
            }
        }

        if chunk.old_lines.is_empty() {
            let insert_at = if chunk.change_context.is_some() {
                line_index.min(original_lines.len())
            } else {
                original_lines.len()
            };
            replacements.push((insert_at, 0, chunk.new_lines.clone()));
            line_index = insert_at;
            continue;
        }

        let mut pattern: &[String] = &chunk.old_lines;
        let mut new_slice: &[String] = &chunk.new_lines;
        let mut found = seek_sequence(&original_lines, pattern, line_index, chunk.is_end_of_file);

        if found.is_none() && pattern.last().is_some_and(String::is_empty) {
            pattern = &pattern[..pattern.len() - 1];
            if new_slice.last().is_some_and(String::is_empty) {
                new_slice = &new_slice[..new_slice.len() - 1];
            }
            found = seek_sequence(&original_lines, pattern, line_index, chunk.is_end_of_file);
        }

        // Fall back from search_start to 0 for out-of-order chunks when unambiguous from start.
        if found.is_none() && line_index > 0 {
            found = seek_sequence(&original_lines, pattern, 0, chunk.is_end_of_file);
        }

        let Some(start_idx) = found else {
            return AppliedChunksResult {
                ok: false,
                content: String::new(),
                unified_diff: String::new(),
                added_lines: 0,
                removed_lines: 0,
                error: Some(format!(
                    "Failed to locate patch chunk in {path}: '{}'",
                    chunk.old_lines.first().map(String::as_str).unwrap_or("")
                )),
            };
        };

        let mut old_start = 0;
        let mut new_start = 0;
        for &(old_context, new_context) in &chunk.context_line_indices {
            if old_context >= pattern.len() || new_context >= new_slice.len() {
                break;
            }
            if old_start != old_context || new_start != new_context {
                replacements.push((
                    start_idx + old_start,
                    old_context - old_start,
                    new_slice[new_start..new_context].to_vec(),
                ));
            }
            old_start = old_context + 1;
            new_start = new_context + 1;
        }
        if old_start != pattern.len() || new_start != new_slice.len() {
            replacements.push((
                start_idx + old_start,
                pattern.len() - old_start,
                new_slice[new_start..].to_vec(),
            ));
        }
        line_index = start_idx + pattern.len();
    }

    replacements.sort_by_key(|(idx, _, _)| *idx);
    source_file.apply_replacements(&replacements);
    let new_contents = source_file.into_contents();
    let diff = compute_unified_diff(path, original, &new_contents, context_radius);

    AppliedChunksResult {
        ok: true,
        content: new_contents,
        unified_diff: diff.unified_diff,
        added_lines: diff.added_lines,
        removed_lines: diff.removed_lines,
        error: None,
    }
}

pub fn compute_unified_diff(
    label: &str,
    old_text: &str,
    new_text: &str,
    context_radius: usize,
) -> UnifiedDiffResult {
    let diff = TextDiff::from_lines(old_text, new_text);
    let mut added_lines = 0usize;
    let mut removed_lines = 0usize;
    for change in diff.iter_all_changes() {
        match change.tag() {
            similar::ChangeTag::Insert => added_lines += 1,
            similar::ChangeTag::Delete => removed_lines += 1,
            similar::ChangeTag::Equal => {}
        }
    }
    let body = diff
        .unified_diff()
        .context_radius(context_radius)
        .header(&format!("a/{label}"), &format!("b/{label}"))
        .to_string();
    UnifiedDiffResult {
        unified_diff: body.trim_end().to_string(),
        added_lines,
        removed_lines,
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TurnFileChangeInput {
    pub relative_path: String,
    pub renamed_from: Option<String>,
    pub before_content: Option<String>,
    pub after_content: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TurnFileDiffSummary {
    pub relative_path: String,
    pub status: String,
    pub renamed_from: Option<String>,
    pub added_lines: usize,
    pub removed_lines: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NetTurnDiffResult {
    pub ok: bool,
    pub files: Vec<TurnFileDiffSummary>,
    pub total_added: usize,
    pub total_removed: usize,
    pub unified_diff: String,
}

/// Aggregates net turn-level diffs across baseline -> final contents (mirroring `TurnDiffTracker`):
/// elides edits that net out to zero change, counts added/removed lines, and renders combined unified diff.
pub fn compute_net_turn_diff(
    mut entries: Vec<TurnFileChangeInput>,
    context_radius: usize,
) -> NetTurnDiffResult {
    entries.sort_by(|a, b| a.relative_path.cmp(&b.relative_path));
    let mut files = Vec::new();
    let mut diff_sections = Vec::new();
    let mut total_added = 0usize;
    let mut total_removed = 0usize;

    for entry in entries {
        let before = entry.before_content.as_deref();
        let after = entry.after_content.as_deref();
        let renamed_same = entry.renamed_from.as_deref() == Some(entry.relative_path.as_str());
        let status = match (before, after, &entry.renamed_from) {
            (None, Some(_), _) => "added",
            (Some(_), None, _) => "deleted",
            (Some(b), Some(a), Some(_)) if !renamed_same && b != a => "renamed",
            (Some(b), Some(a), Some(_)) if !renamed_same && b == a => "renamed",
            (Some(b), Some(a), _) if b == a => continue,
            (Some(_), Some(_), _) => "modified",
            (None, None, _) => continue,
        };

        let left_text = before.unwrap_or("");
        let right_text = after.unwrap_or("");
        // Guard very large inputs so diff rendering stays responsive.
        let section = if left_text.len().saturating_add(right_text.len()) > 1_500_000 {
            let old_lines = left_text.lines().count();
            let new_lines = right_text.lines().count();
            let added = new_lines.saturating_sub(old_lines);
            let removed = old_lines.saturating_sub(new_lines);
            total_added += added;
            total_removed += removed;
            files.push(TurnFileDiffSummary {
                relative_path: entry.relative_path.clone(),
                status: status.to_string(),
                renamed_from: entry.renamed_from.clone(),
                added_lines: added,
                removed_lines: removed,
            });
            format!(
                "diff --git a/{0} b/{1}\n--- a/{0}\n+++ b/{1}\n@@ -1,{2} +1,{3} @@\n[large diff omitted]\n",
                entry
                    .renamed_from
                    .as_deref()
                    .unwrap_or(&entry.relative_path),
                entry.relative_path,
                old_lines,
                new_lines
            )
        } else {
            let left_label = match (before, &entry.renamed_from) {
                (None, _) => "/dev/null".to_string(),
                (Some(_), Some(from)) => format!("a/{from}"),
                (Some(_), None) => format!("a/{}", entry.relative_path),
            };
            let right_label = match after {
                None => "/dev/null".to_string(),
                Some(_) => format!("b/{}", entry.relative_path),
            };
            let diff = TextDiff::from_lines(left_text, right_text);
            let mut added = 0usize;
            let mut removed = 0usize;
            for change in diff.iter_all_changes() {
                match change.tag() {
                    similar::ChangeTag::Insert => added += 1,
                    similar::ChangeTag::Delete => removed += 1,
                    similar::ChangeTag::Equal => {}
                }
            }
            total_added += added;
            total_removed += removed;
            files.push(TurnFileDiffSummary {
                relative_path: entry.relative_path.clone(),
                status: status.to_string(),
                renamed_from: entry.renamed_from.clone(),
                added_lines: added,
                removed_lines: removed,
            });
            let body = diff
                .unified_diff()
                .context_radius(context_radius)
                .header(&left_label, &right_label)
                .to_string();
            let src_hdr = entry
                .renamed_from
                .as_deref()
                .unwrap_or(&entry.relative_path);
            if body.is_empty() {
                format!(
                    "diff --git a/{src_hdr} b/{}\nrename from {src_hdr}\nrename to {}\n",
                    entry.relative_path, entry.relative_path
                )
            } else {
                format!("diff --git a/{src_hdr} b/{}\n{body}", entry.relative_path)
            }
        };
        diff_sections.push(section.trim_end().to_string());
    }

    NetTurnDiffResult {
        ok: true,
        files,
        total_added,
        total_removed,
        unified_diff: diff_sections.join("\n\n"),
    }
}

pub fn parse_patch_text(raw: &str) -> ParsedPatchResult {
    let lines: Vec<&str> = raw.trim().lines().collect();
    let mut patch_lines = lines.as_slice();

    if check_boundaries(patch_lines).is_err() {
        if let [first, .., last] = patch_lines
            && (*first == "<<EOF" || *first == "<<'EOF'" || *first == "<<\"EOF\"")
            && last.ends_with("EOF")
            && patch_lines.len() >= 4
        {
            patch_lines = &patch_lines[1..patch_lines.len() - 1];
        }
    }

    if let Err(err) = check_boundaries(patch_lines) {
        return ParsedPatchResult {
            ok: false,
            workdir: None,
            environment_id: None,
            operations: Vec::new(),
            error: Some(err),
        };
    }

    let inner = &patch_lines[1..patch_lines.len() - 1];
    let mut ops = Vec::new();
    let mut env_id = None;
    let mut i = 0;

    while i < inner.len() {
        let raw_line = inner[i];
        let trimmed = raw_line.trim();
        if i == 0
            && env_id.is_none()
            && let Some(rest) = trimmed.strip_prefix(ENVIRONMENT_ID_MARKER)
        {
            let clean = rest.trim();
            if clean.is_empty() {
                return patch_err("apply_patch environment_id cannot be empty".to_string());
            }
            env_id = Some(clean.to_string());
            i += 1;
            continue;
        }
        if let Some(path) = trimmed.strip_prefix(ADD_FILE_MARKER) {
            i += 1;
            let mut added = Vec::new();
            while i < inner.len() {
                let l = inner[i];
                if l.trim_start().starts_with("*** ") {
                    break;
                }
                added.push(l.strip_prefix('+').unwrap_or(l));
                i += 1;
            }
            ops.push(PatchOperationDto::Add {
                path: path.trim().to_string(),
                contents: added.join("\n"),
            });
        } else if let Some(path) = trimmed.strip_prefix(DELETE_FILE_MARKER) {
            ops.push(PatchOperationDto::Delete {
                path: path.trim().to_string(),
            });
            i += 1;
        } else if let Some(path) = trimmed.strip_prefix(UPDATE_FILE_MARKER) {
            i += 1;
            let mut move_to = None;
            if i < inner.len()
                && let Some(dest) = inner[i].trim().strip_prefix(MOVE_TO_MARKER)
            {
                move_to = Some(dest.trim().to_string());
                i += 1;
            }
            let mut chunks: Vec<PatchChunkInput> = Vec::new();
            while i < inner.len() {
                let l = inner[i];
                let t = l.trim_end();
                if t.starts_with("*** ") && t != EOF_MARKER {
                    break;
                }
                if t == EMPTY_CHANGE_CONTEXT_MARKER {
                    chunks.push(PatchChunkInput {
                        change_context: None,
                        old_lines: Vec::new(),
                        new_lines: Vec::new(),
                        context_line_indices: Vec::new(),
                        is_end_of_file: false,
                    });
                } else if let Some(ctx) = t
                    .strip_prefix(CHANGE_CONTEXT_MARKER)
                    .or_else(|| t.strip_prefix(EMPTY_CHANGE_CONTEXT_MARKER))
                {
                    let trimmed_ctx = ctx.trim();
                    chunks.push(PatchChunkInput {
                        change_context: (!trimmed_ctx.is_empty()).then(|| trimmed_ctx.to_string()),
                        old_lines: Vec::new(),
                        new_lines: Vec::new(),
                        context_line_indices: Vec::new(),
                        is_end_of_file: false,
                    });
                } else if t == EOF_MARKER {
                    let Some(last) = chunks.last_mut() else {
                        return patch_err("Update hunk ends at EOF without lines".to_string());
                    };
                    last.is_end_of_file = true;
                } else {
                    if chunks.is_empty() {
                        chunks.push(PatchChunkInput {
                            change_context: None,
                            old_lines: Vec::new(),
                            new_lines: Vec::new(),
                            context_line_indices: Vec::new(),
                            is_end_of_file: false,
                        });
                    }
                    let chunk = chunks.last_mut().expect("chunk initialized");
                    if let Some(rest) = l.strip_prefix(' ') {
                        chunk
                            .context_line_indices
                            .push((chunk.old_lines.len(), chunk.new_lines.len()));
                        chunk.old_lines.push(rest.to_string());
                        chunk.new_lines.push(rest.to_string());
                    } else if let Some(rest) = l.strip_prefix('-') {
                        chunk.old_lines.push(rest.to_string());
                    } else if let Some(rest) = l.strip_prefix('+') {
                        chunk.new_lines.push(rest.to_string());
                    } else if l.is_empty() {
                        chunk
                            .context_line_indices
                            .push((chunk.old_lines.len(), chunk.new_lines.len()));
                        chunk.old_lines.push(String::new());
                        chunk.new_lines.push(String::new());
                    } else {
                        chunk
                            .context_line_indices
                            .push((chunk.old_lines.len(), chunk.new_lines.len()));
                        chunk.old_lines.push(l.to_string());
                        chunk.new_lines.push(l.to_string());
                    }
                }
                i += 1;
            }
            ops.push(PatchOperationDto::Update {
                path: path.trim().to_string(),
                move_to,
                chunks,
            });
        } else if trimmed.is_empty() {
            i += 1;
        } else {
            return patch_err(format!("Unexpected patch line: '{raw_line}'"));
        }
    }

    ParsedPatchResult {
        ok: true,
        workdir: None,
        environment_id: env_id,
        operations: ops,
        error: None,
    }
}

/// Extracts `apply_patch <<'EOF' ... EOF` or `cd dir && apply_patch <<'EOF' ... EOF` from a shell command,
/// including `bash -lc "..."` / `sh -c "..."` wrappers, using tree-sitter-bash.
pub fn extract_shell_apply_patch(command: &str) -> ShellPatchExtractionResult {
    let trimmed = command.trim();
    if let Ok(parsed) = Ok::<_, ()>(parse_patch_text(trimmed))
        && parsed.ok
    {
        return ShellPatchExtractionResult {
            found: true,
            workdir: None,
            patch_body: Some(trimmed.to_string()),
            error: None,
        };
    }

    // Unwrap `bash -lc '...'` or `sh -c "..."` if present.
    let script_storage: String;
    let script = if let Some(words) = shlex::split(trimmed)
        && words.len() == 3
        && matches!(words[1].as_str(), "-c" | "-lc")
        && matches!(
            words[0].rsplit('/').next().unwrap_or(words[0].as_str()),
            "bash" | "sh" | "zsh"
        ) {
        script_storage = words[2].clone();
        script_storage.as_str()
    } else {
        trimmed
    };

    static APPLY_PATCH_QUERY: LazyLock<Query> = LazyLock::new(|| {
        let language = BASH.into();
        Query::new(
            &language,
            r#"
            (program
              . (redirected_statement
                  body: [
                    (command name: (command_name (word)) @apply_name .) @apply
                    (list
                      . (command name: (command_name (word)) @cd_name .
                                 argument: (_) @cd_path .)
                      "&&"
                      . (command name: (command_name (word)) @apply_name) @apply .)
                  ]
                  redirect: (heredoc_redirect
                              . (heredoc_start)
                              . (heredoc_body) @heredoc
                              . (heredoc_end) .)
                  (#eq? @cd_name "cd")
                  (#any-of? @apply_name "apply_patch" "applypatch")) @statement
              .)
            "#,
        )
        .expect("valid bash apply_patch heredoc query")
    });

    let lang = BASH.into();
    let mut parser = Parser::new();
    if parser.set_language(&lang).is_err() {
        return ShellPatchExtractionResult {
            found: false,
            workdir: None,
            patch_body: None,
            error: Some("Failed to initialize bash grammar".to_string()),
        };
    }
    let Some(tree) = parser.parse(script, None) else {
        return ShellPatchExtractionResult {
            found: false,
            workdir: None,
            patch_body: None,
            error: None,
        };
    };

    let mut cursor = QueryCursor::new();
    let mut matches = cursor.matches(&APPLY_PATCH_QUERY, tree.root_node(), script.as_bytes());
    let Some(m) = matches.next() else {
        return ShellPatchExtractionResult {
            found: false,
            workdir: None,
            patch_body: None,
            error: None,
        };
    };
    if tree.root_node().has_error() {
        return ShellPatchExtractionResult {
            found: true,
            workdir: None,
            patch_body: None,
            error: Some("Unsupported or malformed apply_patch shell syntax".to_string()),
        };
    }

    let mut heredoc = None;
    let mut cd_path = None;
    for capture in m.captures {
        let node = capture.node;
        let name = APPLY_PATCH_QUERY.capture_names()[capture.index as usize];
        match name {
            "heredoc" => heredoc = Some(script[node.byte_range()].trim_end_matches('\n')),
            "statement" if node.named_child_count() != 2 => {
                return ShellPatchExtractionResult {
                    found: true,
                    workdir: None,
                    patch_body: None,
                    error: Some("Unsupported apply_patch compound statement".to_string()),
                };
            }
            "cd_name" if node.prev_named_sibling().is_some() => {
                return ShellPatchExtractionResult {
                    found: true,
                    workdir: None,
                    patch_body: None,
                    error: Some("Unsupported assignment prefix before cd".to_string()),
                };
            }
            "apply"
                if node.child_by_field_name("redirect").is_some()
                    || node.child_by_field_name("argument").is_some() =>
            {
                return ShellPatchExtractionResult {
                    found: true,
                    workdir: None,
                    patch_body: None,
                    error: Some("Unsupported arguments or redirects on apply_patch".to_string()),
                };
            }
            "cd_path" => {
                let dir = match node.kind() {
                    "word" | "string" | "raw_string" => parse_literal_shell_word(node, script),
                    _ => None,
                }
                .filter(|d| {
                    !d.is_empty() && !d.starts_with('-') && !d.contains(['\t', '\n', '\r'])
                });
                let Some(dir) = dir else {
                    return ShellPatchExtractionResult {
                        found: true,
                        workdir: None,
                        patch_body: None,
                        error: Some(
                            "Unsupported cd target in apply_patch shell invocation".to_string(),
                        ),
                    };
                };
                cd_path = Some(dir);
            }
            _ => {}
        }
    }

    ShellPatchExtractionResult {
        found: true,
        workdir: cd_path,
        patch_body: heredoc.map(str::to_string),
        error: None,
    }
}

fn check_boundaries(lines: &[&str]) -> Result<(), String> {
    let first = lines.first().map(|s| s.trim());
    let last = lines.last().map(|s| s.trim());
    match (first, last) {
        (Some(f), Some(l)) if f == BEGIN_PATCH_MARKER && l == END_PATCH_MARKER => Ok(()),
        (Some(f), _) if f != BEGIN_PATCH_MARKER => {
            Err("The first line of the patch must be '*** Begin Patch'".to_string())
        }
        _ => Err("The last line of the patch must be '*** End Patch'".to_string()),
    }
}

fn patch_err(error: String) -> ParsedPatchResult {
    ParsedPatchResult {
        ok: false,
        workdir: None,
        environment_id: None,
        operations: Vec::new(),
        error: Some(error),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn four_pass_seek_handles_unicode_punctuation_and_mixed_crlf() {
        let original = "fn greet() {\r\n    // “hello” — world\r\n    println!(\"ok\")\n}\n";
        let patch = "*** Begin Patch\n*** Update File: demo.rs\n@@ fn greet() {\n-    // \"hello\" - world\n-    println!(\"ok\")\n+    println!(\"updated\")\n }\n*** End of File\n*** End Patch";
        let parsed = parse_patch_text(patch);
        assert!(parsed.ok, "{:?}", parsed.error);
        let PatchOperationDto::Update { chunks, .. } = &parsed.operations[0] else {
            panic!("expected update op");
        };
        let applied = apply_chunks_to_text(original, "demo.rs", chunks, 1);
        assert!(applied.ok, "{:?}", applied.error);
        assert_eq!(
            applied.content,
            "fn greet() {\r\n    println!(\"updated\")\r\n}\n"
        );
        assert!(applied.unified_diff.contains("-    //"));
    }

    #[test]
    fn context_header_supports_partial_function_signature_matching() {
        let original = "fun a() = 1\nfun b() = 2\n";
        let patch = "*** Begin Patch\n*** Update File: Alpha.kt\n@@ fun a()\n-fun b() = 2\n+fun b() = 42\n*** End Patch";
        let parsed = parse_patch_text(patch);
        assert!(parsed.ok, "{:?}", parsed.error);
        let PatchOperationDto::Update { chunks, .. } = &parsed.operations[0] else {
            panic!("expected update");
        };
        let applied = apply_chunks_to_text(original, "Alpha.kt", chunks, 1);
        assert!(applied.ok, "{:?}", applied.error);
        assert_eq!(applied.content, "fun a() = 1\nfun b() = 42\n");
    }

    #[test]
    fn end_of_file_anchor_selects_trailing_duplicate_match() {
        let original = "marker\nfirst\n\nmarker\nlast\n";
        let patch = "*** Begin Patch\n*** Update File: f.txt\n@@\n marker\n-last\n+updated_last\n*** End of File\n*** End Patch";
        let parsed = parse_patch_text(patch);
        let PatchOperationDto::Update { chunks, .. } = &parsed.operations[0] else {
            panic!("expected update");
        };
        let applied = apply_chunks_to_text(original, "f.txt", chunks, 1);
        assert!(applied.ok, "{:?}", applied.error);
        assert_eq!(applied.content, "marker\nfirst\n\nmarker\nupdated_last\n");
    }

    #[test]
    fn extracts_heredoc_apply_patch_from_shell() {
        let cmd = "cd packages/app && apply_patch <<'EOF'\n*** Begin Patch\n*** Add File: hi.txt\n+hello\n*** End Patch\nEOF";
        let ext = extract_shell_apply_patch(cmd);
        assert!(ext.found);
        assert_eq!(ext.workdir.as_deref(), Some("packages/app"));
        let parsed = parse_patch_text(ext.patch_body.as_deref().unwrap());
        assert!(parsed.ok);
        assert_eq!(parsed.operations.len(), 1);
    }

    #[test]
    fn net_turn_diff_elides_reverts_and_aggregates_edits() {
        let res = compute_net_turn_diff(
            vec![
                TurnFileChangeInput {
                    relative_path: "Noop.kt".to_string(),
                    renamed_from: None,
                    before_content: Some("val x = 1\n".to_string()),
                    after_content: Some("val x = 1\n".to_string()),
                },
                TurnFileChangeInput {
                    relative_path: "App.kt".to_string(),
                    renamed_from: None,
                    before_content: Some("val a = 1\nval b = 2\n".to_string()),
                    after_content: Some("val a = 10\nval b = 2\nval c = 3\n".to_string()),
                },
            ],
            2,
        );
        assert!(res.ok);
        assert_eq!(res.files.len(), 1);
        assert_eq!(res.files[0].relative_path, "App.kt");
        assert_eq!(res.files[0].status, "modified");
        assert_eq!(res.total_added, 2);
        assert_eq!(res.total_removed, 1);
        assert!(res.unified_diff.contains("diff --git a/App.kt b/App.kt"));
    }
}
