# Botix

An autonomous Android coding workspace built with Jetpack Compose, a Kotlin agent kernel, Rust JNI engines, JGit, an embedded WebView browser, and an Ubuntu 24.04 PRoot Linux terminal.

- Package ID: `dev.algospider.agent`
- Website and docs: https://algospider.github.io/Botix-Studio/
- Current release: [v2.2.0](https://github.com/algospider/Botix-Studio/releases/tag/v2.2.0)
- All releases: https://github.com/algospider/Botix-Studio/releases
- License: [Apache-2.0](./LICENSE)
- Third-party attributions: [THIRD_PARTY_NOTICES.md](./THIRD_PARTY_NOTICES.md)

## Screenshots

| Mission Workspace | Code and Git Workbench | Rust PTY Terminal |
| :---: | :---: | :---: |
| <img src="./docs/assets/screenshots/mission.png" width="220" alt="Mission Workspace" /> | <img src="./docs/assets/screenshots/editor.png" width="220" alt="Code and Git Workbench" /> | <img src="./docs/assets/screenshots/terminal.png" width="220" alt="Rust PTY Terminal" /> |
| Planning, fast, and autonomous modes | File browser, code editor, and JGit diff | Native rustix PTY with Ubuntu 24.04 PRoot |

| Embedded Browser QA | Multi-Provider Hub | Autonomy and Subagents |
| :---: | :---: | :---: |
| <img src="./docs/assets/screenshots/browser.png" width="220" alt="Embedded Browser QA" /> | <img src="./docs/assets/screenshots/models.png" width="220" alt="Multi-Provider Hub" /> | <img src="./docs/assets/screenshots/agent.png" width="220" alt="Autonomy and Subagents" /> |
| Local HTTP preview, DOM diff, and logs | Live model discovery and endpoint cleanup | Policy gates, thinking levels, and tool settings |

## Modules

| Module | Responsibility |
| :--- | :--- |
| `:app` | Jetpack Compose Studio interface for Mission, Code and Git, Terminal, Browser, and Artifacts |
| `:agent-kernel` | Autonomous turn loop, parallel tool scheduler, policy gates, six subagent roles, and post-edit verification |
| `:llm-providers` | Streaming SSE and REST provider clients, URL normalization, rate-limit tracking, and live model catalogs |
| `:terminal-engine` | Native Rust PTY JNI bridge, PRoot Ubuntu 24.04 launcher, Python 3.12 setup, and shell sanitization |
| `:workspace-git` | Local and SAF storage access, workspace discovery, Rust search/patch/AST JNI engine, and JGit integration |
| `:browser-engine` | WebView controller, multi-engine web research, Reader Mode extraction, and NanoHTTPD preview server |
| `:syntax-engine` | Monarch and Oniguruma multi-language syntax highlighter covering over 80 languages and templates |
| `:mcp-client` | Model Context Protocol client over Streamable HTTP and SSE with persistent tool catalog caching |

## Features

### Agent Runtime

Botix runs a multi-step agent loop natively on Android with streaming responses and live mid-turn user steering. Tasks update in place through a focused status banner (`update_focus`) and single mutable checklist (`write_todos`).

Six built-in subagent roles (`codebase_investigator`, `researcher`, `generalist`, `verifier`, `reviewer`, and `browser_qa`) handle specialized work, with concurrent read-only fan-out via `dispatch_parallel_agents`. Tool execution is guarded by approval policy rules, three-layer loop detection, inline post-edit syntax checks, file checkpoints for rollback, and graduated context compaction backed by a verbatim on-disk transcript archive (`read_earlier`).

### Linux Terminal

The terminal pairs a native Rust PTY supervisor (`rustix`, with a C fallback) across four Android ABIs (`arm64-v8a`, `armeabi-v7a`, `x86`, and `x86_64`) with an unprivileged Ubuntu 24.04 user-space environment powered by `proot-rs`. It runs within Android 8 through Android 16 W^X constraints (`targetSdk 36`).

First launch configures Python 3.12, `pip`, TLS certificates, DNS synchronization, persistent PRoot temporary directories, and optional one-tap installers for Go, Rust, Node, and core build tools.

### Model Providers

Botix supports Gemini, Claude, OpenAI (Chat Completions and Responses APIs), DeepSeek, Groq, OpenRouter, NVIDIA NIM, SambaNova, Cohere, Z.AI, OpenCode Zen, Ollama, LM Studio, custom OpenAI-compatible endpoints, and keyless Kilo Gateway models.

It automatically cleans pasted base URLs, schedules Anthropic prompt-cache breakpoints, tracks provider rate-limit headers for cooldown and retry backoff, and syncs live provider metadata through `models.dev`.

### Workspace, Syntax Highlighting, and Git

Workspace operations combine Kotlin JGit workflows with a native Rust library (`antigravity-workspace-rs`) for tree-sitter Bash AST safety inspection, four-pass patch alignment, Starlark `.rules` evaluation, and parallel codebase search.

The code editor highlights over 80 languages and web templates (including Kotlin, Rust, Python, TypeScript, and Astro) using Monarch and Oniguruma grammars. Project folders can live directly in fast app-private POSIX storage or be imported from shared storage through Android SAF.

### Embedded Browser and MCP

A built-in WebView browser lets both you and the agent preview local servers served over NanoHTTPD, capture console and network errors, inspect compact DOM diffs, and extract clean article text in Reader Mode. Agent web research combines multiple search engines using reciprocal rank fusion (`web_search` and `web_fetch`).

External tool servers connect over Model Context Protocol (`Streamable HTTP` and `SSE`) with cycle-guarded pagination, schema resilience, and cached tool catalogs.

## Building from Source

Prerequisites:
- JDK 21
- Android SDK (`compileSdk 36`, `minSdk 26`, `targetSdk 36`)
- Android NDK `28.0.13004108`
- Rust toolchain with `aarch64`, `armv7`, `x86_64`, and `i686` Android targets (only required when rebuilding `.so` binaries via `workspace-git/scripts/build_rust_android.sh` or `terminal-engine/scripts/build_rust_android.sh`)

Run unit tests and build the debug APK:

```bash
./gradlew testDebugUnitTest assembleDebug
```

Build a signed release APK (reads `~/.android/botix-release.jks` by default when signing env vars are exported, or overrides via `BOTIX_KEYSTORE_PATH` and `BOTIX_KEY_ALIAS`):

```bash
export BOTIX_KEYSTORE_PASSWORD="your-store-password"
export BOTIX_KEY_PASSWORD="your-key-password"
./gradlew assembleRelease
```

## License

Licensed under the [Apache License 2.0](./LICENSE). Open-source dependencies and architectural attributions are listed in [THIRD_PARTY_NOTICES.md](./THIRD_PARTY_NOTICES.md).

Botix is an independent community project and is not affiliated with Google LLC, Anthropic PBC, OpenAI, DeepSeek, or Canonical Ltd.
