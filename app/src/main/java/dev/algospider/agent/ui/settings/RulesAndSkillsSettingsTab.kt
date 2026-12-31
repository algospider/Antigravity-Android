package dev.algospider.agent.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.algospider.agent.kernel.agents.LocalAgentDefinition
import dev.algospider.agent.kernel.context.ExperienceCard
import dev.algospider.agent.ui.theme.LocalAntigravityColors
import dev.algospider.agent.workspace.WorkspaceDiscovery
import dev.algospider.agent.workspace.WorkspaceFiles
import dev.algospider.agent.workspace.WorkspaceInspection
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun RulesAndSkillsTab(
    workspacePath: String,
    discoveredSubagents: List<LocalAgentDefinition>,
    discoveredHooks: List<WorkspaceDiscovery.DiscoveredHookEntry>,
    experienceCards: List<ExperienceCard>,
    readHooksJsonAsync: suspend () -> String,
    onSaveHooksJson: (String) -> Unit,
    onSaveExperienceCard: (String, String, String, String, String) -> Unit,
    onSaveInstructions: (String) -> Unit,
    onCreateSkill: (String, String, String) -> Unit,
) {
    val colors = LocalAntigravityColors.current
    val inspection by
        produceState<WorkspaceInspection?>(initialValue = null, workspacePath) {
            value = withContext(Dispatchers.IO) { WorkspaceFiles.inspectWorkspace(File(workspacePath)) }
        }
    val initialHooksJson by
        produceState(initialValue = "{\n  \"hooks\": {}\n}\n", workspacePath) {
            value = withContext(Dispatchers.IO) { readHooksJsonAsync() }
        }

    val loadedInspection = inspection
    var agentsMd by
        remember(workspacePath, loadedInspection?.instructionsText) {
            mutableStateOf(
                loadedInspection?.instructionsText
                    ?: "# Project Instructions (AGENTS.md)\n\n- Keep changes modular and verified.\n"
            )
        }
    var skillName by remember { mutableStateOf("") }
    var skillDesc by remember { mutableStateOf("") }
    var skillBody by remember { mutableStateOf("") }

    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Workspace Context Snapshot", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
            Text(
                text =
                    if (loadedInspection == null) {
                        "Scanning workspace…"
                    } else {
                        "Files: ${loadedInspection.fileCount} • Stack: ${loadedInspection.techStack.ifEmpty { listOf("Generic") }.joinToString(", ")}"
                    },
                style = MaterialTheme.typography.bodySmall,
                color = colors.secondaryForeground,
            )
            if (discoveredSubagents.isNotEmpty()) {
                Text(
                    text = "Subagents: ${discoveredSubagents.joinToString(", ") { it.name }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedForeground,
                )
            }
        }
    }

    Text("Workspace AGENTS.md Instructions", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    OutlinedTextField(
        value = agentsMd,
        onValueChange = { agentsMd = it },
        label = { Text("AGENTS.md Instructions") },
        minLines = 5,
        modifier = Modifier.fillMaxWidth(),
        colors =
            OutlinedTextFieldDefaults.colors(
                focusedBorderColor = colors.accent,
                unfocusedBorderColor = colors.border,
                focusedTextColor = colors.foreground,
                unfocusedTextColor = colors.foreground,
            ),
    )
    Button(
        onClick = { onSaveInstructions(agentsMd) },
        shape = RoundedCornerShape(8.dp),
        colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
    ) {
        Text("Save AGENTS.md")
    }

    Text("Discovered Skills (.agent/skills)", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
    val skills = loadedInspection?.skills.orEmpty()
    if (skills.isEmpty()) {
        Text(
            "No local workspace skills yet.",
            style = MaterialTheme.typography.bodySmall,
            color = colors.mutedForeground,
        )
    } else {
        skills.forEach { sk ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                color = colors.card,
                border = BorderStroke(1.dp, colors.border),
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(sk.name, style = MaterialTheme.typography.labelMedium, color = colors.accent)
                    if (sk.description.isNotBlank()) {
                        Text(
                            sk.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.secondaryForeground,
                        )
                    }
                }
            }
        }
    }

    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Create Workspace Skill", style = MaterialTheme.typography.titleSmall, color = colors.foreground)
            OutlinedTextField(
                value = skillName,
                onValueChange = { skillName = it },
                label = { Text("Skill slug (e.g. api-testing)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Skill slug" },
            )
            OutlinedTextField(
                value = skillDesc,
                onValueChange = { skillDesc = it },
                label = { Text("When to use this skill") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "When to use this skill" },
            )
            OutlinedTextField(
                value = skillBody,
                onValueChange = { skillBody = it },
                label = { Text("Skill instructions (Markdown)") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Skill instructions Markdown" },
            )
            Button(
                onClick = {
                    if (skillName.isNotBlank()) {
                        onCreateSkill(skillName, skillDesc, skillBody)
                        skillName = ""
                        skillDesc = ""
                        skillBody = ""
                    }
                },
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
            ) {
                Text("Add Skill")
            }
        }
    }

    var hooksDraft by remember(workspacePath, initialHooksJson) { mutableStateOf(initialHooksJson) }
    Text(
        "Lifecycle Hooks (.agent/hooks.json · ${discoveredHooks.size} active)",
        style = MaterialTheme.typography.titleSmall,
        color = colors.foreground,
    )
    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (discoveredHooks.isNotEmpty()) {
                discoveredHooks.take(6).forEach { h ->
                    Text(
                        "• [${h.event}] matcher=${h.matcher} (${h.type}): ${h.description.ifBlank { h.command.ifBlank { h.pattern } }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.secondaryForeground,
                    )
                }
            }
            OutlinedTextField(
                value = hooksDraft,
                onValueChange = { hooksDraft = it },
                label = { Text("hooks.json Configuration") },
                minLines = 5,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "hooks.json Configuration" },
                colors =
                    OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.accent,
                        unfocusedBorderColor = colors.border,
                        focusedTextColor = colors.foreground,
                        unfocusedTextColor = colors.foreground,
                    ),
            )
            Button(
                onClick = { onSaveHooksJson(hooksDraft) },
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
            ) {
                Text("Save hooks.json")
            }
        }
    }

    var expTitle by remember { mutableStateOf("") }
    var expProblem by remember { mutableStateOf("") }
    var expRootCause by remember { mutableStateOf("") }
    var expSolution by remember { mutableStateOf("") }
    var expTags by remember { mutableStateOf("") }
    Text(
        "REM Episodic Experience Memory (${experienceCards.size})",
        style = MaterialTheme.typography.titleSmall,
        color = colors.foreground,
    )
    Surface(shape = RoundedCornerShape(10.dp), color = colors.card, border = BorderStroke(1.dp, colors.border)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            experienceCards.takeLast(6).reversed().forEach { card ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = colors.sidebarElevated,
                    border = BorderStroke(1.dp, colors.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(card.title, style = MaterialTheme.typography.labelMedium, color = colors.accent)
                        if (card.problem.isNotBlank()) {
                            Text(card.problem, style = MaterialTheme.typography.bodySmall, color = colors.foreground)
                        }
                        if (card.verifiedSolution.isNotBlank()) {
                            Text(
                                "Fix: ${card.verifiedSolution}",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.success,
                            )
                        }
                    }
                }
            }
            OutlinedTextField(
                value = expTitle,
                onValueChange = { expTitle = it },
                label = { Text("Experience card title") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Experience card title" },
            )
            OutlinedTextField(
                value = expProblem,
                onValueChange = { expProblem = it },
                label = { Text("Problem symptom") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Problem symptom" },
            )
            OutlinedTextField(
                value = expRootCause,
                onValueChange = { expRootCause = it },
                label = { Text("Root cause") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Root cause" },
            )
            OutlinedTextField(
                value = expSolution,
                onValueChange = { expSolution = it },
                label = { Text("Verified solution / rule") },
                minLines = 2,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Verified solution or rule" },
            )
            OutlinedTextField(
                value = expTags,
                onValueChange = { expTags = it },
                label = { Text("Tags (comma separated)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Experience tags" },
            )
            Button(
                onClick = {
                    if (expTitle.isNotBlank() && expSolution.isNotBlank()) {
                        onSaveExperienceCard(expTitle, expProblem, expRootCause, expSolution, expTags)
                        expTitle = ""
                        expProblem = ""
                        expRootCause = ""
                        expSolution = ""
                        expTags = ""
                    }
                },
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
            ) {
                Text("Save Experience Card")
            }
        }
    }
}
