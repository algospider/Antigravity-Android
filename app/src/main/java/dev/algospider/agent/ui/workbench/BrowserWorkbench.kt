package dev.algospider.agent.ui.workbench

import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.algospider.agent.StudioCoordinator
import dev.algospider.agent.browser.BrowserControlMode
import dev.algospider.agent.browser.SearchEnginePreset
import dev.algospider.agent.ui.mission.MarkdownBlockRenderer
import dev.algospider.agent.ui.theme.LocalAntigravityColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BrowserWorkbench(coordinator: StudioCoordinator, modifier: Modifier = Modifier) {
    val colors = LocalAntigravityColors.current
    val browser = coordinator.browserController
    val state by browser.state.collectAsState()
    val focusManager = LocalFocusManager.current

    var omniboxDraft by
        remember(state.currentUrl) {
            mutableStateOf(if (state.currentUrl == "about:blank") state.lastSearchQuery else state.currentUrl)
        }
    var showConsole by remember { mutableStateOf(false) }
    var showFindBar by remember { mutableStateOf(false) }

    LaunchedEffect(state.currentUrl, state.showSearchResults, state.lastSearchQuery) {
        omniboxDraft =
            when {
                state.showSearchResults && state.lastSearchQuery.isNotBlank() -> state.lastSearchQuery
                state.currentUrl == "about:blank" -> state.lastSearchQuery
                else -> state.currentUrl
            }
    }

    BackHandler(enabled = showConsole || showFindBar || state.showSearchResults || state.readerModeEnabled || state.canGoBack) {
        when {
            showFindBar -> showFindBar = false
            showConsole -> showConsole = false
            state.readerModeEnabled -> browser.toggleReaderMode()
            state.showSearchResults -> browser.closeSearchResultsOverlay()
            state.canGoBack -> browser.goBack()
        }
    }

    Column(modifier = modifier.fillMaxSize().background(colors.canvas)) {
        // 1. Spacious URL / Meta-Search Omnibox Row (keeps full domain/path legible on 360dp phones)
        Row(
            modifier = Modifier.fillMaxWidth().background(colors.sidebar).padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = colors.sidebarElevated,
                modifier = Modifier.weight(1f).defaultMinSize(minHeight = 46.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Outlined.Search, null, tint = colors.mutedForeground, modifier = Modifier.size(16.dp))
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (omniboxDraft.isEmpty()) {
                            Text(
                                "Search ${state.activeSearchEngine.label} or enter URL…",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.placeholder,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = omniboxDraft,
                            onValueChange = { omniboxDraft = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(color = colors.foreground),
                            cursorBrush = SolidColor(colors.accent),
                            keyboardOptions =
                                KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                            keyboardActions =
                                KeyboardActions(
                                    onGo = {
                                        browser.submitOmnibox(omniboxDraft)
                                        focusManager.clearFocus()
                                    }
                                ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (omniboxDraft.isNotEmpty()) {
                        Box(
                            modifier = Modifier.defaultMinSize(minWidth = 36.dp, minHeight = 36.dp).clickable { omniboxDraft = "" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Outlined.Close,
                                contentDescription = "Clear omnibox",
                                tint = colors.mutedForeground,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
            IconButton(onClick = { browser.reload() }, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Outlined.Refresh, "Reload", tint = colors.foreground, modifier = Modifier.size(19.dp))
            }
        }

        // 2. Navigation controls, Reader/Console toggles & Search Engine Pills
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .background(colors.sidebar)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp)
                    .padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = { browser.goBack() }, enabled = state.canGoBack, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.AutoMirrored.Outlined.ArrowBack,
                    "Back",
                    tint = if (state.canGoBack) colors.foreground else colors.placeholder,
                    modifier = Modifier.size(18.dp),
                )
            }
            IconButton(
                onClick = { browser.goForward() },
                enabled = state.canGoForward,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    Icons.AutoMirrored.Outlined.ArrowForward,
                    "Forward",
                    tint = if (state.canGoForward) colors.foreground else colors.placeholder,
                    modifier = Modifier.size(18.dp),
                )
            }
            IconButton(onClick = { browser.toggleReaderMode() }, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.AutoMirrored.Outlined.MenuBook,
                    contentDescription = if (state.readerModeEnabled) "Exit Reader Mode" else "Reader View (Markdown)",
                    tint = if (state.readerModeEnabled) colors.accent else colors.secondaryForeground,
                    modifier = Modifier.size(19.dp),
                )
            }
            Box(
                modifier =
                    Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable {
                        showConsole = !showConsole
                    },
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (showConsole) colors.accentMuted else colors.sidebarElevated,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Outlined.BugReport,
                            "Console",
                            tint =
                                if (state.consoleLogs.any { it.level.contains("ERROR") }) colors.error
                                else colors.secondaryForeground,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            state.consoleLogs.size.toString(),
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = colors.foreground,
                        )
                    }
                }
            }
            SearchEnginePreset.entries.forEach { preset ->
                val selected = state.activeSearchEngine == preset
                Box(
                    modifier =
                        Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable {
                            browser.selectSearchEngine(preset)
                            if (omniboxDraft.isNotBlank() && !omniboxDraft.contains("://")) {
                                browser.submitOmnibox(omniboxDraft, engineOverride = preset)
                                focusManager.clearFocus()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(shape = RoundedCornerShape(999.dp), color = if (selected) colors.accent else colors.card) {
                        Text(
                            preset.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) colors.onAccent else colors.secondaryForeground,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        )
                    }
                }
            }
            Box(
                modifier =
                    Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable {
                        browser.startOrOpenWorkspacePreview()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Surface(shape = RoundedCornerShape(999.dp), color = colors.success.copy(alpha = 0.14f)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(Icons.Outlined.Visibility, null, tint = colors.success, modifier = Modifier.size(14.dp))
                        Text("Serve Workspace", style = MaterialTheme.typography.labelSmall, color = colors.success)
                    }
                }
            }
            Box(
                modifier =
                    Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable {
                        coordinator.attachBrowserSnapshot()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Surface(shape = RoundedCornerShape(999.dp), color = colors.accentMuted) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Outlined.Send,
                            null,
                            tint = colors.link,
                            modifier = Modifier.size(14.dp),
                        )
                        Text("@browser", style = MaterialTheme.typography.labelSmall, color = colors.link)
                    }
                }
            }
            Box(
                modifier =
                    Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).clickable {
                        showFindBar = !showFindBar
                        if (!showFindBar) browser.updateFindInPage("")
                    },
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (showFindBar) colors.accentMuted else colors.card,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Search,
                            null,
                            tint = if (showFindBar) colors.accent else colors.secondaryForeground,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            "Find",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (showFindBar) colors.accent else colors.secondaryForeground,
                        )
                    }
                }
            }
        }

        AnimatedVisibility(visible = showFindBar) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(colors.sidebarElevated)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedTextField(
                    value = state.findQuery,
                    onValueChange = { browser.updateFindInPage(it) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = { Text("Find on page…", style = MaterialTheme.typography.bodySmall) },
                )
                IconButton(onClick = { browser.findNextInPage(forward = false) }, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Outlined.KeyboardArrowUp, "Previous match", tint = colors.foreground)
                }
                IconButton(onClick = { browser.findNextInPage(forward = true) }, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Outlined.KeyboardArrowDown, "Next match", tint = colors.foreground)
                }
            }
        }

        if (state.isLoading || state.isSearching || state.isExtractingReader) {
            LinearProgressIndicator(
                progress = { if (state.isSearching || state.isExtractingReader) 0.5f else state.progress / 100f },
                color = colors.accent,
                trackColor = colors.border,
                modifier = Modifier.fillMaxWidth().height(2.dp),
            )
        } else {
            HorizontalDivider(thickness = 1.dp, color = colors.border)
        }

        // 4. Main Stage: WebView + Search Results Overlay + Reader Mode + Research Home
        Box(modifier = Modifier.weight(1f).fillMaxWidth().background(colors.canvas)) {
            AndroidView(
                factory = {
                    val container = browser.hostContainer
                    (container.parent as? ViewGroup)?.removeView(container)
                    container
                },
                modifier = Modifier.fillMaxSize(),
            )

            // Multi-Engine RRF Search Results View
            if (state.showSearchResults) {
                Surface(modifier = Modifier.fillMaxSize(), color = colors.canvas) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Row(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .background(colors.sidebar)
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "Meta-Search: \"${state.lastSearchQuery}\"",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.foreground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val report = state.searchReport
                                val sub =
                                    if (state.isSearching) {
                                        "Fanning out across ${state.activeSearchEngine.label}…"
                                    } else if (report != null) {
                                        val okCount = report.engineStatuses.count { it.ok && it.hitCount > 0 }
                                        "${report.hits.size} RRF-ranked hits · $okCount engines · ${report.elapsedMs}ms"
                                    } else {
                                        ""
                                    }
                                if (sub.isNotBlank()) {
                                    Text(
                                        sub,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.mutedForeground,
                                    )
                                }
                            }
                            IconButton(
                                onClick = { browser.closeSearchResultsOverlay() },
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(Icons.Outlined.Close, "Show WebView", tint = colors.foreground)
                            }
                        }
                        HorizontalDivider(color = colors.border)

                        if (state.isSearching) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = colors.accent)
                            }
                        } else {
                            val report = state.searchReport
                            LazyColumn(
                                modifier = Modifier.fillMaxSize().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (report != null && report.engineStatuses.isNotEmpty()) {
                                    item(key = "engine_status_row") {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            report.engineStatuses.forEach { st ->
                                                val ok = st.ok && st.hitCount > 0
                                                val col = if (ok) colors.success else colors.mutedForeground
                                                Surface(
                                                    shape = RoundedCornerShape(5.dp),
                                                    color = col.copy(alpha = 0.12f),
                                                    border = BorderStroke(1.dp, col.copy(alpha = 0.35f)),
                                                ) {
                                                    Text(
                                                        text =
                                                            if (st.ok) "${st.engine}: ${st.hitCount}"
                                                            else "${st.engine}: blocked/timeout",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = col,
                                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                val hits = report?.hits.orEmpty()
                                if (hits.isEmpty()) {
                                    item(key = "empty_search") {
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = colors.card,
                                            border = BorderStroke(1.dp, colors.border),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(14.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Text(
                                                    "No results matched directly. Try opening in WebView with DuckDuckGo or Google:",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = colors.secondaryForeground,
                                                )
                                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    Surface(
                                                        shape = RoundedCornerShape(7.dp),
                                                        color = colors.accentMuted,
                                                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                                                        onClick = {
                                                            browser.openSearchResultInBrowser(
                                                                SearchEnginePreset.GOOGLE.buildSearchUrl(
                                                                    state.lastSearchQuery
                                                                )
                                                            )
                                                        },
                                                    ) {
                                                        Box(
                                                            modifier =
                                                                Modifier.defaultMinSize(minHeight = 48.dp)
                                                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                                            contentAlignment = Alignment.Center,
                                                        ) {
                                                            Text(
                                                                "Open in Google",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = colors.accent,
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    itemsIndexed(hits, key = { idx, h -> "$idx:${h.canonicalUrl}" }) { idx, hit ->
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = colors.card,
                                            border = BorderStroke(1.dp, colors.border),
                                            onClick = { browser.openSearchResultInBrowser(hit.url) },
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(5.dp),
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                ) {
                                                    Text(
                                                        "[${idx + 1}]",
                                                        style =
                                                            MaterialTheme.typography.labelSmall.copy(
                                                                fontFeatureSettings = "tnum"
                                                            ),
                                                        color = colors.accent,
                                                    )
                                                    Text(
                                                        hit.title,
                                                        style = MaterialTheme.typography.labelMedium,
                                                        color = colors.foreground,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f),
                                                    )
                                                }
                                                Text(
                                                    hit.url,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = colors.link,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                hit.snippet
                                                    ?.takeIf { it.isNotBlank() }
                                                    ?.let { snip ->
                                                        Text(
                                                            snip,
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = colors.secondaryForeground,
                                                            maxLines = 3,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    }
                                                FlowRow(
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                                ) {
                                                    hit.engines.forEach { eng ->
                                                        Surface(
                                                            shape = RoundedCornerShape(4.dp),
                                                            color = colors.accentMuted,
                                                        ) {
                                                            Text(
                                                                eng,
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = colors.accent,
                                                                modifier =
                                                                    Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (state.readerModeEnabled) {
                // Reader Mode (Rust dom_smoothie + htmd Clean Markdown)
                Surface(modifier = Modifier.fillMaxSize(), color = colors.canvas) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Row(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .background(colors.sidebar)
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    state.readerPage?.title?.ifBlank { "Reader View" } ?: "Extracting Article…",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.foreground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                state.readerPage?.siteName?.let { site ->
                                    Text(
                                        site,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.mutedForeground,
                                    )
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(7.dp),
                                    color = colors.accentMuted,
                                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                                    onClick = { coordinator.attachBrowserSnapshot() },
                                ) {
                                    Box(
                                        modifier =
                                            Modifier.defaultMinSize(minHeight = 48.dp)
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            "+ Send MD",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.accent,
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { browser.toggleReaderMode(false) },
                                    modifier = Modifier.size(48.dp),
                                ) {
                                    Icon(Icons.Outlined.Close, "Close Reader View", tint = colors.foreground)
                                }
                            }
                        }
                        HorizontalDivider(color = colors.border)

                        if (state.isExtractingReader) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = colors.accent)
                            }
                        } else {
                            val reader = state.readerPage
                            if (reader == null || reader.markdown.isBlank()) {
                                Box(
                                    modifier = Modifier.fillMaxSize().padding(20.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        "No extractable article content on the active page.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.mutedForeground,
                                    )
                                }
                            } else {
                                Column(
                                    modifier =
                                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    reader.byline?.let {
                                        Text(
                                            "By $it",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.mutedForeground,
                                        )
                                    }
                                    MarkdownBlockRenderer(
                                        markdown = reader.markdown,
                                        onRunInTerminal = { coordinator.sendCodeToTerminal(it) },
                                    )
                                    if (reader.links.isNotEmpty()) {
                                        HorizontalDivider(color = colors.border)
                                        Text(
                                            "Extracted Links (${reader.links.size})",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = colors.foreground,
                                        )
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            reader.links.take(12).forEach { link ->
                                                Surface(
                                                    shape = RoundedCornerShape(6.dp),
                                                    color = colors.card,
                                                    border = BorderStroke(1.dp, colors.border),
                                                    onClick = { browser.openSearchResultInBrowser(link.url) },
                                                ) {
                                                    Box(
                                                        modifier =
                                                            Modifier.defaultMinSize(minHeight = 48.dp)
                                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        Text(
                                                            link.text,
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = colors.link,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (state.currentUrl == "about:blank" && !state.isLoading) {
                // Obsidian Prism Research Home Launcher
                Box(
                    modifier = Modifier.fillMaxSize().background(colors.canvas).padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = colors.card,
                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.28f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "MULTI-ENGINE WEB RESEARCH",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.link,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.TravelExplore,
                                        contentDescription = null,
                                        tint = colors.accent,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Text(
                                        text = "Agent Research Browser",
                                        style = MaterialTheme.typography.headlineSmall,
                                        color = colors.foreground,
                                    )
                                }
                            }
                            Text(
                                text =
                                    "Search across DuckDuckGo, Bing, GitHub, Wikipedia, arXiv, StackOverflow, Google, or SearXNG. Switch to Reader View anytime to extract clean Markdown for your agent.",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.secondaryForeground,
                            )
                            Text(
                                "Quick Research Queries",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.foreground,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                listOf(
                                        "Kotlin Jetpack Compose 2026",
                                        "Rust dom_smoothie readability",
                                        "arXiv LLM coding agents",
                                    )
                                    .forEach { sampleQuery ->
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = colors.accentMuted,
                                            onClick = { browser.runMetaSearch(sampleQuery, SearchEnginePreset.MULTI) },
                                        ) {
                                            Box(
                                                modifier =
                                                    Modifier.defaultMinSize(minHeight = 48.dp)
                                                        .padding(horizontal = 14.dp, vertical = 8.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    sampleQuery,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.link,
                                                )
                                            }
                                        }
                                    }
                            }
                            Text(
                                "Bookmarks & Local Dev",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.foreground,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                listOf(
                                        "Android Docs" to "https://developer.android.com",
                                        "Docs.rs" to "https://docs.rs",
                                        "GitHub" to "https://github.com",
                                        "Wikipedia" to "https://en.wikipedia.org",
                                    )
                                    .forEach { (label, url) ->
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = colors.sidebarElevated,
                                            onClick = { browser.openSearchResultInBrowser(url) },
                                        ) {
                                            Row(
                                                modifier =
                                                    Modifier.defaultMinSize(minHeight = 48.dp)
                                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Icon(
                                                    Icons.Outlined.OpenInBrowser,
                                                    null,
                                                    tint = colors.link,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                                Text(
                                                    label,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = colors.foreground,
                                                )
                                            }
                                        }
                                    }
                            }
                        }
                    }
                }
            }

            if (state.controlMode != BrowserControlMode.IDLE) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = colors.sidebar.copy(alpha = 0.94f),
                    border = BorderStroke(1.dp, if (state.userPausedAgent) colors.warning else colors.accent),
                    modifier = Modifier.align(Alignment.BottomCenter).padding(14.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = state.lastAgentAction ?: "Browser automation active",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.foreground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (state.userPausedAgent) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = colors.accent,
                                onClick = { browser.resumeAgentControl() },
                            ) {
                                Row(
                                    modifier =
                                        Modifier.defaultMinSize(minHeight = 40.dp)
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        Icons.Outlined.PlayArrow,
                                        null,
                                        tint = colors.onAccent,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text("Resume", style = MaterialTheme.typography.labelSmall, color = colors.onAccent)
                                }
                            }
                        } else {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = colors.warning.copy(alpha = 0.18f),
                                border = BorderStroke(1.dp, colors.warning.copy(alpha = 0.55f)),
                                onClick = { browser.takeControlByUser() },
                            ) {
                                Row(
                                    modifier =
                                        Modifier.defaultMinSize(minHeight = 40.dp)
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        Icons.Outlined.PanTool,
                                        null,
                                        tint = colors.warning,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        "Take control",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.warning,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(visible = showConsole) {
            Column(modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 210.dp).background(colors.sidebar)) {
                HorizontalDivider(thickness = 1.dp, color = colors.border)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "CONSOLE (${state.consoleLogs.size})",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.mutedForeground,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = colors.card,
                            border = BorderStroke(1.dp, colors.border),
                            onClick = { browser.clearConsoleLogs() },
                        ) {
                            Text(
                                "Clear",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.secondaryForeground,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                        IconButton(onClick = { showConsole = false }, modifier = Modifier.size(48.dp)) {
                            Icon(
                                Icons.Outlined.Close,
                                "Close console",
                                tint = colors.mutedForeground,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
                if (state.consoleLogs.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                        Text(
                            "No console output captured",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.mutedForeground,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(state.consoleLogs) { log ->
                            val c =
                                when {
                                    log.level.contains("ERROR") || log.level.contains("BLOCKED") -> colors.error
                                    log.level.contains("WARN") -> colors.warning
                                    else -> colors.foreground
                                }
                            Text(
                                "[${log.timestamp}] ${log.level}: ${log.message}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = c,
                            )
                        }
                    }
                }
            }
        }
    }
}
