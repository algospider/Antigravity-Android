package dev.algospider.agent.config

/**
 * Pure, JVM-testable device classification, Android version permission mapping, OEM background-keeper instructions, AI
 * provider setup instructions, and beginner guide catalog covering every Android device family (Samsung OneUI, Xiaomi
 * HyperOS/MIUI, OnePlus/Oppo/Realme ColorOS, Vivo/iQOO, Google Pixel, Huawei/Honor, tablets, Chromebooks, and
 * emulators).
 */
enum class AndroidOemFamily(val displayName: String) {
    SAMSUNG("Samsung (OneUI)"),
    XIAOMI("Xiaomi / Redmi / POCO (HyperOS & MIUI)"),
    OPPO_ONEPLUS_REALME("OnePlus / Oppo / Realme (ColorOS & OxygenOS)"),
    VIVO_IQOO("Vivo / iQOO (FuntouchOS & OriginOS)"),
    GOOGLE_PIXEL("Google Pixel / Android One"),
    HUAWEI_HONOR("Huawei / Honor (EMUI & MagicOS)"),
    GENERIC_AOSP("Generic Android / Tablet / Chromebook"),
}

data class DeviceReadinessProfile(
    val manufacturer: String,
    val model: String,
    val androidVersionName: String,
    val sdkInt: Int,
    val primaryAbi: String,
    val supportedAbis: List<String>,
    val cpuCores: Int,
    val ramTotalMb: Long,
    val freeStorageMb: Long,
    val oemFamily: AndroidOemFamily,
    val supportsNativeProotRs: Boolean,
    val adrenoChipHex: String?,
    val isLargeScreen: Boolean,
) {
    val needsPhantomProcessGuidance: Boolean
        get() = sdkInt >= 31

    val usesAllFilesStoragePermission: Boolean
        get() = sdkInt >= 30

    val requiresRuntimeNotificationPermission: Boolean
        get() = sdkInt >= 33

    val requiresLocalNetworkPermission: Boolean
        get() = sdkInt >= 36
}

enum class GuidePermissionId {
    STORAGE,
    NOTIFICATIONS,
    BATTERY,
    MEDIA,
    LOCAL_NETWORK,
}

data class PermissionGuideItem(
    val id: GuidePermissionId,
    val title: String,
    val importanceLabel: String,
    val granted: Boolean,
    val beginnerWhy: String,
    val androidVersionNote: String,
    val actionLabel: String,
)

data class OemBackgroundGuide(
    val oem: AndroidOemFamily,
    val badge: String,
    val summary: String,
    val exactSteps: List<String>,
)

data class ProviderBeginnerGuide(
    val preset: ProviderPreset,
    val tagline: String,
    val costBadge: String,
    val signupUrl: String,
    val howToGetKey: List<String>,
)

data class WorkspaceFeatureGuide(val title: String, val subtitle: String, val beginnerTips: List<String>)

data class QuickFixTip(val symptom: String, val solution: String)

object DeviceSetupCatalog {

    fun classifyOem(manufacturer: String, brand: String = ""): AndroidOemFamily {
        val m = "${manufacturer.lowercase()} ${brand.lowercase()}"
        return when {
            "samsung" in m -> AndroidOemFamily.SAMSUNG
            "xiaomi" in m || "redmi" in m || "poco" in m -> AndroidOemFamily.XIAOMI
            "oneplus" in m || "oppo" in m || "realme" in m -> AndroidOemFamily.OPPO_ONEPLUS_REALME
            "vivo" in m || "iqoo" in m -> AndroidOemFamily.VIVO_IQOO
            "google" in m -> AndroidOemFamily.GOOGLE_PIXEL
            "huawei" in m || "honor" in m -> AndroidOemFamily.HUAWEI_HONOR
            else -> AndroidOemFamily.GENERIC_AOSP
        }
    }

