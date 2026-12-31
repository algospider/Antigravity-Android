package dev.algospider.agent.mcp

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpClientModulesTest {

    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun `risk classifier enforces fail-closed approval, collision-safe names, and canonical json`() {
        // Fail closed when hints are absent even if server requireApproval = false
        assertThat(McpRiskClassifier.requiresApproval(serverRequireApproval = false, McpToolHints())).isTrue()
        // Explicit readOnlyHint = true with no destructive/openWorld skips approval
        assertThat(
                McpRiskClassifier.requiresApproval(
                    serverRequireApproval = false,
                    McpToolHints(readOnlyHint = true, destructiveHint = false, openWorldHint = false),
                )
            )
            .isFalse()
        // Server override always requires approval
        assertThat(
                McpRiskClassifier.requiresApproval(
                    serverRequireApproval = true,
                    McpToolHints(readOnlyHint = true, destructiveHint = false, openWorldHint = false),
                )
            )
            .isTrue()

        val n1 =
            McpRiskClassifier.normalizeToolName("github-prod", "very_long_repository_issue_listing_tool_name_alpha")
        val n2 = McpRiskClassifier.normalizeToolName("github-prod", "very_long_repository_issue_listing_tool_name_beta")
        assertThat(n1.length).isAtMost(60)
        assertThat(n2.length).isAtMost(60)
        assertThat(n1).isNotEqualTo(n2)

        val unsorted = buildJsonObject {
            put("z", JsonPrimitive(1))
            put(
                "a",
                buildJsonObject {
                    put("d", JsonPrimitive("x"))
                    put("b", JsonPrimitive("y"))
                },
            )
        }
        val canonical = McpRiskClassifier.canonicalizeJson(unsorted) as JsonObject
        assertThat(canonical.keys.toList()).containsExactly("a", "z").inOrder()
        val nested = canonical["a"] as JsonObject
        assertThat(nested.keys.toList()).containsExactly("b", "d").inOrder()

        val wrapped = McpRiskClassifier.wrapUntrustedText("srv", "hello")
        assertThat(wrapped).contains("<mcp_output server=\"srv\">")
    }

    @Test
    fun `pagination collects multiple pages and stops on duplicate cursor cycle`() = runBlocking {
        val pages =
            McpPagination.collectPaginated("tools/list") { cursor ->
                when (cursor) {
                    null -> McpPage(listOf("t1", "t2"), "c2")
                    "c2" -> McpPage(listOf("t3"), null)
                    else -> McpPage(emptyList(), null)
                }
            }
        assertThat(pages).containsExactly("t1", "t2", "t3").inOrder()

        var failed = false
        try {
            McpPagination.collectPaginated("tools/list") { _ -> McpPage(listOf("x"), "loop-cursor") }
        } catch (e: IllegalStateException) {
            failed = e.message?.contains("duplicate cursor") == true
        }
        assertThat(failed).isTrue()
    }

    @Test
    fun `catalog cache validates config hash and restores fresh entries`() {
        val json = Json { ignoreUnknownKeys = true }
        val cache = McpToolCatalogCache(tempFolder.newFolder("mcp_cache"), json)
        val profile =
            McpServerProfile(
                id = "srv1",
                name = "Docs",
                url = "https://mcp.example.com/sse",
                headers = listOf(McpHeader("Authorization", "Bearer a")),
            )
        val tool =
            McpDiscoveredTool(
                serverId = "srv1",
                serverName = "Docs",
                remoteName = "search",
                exposedName = "mcp_docs_search",
                description = "Search docs",
            )
        cache.write(
            profile,
            CachedMcpServerCatalog(cache.computeConfigHash(profile), System.currentTimeMillis(), tools = listOf(tool)),
        )

        val hit = cache.readIfFresh(profile)
        assertThat(hit).isNotNull()
        assertThat(hit!!.tools).containsExactly(tool)

        val changedHeaders = profile.copy(headers = listOf(McpHeader("Authorization", "Bearer b")))
        assertThat(cache.readIfFresh(changedHeaders)).isNull()
    }

    @Test
    fun `reconnect backoff distinguishes live and cold start schedules`() {
        assertThat(McpReconnectCoordinator.computeBackoffMs(1, coldStart = false)).isEqualTo(1_000L)
        assertThat(McpReconnectCoordinator.computeBackoffMs(3, coldStart = false)).isEqualTo(4_000L)
        assertThat(McpReconnectCoordinator.computeBackoffMs(6, coldStart = false)).isEqualTo(10_000L)

        assertThat(McpReconnectCoordinator.computeBackoffMs(1, coldStart = true)).isEqualTo(2_000L)
        assertThat(McpReconnectCoordinator.computeBackoffMs(2, coldStart = true)).isEqualTo(8_000L)
        assertThat(McpReconnectCoordinator.computeBackoffMs(3, coldStart = true)).isEqualTo(32_000L)
    }
}
