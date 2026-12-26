# Third-Party Notices & Open-Source Attributions

Original Kotlin, Android Compose, and Rust wrapper source code in this repository is licensed under the Apache License, Version 2.0 (see `LICENSE`). Certain bundled components and adaptations originate from the open-source projects below under their respective licenses:

1. **Termux Terminal Emulator & Terminal View** (`terminal-engine/.../pty/`, `terminal-engine/.../view/`, `antigravity_pty.c`)
   - Upstream: https://github.com/termux/termux-app
   - Licenses: Apache-2.0 / GPL-3.0 (terminal-emulator / terminal-view components; `WcWidth` derived from https://github.com/termux/wcwidth and `libandroid-support`)

2. **PRoot-rs (Rust user-space `chroot`/`mount --bind` implementation)** (`libproot_rs.so`, `libproot_rs_loader.so`)
   - Upstream: https://github.com/localdesktop/proot-rs
   - License: GPL-2.0-or-later
   - Executed as an external sandbox process in `nativeLibraryDir`. Corresponding upstream source is maintained at the URL above.

3. **GNU C Library Dynamic Linker (`ld-linux-aarch64.so.1`)**
   - Upstream: https://www.gnu.org/software/libc/
   - License: LGPL-2.1-or-later

4. **Android Open Source Project (`PopupWindowCompatGingerbread.java`) & Gradle Wrapper (`gradlew`, `gradlew.bat`)**
   - License: Apache-2.0

5. **Ubuntu Base Rootfs & Packaging Helpers**
   - Base Ubuntu 24.04.5 LTS rootfs downloads on-device at runtime directly from Canonical Ubuntu (`cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/`, with https://github.com/Xed-Editor/Karbon-PackagesX as legacy fallback/mirror) and packages install via Canonical Ubuntu Ports (`ports.ubuntu.com`).

6. **JetBrains Mono Font** (`app/src/main/assets/fonts/JetBrainsMono-*.ttf`)
   - Upstream: https://github.com/JetBrains/JetBrainsMono
   - License: SIL Open Font License 1.1

7. **JVM / Android Libraries (`gradle/libs.versions.toml`)**
   - AndroidX / Jetpack Compose / Material Icons (Apache-2.0)
   - Eclipse JGit (EDL-1.0 / BSD-3-Clause)
   - OkHttp & OkHttp SSE (Apache-2.0)
   - NanoHTTPD (BSD-3-Clause)
   - kotlinx.coroutines & kotlinx.serialization (Apache-2.0)
   - Model Context Protocol Kotlin SDK (MIT)

8. **Architectural Inspiration & Clean-Room Ports**
   - Agent loop, policy engine, workspace context management, repository mapping, checkpoints, catalog metadata, and provider abstractions draw clean-room architectural inspiration from open-source coding agents and registries (`google-gemini/gemini-cli`, `anomalyco/opencode`, `models.dev`, `deepseek-ai/deepseek-harness`, `Aider`, `Cline`, `kuafuai/andee`) implemented from scratch in Kotlin.

## Trademark Disclaimer
"Gemini", "Claude", "OpenAI", "DeepSeek", "Ubuntu", and related product names remain the trademarks of their respective owners and are used solely to identify compatible API endpoints or guest Linux distributions.