    fun buildPermissionItems(
        profile: DeviceReadinessProfile,
        snapshot: PermissionStatusSnapshot?,
    ): List<PermissionGuideItem> {
        val snap = snapshot ?: PermissionStatusSnapshot(false, false, false, false, false)
        val items = mutableListOf<PermissionGuideItem>()

        items +=
            if (profile.usesAllFilesStoragePermission) {
                PermissionGuideItem(
                    id = GuidePermissionId.STORAGE,
                    title = "All-Files Storage Access",
                    importanceLabel = "Required for /sdcard repos",
                    granted = snap.storageGranted,
                    beginnerWhy =
                        "Lets Botix open project folders inside Downloads, Documents, or /sdcard and mount them inside Ubuntu Linux.",
                    androidVersionNote =
                        "Android 11+ (API ${profile.sdkInt}): opens the 'All files access' toggle page. Turn on the switch for Botix.",
                    actionLabel = if (snap.storageGranted) "Granted" else "Open Toggle",
                )
            } else {
                PermissionGuideItem(
                    id = GuidePermissionId.STORAGE,
                    title = "Storage Read & Write",
                    importanceLabel = "Required",
                    granted = snap.storageGranted,
                    beginnerWhy = "Lets the agent create and edit project files on your phone's internal storage.",
                    androidVersionNote =
                        "Android ${profile.androidVersionName} (API ${profile.sdkInt}): tap Grant All and allow file access in the system popup.",
                    actionLabel = if (snap.storageGranted) "Granted" else "Grant Now",
                )
            }

        items +=
            PermissionGuideItem(
                id = GuidePermissionId.NOTIFICATIONS,
                title = "Notifications & Live Service",
                importanceLabel =
                    if (profile.requiresRuntimeNotificationPermission) "Recommended" else "Auto on Android 8-12",
                granted = snap.notificationsGranted,
                beginnerWhy =
                    "Keeps Ubuntu servers, pip/apt installs, and AI coding tasks alive in the background without Android killing them.",
                androidVersionNote =
                    if (profile.requiresRuntimeNotificationPermission) {
                        "Android 13+ (API ${profile.sdkInt}): tap Allow when prompted so the persistent terminal notification can stay active."
                    } else {
                        "Android ${profile.androidVersionName}: allowed automatically; tap Open Settings only if you muted channels."
                    },
                actionLabel = if (snap.notificationsGranted) "Granted" else "Allow",
            )

        items +=
            PermissionGuideItem(
                id = GuidePermissionId.BATTERY,
                title = "Unrestricted Background Battery",
                importanceLabel = "Strongly Recommended",
                granted = snap.batteryUnrestricted,
                beginnerWhy =
                    "Stops Android or phone battery savers from pausing long builds, Python servers, or multi-step AI missions.",
                androidVersionNote =
                    "Opens Android's battery exemption prompt. Choose Allow / Unrestricted for uninterrupted terminal sessions.",
                actionLabel = if (snap.batteryUnrestricted) "Unrestricted" else "Set Unrestricted",
            )

        if (profile.sdkInt >= 33) {
            items +=
                PermissionGuideItem(
                    id = GuidePermissionId.MEDIA,
                    title = "Photos, Video & Audio Access",
                    importanceLabel = "Optional",
                    granted = snap.mediaGranted || snap.storageGranted,
                    beginnerWhy =
                        "Only needed if you attach screenshots, images, or audio clips from your gallery when All-Files Access is off.",
                    androidVersionNote =
                        if (profile.sdkInt >= 34) {
                            "Android 14+ (API ${profile.sdkInt}): supports choosing either selected photos or full media access."
                        } else {
                            "Android 13 (API 33): grants access to media assets you attach to missions."
                        },
                    actionLabel = if (snap.mediaGranted || snap.storageGranted) "Granted" else "Allow Media",
                )
        }

        if (profile.requiresLocalNetworkPermission) {
            items +=
                PermissionGuideItem(
                    id = GuidePermissionId.LOCAL_NETWORK,
                    title = "Local Network Access",
                    importanceLabel = "Required for local servers",
                    granted = snap.localNetworkGranted,
                    beginnerWhy =
                        "Allows Botix to reach Ollama, LM Studio, local dev web servers, and LAN MCP tools on Android 16+.",
                    androidVersionNote = "Android 16+ (API ${profile.sdkInt}): grant in the runtime popup or App Info.",
                    actionLabel = if (snap.localNetworkGranted) "Granted" else "Grant Access",
                )
        }

        return items
    }

