package com.example.angi.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.AngiApp
import com.example.angi.data.settings.AngiSettings
import com.example.angi.runtime.proot.KaliAuthorizationPolicy
import com.example.angi.runtime.proot.LinuxDistroId
import com.example.ui.theme.AngiDarkBackground
import com.example.ui.theme.AngiDarkSurface
import com.example.ui.theme.AngiDarkSurfaceVariant
import com.example.ui.theme.AngiPrimary
import com.example.ui.theme.AngiSecondary
import com.example.ui.theme.AngiTextPrimary
import com.example.ui.theme.AngiTextSecondary
import com.example.ui.theme.AngiTextTertiary

/** Memory, dynamic context, permission boundaries, extensible tools and rootless Kali controls. */
@Composable
fun AgentCapabilitiesSettings(
    viewModel: SettingsViewModel,
    settings: AngiSettings,
    modifier: Modifier = Modifier
) {
    val memories by viewModel.memories.collectAsState()
    val actionMessage by viewModel.agentActionMessage.collectAsState()
    val isKaliInstalling by viewModel.isKaliToolkitInstalling.collectAsState()
    val customRevision by viewModel.customToolsRevision.collectAsState()
    val customTools = remember(customRevision) { viewModel.customTools() }
    val skillsRevision by viewModel.skillsRevision.collectAsState()
    val skills = remember(skillsRevision) { viewModel.skills() }
    val clipboard = LocalClipboardManager.current

    var newMemory by remember { mutableStateOf("") }
    var manifestJson by remember { mutableStateOf("") }
    var skillJson by remember { mutableStateOf("") }
    var kaliScope by remember { mutableStateOf(settings.kaliAuthorizationScope) }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = AngiDarkSurface)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                "Autonomous Memory & Context",
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                color = AngiTextPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                "Persistent facts, objectives and lessons survive restarts. Dynamic context compacts long tool output and prioritises recent turns and failures.",
                fontSize = 12.sp,
                color = AngiTextSecondary
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Enable intelligent memory (${memories.size} stored)", fontSize = 13.sp, color = AngiTextPrimary)
                Switch(
                    checked = settings.isMemoryEnabled,
                    onCheckedChange = { viewModel.updateSettings(settings.copy(isMemoryEnabled = it)) }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Context budget: ${settings.contextTokenBudget} tokens", fontSize = 13.sp, color = AngiTextPrimary)
            }
            Slider(
                value = settings.contextTokenBudget.toFloat(),
                onValueChange = { viewModel.updateSettings(settings.copy(contextTokenBudget = (it / 256).toInt() * 256)) },
                valueRange = 512f..4096f,
                steps = 13
            )

            if (settings.isMemoryEnabled) {
                OutlinedTextField(
                    value = newMemory,
                    onValueChange = { newMemory = it },
                    label = { Text("Add a memory (e.g. My project uses Python 3.11)") },
                    modifier = Modifier.fillMaxWidth().testTag("memory_input"),
                    maxLines = 3
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { viewModel.addMemory(newMemory); newMemory = "" },
                        modifier = Modifier.testTag("save_memory_button")
                    ) { Text("Save", fontSize = 12.sp) }
                    OutlinedButton(onClick = { viewModel.clearMemories() }) { Text("Clear all", fontSize = 12.sp) }
                }
                if (memories.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    memories.take(8).forEach { memory ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${memory.kind.name}: ${memory.content.take(90)}",
                                fontSize = 11.sp,
                                color = AngiTextSecondary,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = { viewModel.deleteMemory(memory.id) }) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete memory", tint = AngiTextTertiary)
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Text("Permission Boundaries & Extensible Tools", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = AngiTextPrimary)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Android system tools", fontSize = 13.sp, color = AngiTextPrimary)
                Switch(
                    checked = settings.isAndroidSystemToolsEnabled,
                    onCheckedChange = { viewModel.updateSettings(settings.copy(isAndroidSystemToolsEnabled = it)) }
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Custom / plugin tools", fontSize = 13.sp, color = AngiTextPrimary)
                Switch(
                    checked = settings.isCustomToolsEnabled,
                    onCheckedChange = { viewModel.updateSettings(settings.copy(isCustomToolsEnabled = it)) }
                )
            }
            Text(
                "Sensitive actions (clipboard read, notifications, app launch, custom shell tools) always require explicit approval in Chat.",
                fontSize = 11.sp,
                color = AngiTextTertiary
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = manifestJson,
                onValueChange = { manifestJson = it },
                label = { Text("Import custom tool manifest JSON") },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 4
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { viewModel.importCustomTools(manifestJson); manifestJson = "" },
                    modifier = Modifier.testTag("import_custom_tools_button")
                ) {
                    Icon(Icons.Default.Extension, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Import", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(AngiApp.instance.customToolRepository.exportManifest())) }
                ) { Text("Export", fontSize = 12.sp) }
            }
            customTools.forEach { tool ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${tool.name} (${tool.kind})",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = AngiTextSecondary,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { viewModel.deleteCustomTool(tool.name) }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete custom tool", tint = AngiTextTertiary)
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Text("Skills", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = AngiTextPrimary)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Enable skills", fontSize = 13.sp, color = AngiTextPrimary)
                Switch(
                    checked = settings.isSkillsEnabled,
                    onCheckedChange = { viewModel.updateSettings(settings.copy(isSkillsEnabled = it)) }
                )
            }
            Text(
                "A skill bundles instructions (optionally keyword-triggered) with its own tools. " +
                    "Drop a folder containing SKILL.md (and optional tools.json) into filesDir/skills, " +
                    "or import skill JSON here. Bundled tools obey the same policy as custom tools.",
                fontSize = 11.sp,
                color = AngiTextTertiary
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = skillJson,
                onValueChange = { skillJson = it },
                label = { Text("Import skill JSON ({\"skills\":[...]})") },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 4
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { viewModel.importSkill(skillJson); skillJson = "" },
                    modifier = Modifier.testTag("import_skill_button")
                ) {
                    Icon(Icons.Default.Extension, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Import skill", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(AngiApp.instance.skillRepository.exportManifest())) }
                ) { Text("Export skills", fontSize = 12.sp) }
            }
            skills.forEach { skill ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            skill.name,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AngiTextPrimary
                        )
                        Text(
                            "${skill.id} · ${skill.description.take(90)}" +
                                if (skill.tools.isNotEmpty()) " · tools: ${skill.tools.joinToString { it.name }}" else "",
                            fontSize = 10.sp,
                            color = AngiTextSecondary
                        )
                    }
                    Switch(
                        checked = skill.enabled,
                        onCheckedChange = { enabled -> viewModel.setSkillEnabled(skill.id, enabled) },
                        modifier = Modifier.testTag("toggle_skill_${skill.id}")
                    )
                    IconButton(onClick = { viewModel.deleteSkill(skill.id) }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete skill", tint = AngiTextTertiary)
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Text("Rootless Linux Distribution", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = AngiTextPrimary)
            Text(
                "One canonical PRoot sandbox at filesDir/linux-sandbox. Switching distributions requires deleting the current rootfs in Diagnostics first.",
                fontSize = 11.sp,
                color = AngiTextSecondary
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LinuxDistroId.values().forEach { distro ->
                    FilterChip(
                        selected = settings.linuxDistro == distro,
                        onClick = { viewModel.selectLinuxDistro(distro) },
                        label = { Text(if (distro == LinuxDistroId.KALI_ROLLING) "Kali Rolling" else "Debian 12", fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = AngiSecondary,
                            selectedLabelColor = AngiDarkBackground,
                            containerColor = AngiDarkSurfaceVariant,
                            labelColor = AngiTextPrimary
                        ),
                        modifier = Modifier.testTag("distro_chip_${distro.name}")
                    )
                }
            }
            if (settings.linuxDistro == LinuxDistroId.KALI_ROLLING) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    KaliAuthorizationPolicy.POLICY_TEXT,
                    fontSize = 11.sp,
                    color = AngiSecondary
                )
                OutlinedTextField(
                    value = kaliScope,
                    onValueChange = { kaliScope = it },
                    label = { Text("Authorised target / scope (required)") },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 2
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { viewModel.grantKaliAuthorization(kaliScope) },
                        modifier = Modifier.testTag("grant_kali_authorization_button")
                    ) {
                        Icon(Icons.Default.Security, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Record consent", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = { viewModel.revokeKaliAuthorization() }) {
                        Text("Revoke", fontSize = 12.sp)
                    }
                }
                Button(
                    onClick = { viewModel.installKaliToolkit() },
                    enabled = !isKaliInstalling && settings.kaliAuthorizationAcknowledged,
                    modifier = Modifier.testTag("install_kali_toolkit_button")
                ) {
                    Text(if (isKaliInstalling) "Installing toolkit..." else "Install authorised Kali toolkit", fontSize = 12.sp)
                }
            }

            if (actionMessage != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    actionMessage!!,
                    fontSize = 11.sp,
                    color = AngiPrimary,
                    modifier = Modifier.fillMaxWidth().background(AngiDarkSurfaceVariant, RoundedCornerShape(6.dp)).padding(8.dp)
                )
            }
        }
    }
}
