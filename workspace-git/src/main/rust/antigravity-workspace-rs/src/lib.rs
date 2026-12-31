pub mod patch_ops;
pub mod rule_policy;
pub mod search_ops;
pub mod shell_ast;
pub mod web_ops;

use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{JNI_TRUE, jboolean, jint, jstring};
use std::panic::{AssertUnwindSafe, catch_unwind};

use crate::patch_ops::{
    PatchChunkInput, TurnFileChangeInput, apply_chunks_to_text, compute_net_turn_diff,
    compute_unified_diff, extract_shell_apply_patch, parse_patch_text,
};
use crate::rule_policy::{
    StarlarkRuleFileInput, append_allow_rule_to_file, evaluate_starlark_rules,
    format_allow_prefix_rule, validate_rules_content,
};
use crate::search_ops::{fuzzy_search_files, glob_files, grep_search};
use crate::shell_ast::analyze_shell;
use crate::web_ops::{
    FusedSearchBatchInput, extract_readable_markdown, fuse_search_results, parse_serp_html,
};

fn read_jstring(env: &mut JNIEnv, input: JString) -> String {
    env.get_string(&input)
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_default()
}

fn to_jstring_or_null(env: &mut JNIEnv, value: &str) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn jni_json_boundary<F>(env: &mut JNIEnv, fallback_json: &str, f: F) -> jstring
where
    F: FnOnce(&mut JNIEnv) -> String,
{
    let result = catch_unwind(AssertUnwindSafe(|| f(env)));
    match result {
        Ok(json) => to_jstring_or_null(env, &json),
        Err(_) => to_jstring_or_null(env, fallback_json),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeVersion<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    to_jstring_or_null(&mut env, "antigravity-workspace-rs/0.1.0")
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeAnalyzeShell<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    command: JString<'local>,
) -> jstring {
    let raw = read_jstring(&mut env, command);
    jni_json_boundary(&mut env, "{}", |_| {
        serde_json::to_string(&analyze_shell(&raw)).unwrap_or_else(|_| "{}".to_string())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeParsePatch<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw_patch: JString<'local>,
) -> jstring {
    let raw = read_jstring(&mut env, raw_patch);
    jni_json_boundary(
        &mut env,
        r#"{"ok":false,"operations":[],"error":"native panic"}"#,
        |_| serde_json::to_string(&parse_patch_text(&raw)).unwrap_or_else(|_| "{}".to_string()),
    )
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeExtractShellApplyPatch<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    command: JString<'local>,
) -> jstring {
    let raw = read_jstring(&mut env, command);
    jni_json_boundary(&mut env, r#"{"found":false}"#, |_| {
        serde_json::to_string(&extract_shell_apply_patch(&raw))
            .unwrap_or_else(|_| r#"{"found":false}"#.to_string())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeApplyPatchChunks<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    original: JString<'local>,
    path: JString<'local>,
    chunks_json: JString<'local>,
    context_radius: jint,
) -> jstring {
    let orig = read_jstring(&mut env, original);
    let path_str = read_jstring(&mut env, path);
    let chunks_raw = read_jstring(&mut env, chunks_json);
    jni_json_boundary(
        &mut env,
        r#"{"ok":false,"error":"native panic applying patch"}"#,
        |_| {
            let chunks: Vec<PatchChunkInput> = match serde_json::from_str(&chunks_raw) {
                Ok(c) => c,
                Err(e) => {
                    return format!(
                        r#"{{"ok":false,"content":"","unifiedDiff":"","addedLines":0,"removedLines":0,"error":{}}}"#,
                        serde_json::to_string(&e.to_string()).unwrap_or_default()
                    );
                }
            };
            let res =
                apply_chunks_to_text(&orig, &path_str, &chunks, context_radius.max(0) as usize);
            serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_string())
        },
    )
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeComputeUnifiedDiff<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    label: JString<'local>,
    old_text: JString<'local>,
    new_text: JString<'local>,
    context_radius: jint,
) -> jstring {
    let label_str = read_jstring(&mut env, label);
    let old_str = read_jstring(&mut env, old_text);
    let new_str = read_jstring(&mut env, new_text);
    jni_json_boundary(&mut env, "{}", |_| {
        let res = compute_unified_diff(
            &label_str,
            &old_str,
            &new_str,
            context_radius.max(0) as usize,
        );
        serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_string())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeGlobFiles<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    root_path: JString<'local>,
    pattern: JString<'local>,
    case_sensitive: jboolean,
    respect_ignore: jboolean,
    max_results: jint,
) -> jstring {
    let root = read_jstring(&mut env, root_path);
    let pat = read_jstring(&mut env, pattern);
    let cs = case_sensitive == JNI_TRUE;
    let ri = respect_ignore == JNI_TRUE;
    let max_n = max_results.max(0) as usize;
    jni_json_boundary(&mut env, r#"{"ok":false,"paths":[]}"#, |_| {
        let res = glob_files(&root, &pat, cs, ri, max_n);
        serde_json::to_string(&res).unwrap_or_else(|_| r#"{"ok":false,"paths":[]}"#.to_string())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeFuzzySearchFiles<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    root_path: JString<'local>,
    query: JString<'local>,
    respect_ignore: jboolean,
    max_results: jint,
) -> jstring {
    let root = read_jstring(&mut env, root_path);
    let q = read_jstring(&mut env, query);
    let ri = respect_ignore == JNI_TRUE;
    let max_n = max_results.max(0) as usize;
    jni_json_boundary(&mut env, r#"{"ok":false,"matches":[]}"#, |_| {
        let res = fuzzy_search_files(&root, &q, ri, max_n);
        serde_json::to_string(&res).unwrap_or_else(|_| r#"{"ok":false,"matches":[]}"#.to_string())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeGrepSearch<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    root_path: JString<'local>,
    sub_path: JString<'local>,
    query: JString<'local>,
    include_glob: JString<'local>,
    case_sensitive: jboolean,
    fixed_strings: jboolean,
    max_matches: jint,
) -> jstring {
    let root = read_jstring(&mut env, root_path);
    let sub = read_jstring(&mut env, sub_path);
    let q = read_jstring(&mut env, query);
    let inc = read_jstring(&mut env, include_glob);
    let cs = case_sensitive == JNI_TRUE;
    let fs_flag = fixed_strings == JNI_TRUE;
    let max_m = max_matches.max(0) as usize;
    jni_json_boundary(&mut env, r#"{"ok":false,"hits":[]}"#, |_| {
        let res = grep_search(&root, &sub, &q, &inc, cs, fs_flag, max_m);
        serde_json::to_string(&res).unwrap_or_else(|_| r#"{"ok":false,"hits":[]}"#.to_string())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeEvaluateStarlarkRules<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    rules_json: JString<'local>,
    command: JString<'local>,
) -> jstring {
    let rules_raw = read_jstring(&mut env, rules_json);
    let cmd = read_jstring(&mut env, command);
    jni_json_boundary(
        &mut env,
        r#"{"ok":false,"matched":false,"matchedRules":[],"error":"native panic"}"#,
        |_| {
            let files: Vec<StarlarkRuleFileInput> =
                serde_json::from_str(&rules_raw).unwrap_or_default();
            let res = evaluate_starlark_rules(&files, &cmd);
            serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_string())
        },
    )
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeFormatAllowRule<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    prefix_json: JString<'local>,
) -> jstring {
    let raw = read_jstring(&mut env, prefix_json);
    jni_json_boundary(&mut env, "", |_| {
        let tokens: Vec<String> = serde_json::from_str(&raw).unwrap_or_default();
        format_allow_prefix_rule(&tokens).unwrap_or_default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeValidateRulesContent<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    identifier: JString<'local>,
    content: JString<'local>,
) -> jstring {
    let id = read_jstring(&mut env, identifier);
    let body = read_jstring(&mut env, content);
    jni_json_boundary(
        &mut env,
        r#"{"ok":false,"ruleCount":0,"error":"native panic"}"#,
        |_| {
            let res = validate_rules_content(&id, &body);
            serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_string())
        },
    )
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeAppendAllowRuleToFile<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    policy_path: JString<'local>,
    prefix_json: JString<'local>,
) -> jstring {
    let path_str = read_jstring(&mut env, policy_path);
    let prefix_raw = read_jstring(&mut env, prefix_json);
    jni_json_boundary(
        &mut env,
        r#"{"ok":false,"added":false,"error":"native panic"}"#,
        |_| {
            let tokens: Vec<String> = serde_json::from_str(&prefix_raw).unwrap_or_default();
            let res = append_allow_rule_to_file(std::path::Path::new(&path_str), &tokens);
            serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_string())
        },
    )
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeComputeNetTurnDiff<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    entries_json: JString<'local>,
    context_radius: jint,
) -> jstring {
    let entries_raw = read_jstring(&mut env, entries_json);
    jni_json_boundary(
        &mut env,
        r#"{"ok":false,"files":[],"totalAdded":0,"totalRemoved":0,"unifiedDiff":""}"#,
        |_| {
            let entries: Vec<TurnFileChangeInput> =
                serde_json::from_str(&entries_raw).unwrap_or_default();
            let res = compute_net_turn_diff(entries, context_radius.max(0) as usize);
            serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_string())
        },
    )
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeExtractReadableMarkdown<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
    html: JString<'local>,
    max_chars: jint,
) -> jstring {
    let url_str = read_jstring(&mut env, url);
    let html_str = read_jstring(&mut env, html);
    jni_json_boundary(
        &mut env,
        r#"{"ok":false,"title":"","markdown":"","textLength":0,"links":[],"error":"native panic"}"#,
        |_| {
            let cap = max_chars.max(256) as usize;
            let res = extract_readable_markdown(&url_str, &html_str, cap);
            serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_string())
        },
    )
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeParseSerpHtml<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    engine: JString<'local>,
    base_url: JString<'local>,
    html: JString<'local>,
    max_results: jint,
) -> jstring {
    let engine_str = read_jstring(&mut env, engine);
    let base_str = read_jstring(&mut env, base_url);
    let html_str = read_jstring(&mut env, html);
    jni_json_boundary(
        &mut env,
        r#"{"ok":false,"blocked":false,"hits":[],"error":"native panic"}"#,
        |_| {
            let res = parse_serp_html(
                &engine_str,
                &base_str,
                &html_str,
                max_results.max(0) as usize,
            );
            serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_string())
        },
    )
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_algospider_agent_workspace_NativeWorkspaceBridge_nativeFuseSearchResults<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    batches_json: JString<'local>,
    max_results: jint,
) -> jstring {
    let batches_raw = read_jstring(&mut env, batches_json);
    jni_json_boundary(&mut env, r#"{"ok":false,"results":[]}"#, |_| {
        let batches: Vec<FusedSearchBatchInput> =
            serde_json::from_str(&batches_raw).unwrap_or_default();
        let res = fuse_search_results(batches, max_results.max(0) as usize);
        serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_string())
    })
}