    fun getOemBackgroundGuide(oem: AndroidOemFamily): OemBackgroundGuide =
        when (oem) {
            AndroidOemFamily.SAMSUNG ->
                OemBackgroundGuide(
                    oem = oem,
                    badge = "OneUI Background Rules",
                    summary = "Samsung puts idle terminal apps into Deep Sleep unless marked Unrestricted.",
                    exactSteps =
                        listOf(
                            "1. Tap 'Set Unrestricted' above, or open Phone Settings -> Apps -> Botix -> Battery -> choose Unrestricted.",
                            "2. Go to Settings -> Device care -> Battery -> Background usage limits -> Never auto sleeping apps -> tap '+' and add Botix.",
                            "3. If your Ubuntu build ever stops mid-install with Signal 9, open Settings -> Developer options -> turn ON 'Disable child process restrictions'.",
                        ),
                )
            AndroidOemFamily.XIAOMI ->
                OemBackgroundGuide(
                    oem = oem,
                    badge = "MIUI / HyperOS Strict Killer",
                    summary =
                        "Xiaomi aggressively kills background terminals unless Autostart and Battery Saver exemptions are enabled.",
                    exactSteps =
                        listOf(
                            "1. Open App Info -> Autostart -> turn ON for Botix.",
                            "2. In App Info -> Battery saver -> choose 'No restrictions'.",
                            "3. Open Recent Apps screen -> long-press Botix card -> tap the Lock icon so HyperOS does not swipe-kill Ubuntu.",
                            "4. In Settings -> Additional settings -> Developer options -> enable 'Disable child process restrictions' (Android 12+).",
                        ),
                )
            AndroidOemFamily.OPPO_ONEPLUS_REALME ->
                OemBackgroundGuide(
                    oem = oem,
                    badge = "ColorOS / OxygenOS Rules",
                    summary =
                        "Oppo, OnePlus, and Realme require explicit Background Activity approval for long builds.",
                    exactSteps =
                        listOf(
                            "1. Open App Info -> Battery usage -> turn ON 'Allow background activity' and 'Allow foreground activity'.",
                            "2. If visible on your phone, turn ON 'Allow auto-launch'.",
                            "3. In Recent Apps, pull down or tap menu on Botix and choose Lock.",
                            "4. For Android 12+, enable Developer options -> 'Disable child process restrictions' if large compiles stop.",
                        ),
                )
            AndroidOemFamily.VIVO_IQOO ->
                OemBackgroundGuide(
                    oem = oem,
                    badge = "FuntouchOS / OriginOS Rules",
                    summary = "Vivo and iQOO throttle background shells unless High Background Power is allowed.",
                    exactSteps =
                        listOf(
                            "1. Open iManager or Settings -> Battery -> Background power consumption management -> set Botix to 'Don't restrict background power usage'.",
                            "2. Open App Info -> Permissions -> Autostart -> turn ON.",
                            "3. Lock Botix in the Recent Apps switcher when running servers.",
                        ),
                )
            AndroidOemFamily.GOOGLE_PIXEL ->
                OemBackgroundGuide(
                    oem = oem,
                    badge = "Stock Android & Pixel",
                    summary =
                        "Clean Android behavior; only Battery Unrestricted and Android 12+ Child Process exemption matter.",
                    exactSteps =
                        listOf(
                            "1. Tap 'Set Unrestricted' above (Settings -> Apps -> Botix -> App battery usage -> Allow background usage -> Unrestricted).",
                            "2. Optional for heavy compilation: Settings -> System -> Developer options -> enable 'Disable child process restrictions'.",
                        ),
                )
            AndroidOemFamily.HUAWEI_HONOR ->
                OemBackgroundGuide(
                    oem = oem,
                    badge = "EMUI / MagicOS App Launch",
                    summary = "Set App Launch to Manual so PowerGenie keeps terminal processes running.",
                    exactSteps =
                        listOf(
                            "1. Open Phone Settings -> Apps -> Apps -> Botix -> Power usage details -> App launch.",
                            "2. Turn OFF 'Manage automatically'.",
                            "3. Keep ALL three toggles ON: Auto-launch, Secondary launch, and Run in background.",
                        ),
                )
            AndroidOemFamily.GENERIC_AOSP ->
                OemBackgroundGuide(
                    oem = oem,
                    badge = "Standard Android / Tablet / Chromebook",
                    summary =
                        "Works out of the box once storage, notification, and unrestricted battery permissions are enabled.",
                    exactSteps =
                        listOf(
                            "1. Grant All-Files Access (or Storage) so Botix can edit files anywhere on your device.",
                            "2. Set Battery optimization to Unrestricted for long-running servers or apt/pip installs.",
                            "3. On Android 12+, if heavy compilers exit suddenly with Signal 9, toggle 'Disable child process restrictions' in Developer Options.",
                        ),
                )
        }

