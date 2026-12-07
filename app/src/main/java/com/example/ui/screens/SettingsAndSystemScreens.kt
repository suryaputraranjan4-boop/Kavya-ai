package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.example.ai.OfflinePrivacyGuard
import com.example.ui.components.GlassCard
import com.example.ui.components.StatusBadge
import com.example.ui.theme.*
import com.example.utils.AppPreferences
import com.example.viewmodel.KavyaViewModel
import java.io.File
import java.util.Locale

@Composable
fun SettingsScreen(navController: NavController) {
    SimpleScreen("Settings", navController) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            contentPadding = PaddingValues(top = 12.dp, bottom = 100.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                SettingsSectionHeader("Companion")
                val context = LocalContext.current
                var selectedVoice by remember { mutableStateOf(AppPreferences.getLiveVoiceName(context)) }
                var selectedSensitivity by remember {
                    mutableStateOf(com.example.voice.NoiseSensitivity.fromPreference(AppPreferences.getLiveNoiseSensitivity(context)))
                }

                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    backgroundColor = SurfaceGlass.copy(alpha = 0.80f)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SettingRow("Proactive Conversation", "Natural follow-ups, screen context & silence rules", Icons.Default.ChatBubble, AccentCyan) {
                            navController.navigate("proactive_settings")
                        }

                        HorizontalDivider(color = OutlineVariant)

                        // Minimal Gemini Live Voice & Noise Sensitivity controls
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(PrimaryLight.copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.Mic, contentDescription = null, tint = PrimaryLight, modifier = Modifier.size(20.dp))
                            }
                            Spacer(modifier = Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "Gemini Live Voice",
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = TextPrimary
                                )
                                Text(
                                    "Hindi, English & Hinglish • Real-time barge-in",
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                    color = TextTertiary
                                )
                            }
                        }

                        Text(
                            text = "Voice",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                            color = TextSecondary,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )

                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            items(com.example.ai.GeminiModelRegistry.LIVE_FEMININE_VOICES) { option ->
                                val isSelected = selectedVoice.equals(option.name, ignoreCase = true)
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (isSelected) Primary.copy(alpha = 0.28f) else SurfaceVariant.copy(alpha = 0.6f),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .border(
                                            1.dp,
                                            if (isSelected) PrimaryLight else OutlineVariant,
                                            RoundedCornerShape(14.dp)
                                        )
                                        .clickable {
                                            selectedVoice = option.name
                                            AppPreferences.setLiveVoiceName(context, option.name)
                                            com.example.voice.LiveVoiceService.reloadSettings(context)
                                        }
                                        .testTag("settings_live_voice_${option.name.lowercase(Locale.ROOT)}")
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalArrangement = Arrangement.Center
                                    ) {
                                        Text(
                                            text = option.name,
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (isSelected) Color.White else TextPrimary
                                        )
                                        Text(
                                            text = option.tone,
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                            color = if (isSelected) PrimaryLight else TextTertiary
                                        )
                                    }
                                }
                            }
                        }

                        Text(
                            text = "Noise Sensitivity",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                            color = TextSecondary,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            com.example.voice.NoiseSensitivity.entries.forEach { level ->
                                val isSelected = selectedSensitivity == level
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isSelected) AccentCyan.copy(alpha = 0.22f) else SurfaceVariant.copy(alpha = 0.6f),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .border(
                                            1.dp,
                                            if (isSelected) AccentCyan else OutlineVariant,
                                            RoundedCornerShape(12.dp)
                                        )
                                        .clickable {
                                            selectedSensitivity = level
                                            AppPreferences.setLiveNoiseSensitivity(context, level.name)
                                            com.example.voice.LiveVoiceService.reloadSettings(context)
                                        }
                                        .testTag("settings_noise_${level.name.lowercase(Locale.ROOT)}")
                                ) {
                                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 10.dp)) {
                                        Text(
                                            text = level.label,
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (isSelected) AccentCyan else TextPrimary
                                        )
                                    }
                                }
                            }
                        }

                        Text(
                            text = when (selectedSensitivity) {
                                com.example.voice.NoiseSensitivity.LOW -> "Low: Strongest background noise filtering for busy or windy spaces."
                                com.example.voice.NoiseSensitivity.MEDIUM -> "Medium: Balanced noise filtering for everyday rooms and fans."
                                com.example.voice.NoiseSensitivity.HIGH -> "High: Best for quiet rooms and soft-spoken voice pickup."
                            },
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                            color = TextTertiary,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )
                    }
                }
            }

            item {
                SettingsSectionHeader("Vision & Setup")
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    backgroundColor = SurfaceGlass.copy(alpha = 0.80f)
                ) {
                    SettingRow("AI Provider Hub", "OpenRouter, Hugging Face, Gemini & Local Models", Icons.Default.VpnKey, AccentPurpleLight) {
                        navController.navigate("ai_api_hub")
                    }
                    HorizontalDivider(color = OutlineVariant, modifier = Modifier.padding(vertical = 4.dp))
                    SettingRow("Permissions & Service Status", "Accessibility, overlay & notification permissions", Icons.Default.Security, SuccessGreen) {
                        navController.navigate("permissions")
                    }
                    HorizontalDivider(color = OutlineVariant, modifier = Modifier.padding(vertical = 4.dp))
                    SettingRow("Run Setup Flow Again", "First-launch configuration & permissions wizard", Icons.Default.RestartAlt, PrimaryLight) {
                        navController.navigate("onboarding")
                    }
                    HorizontalDivider(color = OutlineVariant, modifier = Modifier.padding(vertical = 4.dp))
                    SettingRow("Share Screen & Vision", "Live perception feed & screen controls", Icons.Default.ScreenShare, AccentCyan) {
                        navController.navigate("screenshare")
                    }
                    HorizontalDivider(color = OutlineVariant, modifier = Modifier.padding(vertical = 4.dp))
                    SettingRow("Vision Studio & Orb", "Visualization library, on-device vision & floating orb", Icons.Default.BlurOn, Primary) {
                        navController.navigate("jarvis_intelligence")
                    }
                    HorizontalDivider(color = OutlineVariant, modifier = Modifier.padding(vertical = 4.dp))
                    SettingRow("Automations & Routines", "Multi-step shortcuts & offline alarms", Icons.Default.AutoMode, AccentPurpleLight) {
                        navController.navigate("routines")
                    }
                    HorizontalDivider(color = OutlineVariant, modifier = Modifier.padding(vertical = 4.dp))
                    SettingRow("Visual Action Engine", "Precision screen control & emergency stop", Icons.Default.TouchApp, AccentCyan) {
                        navController.navigate("visual_action_control")
                    }
                }
            }

            item {
                SettingsSectionHeader("System & Preferences")
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    backgroundColor = SurfaceGlass.copy(alpha = 0.80f)
                ) {
                    SettingRow("Automation Diagnostics", "Live state, task traces & self-test", Icons.Default.BugReport, PrimaryLight) {
                        navController.navigate("automation_debug")
                    }
                    HorizontalDivider(color = OutlineVariant, modifier = Modifier.padding(vertical = 4.dp))
                    SettingRow("Appearance", "Glass themes and display preferences", Icons.Default.Palette, Secondary) {
                        navController.navigate("appearance")
                    }
                    HorizontalDivider(color = OutlineVariant, modifier = Modifier.padding(vertical = 4.dp))
                    SettingRow("Language", "Chat & interface language settings", Icons.Default.Language, TextSecondary) {
                        navController.navigate("language")
                    }
                    HorizontalDivider(color = OutlineVariant, modifier = Modifier.padding(vertical = 4.dp))
                    SettingRow("Assistant Memory", "Learned app aliases & Obsidian sync", Icons.Default.Memory, TextSecondary) {
                        navController.navigate("memory")
                    }
                    HorizontalDivider(color = OutlineVariant, modifier = Modifier.padding(vertical = 4.dp))
                    SettingRow("Advanced", "Strict offline mode, cache & runtime info", Icons.Default.SettingsApplications, TextSecondary) {
                        navController.navigate("advanced")
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        color = TextSecondary,
        modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
    )
}

@Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    iconColor: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(iconColor.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = iconColor, modifier = Modifier.size(20.dp))
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = TextPrimary)
            Text(subtitle, style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp), color = TextTertiary)
        }
        Icon(Icons.Default.ChevronRight, contentDescription = null, tint = TextTertiary, modifier = Modifier.size(20.dp))
    }
}

@Composable
fun AppearanceScreen(navController: NavController) {
    val context = LocalContext.current
    var selectedTheme by remember { mutableStateOf(AppPreferences.getSelectedTheme(context)) }

    SimpleScreen("Appearance", navController) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Theme Selection", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = TextSecondary)
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedTheme = "Futuristic Dark"
                                AppPreferences.setSelectedTheme(context, selectedTheme)
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text("Futuristic Dark", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                            Text("Deep Navy/Black with Pink & Purple Glow", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                        RadioButton(
                            selected = selectedTheme == "Futuristic Dark",
                            onClick = {
                                selectedTheme = "Futuristic Dark"
                                AppPreferences.setSelectedTheme(context, selectedTheme)
                            }
                        )
                    }

                    HorizontalDivider(color = OutlineVariant)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedTheme = "Cyber Anime"
                                AppPreferences.setSelectedTheme(context, selectedTheme)
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text("Cyber Anime", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                            Text("Vibrant Neon & Soft Glow Accents", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                        RadioButton(
                            selected = selectedTheme == "Cyber Anime",
                            onClick = {
                                selectedTheme = "Cyber Anime"
                                AppPreferences.setSelectedTheme(context, selectedTheme)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun LanguageScreen(navController: NavController) {
    val context = LocalContext.current
    var selectedLang by remember { mutableStateOf(AppPreferences.getLanguage(context)) }

    SimpleScreen("Language", navController) {
        LazyColumn(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text("Chat & Interface Language", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = TextSecondary)
            }
            item {
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedLang = "hi"
                                    AppPreferences.setLanguage(context, "hi")
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text("Hindi & Hinglish (हिंदी / Hinglish)", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                                Text("Natural native conversational tone (Default)", style = MaterialTheme.typography.bodySmall, color = SuccessGreenGlow)
                            }
                            RadioButton(
                                selected = selectedLang == "hi",
                                onClick = {
                                    selectedLang = "hi"
                                    AppPreferences.setLanguage(context, "hi")
                                }
                            )
                        }

                        HorizontalDivider(color = OutlineVariant)

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedLang = "en"
                                    AppPreferences.setLanguage(context, "en")
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text("English", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                                Text("Clear English text responses", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                            }
                            RadioButton(
                                selected = selectedLang == "en",
                                onClick = {
                                    selectedLang = "en"
                                    AppPreferences.setLanguage(context, "en")
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PrivacyScreen(navController: NavController, viewModel: KavyaViewModel) {
    val diag by viewModel.latestDiagnostic.collectAsState()
    val agentDiagnostics by com.example.agent.DiagnosticEngine.recentDiagnostics.collectAsState()
    var testQuery by remember { mutableStateOf("") }
    var testResult by remember { mutableStateOf<String?>(null) }

    SimpleScreen("Developer Diagnostics", navController) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
            contentPadding = PaddingValues(top = 12.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Text("Universal Agent & Resolver Diagnostics", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = TextPrimary)
                Spacer(modifier = Modifier.height(4.dp))
                Text("Deterministic index, multi-step execution traces, and verification logs.", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }

            item {
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Agent Execution Traces", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = TextPrimary)
                        if (agentDiagnostics.isNotEmpty()) {
                            TextButton(onClick = { com.example.agent.DiagnosticEngine.clearDiagnostics() }) {
                                Text("Clear", color = TextTertiary, fontSize = 12.sp)
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))

                    if (agentDiagnostics.isEmpty()) {
                        Text("No multi-step automation traces recorded yet.", style = MaterialTheme.typography.bodySmall, color = TextTertiary)
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            agentDiagnostics.take(5).forEach { record ->
                                val isPass = record.success
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Surface.copy(alpha = 0.6f))
                                        .padding(10.dp)
                                ) {
                                    Column {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(
                                                text = "Target: ${record.targetApp}",
                                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                                color = TextPrimary
                                            )
                                            Text(
                                                text = if (isPass) "SUCCESS (${record.completedSteps}/${record.totalSteps})" else "FAILED",
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (isPass) SuccessGreen else Error
                                                )
                                            )
                                        }
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = "Prompt: \"${record.prompt}\"",
                                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                            color = TextSecondary
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                        record.stepsSummary.forEach { step ->
                                            Text(
                                                text = "• $step",
                                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextTertiary)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Text("Interactive App Resolver Test", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = TextPrimary)
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = testQuery,
                        onValueChange = {
                            testQuery = it
                            if (it.isNotBlank()) {
                                val res = viewModel.commandRouter.appResolver.resolve(it)
                                testResult = "• Target: ${viewModel.commandRouter.appResolver.extractAppNameFromNaturalLanguage(it)}\n• Matched: ${res.matchedApp?.appName ?: "None"}\n• Package: ${res.matchedApp?.packageName ?: "None"}\n• Confidence: ${res.confidence}\n• Reason: ${res.reason}"
                            } else {
                                testResult = null
                            }
                        },
                        label = { Text("Enter prompt (e.g. YT kholo, Open YouTube)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (testResult != null) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(testResult!!, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = TextSecondary))
                    }
                }
            }

            item {
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Text("Latest Launch Diagnostic", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = TextPrimary)
                    Spacer(modifier = Modifier.height(8.dp))
                    if (diag != null) {
                        Text("Requested: ${diag!!.requestedApp}", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, color = TextSecondary))
                        Text("Resolved: ${diag!!.resolvedApp}", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, color = TextSecondary))
                        Text("Package: ${diag!!.packageName}", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, color = TextSecondary))
                        Text("Verification: ${diag!!.verification}", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, color = if (diag!!.verification.startsWith("PASS")) SuccessGreen else Error))
                    } else {
                        Text("No app launch performed yet.", style = MaterialTheme.typography.bodySmall, color = TextTertiary)
                    }
                }
            }

            item {
                val count = viewModel.commandRouter.appResolver.getInstalledApps().size
                Button(
                    onClick = { viewModel.commandRouter.appResolver.refreshIndex() },
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Primary)
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, tint = Color.White)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Re-index Installed Apps ($count)", color = Color.White)
                }
            }
        }
    }
}

@Composable
fun AdvancedScreen(navController: NavController) {
    val context = LocalContext.current
    var strictOffline by remember { mutableStateOf(OfflinePrivacyGuard.isStrictOfflineMode(context)) }
    var cacheBytes by remember { mutableLongStateOf(directorySizeBytes(context.cacheDir)) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    SimpleScreen("Advanced", navController) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Strict Offline Privacy Mode", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold), color = TextPrimary)
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            "Blocks all outbound AI and model download requests. Forces on-device inference only.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                    Switch(
                        checked = strictOffline,
                        onCheckedChange = { enabled ->
                            strictOffline = enabled
                            AppPreferences.setOfflineFallbackEnabled(context, enabled)
                            if (enabled) {
                                OfflinePrivacyGuard.cancelAllActiveCloudRequests("User enabled Strict Offline Mode")
                            }
                            statusMessage = if (enabled) "Strict Offline Mode enabled." else "Online providers & downloads enabled."
                        },
                        modifier = Modifier.testTag("advanced_strict_offline_switch")
                    )
                }
            }

            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Storage & Cache Maintenance", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold), color = TextPrimary)
                    val cacheMb = String.format(Locale.US, "%.2f MB", cacheBytes / (1024f * 1024f))
                    Text("Temporary cache size: $cacheMb", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    OutlinedButton(
                        onClick = {
                            context.cacheDir?.listFiles()?.forEach { child ->
                                runCatching { child.deleteRecursively() }
                            }
                            cacheBytes = directorySizeBytes(context.cacheDir)
                            statusMessage = "Temporary cache cleared."
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("advanced_clear_cache_button")
                    ) {
                        Icon(Icons.Default.CleaningServices, contentDescription = null, tint = AccentCyan, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Clear Temporary Cache", color = AccentCyan)
                    }
                    statusMessage?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = SuccessGreenGlow)
                    }
                }
            }

            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Runtime Environment", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold), color = TextPrimary)
                    Text("Android API: ${android.os.Build.VERSION.SDK_INT}", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    Text("ABIs: ${android.os.Build.SUPPORTED_ABIS.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    Text("Primary AI Stack: Gemini + OpenRouter + On-Device GGUF/ONNX", style = MaterialTheme.typography.bodySmall, color = TextTertiary)
                }
            }
        }
    }
}

