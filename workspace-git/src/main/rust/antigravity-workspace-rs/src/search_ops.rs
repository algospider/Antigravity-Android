use globset::{GlobBuilder, GlobSetBuilder};
use grep_regex::RegexMatcherBuilder;
use grep_searcher::sinks::UTF8;
use grep_searcher::{BinaryDetection, SearcherBuilder};
use ignore::WalkBuilder;
use nucleo::Utf32Str;
use nucleo::pattern::{CaseMatching, Normalization, Pattern};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::UNIX_EPOCH;

const DEFAULT_EXCLUDED_DIRS: &[&str] = &[
    ".git",
    ".gradle",
    "build",
    "dist",
    "node_modules",
    "__pycache__",
    ".venv",
    ".idea",
    ".vscode",
    ".dsh",
    "out",
    "target",
];

const BINARY_EXTENSIONS: &[&str] = &[
    ".png", ".jpg", ".jpeg", ".webp", ".gif", ".ico", ".zip", ".tar", ".gz", ".jar", ".aar",
    ".apk", ".so", ".dex", ".class", ".pdf", ".ttf", ".otf",
];

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GlobSearchResponse {
    pub ok: bool,
    pub paths: Vec<String>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FuzzyFileMatch {
    pub relative_path: String,
    pub score: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FuzzySearchResponse {
    pub ok: bool,
    pub matches: Vec<FuzzyFileMatch>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GrepHitDto {
    pub file: String,
    pub absolute_path: String,
    pub line: u64,
    pub preview: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GrepSearchResponse {
    pub ok: bool,
    pub hits: Vec<GrepHitDto>,
    pub error: Option<String>,
}

pub fn glob_files(
    root_path: &str,
    pattern: &str,
    case_sensitive: bool,
    respect_ignore: bool,
    max_results: usize,
) -> GlobSearchResponse {
    let root = PathBuf::from(root_path);
    if !root.is_dir() {
        return GlobSearchResponse {
            ok: true,
            paths: Vec::new(),
            error: None,
        };
    }
    let Ok(canonical_root) = root.canonicalize() else {
        return GlobSearchResponse {
            ok: false,
            paths: Vec::new(),
            error: Some(format!("Cannot canonicalize root: {root_path}")),
        };
    };

    let glob_set = match build_glob_set(pattern, case_sensitive) {
        Ok(set) => set,
        Err(err) => {
            return GlobSearchResponse {
                ok: false,
                paths: Vec::new(),
                error: Some(err),
            };
        }
    };

    let collected = collect_walked_files(&root, &canonical_root, respect_ignore, true);
    let mut matched: Vec<(u128, String)> = collected
        .into_iter()
        .filter_map(|(abs_path, rel_path)| {
            if glob_set.is_match(&rel_path) {
                let mtime_nanos = abs_path
                    .metadata()
                    .and_then(|m| m.modified())
                    .ok()
                    .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                    .map(|d| d.as_nanos())
                    .unwrap_or(0);
                Some((mtime_nanos, abs_path.to_string_lossy().into_owned()))
            } else {
                None
            }
        })
        .collect();

    // Newest-modified first, tie-broken deterministically by path.
    matched.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    let paths = matched
        .into_iter()
        .take(max_results)
        .map(|(_, path)| path)
        .collect();

    GlobSearchResponse {
        ok: true,
        paths,
        error: None,
    }
}

pub fn fuzzy_search_files(
    root_path: &str,
    query: &str,
    respect_ignore: bool,
    max_results: usize,
) -> FuzzySearchResponse {
    let root = PathBuf::from(root_path);
    if !root.is_dir() || max_results == 0 {
        return FuzzySearchResponse {
            ok: true,
            matches: Vec::new(),
            error: None,
        };
    }
    let Ok(canonical_root) = root.canonicalize() else {
        return FuzzySearchResponse {
            ok: false,
            matches: Vec::new(),
            error: Some(format!("Cannot canonicalize root: {root_path}")),
        };
    };

    let entries = collect_walked_files(&root, &canonical_root, respect_ignore, false);
    let trimmed_query = query.trim();

    if trimmed_query.is_empty() {
        let mut all: Vec<FuzzyFileMatch> = entries
            .into_iter()
            .map(|(_, rel)| FuzzyFileMatch {
                relative_path: rel,
                score: 0,
            })
            .collect();
        all.sort_by(|a, b| a.relative_path.cmp(&b.relative_path));
        all.truncate(max_results);
        return FuzzySearchResponse {
            ok: true,
            matches: all,
            error: None,
        };
    }

    let pattern = Pattern::parse(trimmed_query, CaseMatching::Smart, Normalization::Smart);
    let mut matcher = nucleo::Matcher::new(nucleo::Config::DEFAULT.match_paths());
    let mut buf = Vec::new();
    let mut scored = Vec::new();

    for (_, rel) in entries {
        buf.clear();
        let haystack = Utf32Str::new(&rel, &mut buf);
        if let Some(score) = pattern.score(haystack, &mut matcher) {
            scored.push(FuzzyFileMatch {
                relative_path: rel,
                score,
            });
        }
    }

    scored.sort_by(|a, b| {
        b.score
            .cmp(&a.score)
            .then_with(|| a.relative_path.len().cmp(&b.relative_path.len()))
            .then_with(|| a.relative_path.cmp(&b.relative_path))
    });
    scored.truncate(max_results);

    FuzzySearchResponse {
        ok: true,
        matches: scored,
        error: None,
    }
}

pub fn grep_search(
    root_path: &str,
    sub_path: &str,
    query: &str,
    include_glob: &str,
    case_sensitive: bool,
    fixed_strings: bool,
    max_matches: usize,
) -> GrepSearchResponse {
    if query.trim().is_empty() || max_matches == 0 {
        return GrepSearchResponse {
            ok: true,
            hits: Vec::new(),
            error: None,
        };
    }

    let workspace_root = PathBuf::from(root_path);
    let Ok(canonical_ws) = workspace_root.canonicalize() else {
        return GrepSearchResponse {
            ok: false,
            hits: Vec::new(),
            error: Some(format!("Cannot inspect root: {root_path}")),
        };
    };

    let search_root = if sub_path.trim().is_empty() {
        workspace_root.clone()
    } else {
        let candidate = Path::new(sub_path);
        if candidate.is_absolute() {
            candidate.to_path_buf()
        } else {
            workspace_root.join(candidate)
        }
    };
    let Ok(canonical_target) = search_root.canonicalize() else {
        return GrepSearchResponse {
            ok: true,
            hits: Vec::new(),
            error: None,
        };
    };
    if !canonical_target.starts_with(&canonical_ws) {
        return GrepSearchResponse {
            ok: false,
            hits: Vec::new(),
            error: Some("Search path escapes workspace boundary".to_string()),
        };
    }

    let matcher = match RegexMatcherBuilder::new()
        .case_insensitive(!case_sensitive)
        .fixed_strings(fixed_strings)
        .build(query)
    {
        Ok(m) => m,
        Err(err) => {
            return GrepSearchResponse {
                ok: false,
                hits: Vec::new(),
                error: Some(format!("Invalid regex pattern: {err}")),
            };
        }
    };

    let include_set = if include_glob.trim().is_empty() {
        None
    } else {
        match build_glob_set(include_glob, false) {
            Ok(set) => Some(set),
            Err(err) => {
                return GrepSearchResponse {
                    ok: false,
                    hits: Vec::new(),
                    error: Some(err),
                };
            }
        }
    };

    let mut candidate_files: Vec<PathBuf> = if search_root.is_file() {
        vec![search_root]
    } else {
        collect_walked_files(&search_root, &canonical_ws, true, false)
            .into_iter()
            .filter_map(|(abs, _)| {
                let rel = abs
                    .strip_prefix(&workspace_root)
                    .ok()
                    .map(normalize_separators)
                    .unwrap_or_else(|| abs.to_string_lossy().into_owned());
                if let Some(ref set) = include_set
                    && !set.is_match(&rel)
                {
                    return None;
                }
                Some(abs)
            })
            .collect()
    };
    candidate_files.sort();

    let mut searcher = SearcherBuilder::new()
        .binary_detection(BinaryDetection::quit(b'\x00'))
        .line_number(true)
        .build();

    let mut hits = Vec::new();
    for file in candidate_files {
        if hits.len() >= max_matches {
            break;
        }
        if !is_searchable_text_candidate(&file) {
            continue;
        }
        let rel = file
            .strip_prefix(&workspace_root)
            .ok()
            .map(normalize_separators)
            .unwrap_or_else(|| file.to_string_lossy().into_owned());
        let abs_str = file.to_string_lossy().into_owned();
        let remaining = max_matches - hits.len();
        let mut local_hits = Vec::new();
        let _ = searcher.search_path(
            &matcher,
            &file,
            UTF8(|line_num, line_text| {
                let trimmed: String = line_text.trim().chars().take(240).collect();
                local_hits.push(GrepHitDto {
                    file: rel.clone(),
                    absolute_path: abs_str.clone(),
                    line: line_num,
                    preview: trimmed,
                });
                Ok(local_hits.len() < remaining)
            }),
        );
        hits.extend(local_hits);
    }

    GrepSearchResponse {
        ok: true,
        hits,
        error: None,
    }
}

fn collect_walked_files(
    walk_root: &Path,
    boundary_canonical: &Path,
    respect_ignore: bool,
    with_mtime_filter: bool,
) -> Vec<(PathBuf, String)> {
    let mut builder = WalkBuilder::new(walk_root);
    let threads = std::thread::available_parallelism()
        .map(|n| n.get().clamp(2, 4))
        .unwrap_or(2);
    builder
        .threads(threads)
        .hidden(false)
        .follow_links(false)
        .require_git(false)
        .git_global(false)
        .git_ignore(respect_ignore)
        .git_exclude(respect_ignore)
        .ignore(respect_ignore)
        .parents(respect_ignore);
    if respect_ignore {
        builder.add_custom_ignore_filename(".geminiignore");
        builder.filter_entry(|entry| {
            if entry.depth() == 0 {
                return true;
            }
            let is_dir = entry.file_type().is_some_and(|ft| ft.is_dir());
            if is_dir
                && let Some(name) = entry.file_name().to_str()
                && DEFAULT_EXCLUDED_DIRS.contains(&name)
            {
                return false;
            }
            true
        });
    }

    let out = Arc::new(Mutex::new(Vec::<(PathBuf, String)>::new()));
    let seen = Arc::new(Mutex::new(HashSet::<String>::new()));
    let walk_root_buf = walk_root.to_path_buf();
    let boundary = boundary_canonical.to_path_buf();

    builder.build_parallel().run(|| {
        let out = Arc::clone(&out);
        let seen = Arc::clone(&seen);
        let walk_root = walk_root_buf.clone();
        let boundary = boundary.clone();
        Box::new(move |entry| {
            let Ok(entry) = entry else {
                return ignore::WalkState::Continue;
            };
            if !entry.file_type().is_some_and(|ft| ft.is_file()) {
                return ignore::WalkState::Continue;
            }
            let abs = entry.path();
            if entry.path_is_symlink() {
                let Ok(target) = abs.canonicalize() else {
                    return ignore::WalkState::Continue;
                };
                if !target.starts_with(&boundary) {
                    return ignore::WalkState::Continue;
                }
            }
            let _ = with_mtime_filter;
            let rel = abs
                .strip_prefix(&walk_root)
                .ok()
                .map(normalize_separators)
                .unwrap_or_else(|| abs.to_string_lossy().into_owned());
            if let Ok(mut guard) = seen.lock()
                && guard.insert(rel.clone())
                && let Ok(mut vec_guard) = out.lock()
            {
                vec_guard.push((abs.to_path_buf(), rel));
            }
            ignore::WalkState::Continue
        })
    });

    Arc::try_unwrap(out)
        .map(|m| m.into_inner().unwrap_or_default())
        .unwrap_or_else(|arc| arc.lock().map(|g| g.clone()).unwrap_or_default())
}

fn build_glob_set(raw_pattern: &str, case_sensitive: bool) -> Result<globset::GlobSet, String> {
    let cleaned = raw_pattern
        .trim()
        .trim_start_matches("./")
        .replace('\\', "/");
    let effective = if cleaned.is_empty() {
        "**/*".to_string()
    } else {
        cleaned
    };

    let mut set_builder = GlobSetBuilder::new();
    let mut primary = GlobBuilder::new(&effective);
    primary.case_insensitive(!case_sensitive);
    primary.literal_separator(true);
    set_builder.add(primary.build().map_err(|e| format!("Invalid glob: {e}"))?);

    // Match root files too when pattern is `**/*.kt` or bare `*.kt`.
    if !effective.contains('/') && !effective.starts_with("**") {
        let nested_pattern = format!("**/{effective}");
        let mut nested = GlobBuilder::new(&nested_pattern);
        nested.case_insensitive(!case_sensitive);
        nested.literal_separator(true);
        set_builder.add(nested.build().map_err(|e| format!("Invalid glob: {e}"))?);
    } else if let Some(rest) = effective.strip_prefix("**/") {
        let mut root_match = GlobBuilder::new(rest);
        root_match.case_insensitive(!case_sensitive);
        root_match.literal_separator(true);
        set_builder.add(
            root_match
                .build()
                .map_err(|e| format!("Invalid glob: {e}"))?,
        );
    }

    set_builder
        .build()
        .map_err(|e| format!("Failed compiling glob set: {e}"))
}

fn normalize_separators(path: &Path) -> String {
    path.to_string_lossy().replace('\\', "/")
}

fn is_searchable_text_candidate(path: &Path) -> bool {
    let Ok(meta) = path.metadata() else {
        return false;
    };
    if !meta.is_file() || meta.len() > 1_048_576 {
        return false;
    }
    let lower = path
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    !BINARY_EXTENSIONS.iter().any(|ext| lower.ends_with(ext))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::time::{Duration, SystemTime};

    #[test]
    fn glob_respects_gitignore_without_dot_git_and_sorts_newest_first() {
        let temp = std::env::temp_dir().join(format!(
            "ag_glob_test_{}_{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir_all(temp.join("src")).unwrap();
        fs::create_dir_all(temp.join("ignored_dir")).unwrap();
        fs::write(temp.join(".gitignore"), "ignored_dir/\n*.log\n!keep.log\n").unwrap();
        fs::write(temp.join("src/Alpha.kt"), "class Alpha").unwrap();
        std::thread::sleep(Duration::from_millis(20));
        fs::write(temp.join("src/Beta.kt"), "class Beta").unwrap();
        fs::write(temp.join("ignored_dir/Hidden.kt"), "class Hidden").unwrap();
        fs::write(temp.join("drop.log"), "drop").unwrap();
        fs::write(temp.join("keep.log"), "keep").unwrap();

        let res = glob_files(temp.to_str().unwrap(), "**/*.kt", false, true, 50);
        assert!(res.ok);
        let names: Vec<&str> = res
            .paths
            .iter()
            .map(|p| Path::new(p).file_name().unwrap().to_str().unwrap())
            .collect();
        assert_eq!(names, vec!["Beta.kt", "Alpha.kt"]);

        let all = glob_files(temp.to_str().unwrap(), "**/*.kt", false, false, 50);
        assert_eq!(all.paths.len(), 3);

        let logs = glob_files(temp.to_str().unwrap(), "*.log", false, true, 50);
        assert_eq!(logs.paths.len(), 1);
        assert!(logs.paths[0].ends_with("keep.log"));

        let _ = fs::remove_dir_all(&temp);
    }

    #[test]
    fn nucleo_fuzzy_and_grep_search_work_accurately() {
        let temp = std::env::temp_dir().join(format!(
            "ag_fuzzy_test_{}_{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir_all(temp.join("agent-kernel/policy")).unwrap();
        fs::write(
            temp.join("agent-kernel/policy/PolicyEngine.kt"),
            "class PolicyEngine {\n    fun evaluate() {}\n}\n",
        )
        .unwrap();
        fs::write(
            temp.join("agent-kernel/policy/ShellAstScanner.kt"),
            "object ShellAstScanner\n",
        )
        .unwrap();

        let fuzzy = fuzzy_search_files(temp.to_str().unwrap(), "pe.kt", true, 10);
        assert!(fuzzy.ok);
        assert_eq!(
            fuzzy.matches[0].relative_path,
            "agent-kernel/policy/PolicyEngine.kt"
        );

        let grep = grep_search(
            temp.to_str().unwrap(),
            "",
            "fun evaluate",
            "",
            false,
            true,
            20,
        );
        assert!(grep.ok);
        assert_eq!(grep.hits.len(), 1);
        assert_eq!(grep.hits[0].line, 2);

        let _ = fs::remove_dir_all(&temp);
    }
}