    fun providerGuides(): List<ProviderBeginnerGuide> =
        listOf(
            ProviderBeginnerGuide(
                preset = ProviderPreset.KILO,
                tagline = "Instant keyless gateway: free models (kilo-auto/free, Nemotron, Solar) with zero sign-up",
                costBadge = "Free · No Key Needed",
                signupUrl = "https://kilo.ai",
                howToGetKey =
                    listOf(
                        "1. Leave API Key blank! Kilo Gateway serves verified ':free' and '-free' models without authentication.",
                        "2. Tap 'Use Free Kilo (No Key)' or 'Save & Test Models' to load live free models immediately.",
                        "3. Optional: add an API key from kilo.ai later if you want paid frontier models too.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.GEMINI,
                tagline = "Fast multimodal coding + free tier via Google AI Studio",
                costBadge = "Free Tier Available",
                signupUrl = "https://aistudio.google.com/apikey",
                howToGetKey =
                    listOf(
                        "1. Sign in at aistudio.google.com/apikey with a Google account.",
                        "2. Tap 'Create API key', copy the key starting with 'AIza...'.",
                        "3. Paste it below, pick 'gemini-2.5-flash', and tap 'Save & Test Models'.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.NVIDIA,
                tagline = "Free inference credits for DeepSeek-R1, Nemotron, Qwen, Llama",
                costBadge = "Free API Credits",
                signupUrl = "https://build.nvidia.com",
                howToGetKey =
                    listOf(
                        "1. Open build.nvidia.com in Browser and sign in.",
                        "2. Open any model card -> tap 'Get API Key' (starts with 'nvapi-...').",
                        "3. Paste it below and tap 'Save & Test Models'.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.GROQ,
                tagline = "Sub-second token speed on Llama 3.3 and Qwen with free tier",
                costBadge = "Free Tier Available",
                signupUrl = "https://console.groq.com/keys",
                howToGetKey =
                    listOf(
                        "1. Sign in at console.groq.com/keys.",
                        "2. Create an API key starting with 'gsk_...'.",
                        "3. Paste below and fetch live models.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.CEREBRAS,
                tagline = "Ultra-fast wafer-scale inference with generous free developer tier",
                costBadge = "Free Tier Available",
                signupUrl = "https://cloud.cerebras.ai",
                howToGetKey =
                    listOf(
                        "1. Sign in at cloud.cerebras.ai with Google or GitHub.",
                        "2. Generate a free API key and tap 'Save & Test Models'.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.SAMBANOVA,
                tagline = "Fast open-weights Llama 3.3 70B & DeepSeek-R1 free developer tier",
                costBadge = "Free Tier Available",
                signupUrl = "https://cloud.sambanova.ai/apis",
                howToGetKey =
                    listOf(
                        "1. Sign in at cloud.sambanova.ai/apis.",
                        "2. Copy your SambaNova API key and tap 'Save & Test Models'.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.Z_AI,
                tagline = "Free GLM-4.7-Flash, GLM-4.6V-Flash & GLM-4.5-Flash coding models",
                costBadge = "Free Flash Models",
                signupUrl = "https://z.ai/manage-apikey/apikey-list",
                howToGetKey =
                    listOf(
                        "1. Sign in at z.ai/manage-apikey/apikey-list and create a free API key.",
                        "2. Select 'glm-4.7-flash' or 'glm-4.6v-flash' (unlimited free models on Z.AI).",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.OPENROUTER,
                tagline = "One API key for Claude, Gemini, GPT, DeepSeek, and free ':free' models",
                costBadge = "Free + Pay-as-you-go",
                signupUrl = "https://openrouter.ai/keys",
                howToGetKey =
                    listOf(
                        "1. Sign in at openrouter.ai/keys and generate a key ('sk-or-...').",
                        "2. Tip: pick 'openrouter/free' or ':free' models for zero-cost coding.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.MISTRAL,
                tagline = "Codestral & Devstral coding models with free Experiment tier",
                costBadge = "Free Tier Available",
                signupUrl = "https://console.mistral.ai/api-keys",
                howToGetKey =
                    listOf(
                        "1. Sign in at console.mistral.ai and enable Experiment free plan.",
                        "2. Create an API key and test devstral-small-2505 or codestral-latest.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.HUGGINGFACE,
                tagline = "Free monthly inference allowance across open Qwen & DeepSeek routers",
                costBadge = "Free Tier",
                signupUrl = "https://huggingface.co/settings/tokens",
                howToGetKey =
                    listOf(
                        "1. Create a Read / Inference token ('hf_...') at huggingface.co/settings/tokens.",
                        "2. Paste it below and tap 'Save & Test Models'.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.GITHUB_MODELS,
                tagline = "Free developer quota on GPT-4.1 & o3-mini using your GitHub PAT",
                costBadge = "Free w/ GitHub",
                signupUrl = "https://github.com/settings/tokens",
                howToGetKey =
                    listOf(
                        "1. Create a fine-grained GitHub PAT with 'models:read' permission.",
                        "2. Paste it below and select gpt-4.1 or o3-mini.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.COHERE,
                tagline = "Command A & Command R+ coding models via Cohere free trial key",
                costBadge = "Free Trial Key",
                signupUrl = "https://dashboard.cohere.com/api-keys",
                howToGetKey =
                    listOf(
                        "1. Sign in at dashboard.cohere.com/api-keys and copy your Trial key.",
                        "2. Paste below (uses OpenAI compatibility endpoint automatically).",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.OPENCODE,
                tagline = "OpenCode Zen curated coding endpoint with '-free' Flash/DeepSeek models",
                costBadge = "Free Models + Key",
                signupUrl = "https://opencode.ai/auth",
                howToGetKey =
                    listOf(
                        "1. Sign in at opencode.ai/auth to create an API key (public unkeyed quota may rate-limit).",
                        "2. Try mimo-v2.6-flash-free or deepseek-v4.1-flash-free.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.CLAUDE,
                tagline = "Anthropic Claude Sonnet & Haiku for deep software engineering",
                costBadge = "Paid API",
                signupUrl = "https://console.anthropic.com",
                howToGetKey =
                    listOf(
                        "1. Create an API key in console.anthropic.com.",
                        "2. Paste the key ('sk-ant-...') below and select claude-sonnet-4.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.OPENAI,
                tagline = "GPT-4.1, GPT-4o, and o3-mini models from OpenAI",
                costBadge = "Paid API",
                signupUrl = "https://platform.openai.com/api-keys",
                howToGetKey =
                    listOf(
                        "1. Create a secret key at platform.openai.com/api-keys.",
                        "2. Paste the key below and tap 'Save & Test Models'.",
                    ),
            ),
            ProviderBeginnerGuide(
                preset = ProviderPreset.OLLAMA,
                tagline = "Run private open-weights models locally or over Wi-Fi with no API key",
                costBadge = "100% Free & Offline",
                signupUrl = "http://127.0.0.1:11434",
                howToGetKey =
                    listOf(
                        "1. Start Ollama on this device (port 11434) or a PC on the same Wi-Fi.",
                        "2. Set Base URL to http://127.0.0.1:11434/v1 (or your PC's LAN IP) with no API key needed.",
                        "3. On Android 16+, grant 'Local Network Access' in Step 2 so LAN connections work.",
                    ),
            ),
        )

    fun workspaceGuides(): List<WorkspaceFeatureGuide> =
        listOf(
            WorkspaceFeatureGuide(
                title = "1. Mission Tab (Your Autonomous AI Partner)",
                subtitle =
                    "Ask in plain English; the agent plans, reads files, writes code, and runs terminal commands.",
                beginnerTips =
                    listOf(
                        "Type @ to attach workspace files, git diffs, or live terminal output directly to your message.",
                        "Approval modes: 'Ask' checks every command; 'Auto-Edit' (recommended) auto-writes files safely; 'Plan' is read-only architecture.",
                        "Use the model chip in the composer anytime to switch models or set Thinking (Off / Low / Medium / High).",
                    ),
            ),
            WorkspaceFeatureGuide(
                title = "2. Code & Git Tab (File Explorer, Editor & Commits)",
                subtitle =
                    "Browse project files, inspect syntax-highlighted code, run single files with Run, and view diffs.",
                beginnerTips =
                    listOf(
                        "Tap the Run button on Python, Node, Kotlin, HTML, or shell files to execute immediately in Ubuntu Linux.",
                        "Review staged/unstaged changes, commit locally, and create branches straight from the Git panel.",
                    ),
            ),
            WorkspaceFeatureGuide(
                title = "3. Terminal Tab (Full Ubuntu 24.04 Linux + GPU)",
                subtitle =
                    "Real bash shell inside Canonical Ubuntu 24.04 with Rust proot-rs seccomp and multi-core tools.",
                beginnerTips =
                    listOf(
                        "Use Tools ▾ -> Core Dev Tools / Python Libs / Go & Rust / GPU & Vulkan Compute to install full toolchains in 1 tap.",
                        "Tap '+ -> New Ubuntu Linux Tab' or switch between Ubuntu and Host sh anytime.",
                        "Swipe or pinch text to zoom font size, and use the CTRL/ALT/ESC/TAB strip for vim, tmux, and Ctrl+C.",
                    ),
            ),
            WorkspaceFeatureGuide(
                title = "4. Browser & Artifacts Tabs (Live Previews & Plans)",
                subtitle =
                    "Inspect local web apps you build (e.g. localhost:3000) and view saved plans or HTML/Markdown reports.",
                beginnerTips =
                    listOf(
                        "Any URL detected in terminal output (such as http://127.0.0.1:8000) opens in one tap inside Browser.",
                        "Artifacts stores structured plans and architecture reports created during missions.",
                    ),
            ),
        )

    fun starterPrompts(): List<String> =
        listOf(
            "Inspect everything in my current workspace and explain what each file does simply",
            "Check Python, git, CPU cores, and Ubuntu packages in the terminal and summarize what is ready",
            "Build a clean responsive personal portfolio page in index.html and preview it in Browser",
        )

    fun quickTroubleshootingTips(): List<QuickFixTip> =
        listOf(
            QuickFixTip(
                symptom = "Model returns 'Add API key' or HTTP 401/403",
                solution =
                    "Open Step 3 (AI Provider) or Settings -> Models, verify there are no extra spaces around your key, and tap 'Save & Test Models'.",
            ),
            QuickFixTip(
                symptom = "Ubuntu command stopped with 'Killed' or Signal 9 on Android 12-16",
                solution =
                    "Android's Phantom Process Killer stops heavy child builds. Open Phone Settings -> Developer options -> turn ON 'Disable child process restrictions', and apply your OEM Battery rule in Step 2.",
            ),
            QuickFixTip(
                symptom = "'Permission denied' when opening folders in /sdcard or Downloads",
                solution =
                    "In Step 2 (Permissions), tap 'Open Toggle' on All-Files Storage Access and enable the switch for Botix, OR use System Picker (SAF) to import any folder into fast App-Private POSIX storage without All-Files Access.",
            ),
            QuickFixTip(
                symptom = "./gradlew, npm, or git symlinks fail inside /sdcard or Downloads",
                solution =
                    "Android mounts shared storage with MS_NOEXEC and blocks symlinks/chmod on FUSE. Tap 'Copy to Fast POSIX' on the workspace strip or run Gradle via 'sh ./gradlew'.",
            ),
            QuickFixTip(
                symptom = "Local server (127.0.0.1 or Ollama on PC) fails on Android 16+",
                solution =
                    "Grant Local Network Access in Step 2 (Permissions) and disable battery restriction in App Info.",
            ),
        )
}
