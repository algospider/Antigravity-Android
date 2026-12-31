use caseless::Caseless;
use multimap::MultiMap;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fs::OpenOptions;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;
use std::sync::Arc;
use unicode_normalization::UnicodeNormalization;

use crate::shell_ast::{analyze_shell, parse_shell_script_into_commands};

#[derive(Clone, Copy, Debug, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum RuleDecision {
    Allow,
    Prompt,
    Forbidden,
}

impl RuleDecision {
    fn parse(raw: &str) -> Result<Self, String> {
        match raw {
            "allow" => Ok(Self::Allow),
            "prompt" => Ok(Self::Prompt),
            "forbidden" | "deny" => Ok(Self::Forbidden),
            other => Err(format!("invalid rule decision '{other}'")),
        }
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
enum PatternToken {
    Single(String),
    Alts(Vec<String>),
}

impl PatternToken {
    fn alternatives(&self) -> &[String] {
        match self {
            Self::Single(s) => std::slice::from_ref(s),
            Self::Alts(alts) => alts,
        }
    }
}

#[derive(Clone, Debug)]
struct PrefixRule {
    canonical_matching: bool,
    first: Arc<str>,
    rest: Arc<[PatternToken]>,
    decision: RuleDecision,
    justification: Option<String>,
}

impl PrefixRule {
    fn tokens_equal(&self, a: &str, b: &str) -> bool {
        if self.canonical_matching {
            a.nfd()
                .default_case_fold()
                .nfd()
                .eq(b.nfd().default_case_fold().nfd())
        } else {
            a == b
        }
    }

    fn matches(&self, cmd: &[String]) -> Option<MatchedPrefixDto> {
        let len = self.rest.len() + 1;
        if cmd.len() < len || !self.tokens_equal(&cmd[0], &self.first) {
            return None;
        }
        for (pat, tok) in self.rest.iter().zip(&cmd[1..len]) {
            if !pat
                .alternatives()
                .iter()
                .any(|alt| self.tokens_equal(alt, tok))
            {
                return None;
            }
        }
        Some(MatchedPrefixDto {
            prefix: cmd[..len].to_vec(),
            decision: self.decision,
            justification: self.justification.clone(),
        })
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StarlarkRuleFileInput {
    pub identifier: String,
    pub content: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct MatchedPrefixDto {
    pub prefix: Vec<String>,
    pub decision: RuleDecision,
    pub justification: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StarlarkEvaluationResponse {
    pub ok: bool,
    pub matched: bool,
    pub decision: Option<RuleDecision>,
    pub matched_rules: Vec<MatchedPrefixDto>,
    pub justification: Option<String>,
    pub error: Option<String>,
}

#[derive(Debug, Clone)]
enum DslValue {
    Str(String),
    Bool(bool),
    NoneVal,
    List(Vec<DslValue>),
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum Tok {
    Ident(String),
    Str(String),
    LParen,
    RParen,
    LBracket,
    RBracket,
    Comma,
    Eq,
    Plus,
    Eof,
}

struct Lexer<'a> {
    src: &'a [u8],
    pos: usize,
    line: usize,
}

impl<'a> Lexer<'a> {
    fn new(input: &'a str) -> Self {
        Self {
            src: input.as_bytes(),
            pos: 0,
            line: 1,
        }
    }

    fn skip_ws_and_comments(&mut self) {
        while self.pos < self.src.len() {
            let b = self.src[self.pos];
            if b == b'\n' {
                self.line += 1;
                self.pos += 1;
            } else if b.is_ascii_whitespace() {
                self.pos += 1;
            } else if b == b'#' {
                while self.pos < self.src.len() && self.src[self.pos] != b'\n' {
                    self.pos += 1;
                }
            } else {
                break;
            }
        }
    }

    fn next_token(&mut self) -> Result<(Tok, usize), String> {
        self.skip_ws_and_comments();
        if self.pos >= self.src.len() {
            return Ok((Tok::Eof, self.line));
        }
        let line = self.line;
        let b = self.src[self.pos];
        match b {
            b'(' => {
                self.pos += 1;
                Ok((Tok::LParen, line))
            }
            b')' => {
                self.pos += 1;
                Ok((Tok::RParen, line))
            }
            b'[' => {
                self.pos += 1;
                Ok((Tok::LBracket, line))
            }
            b']' => {
                self.pos += 1;
                Ok((Tok::RBracket, line))
            }
            b',' => {
                self.pos += 1;
                Ok((Tok::Comma, line))
            }
            b'=' => {
                self.pos += 1;
                Ok((Tok::Eq, line))
            }
            b'+' => {
                self.pos += 1;
                Ok((Tok::Plus, line))
            }
            b'"' | b'\'' => self.lex_string(line).map(|s| (Tok::Str(s), line)),
            _ if b.is_ascii_alphabetic() || b == b'_' => {
                let start = self.pos;
                while self.pos < self.src.len()
                    && (self.src[self.pos].is_ascii_alphanumeric() || self.src[self.pos] == b'_')
                {
                    self.pos += 1;
                }
                let ident = std::str::from_utf8(&self.src[start..self.pos])
                    .map_err(|_| format!("line {line}: invalid UTF-8 in identifier"))?;
                Ok((Tok::Ident(ident.to_string()), line))
            }
            other => Err(format!(
                "line {line}: unexpected character '{}'",
                other as char
            )),
        }
    }

    fn lex_string(&mut self, start_line: usize) -> Result<String, String> {
        let quote = self.src[self.pos];
        let triple = self.src.get(self.pos..self.pos + 3) == Some(&[quote, quote, quote]);
        self.pos += if triple { 3 } else { 1 };

        let mut out = String::new();
        while self.pos < self.src.len() {
            if triple && self.src.get(self.pos..self.pos + 3) == Some(&[quote, quote, quote]) {
                self.pos += 3;
                return Ok(out);
            }
            let b = self.src[self.pos];
            if !triple && b == quote {
                self.pos += 1;
                return Ok(out);
            }
            if !triple && b == b'\n' {
                return Err(format!("line {start_line}: unterminated string literal"));
            }
            if b == b'\\' {
                self.pos += 1;
                if self.pos >= self.src.len() {
                    return Err(format!("line {start_line}: trailing escape in string"));
                }
                let esc = self.src[self.pos];
                self.pos += 1;
                match esc {
                    b'n' => out.push('\n'),
                    b'r' => out.push('\r'),
                    b't' => out.push('\t'),
                    b'\\' => out.push('\\'),
                    b'\'' => out.push('\''),
                    b'"' => out.push('"'),
                    b'\n' => self.line += 1,
                    other => {
                        out.push('\\');
                        out.push(other as char);
                    }
                }
                continue;
            }
            if b == b'\n' {
                self.line += 1;
            }
            let s = std::str::from_utf8(&self.src[self.pos..])
                .map_err(|_| format!("line {start_line}: invalid UTF-8 in string"))?;
            let ch = s.chars().next().ok_or("unexpected EOF")?;
            out.push(ch);
            self.pos += ch.len_utf8();
        }
        Err(format!("line {start_line}: unterminated string literal"))
    }
}

struct Parser {
    tokens: Vec<(Tok, usize)>,
    idx: usize,
    env: HashMap<String, DslValue>,
    rules: MultiMap<String, PrefixRule>,
}

impl Parser {
    fn new(input: &str) -> Result<Self, String> {
        let mut lexer = Lexer::new(input);
        let mut tokens = Vec::new();
        loop {
            let (tok, line) = lexer.next_token()?;
            let done = tok == Tok::Eof;
            tokens.push((tok, line));
            if done {
                break;
            }
        }
        Ok(Self {
            tokens,
            idx: 0,
            env: HashMap::new(),
            rules: MultiMap::new(),
        })
    }

    fn peek(&self) -> &(Tok, usize) {
        self.tokens
            .get(self.idx)
            .unwrap_or_else(|| self.tokens.last().expect("EOF present"))
    }

    fn peek_next(&self) -> Option<&Tok> {
        self.tokens.get(self.idx + 1).map(|(t, _)| t)
    }

    fn advance(&mut self) -> (Tok, usize) {
        let pair = self.peek().clone();
        if self.idx + 1 < self.tokens.len() {
            self.idx += 1;
        }
        pair
    }

    fn parse_file(&mut self) -> Result<(), String> {
        while self.peek().0 != Tok::Eof {
            let (tok, line) = self.peek().clone();
            match tok {
                Tok::Ident(name) if self.peek_next() == Some(&Tok::Eq) => {
                    self.advance();
                    self.advance();
                    let val = self.parse_expr()?;
                    self.env.insert(name, val);
                }
                Tok::Ident(name) if self.peek_next() == Some(&Tok::LParen) => {
                    self.advance();
                    let (pos_args, kw_args) = self.parse_call_args()?;
                    self.eval_call(&name, line, pos_args, kw_args)?;
                }
                other => {
                    return Err(format!("line {line}: unexpected top-level token {other:?}"));
                }
            }
        }
        Ok(())
    }

    fn parse_expr(&mut self) -> Result<DslValue, String> {
        let mut left = self.parse_primary()?;
        while self.peek().0 == Tok::Plus {
            let (_, line) = self.advance();
            let right = self.parse_primary()?;
            left = match (left, right) {
                (DslValue::Str(mut a), DslValue::Str(b)) => {
                    a.push_str(&b);
                    DslValue::Str(a)
                }
                (DslValue::List(mut a), DslValue::List(b)) => {
                    a.extend(b);
                    DslValue::List(a)
                }
                _ => return Err(format!("line {line}: unsupported `+` operand types")),
            };
        }
        Ok(left)
    }

    fn parse_primary(&mut self) -> Result<DslValue, String> {
        let (tok, line) = self.advance();
        match tok {
            Tok::Str(s) => Ok(DslValue::Str(s)),
            Tok::Ident(id) => match id.as_str() {
                "True" => Ok(DslValue::Bool(true)),
                "False" => Ok(DslValue::Bool(false)),
                "None" => Ok(DslValue::NoneVal),
                other => self
                    .env
                    .get(other)
                    .cloned()
                    .ok_or_else(|| format!("line {line}: unknown identifier '{other}'")),
            },
            Tok::LBracket => {
                let mut items = Vec::new();
                while self.peek().0 != Tok::RBracket {
                    if self.peek().0 == Tok::Eof {
                        return Err(format!("line {line}: unclosed '[' list literal"));
                    }
                    items.push(self.parse_expr()?);
                    if self.peek().0 == Tok::Comma {
                        self.advance();
                    } else if self.peek().0 != Tok::RBracket {
                        let (_, bad_line) = self.peek();
                        return Err(format!("line {bad_line}: expected ',' or ']' in list"));
                    }
                }
                self.advance();
                Ok(DslValue::List(items))
            }
            other => Err(format!("line {line}: expected expression, found {other:?}")),
        }
    }

    fn parse_call_args(&mut self) -> Result<(Vec<DslValue>, HashMap<String, DslValue>), String> {
        let (_, open_line) = self.advance();
        let mut pos_args = Vec::new();
        let mut kw_args = HashMap::new();
        while self.peek().0 != Tok::RParen {
            if self.peek().0 == Tok::Eof {
                return Err(format!("line {open_line}: unclosed '(' argument list"));
            }
            if let Tok::Ident(kw) = &self.peek().0
                && self.peek_next() == Some(&Tok::Eq)
            {
                let key = kw.clone();
                self.advance();
                self.advance();
                let val = self.parse_expr()?;
                kw_args.insert(key, val);
            } else {
                pos_args.push(self.parse_expr()?);
            }
            if self.peek().0 == Tok::Comma {
                self.advance();
            } else if self.peek().0 != Tok::RParen {
                let (_, bad_line) = self.peek();
                return Err(format!("line {bad_line}: expected ',' or ')' in call"));
            }
        }
        self.advance();
        Ok((pos_args, kw_args))
    }

    fn eval_call(
        &mut self,
        name: &str,
        line: usize,
        pos_args: Vec<DslValue>,
        kw_args: HashMap<String, DslValue>,
    ) -> Result<(), String> {
        match name {
            "prefix_rule" => self.handle_prefix_rule(line, pos_args, kw_args),
            "network_rule" => self.handle_network_rule(line, pos_args, kw_args),
            "host_executable" => Ok(()),
            other => Err(format!("line {line}: unsupported rule builtin '{other}'")),
        }
    }

    fn handle_network_rule(
        &self,
        line: usize,
        pos: Vec<DslValue>,
        kw: HashMap<String, DslValue>,
    ) -> Result<(), String> {
        let host = kw
            .get("host")
            .or_else(|| pos.first())
            .and_then(|v| match v {
                DslValue::Str(s) => Some(s.as_str()),
                _ => None,
            })
            .ok_or_else(|| format!("line {line}: network_rule requires string host"))?;
        let protocol = kw
            .get("protocol")
            .or_else(|| pos.get(1))
            .and_then(|v| match v {
                DslValue::Str(s) => Some(s.as_str()),
                _ => None,
            })
            .ok_or_else(|| format!("line {line}: network_rule requires string protocol"))?;
        let decision = kw
            .get("decision")
            .or_else(|| pos.get(2))
            .and_then(|v| match v {
                DslValue::Str(s) => Some(s.as_str()),
                _ => None,
            })
            .ok_or_else(|| format!("line {line}: network_rule requires string decision"))?;
        if host.trim().is_empty() || protocol.trim().is_empty() {
            return Err(format!(
                "line {line}: network_rule host and protocol cannot be empty"
            ));
        }
        let _ = RuleDecision::parse(decision).map_err(|e| format!("line {line}: {e}"))?;
        Ok(())
    }

    fn handle_prefix_rule(
        &mut self,
        line: usize,
        pos: Vec<DslValue>,
        kw: HashMap<String, DslValue>,
    ) -> Result<(), String> {
        let pattern_val = kw
            .get("pattern")
            .or_else(|| pos.first())
            .ok_or_else(|| format!("line {line}: prefix_rule missing 'pattern'"))?;
        let pattern_list = match pattern_val {
            DslValue::List(items) if !items.is_empty() => items,
            _ => return Err(format!("line {line}: pattern must be a non-empty list")),
        };
        let tokens: Vec<PatternToken> = pattern_list
            .iter()
            .map(|item| parse_pattern_token(line, item))
            .collect::<Result<_, _>>()?;

        let decision_val = kw.get("decision").or_else(|| pos.get(1));
        let decision = match decision_val {
            None | Some(DslValue::NoneVal) => RuleDecision::Allow,
            Some(DslValue::Str(raw)) => {
                RuleDecision::parse(raw).map_err(|e| format!("line {line}: {e}"))?
            }
            Some(_) => return Err(format!("line {line}: decision must be string")),
        };

        let justification = match kw.get("justification") {
            None | Some(DslValue::NoneVal) => None,
            Some(DslValue::Str(s)) if !s.trim().is_empty() => Some(s.clone()),
            Some(DslValue::Str(_)) => {
                return Err(format!("line {line}: justification cannot be empty"));
            }
            Some(_) => return Err(format!("line {line}: justification must be string")),
        };

        let canonical_matching = match kw.get("canonical_matching") {
            None | Some(DslValue::NoneVal) => false,
            Some(DslValue::Bool(b)) => *b,
            Some(_) => return Err(format!("line {line}: canonical_matching must be bool")),
        };

        let matches = kw
            .get("match")
            .map(|v| parse_examples(line, v))
            .transpose()?
            .unwrap_or_default();
        let not_matches = kw
            .get("not_match")
            .map(|v| parse_examples(line, v))
            .transpose()?
            .unwrap_or_default();

        let (first, rest) = tokens.split_first().expect("non-empty tokens");
        let rest_arc: Arc<[PatternToken]> = rest.to_vec().into();
        let created: Vec<PrefixRule> = first
            .alternatives()
            .iter()
            .map(|head| PrefixRule {
                canonical_matching,
                first: Arc::from(head.as_str()),
                rest: rest_arc.clone(),
                decision,
                justification: justification.clone(),
            })
            .collect();

        for ex in &matches {
            if !created.iter().any(|r| r.matches(ex).is_some()) {
                return Err(format!(
                    "line {line}: rule failed `match` example `{}`",
                    ex.join(" ")
                ));
            }
        }
        for ex in &not_matches {
            if created.iter().any(|r| r.matches(ex).is_some()) {
                return Err(format!(
                    "line {line}: rule unexpectedly matched `not_match` example `{}`",
                    ex.join(" ")
                ));
            }
        }

        for r in created {
            let key = r.first.to_string();
            self.rules.insert(key, r);
        }
        Ok(())
    }
}

fn parse_pattern_token(line: usize, val: &DslValue) -> Result<PatternToken, String> {
    match val {
        DslValue::Str(s) => Ok(PatternToken::Single(s.clone())),
        DslValue::List(items) => {
            if items.is_empty() {
                return Err(format!("line {line}: pattern alternatives cannot be empty"));
            }
            let alts: Vec<String> = items
                .iter()
                .map(|v| match v {
                    DslValue::Str(s) => Ok(s.clone()),
                    _ => Err(format!("line {line}: pattern alternative must be a string")),
                })
                .collect::<Result<_, _>>()?;
            if alts.len() == 1 {
                Ok(PatternToken::Single(alts[0].clone()))
            } else {
                Ok(PatternToken::Alts(alts))
            }
        }
        _ => Err(format!(
            "line {line}: pattern element must be string or list of strings"
        )),
    }
}

fn parse_examples(line: usize, val: &DslValue) -> Result<Vec<Vec<String>>, String> {
    let items = match val {
        DslValue::List(items) => items,
        _ => return Err(format!("line {line}: examples must be a list")),
    };
    items
        .iter()
        .map(|item| match item {
            DslValue::Str(raw) => shlex::split(raw)
                .filter(|t| !t.is_empty())
                .ok_or_else(|| format!("line {line}: invalid example shell string '{raw}'")),
            DslValue::List(tokens) => {
                if tokens.is_empty() {
                    return Err(format!("line {line}: example list cannot be empty"));
                }
                tokens
                    .iter()
                    .map(|t| match t {
                        DslValue::Str(s) => Ok(s.clone()),
                        _ => Err(format!("line {line}: example tokens must be strings")),
                    })
                    .collect()
            }
            _ => Err(format!(
                "line {line}: example must be string or list of strings"
            )),
        })
        .collect()
}

pub fn evaluate_starlark_rules(
    files: &[StarlarkRuleFileInput],
    command: &str,
) -> StarlarkEvaluationResponse {
    let mut combined: MultiMap<String, PrefixRule> = MultiMap::new();
    let mut parse_errors = Vec::new();

    for file in files {
        if file.content.trim().is_empty() {
            continue;
        }
        match Parser::new(&file.content).and_then(|mut p| {
            p.parse_file()?;
            Ok(p.rules)
        }) {
            Ok(rules) => {
                for (prog, list) in rules.iter_all() {
                    for r in list {
                        combined.insert(prog.clone(), r.clone());
                    }
                }
            }
            Err(err) => parse_errors.push(format!("{}: {err}", file.identifier)),
        }
    }

    if !parse_errors.is_empty() {
        return StarlarkEvaluationResponse {
            ok: false,
            matched: false,
            decision: None,
            matched_rules: Vec::new(),
            justification: None,
            error: Some(parse_errors.join("; ")),
        };
    }

    let shell_scan = analyze_shell(command);
    let candidate_cmds: Vec<Vec<String>> =
        if shell_scan.is_word_only_safe_sequence && !shell_scan.word_only_commands.is_empty() {
            shell_scan.word_only_commands
        } else if let Some(plain) = parse_shell_script_into_commands(command) {
            plain
        } else {
            shell_scan.literal_commands
        };

    let mut matched_rules = Vec::new();
    let mut every_command_matched = !candidate_cmds.is_empty();

    for cmd in &candidate_cmds {
        let Some(first) = cmd.first() else {
            continue;
        };
        let mut cmd_matches = Vec::new();
        let base = first.rsplit('/').next().unwrap_or(first);
        let keys = if base == first.as_str() {
            vec![first.as_str()]
        } else {
            vec![first.as_str(), base]
        };
        for key in keys {
            if let Some(rules) = combined.get_vec(key) {
                for rule in rules {
                    let mut norm_cmd = cmd.clone();
                    norm_cmd[0] = key.to_string();
                    if let Some(m) = rule.matches(&norm_cmd)
                        && !cmd_matches.contains(&m)
                    {
                        cmd_matches.push(m);
                    }
                }
            }
        }
        if cmd_matches.is_empty() {
            every_command_matched = false;
        }
        matched_rules.extend(cmd_matches);
    }

    if matched_rules.is_empty() {
        return StarlarkEvaluationResponse {
            ok: true,
            matched: false,
            decision: None,
            matched_rules: Vec::new(),
            justification: None,
            error: None,
        };
    }

    let highest = matched_rules
        .iter()
        .map(|m| m.decision)
        .max()
        .expect("non-empty matched_rules");

    if highest == RuleDecision::Allow
        && (!every_command_matched || !shell_scan.is_word_only_safe_sequence)
    {
        return StarlarkEvaluationResponse {
            ok: true,
            matched: false,
            decision: None,
            matched_rules,
            justification: None,
            error: None,
        };
    }

    let justification = matched_rules
        .iter()
        .filter(|m| m.decision == highest)
        .find_map(|m| m.justification.clone());

    StarlarkEvaluationResponse {
        ok: true,
        matched: true,
        decision: Some(highest),
        matched_rules,
        justification,
        error: None,
    }
}

pub fn format_allow_prefix_rule(prefix_tokens: &[String]) -> Option<String> {
    if prefix_tokens.is_empty() {
        return None;
    }
    let quoted: Vec<String> = prefix_tokens
        .iter()
        .map(serde_json::to_string)
        .collect::<Result<Vec<_>, _>>()
        .ok()?;
    Some(format!(
        "prefix_rule(pattern=[{}], decision=\"allow\")",
        quoted.join(", ")
    ))
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RuleValidationResponse {
    pub ok: bool,
    pub rule_count: usize,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RuleAmendResponse {
    pub ok: bool,
    pub rule_line: Option<String>,
    pub added: bool,
    pub error: Option<String>,
}

pub fn validate_rules_content(identifier: &str, content: &str) -> RuleValidationResponse {
    if content.trim().is_empty() {
        return RuleValidationResponse {
            ok: true,
            rule_count: 0,
            error: None,
        };
    }
    match Parser::new(content).and_then(|mut p| {
        p.parse_file()?;
        Ok(p.rules.iter_all().map(|(_, v)| v.len()).sum::<usize>())
    }) {
        Ok(count) => RuleValidationResponse {
            ok: true,
            rule_count: count,
            error: None,
        },
        Err(err) => RuleValidationResponse {
            ok: false,
            rule_count: 0,
            error: Some(format!("{identifier}: {err}")),
        },
    }
}

/// Advisory-locked append for `.rules` policy files:
/// deduplicates existing rules and creates parent directories atomically before writing.
pub fn append_allow_rule_to_file(
    policy_path: &Path,
    prefix_tokens: &[String],
) -> RuleAmendResponse {
    let Some(rule_line) = format_allow_prefix_rule(prefix_tokens) else {
        return RuleAmendResponse {
            ok: false,
            rule_line: None,
            added: false,
            error: Some("prefix rule requires at least one non-empty token".to_string()),
        };
    };
    let Some(parent) = policy_path.parent() else {
        return RuleAmendResponse {
            ok: false,
            rule_line: Some(rule_line),
            added: false,
            error: Some(format!(
                "policy path has no parent: {}",
                policy_path.display()
            )),
        };
    };
    if let Err(err) = std::fs::create_dir_all(parent) {
        return RuleAmendResponse {
            ok: false,
            rule_line: Some(rule_line),
            added: false,
            error: Some(format!("failed to create policy directory: {err}")),
        };
    }

    let mut file = match OpenOptions::new()
        .create(true)
        .read(true)
        .append(true)
        .open(policy_path)
    {
        Ok(f) => f,
        Err(err) => {
            return RuleAmendResponse {
                ok: false,
                rule_line: Some(rule_line),
                added: false,
                error: Some(format!("failed to open policy file: {err}")),
            };
        }
    };
    if let Err(err) = file.lock() {
        return RuleAmendResponse {
            ok: false,
            rule_line: Some(rule_line),
            added: false,
            error: Some(format!("failed to lock policy file: {err}")),
        };
    }
    let _ = file.seek(SeekFrom::Start(0));
    let mut existing = String::new();
    if let Err(err) = file.read_to_string(&mut existing) {
        return RuleAmendResponse {
            ok: false,
            rule_line: Some(rule_line),
            added: false,
            error: Some(format!("failed to read policy file: {err}")),
        };
    }
    if existing.lines().any(|l| l.trim() == rule_line) {
        return RuleAmendResponse {
            ok: true,
            rule_line: Some(rule_line),
            added: false,
            error: None,
        };
    }
    if !existing.is_empty() && !existing.ends_with('\n') {
        let _ = file.write_all(b"\n");
    }
    if let Err(err) = file.write_all(format!("{rule_line}\n").as_bytes()) {
        return RuleAmendResponse {
            ok: false,
            rule_line: Some(rule_line),
            added: false,
            error: Some(format!("failed to write rule: {err}")),
        };
    }
    RuleAmendResponse {
        ok: true,
        rule_line: Some(rule_line),
        added: true,
        error: None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn evaluates_starlark_alternatives_justification_and_compound_safety() {
        let rules = vec![StarlarkRuleFileInput {
            identifier: "default.rules".to_string(),
            content: r#"
READ_SUBS = ["status", "diff", "log"]

prefix_rule(
    pattern = ["git", READ_SUBS],
    decision = "allow",
    match = ["git status", ["git", "diff", "--stat"]],
    not_match = ["git push origin main"],
)
prefix_rule(
    pattern = ["rm", "-rf"],
    decision = "forbidden",
    justification = "Recursive force deletion is blocked by workspace policy.",
)
"#
            .to_string(),
        }];

        let allow = evaluate_starlark_rules(&rules, "git status && git diff --stat");
        assert!(allow.ok, "{:?}", allow.error);
        assert!(allow.matched);
        assert_eq!(allow.decision, Some(RuleDecision::Allow));

        let compound_mixed = evaluate_starlark_rules(&rules, "git status && npm publish");
        assert!(compound_mixed.ok);
        assert!(!compound_mixed.matched);
        assert_eq!(compound_mixed.decision, None);

        let blocked = evaluate_starlark_rules(&rules, "git status && rm -rf build");
        assert!(blocked.matched);
        assert_eq!(blocked.decision, Some(RuleDecision::Forbidden));
        assert!(blocked.justification.unwrap().contains("blocked"));
    }

    #[test]
    fn rejects_invalid_match_example_during_parse() {
        let bad = vec![StarlarkRuleFileInput {
            identifier: "bad.rules".to_string(),
            content:
                r#"prefix_rule(pattern=["git", "status"], decision="allow", match=["git push"])"#
                    .to_string(),
        }];
        let res = evaluate_starlark_rules(&bad, "git status");
        assert!(!res.ok);
        assert!(res.error.unwrap().contains("failed `match` example"));
    }

    #[test]
    fn validates_and_appends_rules_idempotently_with_file_lock() {
        let dir = std::env::temp_dir().join(format!("ag_rules_amend_{}", std::process::id()));
        let rules_path = dir.join("default.rules");
        let _ = std::fs::remove_dir_all(&dir);

        let first = append_allow_rule_to_file(
            &rules_path,
            &["./gradlew".to_string(), "testDebugUnitTest".to_string()],
        );
        assert!(first.ok, "{:?}", first.error);
        assert!(first.added);

        let dup = append_allow_rule_to_file(
            &rules_path,
            &["./gradlew".to_string(), "testDebugUnitTest".to_string()],
        );
        assert!(dup.ok);
        assert!(!dup.added);

        let contents = std::fs::read_to_string(&rules_path).unwrap();
        let validation = validate_rules_content("default.rules", &contents);
        assert!(validation.ok, "{:?}", validation.error);
        assert_eq!(validation.rule_count, 1);

        let _ = std::fs::remove_dir_all(&dir);
    }
}
