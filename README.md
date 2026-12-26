<div align="center">
  <img src="./docs/assets/hero-banner.svg" width="100%" alt="Antigravity Studio for Android" />
  <br /><br />
  <p>
    <strong>Package:</strong> <code>dev.algospider.agent</code> &nbsp;·&nbsp;
    <a href="https://github.com/algospider/Antigravity-Android/releases">Releases</a> &nbsp;·&nbsp;
    <a href="./LICENSE">Apache-2.0 License</a> &nbsp;·&nbsp;
    <a href="./THIRD_PARTY_NOTICES.md">Third-Party Notices</a>
  </p>
</div>

<br />

<img src="./docs/assets/section-live.svg" width="100%" alt="01 Live Studio on Android" />

<table width="100%">
  <tr>
    <td align="center" width="33%">
      <img src="./docs/assets/screenshots/mission.png" width="230" alt="Mission Workspace" /><br />
      <strong>Mission Workspace</strong><br />
      <sub>Planning, Fast & Autonomous modes</sub>
    </td>
    <td align="center" width="33%">
      <img src="./docs/assets/screenshots/editor.png" width="230" alt="Code Editor" /><br />
      <strong>Code &amp; Git Workbench</strong><br />
      <sub>File tree, code editor & JGit diff</sub>
    </td>
    <td align="center" width="33%">
      <img src="./docs/assets/screenshots/terminal.png" width="230" alt="Rust PTY Terminal" /><br />
      <strong>Rust PTY Terminal</strong><br />
      <sub><code>rustix</code> PTY + Ubuntu 24.04 PRoot</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="./docs/assets/screenshots/browser.png" width="230" alt="Live Browser Preview" /><br />
      <strong>Embedded Browser QA</strong><br />
      <sub>Local HTTP preview, DOM & console</sub>
    </td>
    <td align="center" width="33%">
      <img src="./docs/assets/screenshots/models.png" width="230" alt="Live Provider Models" /><br />
      <strong>Multi-Provider Hub</strong><br />
      <sub>Live model discovery & URL normalization</sub>
    </td>
    <td align="center" width="33%">
      <img src="./docs/assets/screenshots/agent.png" width="230" alt="Agent Settings" /><br />
      <strong>Autonomy &amp; Subagents</strong><br />
      <sub>Policy gates, thinking & tool controls</sub>
    </td>
  </tr>
</table>

<br />

<img src="./docs/assets/section-arch.svg" width="100%" alt="02 Modular Kernel and Engine Stack" />

<p align="center">
  <img src="./docs/assets/architecture-diagram.svg" width="100%" alt="Antigravity Studio Architecture" />
</p>

| Module | Core Responsibility |
| :--- | :--- |
| `:app` | Jetpack Compose Studio UI (`Mission`, `Code & Git`, `Terminal`, `Browser`, `Artifacts`) |
| `:agent-kernel` | Autonomous turn loop, parallel scheduler, policy gates, 6 subagents & verification gate |
| `:llm-providers` | SSE/REST clients, URL normalizer, live model fetcher, error classifier & key rotation |
| `:terminal-engine` | `antigravity-pty-rs` Rust PTY JNI, `proot-rs` launcher, Ubuntu 24.04 + Python 3.12 |
| `:workspace-git` | Local/SAF storage, workspace discovery, project runner detection & JGit |
| `:browser-engine` | WebView controller, DOM/JS evaluator, console log capture & NanoHTTPD server |
| `:mcp-client` | Model Context Protocol client (`Streamable HTTP` & `SSE`) |

<br />

<img src="./docs/assets/section-features.svg" width="100%" alt="03 Core Agent and Runtime Highlights" />

<table>
  <tr>
    <td width="50%" valign="top">
      <strong>Agent Kernel</strong>
      <ul>
        <li><strong>Live Tracking:</strong> <code>update_focus</code> status + in-place <code>write_todos</code> checklist</li>
        <li><strong>Parallel Subagents:</strong> Concurrent read-only fan-out via <code>dispatch_parallel_agents</code></li>
        <li><strong>6 Built-In Roles:</strong> <code>codebase_investigator</code>, <code>researcher</code>, <code>generalist</code>, <code>verifier</code>, <code>reviewer</code>, <code>browser_qa</code></li>
        <li><strong>Safety &amp; Quality:</strong> Post-edit verification gate, 3-layer loop guard &amp; context compression</li>
      </ul>
    </td>
    <td width="50%" valign="top">
      <strong>Native Linux &amp; Terminal</strong>
      <ul>
        <li><strong>Rust + C PTY:</strong> Native <code>rustix</code> JNI PTY with C fallback across 4 Android ABIs</li>
        <li><strong>PRoot Ubuntu 24.04:</strong> W^X-compliant <code>proot-rs</code> runtime (Android 8–16 / targetSdk 36)</li>
        <li><strong>Python 3.12 Ready:</strong> Prewired <code>python</code>, <code>pip</code>, TLS certs &amp; <code>/dev/fd</code></li>
        <li><strong>One-Tap Toolchains:</strong> Core dev tools, Python packages, Go &amp; Rust installers</li>
      </ul>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <strong>Multi-Provider LLM Engine</strong>
      <ul>
        <li><strong>Native Providers:</strong> Gemini, Claude, OpenAI (Chat &amp; Responses), DeepSeek, Groq, OpenRouter, NVIDIA NIM &amp; Ollama</li>
        <li><strong>Smart Endpoints:</strong> Auto-normalizes pasted provider endpoint paths</li>
        <li><strong>Live Catalog:</strong> Paginated live model fetch with per-subagent model overrides</li>
      </ul>
    </td>
    <td width="50%" valign="top">
      <strong>Workspace, Git &amp; Browser</strong>
      <ul>
        <li><strong>Code &amp; Git:</strong> Line-numbered editor, unified <code>apply_patch</code> &amp; JGit diff/commit</li>
        <li><strong>Embedded Preview:</strong> Local server + WebView JS evaluation &amp; <code>browser_console_logs</code></li>
        <li><strong>Extensibility:</strong> Built-in &amp; workspace <code>SKILL.md</code> skills + dynamic MCP tools</li>
      </ul>
    </td>
  </tr>
</table>

<br />

<img src="./docs/assets/section-build.svg" width="100%" alt="04 Build, Rust JNI and Releases" />

**Prerequisites:** JDK 21 · Android SDK (`compileSdk 36`, `minSdk 26`, `targetSdk 36`) · Android NDK `28.0.13004108` · Rust (`aarch64`/`armv7`/`x86_64`/`i686` targets for JNI rebuilds)

```bash
# 1. Optional: Rebuild Rust PTY shared libraries (16 KB page-aligned)
sh ./terminal-engine/scripts/build_rust_android.sh

# 2. Format, run all unit tests, and assemble debug APK
./gradlew ktfmtCheck testDebugUnitTest :app:assembleDebug
```

```bash
# 3. Signed Release APK (supply keystore via env vars, never commit keystores)
export ANTIGRAVITY_KEYSTORE_PATH=/path/to/release.jks
export ANTIGRAVITY_KEYSTORE_PASSWORD=your_store_password
export ANTIGRAVITY_KEY_ALIAS=your_alias
export ANTIGRAVITY_KEY_PASSWORD=your_key_password

./gradlew :app:assembleRelease
# Output: app/build/outputs/apk/release/app-release.apk
```

<br />

<img src="./docs/assets/footer-banner.svg" width="100%" alt="Apache-2.0 Open Source Footer" />
