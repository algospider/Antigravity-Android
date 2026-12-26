# Antigravity Studio for Android

An on-device AI coding studio and native Linux terminal workspace for Android, built with Jetpack Compose, a modular Kotlin agent kernel, a Rust PTY + PRoot Ubuntu Linux runtime, JGit version control, and an embedded preview browser.

---

## Key Capabilities

- **Autonomous Agent Kernel (`:agent-kernel`)**
  - Streaming multi-turn tool execution loop with context compaction, file observation tracking, oversized tool-output spilling, three-layer loop detection, policy/approval gates, unified `apply_patch` edits, subagent delegation, and persistent workspace artifacts.
- **Multi-Provider LLM Engine (`:llm-providers`)**
  - Native clients for **Google Gemini** (AI Studio & Vertex AI), **Anthropic Claude**, **OpenAI** (Chat Completions & Responses API), **OpenRouter**, **DeepSeek**, **Groq**, **NVIDIA NIM**, and local **Ollama** servers.
  - Automatic URL normalization (strips pasted `/chat/completions`, `/responses`, `/messages`, `:generateContent` suffixes) and paginated live model discovery.
- **Native Rust PTY & Ubuntu 24.04 Linux Runtime (`:terminal-engine`)**
  - JNI Rust PTY backend (`antigravity-pty-rs` via `rustix`) paired with `proot-rs` (`libproot_rs.so`) for fast on-device Ubuntu 24.04 execution on Android 8+ (`targetSdk 36` W^X compliant).
  - Preconfigured Python 3.12 (`python` / `pip`, `PIP_BREAK_SYSTEM_PACKAGES=1`), TLS certificates, `/dev/fd` process substitution, user ecosystem `PATH` bins, and one-tap toolchain installers (**Core Dev Tools**, **Python Libs**, **Go & Rust**).
  - Agent shell commands and background dev servers default to the Ubuntu PRoot environment seamlessly, with `shell_mode="host"` available for Android host inspection.
- **Workspace Editor, Git & Browser (`:workspace-git`, `:browser-engine`, `:mcp-client`)**
  - Built-in code editor with syntax/line numbers, JGit status/diff/commit/branch workflows, one-tap module runner, embedded NanoHTTPD preview server + WebView DOM/console inspector, and dynamic MCP client support (`Streamable HTTP` & `SSE`).

---

## Architecture

| Module | Purpose |
| :--- | :--- |
| `:app` | Jetpack Compose Studio UI, Navigation & Settings, Coordinator (`Mission`, `Code & Git`, `Terminal`, `Browser`, `Artifacts`) |
| `:agent-kernel` | Kotlin agent execution engine, tool registry, approval policies, context compression & subagent runner |
| `:llm-providers` | SSE/REST LLM clients, model registry, URL normalizer, error classifier & key rotation |
| `:terminal-engine` | Terminal emulator & view, Rust (`antigravity-pty-rs`) + C PTY JNI, `proot-rs` launcher & rootfs installer |
| `:workspace-git` | Local/SAF storage workspace store, file discovery, project runner detection & JGit engine |
| `:browser-engine` | WebView controller, DOM/JS bridge & local preview HTTP server |
| `:mcp-client` | Model Context Protocol client using `io.modelcontextprotocol:kotlin-sdk` |

---

## Building from Source

### Prerequisites
- **JDK 21**
- **Android SDK** (`compileSdk 36`, `minSdk 26`, `targetSdk 36`)
- **Android NDK** `28.0.13004108`

### Debug Build & Unit Tests
```bash
./gradlew ktfmtCheck testDebugUnitTest :app:assembleDebug
```

### Signed Release APK
Supply signing parameters via environment variables (never commit `.keystore`/`.jks` files to version control):
```bash
export ANTIGRAVITY_KEYSTORE_PATH=/path/to/release.jks
export ANTIGRAVITY_KEYSTORE_PASSWORD=your_store_password
export ANTIGRAVITY_KEY_ALIAS=your_alias
export ANTIGRAVITY_KEY_PASSWORD=your_key_password

./gradlew :app:assembleRelease
```
The release APK is generated at `app/build/outputs/apk/release/app-release.apk`.

---

## Open-Source Licensing & Trademarks

- Original Kotlin, Compose, and Rust wrapper source code is released under the **Apache License, Version 2.0** (`LICENSE`).
- Bundled native binaries and adapted terminal components include notices and upstream source references in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) (including Termux terminal emulator/view components, `localdesktop/proot-rs` GPL-2.0, and GNU glibc dynamic linker).
- **Disclaimer:** This is an independent open-source project and is not affiliated with, sponsored by, or endorsed by Google LLC, Anthropic PBC, OpenAI, DeepSeek, or Canonical Ltd. "Gemini", "Claude", "OpenAI", "DeepSeek", and "Ubuntu" remain the property of their respective trademark owners.
