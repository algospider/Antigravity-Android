use serde::{Deserialize, Serialize};
use tree_sitter::{Node, Parser, Tree};
use tree_sitter_bash::LANGUAGE as BASH;

const MAX_INPUT_BYTES: usize = 64 * 1024;
const MAX_WRAPPER_DEPTH: usize = 8;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum ParsedShellAction {
    Read {
        cmd: String,
        name: String,
        path: String,
    },
    ListFiles {
        cmd: String,
        path: Option<String>,
    },
    Search {
        cmd: String,
        query: Option<String>,
        path: Option<String>,
    },
    Unknown {
        cmd: String,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ShellAnalysisResult {
    pub parsed_ok: bool,
    pub is_word_only_safe_sequence: bool,
    pub segments: Vec<String>,
    pub word_only_commands: Vec<Vec<String>>,
    pub literal_commands: Vec<Vec<String>>,
    pub command_roots: Vec<String>,
    pub parsed_actions: Vec<ParsedShellAction>,
    pub canonical_approval_key: String,
    pub has_redirection: bool,
    pub has_command_substitution: bool,
    pub has_unclosed_quote: bool,
    pub is_opaque: bool,
    pub dangerous_match: Option<String>,
}

pub fn try_parse_shell(script: &str) -> Option<Tree> {
    let lang = BASH.into();
    let mut parser = Parser::new();
    parser.set_language(&lang).ok()?;
    parser.parse(script, None)
}

/// Strictly parses a script into word-only simple commands joined only by `&&`, `||`, `;`, or `|`.
/// Rejects redirections, substitutions, unquoted globs/braces/expansions, control flow, and syntax errors.
pub fn try_parse_word_only_commands_sequence(tree: &Tree, src: &str) -> Option<Vec<Vec<String>>> {
    if tree.root_node().has_error() {
        return None;
    }

    const ALLOWED_KINDS: &[&str] = &[
        "program",
        "list",
        "pipeline",
        "command",
        "command_name",
        "word",
        "string",
        "string_content",
        "raw_string",
        "number",
        "concatenation",
    ];
    const ALLOWED_PUNCT_TOKENS: &[&str] = &["&&", "||", ";", "|", "\"", "'"];

    let root = tree.root_node();
    let mut cursor = root.walk();
    let mut stack = vec![root];
    let mut command_nodes = Vec::new();
    while let Some(node) = stack.pop() {
        let kind = node.kind();
        if node.is_named() {
            if !ALLOWED_KINDS.contains(&kind) {
                return None;
            }
            if matches!(kind, "word" | "number") && !is_literal_word_or_number(node, src) {
                return None;
            }
            if kind == "command" {
                command_nodes.push(node);
            }
        } else {
            if kind.chars().any(|c| "&;|".contains(c)) && !ALLOWED_PUNCT_TOKENS.contains(&kind) {
                return None;
            }
            if !(ALLOWED_PUNCT_TOKENS.contains(&kind) || kind.trim().is_empty()) {
                return None;
            }
        }
        for child in node.children(&mut cursor) {
            stack.push(child);
        }
    }

    command_nodes.sort_by_key(Node::start_byte);

    let mut commands = Vec::with_capacity(command_nodes.len());
    for node in command_nodes {
        commands.push(parse_plain_command_from_node(node, src)?);
    }
    Some(commands)
}

pub fn parse_shell_script_into_commands(script: &str) -> Option<Vec<Vec<String>>> {
    let tree = try_parse_shell(script)?;
    try_parse_word_only_commands_sequence(&tree, script)
}

pub fn extract_bash_command(command: &[String]) -> Option<(&str, &str)> {
    let [shell, flag, script] = command else {
        return None;
    };
    if !matches!(flag.as_str(), "-lc" | "-c") {
        return None;
    }
    let basename = shell.rsplit(['/', '\\']).next().unwrap_or(shell);
    if matches!(basename, "bash" | "sh" | "zsh" | "dash" | "ash") {
        Some((shell, script))
    } else {
        None
    }
}

/// Extracts all statically-literal command vectors from every command node in a valid CST.
pub fn extract_literal_commands(tree: &Tree, src: &str) -> Vec<Vec<String>> {
    if tree.root_node().has_error() {
        return Vec::new();
    }
    let mut nodes = Vec::new();
    let mut stack = vec![tree.root_node()];
    while let Some(node) = stack.pop() {
        if node.kind() == "command" {
            nodes.push(node);
        }
        let mut cursor = node.walk();
        for child in node.named_children(&mut cursor) {
            stack.push(child);
        }
    }
    nodes.sort_by_key(Node::start_byte);
    nodes
        .into_iter()
        .filter_map(|node| parse_literal_command_from_node(node, src))
        .collect()
}

pub fn parse_literal_shell_word(node: Node<'_>, src: &str) -> Option<String> {
    match node.kind() {
        "word" | "number" if is_literal_word_or_number(node, src) => {
            Some(node.utf8_text(src.as_bytes()).ok()?.to_owned())
        }
        "string" => parse_double_quoted_string(node, src),
        "raw_string" => parse_raw_string(node, src),
        "concatenation" => {
            let mut concatenated = String::new();
            let mut cursor = node.walk();
            for part in node.named_children(&mut cursor) {
                concatenated.push_str(&parse_literal_shell_word(part, src)?);
            }
            (!concatenated.is_empty()).then_some(concatenated)
        }
        _ => None,
    }
}

pub fn analyze_shell(raw_command: &str) -> ShellAnalysisResult {
    let trimmed = raw_command.trim();
    if trimmed.is_empty() {
        return ShellAnalysisResult {
            parsed_ok: true,
            is_word_only_safe_sequence: true,
            segments: Vec::new(),
            word_only_commands: Vec::new(),
            literal_commands: Vec::new(),
            command_roots: Vec::new(),
            parsed_actions: Vec::new(),
            canonical_approval_key: String::new(),
            has_redirection: false,
            has_command_substitution: false,
            has_unclosed_quote: false,
            is_opaque: false,
            dangerous_match: None,
        };
    }
    if raw_command.len() > MAX_INPUT_BYTES {
        return ShellAnalysisResult {
            parsed_ok: false,
            is_word_only_safe_sequence: false,
            segments: vec![raw_command.chars().take(512).collect()],
            word_only_commands: Vec::new(),
            literal_commands: Vec::new(),
            command_roots: Vec::new(),
            parsed_actions: vec![ParsedShellAction::Unknown {
                cmd: trimmed.chars().take(240).collect(),
            }],
            canonical_approval_key: String::new(),
            has_redirection: false,
            has_command_substitution: true,
            has_unclosed_quote: false,
            is_opaque: true,
            dangerous_match: Some("Other".to_string()),
        };
    }

    let Some(tree) = try_parse_shell(raw_command) else {
        return ShellAnalysisResult {
            parsed_ok: false,
            is_word_only_safe_sequence: false,
            segments: vec![trimmed.to_string()],
            word_only_commands: Vec::new(),
            literal_commands: Vec::new(),
            command_roots: Vec::new(),
            parsed_actions: vec![ParsedShellAction::Unknown {
                cmd: trimmed.to_string(),
            }],
            canonical_approval_key: trimmed.to_string(),
            has_redirection: false,
            has_command_substitution: false,
            has_unclosed_quote: detect_unclosed_quote_heuristic(raw_command),
            is_opaque: true,
            dangerous_match: Some("Other".to_string()),
        };
    };

    let root = tree.root_node();
    let parsed_ok = !root.has_error();
    let word_only = if parsed_ok {
        try_parse_word_only_commands_sequence(&tree, raw_command)
    } else {
        None
    };
    let is_word_only_safe_sequence = word_only.is_some();
    let word_only_commands = word_only.unwrap_or_default();

    let mut has_redirection = false;
    let mut has_command_substitution = false;
    let mut stack = vec![root];
    while let Some(node) = stack.pop() {
        match node.kind() {
            "file_redirect" | "herestring_redirect" | "heredoc_redirect" => {
                has_redirection = true;
            }
            "command_substitution" | "process_substitution" => {
                has_command_substitution = true;
            }
            _ => {}
        }
        let mut cursor = node.walk();
        for child in node.children(&mut cursor) {
            stack.push(child);
        }
    }

    let literal_commands = extract_literal_commands(&tree, raw_command);
    let segments = if parsed_ok {
        collect_top_level_segments(root, raw_command)
    } else {
        split_segments_fallback(raw_command)
    };
    let has_unclosed_quote = !parsed_ok && detect_unclosed_quote_heuristic(raw_command);
    let is_opaque = !parsed_ok || has_unclosed_quote || has_command_substitution;

    // Inspect literal commands (and recurse through nested bash/sh/zsh/env/sudo/trap wrappers).
    let mut command_roots = Vec::new();
    let mut dangerous_match: Option<DangerousCommandMatch> = None;
    for cmd in &literal_commands {
        collect_unwrapped_roots(cmd, 0, &mut command_roots);
        if dangerous_match.is_none() {
            dangerous_match = dangerous_command_match_with_depth(cmd, 0);
        }
    }
    if command_roots.is_empty() && !segments.is_empty() {
        for seg in &segments {
            if let Some(tokens) = shlex::split(seg) {
                collect_unwrapped_roots(&tokens, 0, &mut command_roots);
                if dangerous_match.is_none() {
                    dangerous_match = dangerous_command_match_with_depth(&tokens, 0);
                }
            }
        }
    }

    let parsed_actions = summarize_parsed_actions(raw_command, &word_only_commands);
    let canonical_approval_key =
        compute_canonical_approval_key(trimmed, &word_only_commands, is_word_only_safe_sequence);

    ShellAnalysisResult {
        parsed_ok,
        is_word_only_safe_sequence,
        segments,
        word_only_commands,
        literal_commands,
        command_roots,
        parsed_actions,
        canonical_approval_key,
        has_redirection,
        has_command_substitution,
        has_unclosed_quote,
        is_opaque,
        dangerous_match: dangerous_match.map(|m| match m {
            DangerousCommandMatch::ForcedRm => "ForcedRm".to_string(),
            DangerousCommandMatch::Other => "Other".to_string(),
        }),
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum DangerousCommandMatch {
    ForcedRm,
    Other,
}

fn collect_unwrapped_roots(command: &[String], depth: usize, out: &mut Vec<String>) {
    if depth > MAX_WRAPPER_DEPTH || command.is_empty() {
        return;
    }

    let mut idx = 0;
    while idx < command.len() {
        let tok = &command[idx];
        if tok.contains('=')
            && !tok.starts_with('-')
            && !tok.starts_with('/')
            && !tok.starts_with("./")
        {
            idx += 1;
            continue;
        }
        let base = tok.rsplit('/').next().unwrap_or(tok);
        if base.is_empty() {
            idx += 1;
            continue;
        }

        match base {
            "sudo" | "doas" | "nohup" | "nice" | "timeout" | "command" | "exec" | "stdbuf"
            | "time" => {
                idx += 1;
                while idx < command.len()
                    && (command[idx].starts_with('-')
                        || (base == "env" && command[idx].contains('=')))
                {
                    idx += 1;
                }
                if idx < command.len() {
                    collect_unwrapped_roots(&command[idx..], depth + 1, out);
                }
                return;
            }
            "env" => {
                let next_idx = skip_env_prefix(&command[idx..]);
                if next_idx < command[idx..].len() {
                    collect_unwrapped_roots(&command[idx + next_idx..], depth + 1, out);
                }
                return;
            }
            "bash" | "sh" | "zsh" | "dash" | "ash" => {
                if let Some((_, script)) = extract_bash_command(&command[idx..]) {
                    if let Some(inner_tree) = try_parse_shell(script) {
                        let inner_cmds = extract_literal_commands(&inner_tree, script);
                        if !inner_cmds.is_empty() {
                            for inner in &inner_cmds {
                                collect_unwrapped_roots(inner, depth + 1, out);
                            }
                            return;
                        }
                    }
                    if let Some(tokens) = shlex::split(script)
                        && !tokens.is_empty()
                    {
                        collect_unwrapped_roots(&tokens, depth + 1, out);
                        return;
                    }
                }
                out.push(base.to_string());
                return;
            }
            "trap" => {
                let mut action_idx = idx + 1;
                if command.get(action_idx).is_some_and(|a| a == "--") {
                    action_idx += 1;
                }
                if let Some(action) = command.get(action_idx).filter(|a| !a.starts_with('-'))
                    && let Some(inner_tree) = try_parse_shell(action)
                {
                    for inner in &extract_literal_commands(&inner_tree, action) {
                        collect_unwrapped_roots(inner, depth + 1, out);
                    }
                }
                out.push(base.to_string());
                return;
            }
            _ => {
                out.push(base.to_string());
                return;
            }
        }
    }
}

fn dangerous_command_match_with_depth(
    command: &[String],
    depth: usize,
) -> Option<DangerousCommandMatch> {
    if depth > MAX_WRAPPER_DEPTH {
        return Some(DangerousCommandMatch::Other);
    }
    if command.is_empty() {
        return None;
    }

    let first_base = command
        .first()
        .and_then(|s| s.rsplit('/').next())
        .filter(|s| !s.is_empty());

    match first_base {
        Some("rm") if rm_args_include_force_option(&command[1..]) => {
            return Some(DangerousCommandMatch::ForcedRm);
        }
        Some("sudo") | Some("doas") => {
            let mut rest_idx = 1;
            while command
                .get(rest_idx)
                .is_some_and(|arg| arg.starts_with('-'))
            {
                rest_idx += 1;
            }
            return dangerous_command_match_with_depth(&command[rest_idx..], depth + 1);
        }
        Some("env") => {
            let next_idx = skip_env_prefix(command);
            return dangerous_command_match_with_depth(&command[next_idx..], depth + 1);
        }
        Some("trap") => {
            let mut action_idx = 1;
            if command.get(action_idx).is_some_and(|arg| arg == "--") {
                action_idx += 1;
            }
            if let Some(action) = command.get(action_idx).filter(|a| !a.starts_with('-')) {
                let shell_cmd = vec!["sh".to_string(), "-c".to_string(), action.clone()];
                return dangerous_command_match_with_depth(&shell_cmd, depth + 1);
            }
            return None;
        }
        _ => {}
    }

    if let Some((_, script)) = extract_bash_command(command) {
        if let Some(tree) = try_parse_shell(script) {
            if !tree.root_node().has_error() {
                for inner in extract_literal_commands(&tree, script) {
                    if let Some(m) = dangerous_command_match_with_depth(&inner, depth + 1) {
                        return Some(m);
                    }
                }
            }
        }
    }

    None
}

fn skip_env_prefix(command: &[String]) -> usize {
    let mut command_index = 1;
    while let Some(argument) = command.get(command_index) {
        if argument == "--" {
            command_index += 1;
            break;
        }
        if matches!(argument.as_str(), "-i" | "--ignore-environment")
            || argument
                .split_once('=')
                .is_some_and(|(name, _)| !name.is_empty() && !name.starts_with('-'))
        {
            command_index += 1;
            continue;
        }
        break;
    }
    command_index
}

fn rm_args_include_force_option(args: &[String]) -> bool {
    args.iter()
        .take_while(|arg| arg.as_str() != "--")
        .any(|arg| {
            arg == "--force"
                || arg
                    .strip_prefix('-')
                    .is_some_and(|flags| !flags.starts_with('-') && flags.contains('f'))
        })
}

fn collect_top_level_segments(root: Node<'_>, src: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cursor = root.walk();
    for child in root.named_children(&mut cursor) {
        collect_statement_segments(child, src, &mut out);
    }
    out
}

fn collect_statement_segments(node: Node<'_>, src: &str, out: &mut Vec<String>) {
    match node.kind() {
        "comment" => {}
        "list" | "pipeline" => {
            let mut cursor = node.walk();
            for child in node.named_children(&mut cursor) {
                collect_statement_segments(child, src, out);
            }
        }
        _ => {
            if let Ok(text) = node.utf8_text(src.as_bytes()) {
                let trimmed = text.trim();
                if !trimmed.is_empty() {
                    out.push(trimmed.to_string());
                }
            }
        }
    }
}

fn parse_plain_command_from_node(cmd: Node<'_>, src: &str) -> Option<Vec<String>> {
    if cmd.kind() != "command" {
        return None;
    }
    let mut words = Vec::new();
    let mut cursor = cmd.walk();
    for child in cmd.named_children(&mut cursor) {
        match child.kind() {
            "command_name" => {
                let word_node = child.named_child(0)?;
                if word_node.kind() != "word" {
                    return None;
                }
                words.push(word_node.utf8_text(src.as_bytes()).ok()?.to_owned());
            }
            "word" | "number" => {
                words.push(child.utf8_text(src.as_bytes()).ok()?.to_owned());
            }
            "string" => words.push(parse_double_quoted_string(child, src)?),
            "raw_string" => words.push(parse_raw_string(child, src)?),
            "concatenation" => {
                let mut concatenated = String::new();
                let mut concat_cursor = child.walk();
                for part in child.named_children(&mut concat_cursor) {
                    match part.kind() {
                        "word" | "number" => {
                            concatenated.push_str(part.utf8_text(src.as_bytes()).ok()?);
                        }
                        "string" => concatenated.push_str(&parse_double_quoted_string(part, src)?),
                        "raw_string" => concatenated.push_str(&parse_raw_string(part, src)?),
                        _ => return None,
                    }
                }
                if concatenated.is_empty() {
                    return None;
                }
                words.push(concatenated);
            }
            _ => return None,
        }
    }
    Some(words)
}

fn parse_literal_command_from_node(cmd: Node<'_>, src: &str) -> Option<Vec<String>> {
    if cmd.kind() != "command" {
        return None;
    }
    let mut words = Vec::new();
    let mut found_command_name = false;
    let mut cursor = cmd.walk();
    for child in cmd.named_children(&mut cursor) {
        if child.kind() == "command_name" {
            let command_name = parse_literal_shell_word(child.named_child(0)?, src)?;
            words.push(command_name);
            found_command_name = true;
        } else if found_command_name && let Some(word) = parse_literal_shell_word(child, src) {
            words.push(word);
        }
    }
    found_command_name.then_some(words)
}

fn is_literal_word_or_number(node: Node<'_>, src: &str) -> bool {
    if !matches!(node.kind(), "word" | "number") {
        return false;
    }
    let mut cursor = node.walk();
    node.named_children(&mut cursor).next().is_none()
        && node.utf8_text(src.as_bytes()).is_ok_and(|word| {
            !word.starts_with('=')
                && !word.contains(['{', '}', '*', '?', '[', ']', '\\', '~', '^', '#', '$', '`'])
        })
}

fn parse_double_quoted_string(node: Node<'_>, src: &str) -> Option<String> {
    if node.kind() != "string" {
        return None;
    }
    let mut cursor = node.walk();
    for part in node.named_children(&mut cursor) {
        if part.kind() != "string_content" {
            return None;
        }
    }
    let raw = node.utf8_text(src.as_bytes()).ok()?;
    let stripped = raw.strip_prefix('"')?.strip_suffix('"')?;
    if stripped
        .as_bytes()
        .windows(2)
        .any(|pair| pair[0] == b'\\' && matches!(pair[1], b'$' | b'`' | b'"' | b'\\' | b'\n'))
    {
        return None;
    }
    Some(stripped.to_owned())
}

fn parse_raw_string(node: Node<'_>, src: &str) -> Option<String> {
    if node.kind() != "raw_string" {
        return None;
    }
    let raw_string = node.utf8_text(src.as_bytes()).ok()?;
    raw_string
        .strip_prefix('\'')
        .and_then(|s| s.strip_suffix('\''))
        .map(str::to_owned)
}

fn detect_unclosed_quote_heuristic(raw: &str) -> bool {
    let mut in_single = false;
    let mut in_double = false;
    let mut escaped = false;
    let chars: Vec<char> = raw.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        let c = chars[i];
        if escaped {
            escaped = false;
            i += 1;
            continue;
        }
        if c == '\\' && !in_single {
            escaped = true;
            i += 1;
            continue;
        }
        if c == '\'' && !in_double {
            in_single = !in_single;
        } else if c == '"' && !in_single {
            in_double = !in_double;
        }
        i += 1;
    }
    in_single || in_double || escaped
}

fn split_segments_fallback(raw: &str) -> Vec<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        Vec::new()
    } else {
        vec![trimmed.to_string()]
    }
}

fn compute_canonical_approval_key(
    trimmed: &str,
    word_only: &[Vec<String>],
    is_word_only_safe: bool,
) -> String {
    if is_word_only_safe
        && let [single] = word_only
        && let Some((_, inner_script)) = extract_bash_command(single)
        && let Some(inner_cmds) = parse_shell_script_into_commands(inner_script)
        && let [inner_single] = inner_cmds.as_slice()
    {
        return shlex::try_join(inner_single.iter().map(String::as_str))
            .unwrap_or_else(|_| inner_single.join(" "));
    }
    if is_word_only_safe
        && let [single] = word_only
        && let Some((_, inner_script)) = extract_bash_command(single)
    {
        let flag = single.get(1).map(String::as_str).unwrap_or("-lc");
        return format!("__shell_script__:{flag}:{inner_script}");
    }
    if let Some(tokens) = shlex::split(trimmed)
        && let Some((_, inner_script)) = extract_bash_command(&tokens)
    {
        if let Some(inner_cmds) = parse_shell_script_into_commands(inner_script)
            && let [inner_single] = inner_cmds.as_slice()
        {
            return shlex::try_join(inner_single.iter().map(String::as_str))
                .unwrap_or_else(|_| inner_single.join(" "));
        }
        let flag = tokens.get(1).map(String::as_str).unwrap_or("-lc");
        return format!("__shell_script__:{flag}:{inner_script}");
    }
    if is_word_only_safe && !word_only.is_empty() {
        return word_only
            .iter()
            .map(|c| shlex::try_join(c.iter().map(String::as_str)).unwrap_or_else(|_| c.join(" ")))
            .collect::<Vec<_>>()
            .join(" && ");
    }
    trimmed.to_string()
}

fn summarize_parsed_actions(
    raw_command: &str,
    word_only: &[Vec<String>],
) -> Vec<ParsedShellAction> {
    let trimmed = raw_command.trim();
    if trimmed.is_empty() {
        return Vec::new();
    }

    let commands: Vec<Vec<String>> = if word_only.len() == 1
        && let Some((_, inner_script)) = extract_bash_command(&word_only[0])
    {
        let Some(inner) = parse_shell_script_into_commands(inner_script) else {
            return vec![ParsedShellAction::Unknown {
                cmd: inner_script.to_string(),
            }];
        };
        inner
    } else if !word_only.is_empty() {
        word_only.to_vec()
    } else if let Some(toks) = shlex::split(trimmed)
        && let Some((_, inner_script)) = extract_bash_command(&toks)
    {
        let Some(inner) = parse_shell_script_into_commands(inner_script) else {
            return vec![ParsedShellAction::Unknown {
                cmd: inner_script.to_string(),
            }];
        };
        inner
    } else {
        return vec![ParsedShellAction::Unknown {
            cmd: trimmed.to_string(),
        }];
    };

    let filtered: Vec<Vec<String>> = commands
        .into_iter()
        .filter(|tokens| !is_small_formatting_command(tokens))
        .collect();
    if filtered.is_empty() {
        return vec![ParsedShellAction::Unknown {
            cmd: trimmed.to_string(),
        }];
    }

    let mut actions = Vec::new();
    let mut cwd: Option<String> = None;
    for tokens in &filtered {
        if let Some((head, tail)) = tokens.split_first()
            && head == "cd"
        {
            if let Some(dir) = tail.iter().find(|t| !t.starts_with('-')) {
                cwd = Some(match &cwd {
                    Some(base) => join_posix_path(base, dir),
                    None => dir.clone(),
                });
            }
            continue;
        }
        let action = summarize_main_tokens(tokens);
        let adjusted = match action {
            ParsedShellAction::Read { cmd, name, path } => {
                let full_path = match &cwd {
                    Some(base) => join_posix_path(base, &path),
                    None => path,
                };
                ParsedShellAction::Read {
                    cmd,
                    name,
                    path: full_path,
                }
            }
            ParsedShellAction::ListFiles { cmd, path } => {
                let full_path = path.map(|p| short_display_path(&p));
                ParsedShellAction::ListFiles {
                    cmd,
                    path: full_path,
                }
            }
            other => other,
        };
        if actions.last() != Some(&adjusted) {
            actions.push(adjusted);
        }
    }

    if actions.is_empty()
        || actions
            .iter()
            .any(|a| matches!(a, ParsedShellAction::Unknown { .. }))
    {
        return vec![ParsedShellAction::Unknown {
            cmd: trimmed.to_string(),
        }];
    }
    actions
}

fn summarize_main_tokens(tokens: &[String]) -> ParsedShellAction {
    let joined =
        shlex::try_join(tokens.iter().map(String::as_str)).unwrap_or_else(|_| tokens.join(" "));
    let Some((raw_head, tail)) = tokens.split_first() else {
        return ParsedShellAction::Unknown { cmd: joined };
    };
    let head = raw_head.rsplit('/').next().unwrap_or(raw_head.as_str());
    match head {
        "ls" | "eza" | "exa" | "tree" | "du" => {
            let flags_with_vals: &[&str] = match head {
                "ls" => &[
                    "-I",
                    "-w",
                    "--block-size",
                    "--format",
                    "--time-style",
                    "--color",
                ],
                "tree" => &["-L", "-P", "-I", "--charset", "--filelimit", "--sort"],
                "du" => &["-d", "--max-depth", "-B", "--block-size", "--exclude"],
                _ => &["-I", "--ignore-glob", "--color", "--sort"],
            };
            let path =
                first_non_flag_operand(tail, flags_with_vals).map(|p| short_display_path(&p));
            ParsedShellAction::ListFiles { cmd: joined, path }
        }
        "rg" | "rga" | "grep" | "egrep" | "fgrep" | "ag" | "ack" => {
            let has_files_flag =
                (head == "rg" || head == "rga") && tail.iter().any(|a| a == "--files");
            let positional = skip_flag_values(
                tail,
                &[
                    "-g",
                    "--glob",
                    "--iglob",
                    "-t",
                    "--type",
                    "-m",
                    "--max-count",
                    "-A",
                    "-B",
                    "-C",
                    "--context",
                    "--max-depth",
                    "-e",
                    "-f",
                ],
            );
            if has_files_flag {
                ParsedShellAction::ListFiles {
                    cmd: joined,
                    path: positional.first().map(|p| short_display_path(p)),
                }
            } else {
                ParsedShellAction::Search {
                    cmd: joined,
                    query: positional.first().cloned(),
                    path: positional.get(1).map(|p| short_display_path(p)),
                }
            }
        }
        "git" => match tail.split_first() {
            Some((sub, sub_tail)) if sub == "grep" => {
                let pos = skip_flag_values(sub_tail, &["-e", "-f"]);
                ParsedShellAction::Search {
                    cmd: joined,
                    query: pos.first().cloned(),
                    path: pos.get(1).map(|p| short_display_path(p)),
                }
            }
            Some((sub, sub_tail)) if sub == "ls-files" => {
                let pos = skip_flag_values(sub_tail, &["--exclude", "--exclude-from"]);
                ParsedShellAction::ListFiles {
                    cmd: joined,
                    path: pos.first().map(|p| short_display_path(p)),
                }
            }
            _ => ParsedShellAction::Unknown { cmd: joined },
        },
        "find" => {
            let path = tail
                .iter()
                .find(|a| !a.starts_with('-') && !matches!(a.as_str(), "!" | "(" | ")"));
            let mut query = None;
            for (idx, tok) in tail.iter().enumerate() {
                if matches!(tok.as_str(), "-name" | "-iname" | "-path" | "-regex")
                    && let Some(val) = tail.get(idx + 1)
                {
                    query = Some(val.clone());
                    break;
                }
            }
            if query.is_some() {
                ParsedShellAction::Search {
                    cmd: joined,
                    query,
                    path: path.map(|p| short_display_path(p)),
                }
            } else {
                ParsedShellAction::ListFiles {
                    cmd: joined,
                    path: path.map(|p| short_display_path(p)),
                }
            }
        }
        "cat" | "bat" | "batcat" | "less" | "more" => {
            if let Some(p) =
                first_non_flag_operand(tail, &["--theme", "--language", "--style", "--line-range"])
            {
                ParsedShellAction::Read {
                    cmd: joined,
                    name: short_display_path(&p),
                    path: p,
                }
            } else {
                ParsedShellAction::Unknown { cmd: joined }
            }
        }
        "head" | "tail" | "nl" => {
            if let Some(p) =
                first_non_flag_operand(tail, &["-n", "-c", "-s", "-w", "-v", "-i", "-b"])
            {
                ParsedShellAction::Read {
                    cmd: joined,
                    name: short_display_path(&p),
                    path: p,
                }
            } else {
                ParsedShellAction::Unknown { cmd: joined }
            }
        }
        "sed" => {
            let has_in_place = tail
                .iter()
                .any(|t| t == "-i" || t.starts_with("-i") || t == "--in-place");
            if !has_in_place && tail.iter().any(|t| t == "-n") {
                let pos = skip_flag_values(tail, &["-e", "-f", "--expression", "--file"]);
                if let Some(file) = pos.iter().rev().find(|tok| !tok.ends_with('p')) {
                    return ParsedShellAction::Read {
                        cmd: joined,
                        name: short_display_path(file),
                        path: (*file).clone(),
                    };
                }
            }
            ParsedShellAction::Unknown { cmd: joined }
        }
        _ => ParsedShellAction::Unknown { cmd: joined },
    }
}

fn is_small_formatting_command(tokens: &[String]) -> bool {
    let Some((head, tail)) = tokens.split_first() else {
        return false;
    };
    match head.as_str() {
        "wc" | "tr" | "cut" | "sort" | "uniq" | "column" | "yes" | "printf" | "true" => true,
        "head" | "tail" => {
            let pos = skip_flag_values(tail, &["-n", "-c"]);
            pos.is_empty()
        }
        "sed" => {
            let has_in_place = tail.iter().any(|t| t == "-i" || t == "--in-place");
            let is_range_read = tail.iter().any(|t| t == "-n");
            !has_in_place && !is_range_read
        }
        _ => false,
    }
}

fn skip_flag_values(args: &[String], flags_with_vals: &[&str]) -> Vec<String> {
    let mut out = Vec::new();
    let mut skip_next = false;
    for arg in args {
        if skip_next {
            skip_next = false;
            continue;
        }
        if arg == "--" {
            continue;
        }
        if flags_with_vals.contains(&arg.as_str()) {
            skip_next = true;
            continue;
        }
        if !arg.starts_with('-') {
            out.push(arg.clone());
        }
    }
    out
}

fn first_non_flag_operand(args: &[String], flags_with_vals: &[&str]) -> Option<String> {
    skip_flag_values(args, flags_with_vals).into_iter().next()
}

fn short_display_path(path: &str) -> String {
    let normalized = path.replace('\\', "/");
    let trimmed = normalized.trim_end_matches('/');
    trimmed
        .split('/')
        .rev()
        .find(|p| !p.is_empty() && !matches!(*p, "build" | "dist" | "node_modules" | "src"))
        .map(str::to_string)
        .unwrap_or_else(|| trimmed.to_string())
}

fn join_posix_path(base: &str, rel: &str) -> String {
    if rel.starts_with('/') || base.is_empty() {
        return rel.to_string();
    }
    format!("{}/{}", base.trim_end_matches('/'), rel)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn splits_safe_pipeline_and_extracts_words() {
        let res = analyze_shell("git status && ls -la src");
        assert!(res.parsed_ok);
        assert!(res.is_word_only_safe_sequence);
        assert_eq!(res.segments, vec!["git status", "ls -la src"]);
        assert_eq!(res.command_roots, vec!["git", "ls"]);
        assert!(!res.has_redirection);
        assert!(!res.has_command_substitution);
        assert_eq!(res.dangerous_match, None);
    }

    #[test]
    fn detects_nested_dangerous_commands_across_control_flow_and_wrappers() {
        let wrapped = analyze_shell("bash -c 'rm -rf /'");
        assert_eq!(wrapped.command_roots, vec!["rm"]);
        assert_eq!(wrapped.dangerous_match.as_deref(), Some("ForcedRm"));

        let loop_rm =
            analyze_shell(r#"bash -lc 'for t in /tmp/a /tmp/b; do env X=1 rm --force "$t"; done'"#);
        assert_eq!(loop_rm.dangerous_match.as_deref(), Some("ForcedRm"));
    }

    #[test]
    fn rejects_runtime_expansions_and_fails_closed_on_unclosed_quotes() {
        let glob = analyze_shell("find . -del*");
        assert!(glob.parsed_ok);
        assert!(!glob.is_word_only_safe_sequence);

        let unclosed = analyze_shell("echo 'unterminated");
        assert!(!unclosed.parsed_ok);
        assert!(unclosed.has_unclosed_quote);
        assert!(unclosed.is_opaque);
    }

    #[test]
    fn ignores_redirection_inside_quotes_or_comments() {
        let quoted = analyze_shell("echo 'a > b' # comment > foo");
        assert!(quoted.parsed_ok);
        assert!(!quoted.has_redirection);

        let real = analyze_shell("echo $(whoami) > out.txt");
        assert!(real.parsed_ok);
        assert!(real.has_command_substitution);
        assert!(real.has_redirection);
    }

    #[test]
    fn classifies_semantic_actions_and_canonical_approval_key() {
        let read_res = analyze_shell("/bin/bash -lc 'cd app/src && cat Main.kt'");
        assert!(read_res.is_word_only_safe_sequence);
        assert_eq!(
            read_res.parsed_actions,
            vec![ParsedShellAction::Read {
                cmd: "cat Main.kt".to_string(),
                name: "Main.kt".to_string(),
                path: "app/src/Main.kt".to_string(),
            }]
        );
        assert_eq!(
            analyze_shell("bash -lc 'git   status'").canonical_approval_key,
            analyze_shell("/bin/zsh -c 'git status'").canonical_approval_key
        );

        let search_res = analyze_shell("rg -n PolicyEngine agent-kernel | head -n 20");
        assert_eq!(
            search_res.parsed_actions,
            vec![ParsedShellAction::Search {
                cmd: "rg -n PolicyEngine agent-kernel".to_string(),
                query: Some("PolicyEngine".to_string()),
                path: Some("agent-kernel".to_string()),
            }]
        );
    }
}