private fun directorySizeBytes(dir: File?): Long {
    if (dir == null || !dir.exists()) return 0L
    if (dir.isFile) return dir.length()
    return dir.listFiles()?.sumOf { directorySizeBytes(it) } ?: 0L
}

@Composable
fun ProactiveSettingsScreen(navController: NavController, viewModel: KavyaViewModel) {
    val isProactive by viewModel.proactiveController.isProactiveMode.collectAsState()
    val isScreenAware by viewModel.proactiveController.isScreenAwareness.collectAsState()
    val frequency by viewModel.proactiveController.frequency.collectAsState()
    val silenceUntil by viewModel.proactiveController.silenceUntil.collectAsState()

    val now = System.currentTimeMillis()
    val isCurrentlySilenced = silenceUntil > now
    val silenceRemainingMin = if (isCurrentlySilenced) ((silenceUntil - now) / 60000L) + 1 else 0

    SimpleScreen("Proactive Conversation", navController) {
        LazyColumn(
            modifier = Modifier.padding(horizontal = 20.dp),
            contentPadding = PaddingValues(top = 12.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    backgroundColor = if (isProactive) SurfaceGlass.copy(alpha = 0.9f) else SurfaceGlass.copy(alpha = 0.5f),
                    borderColor = if (isProactive) PrimaryLight.copy(alpha = 0.4f) else OutlineVariant
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Proactive Mode", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = TextPrimary)
                                Spacer(modifier = Modifier.width(8.dp))
                                if (isProactive) {
                                    StatusBadge(text = "ACTIVE", isActive = true, activeColor = SuccessGreen)
                                } else {
                                    StatusBadge(text = "MUTED", isActive = false, inactiveColor = TextTertiary)
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                "When enabled, Kavya naturally follows up, engages in warm conversations, and reacts without rigid Q&A stopping.",
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp),
                                color = TextSecondary
                            )
                        }
                        Switch(
                            checked = isProactive,
                            onCheckedChange = { viewModel.proactiveController.setProactiveMode(it) },
                            colors = SwitchDefaults.colors(checkedThumbColor = Primary, checkedTrackColor = PrimaryContainer)
                        )
                    }
                }
            }

            item {
                SettingsSectionHeader("Privacy & Perception")
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Screen Context Awareness", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = TextPrimary)
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                "Allow Kavya to offer helpful tips or summaries based on active apps. Off by default. Kavya never reads passwords or private fields.",
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                color = TextSecondary
                            )
                        }
                        Switch(
                            checked = isScreenAware,
                            onCheckedChange = { viewModel.proactiveController.setScreenAwareness(it) },
                            colors = SwitchDefaults.colors(checkedThumbColor = AccentCyan, checkedTrackColor = PrimaryContainer)
                        )
                    }
                }
            }

            item {
                SettingsSectionHeader("Conversation Frequency")
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        com.example.proactive.ProactiveFrequency.entries.forEach { freq ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { viewModel.proactiveController.setFrequency(freq) }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(freq.displayName, color = TextPrimary, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        when (freq) {
                                            com.example.proactive.ProactiveFrequency.QUIET -> "Fewer proactive messages, high patience, only high-relevance moments."
                                            com.example.proactive.ProactiveFrequency.BALANCED -> "Standard natural conversation pacing."
                                            com.example.proactive.ProactiveFrequency.CHATTY -> "Lively, frequent follow-ups and active participation."
                                        },
                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                        color = TextSecondary
                                    )
                                }
                                RadioButton(
                                    selected = frequency == freq,
                                    onClick = { viewModel.proactiveController.setFrequency(freq) }
                                )
                            }
                            if (freq != com.example.proactive.ProactiveFrequency.entries.last()) {
                                HorizontalDivider(color = OutlineVariant)
                            }
                        }
                    }
                }
            }

            item {
                SettingsSectionHeader("Temporary Silence")
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (isCurrentlySilenced) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(AccentPurple.copy(alpha = 0.2f))
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    "Kavya is silenced for ~$silenceRemainingMin min",
                                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold, color = AccentPurpleLight)
                                )
                                TextButton(onClick = { viewModel.proactiveController.clearSilence() }) {
                                    Text("Resume", color = SuccessGreenGlow, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                        Text("Quick Silence Presets:", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { viewModel.proactiveController.setTemporarySilence(5 * 60 * 1000L) },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                            ) {
                                Text("5 Min", fontSize = 11.sp, color = TextPrimary)
                            }
                            OutlinedButton(
                                onClick = { viewModel.proactiveController.setTemporarySilence(15 * 60 * 1000L) },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                            ) {
                                Text("15 Min", fontSize = 11.sp, color = TextPrimary)
                            }
                            OutlinedButton(
                                onClick = { viewModel.proactiveController.setTemporarySilence(30 * 60 * 1000L) },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                            ) {
                                Text("30 Min", fontSize = 11.sp, color = TextPrimary)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun HelpSupportScreen(navController: NavController) {
    val scrollState = rememberScrollState()

    SimpleScreen(
        title = "Help & Support",
        navController = navController
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Spacer(modifier = Modifier.height(2.dp))

            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Kavya AI Assistant • Quick Guide",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = TextPrimary
                    )
                    Text(
                        text = "Kavya is a multimodal Android assistant supporting Gemini, OpenRouter, on-device GGUF/ONNX models, and live screen perception.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            }

            SettingsSectionHeader("Supported Chat & Screen Commands")
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("• \"Explain screen\" / \"Is screen ko samjhao\": Analyzes the current screen.", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                    Text("• \"Guide me step by step\": Launches interactive step guidance.", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                    Text("• \"Stop\" / \"Ruko\": Immediately halts active automation.", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                    Text("• \"Chup raho\": Temporarily pauses proactive follow-ups.", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                }
            }

            SettingsSectionHeader("Chat & Attachments")
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("• Camera: Take a live photo and analyze it with AI.", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                    Text("• PDF Scanner: Scans document images and produces real PDF files.", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                    Text("• Live Screen: Grants real-time MediaProjection screen awareness.", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                    Text("• Document Picker: Extracts text from TXT, MD, CSV, JSON and sends to AI.", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                }
            }

            SettingsSectionHeader("Memory & Obsidian Vault")
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("• Room DB: All learned facts and preferences are persistently stored.", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                    Text("• Obsidian Sync: Select any Obsidian Vault folder via Storage Access Framework to sync memories as structured Markdown notes.", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}
