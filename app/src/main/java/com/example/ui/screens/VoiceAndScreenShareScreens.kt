package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.navigation.NavController
import com.example.services.ScreenShareManager
import com.example.ui.components.FloatingOrbControlCard
import com.example.ui.components.GlassCard
import com.example.ui.components.ScreenSharePreflightDialog
import com.example.ui.components.ScreenSharePreflightSummaryCard
import com.example.ui.components.rememberScreenSharePreflightSnapshot
import com.example.ui.theme.*
import com.example.utils.AppPreferences
import com.example.viewmodel.KavyaViewModel
import com.example.visual.JarvisGuidanceEngine
import com.example.visual.PerformanceProfileManager
import com.example.visual.ScreenSharePresentationLevel
import com.example.visual.ScreenShareQualityMode

@Composable
fun ScreenShareScreen(navController: NavController, viewModel: KavyaViewModel) {
    val context = LocalContext.current
    val shareState by viewModel.screenShareState.collectAsState()
    val telemetry by ScreenShareManager.telemetry.collectAsState()
    val isSharing = shareState is ScreenShareManager.ScreenShareState.Active ||
        shareState is ScreenShareManager.ScreenShareState.StaleFrame ||
        shareState is ScreenShareManager.ScreenShareState.Paused
    val screenContext by viewModel.screenContextText.collectAsState()

    var showWorkspace by remember { mutableStateOf(false) }
    var showPreflightDialog by remember { mutableStateOf(false) }
    val (preflightSnapshot, refreshPreflight) = rememberScreenSharePreflightSnapshot(shareState)

    var selectedPresentationLevel by remember {
        mutableStateOf(
            ScreenSharePresentationLevel.fromId(
                AppPreferences.getScreenPresentationLevel(context)
            )
        )
    }
    val perfSnapshot by PerformanceProfileManager.snapshot.collectAsState()

    LaunchedEffect(Unit) {
        PerformanceProfileManager.loadAndRefresh(context)
    }

    val screenCaptureConsentLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        viewModel.onScreenShareConsentResult(context, result.resultCode, result.data)
    }

    fun launchMediaProjectionConsent() {
        val captureIntent = viewModel.startScreenShareConsent(context)
        if (captureIntent != null) {
            screenCaptureConsentLauncher.launch(captureIntent)
        }
    }

    fun startScreenShare() {
        refreshPreflight()
        if (!preflightSnapshot.canStartMediaProjection) {
            showPreflightDialog = true
            return
        }
        launchMediaProjectionConsent()
    }

    if (showPreflightDialog) {
        ScreenSharePreflightDialog(
            shareState = shareState,
            onDismiss = {
                refreshPreflight()
                showPreflightDialog = false
            },
            onRequestMediaProjection = {
                showPreflightDialog = false
                launchMediaProjectionConsent()
            }
        )
    }

    if (showWorkspace) {
        Dialog(
            onDismissRequest = { showWorkspace = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            ScreenSharePresentationWorkspace(
                viewModel = viewModel,
                initialLevel = selectedPresentationLevel,
                onClose = { showWorkspace = false },
                modifier = Modifier.fillMaxSize()
            )
        }
    }

    SimpleScreen("Screen Share", navController) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp)
        ) {
            GlassCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                backgroundColor = if (isSharing) SurfaceGlass.copy(alpha = 0.9f) else SurfaceGlass.copy(alpha = 0.7f),
                borderColor = if (isSharing) SuccessGreen.copy(alpha = 0.4f) else GlassBorder
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(CircleShape)
                            .background(if (isSharing) SuccessGreen.copy(alpha = 0.15f) else Primary.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isSharing) Icons.Default.ScreenShare else Icons.Default.MobileScreenShare,
                            contentDescription = null,
                            tint = if (isSharing) SuccessGreen else PrimaryLight
                        )
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when (val s = shareState) {
                                is ScreenShareManager.ScreenShareState.Active -> when {
                                    s.isProtectedSurface -> "Protected Surface (Incognito)"
                                    s.isStaticScreen -> "Screen Share Active (Static Ready)"
                                    else -> "Screen Share is Active (${s.fps} FPS)"
                                }
                                is ScreenShareManager.ScreenShareState.Paused ->
                                    if (telemetry.isUserPaused) "Screen Share Paused (Privacy Shield)" else "Waiting for Entire Screen"
                                else -> "Screen Share is Inactive"
                            },
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = TextPrimary
                        )
                        Text(
                            text = when {
                                telemetry.recoveryHint.isNotBlank() -> telemetry.recoveryHint
                                telemetry.activeBrowserUrl.isNotBlank() -> "Observing Chrome: ${telemetry.activeBrowserUrl}"
                                isSharing -> "Kavya is observing and analyzing your screen across apps."
                                else -> "Tap Start and select 'Entire Screen' to observe Chrome and other apps."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            ScreenSharePreflightSummaryCard(
                snapshot = preflightSnapshot,
                onOpenPreflight = {
                    refreshPreflight()
                    showPreflightDialog = true
                }
            )

            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = "Explain Screen Presentation Level:",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = TextSecondary
            )
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(SurfaceGlass)
                    .border(1.dp, GlassBorder, RoundedCornerShape(12.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ScreenSharePresentationLevel.entries.forEach { level ->
                    val isSelected = selectedPresentationLevel == level
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .then(
                                if (isSelected)
                                    Modifier.background(Brush.linearGradient(listOf(Primary, AccentCyan)))
                                else
                                    Modifier
                            )
                            .clickable {
                                selectedPresentationLevel = level
                                AppPreferences.setScreenPresentationLevel(context, level.id)
                            }
                            .padding(vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = level.title,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSelected) Color.White else TextSecondary,
                                fontSize = 11.sp
                            )
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Performance Quality Mode:",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = TextSecondary
                )
                Text(
                    text = "Tier: ${perfSnapshot.effectiveTier.shortLabel} (${perfSnapshot.effectiveTier.maxWidthPx}p)",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        color = AccentCyan
                    )
                )
            }
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(SurfaceGlass)
                    .border(1.dp, GlassBorder, RoundedCornerShape(12.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ScreenShareQualityMode.entries.forEach { mode ->
                    val isSelected = perfSnapshot.selectedMode == mode
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .then(
                                if (isSelected)
                                    Modifier.background(Brush.linearGradient(listOf(Primary, AccentCyan)))
                                else
                                    Modifier
                            )
                            .clickable { PerformanceProfileManager.setQualityMode(context, mode) }
                            .padding(vertical = 7.dp, horizontal = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = mode.title,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSelected) Color.White else TextSecondary,
                                fontSize = 11.sp
                            )
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = perfSnapshot.selectedMode.description,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                color = TextTertiary
            )

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (isSharing) {
                    OutlinedButton(
                        onClick = { ScreenShareManager.toggleUserPause() },
                        modifier = Modifier.weight(0.45f).height(50.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = if (telemetry.isUserPaused) Color(0x33FFB300) else SurfaceGlass,
                            contentColor = if (telemetry.isUserPaused) Color(0xFFFFCA28) else AccentCyan
                        )
                    ) {
                        Icon(
                            imageVector = if (telemetry.isUserPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                            contentDescription = null
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (telemetry.isUserPaused) "Resume" else "Pause",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                Button(
                    onClick = {
                        if (isSharing) {
                            viewModel.toggleScreenSharing(false)
                        } else {
                            startScreenShare()
                        }
                    },
                    modifier = Modifier.weight(if (isSharing) 0.55f else 1f).height(50.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isSharing) Error else Primary
                    )
                ) {
                    Icon(
                        imageVector = if (isSharing) Icons.Default.StopScreenShare else Icons.Default.ScreenShare,
                        contentDescription = null,
                        tint = Color.White
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        if (isSharing) "Stop Sharing" else "Start Sharing Screen with Kavya",
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedButton(
                onClick = { showWorkspace = true },
                modifier = Modifier.fillMaxWidth().height(46.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = SurfaceGlass.copy(alpha = 0.5f),
                    contentColor = AccentCyan
                ),
                border = ButtonDefaults.outlinedButtonBorder(enabled = true).copy(
                    brush = Brush.linearGradient(listOf(AccentCyan.copy(alpha = 0.6f), GlassBorder))
                )
            ) {
                Icon(Icons.Default.OpenInFull, contentDescription = null, tint = AccentCyan, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Open Visual Workspace (${selectedPresentationLevel.title})", fontWeight = FontWeight.Medium, fontSize = 13.sp)
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        JarvisGuidanceEngine.explainActiveScreenAsync(context, "Explain this screen in detail")
                        showWorkspace = true
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Psychology, contentDescription = null, tint = PrimaryLight, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Explain Screen", fontSize = 11.sp, color = PrimaryLight)
                }

                OutlinedButton(
                    onClick = {
                        viewModel.analyzeScreenWithKavya("What clickable buttons or action items are available on this screen?")
                        navController.navigate("chat")
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.TouchApp, contentDescription = null, tint = AccentCyan, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Shows You How", fontSize = 11.sp, color = AccentCyan)
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            FloatingOrbControlCard(modifier = Modifier.fillMaxWidth())
            Spacer(modifier = Modifier.height(14.dp))

            Text("Live Perception Feed:", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = TextSecondary)
            Spacer(modifier = Modifier.height(8.dp))

            GlassCard(
                modifier = Modifier.fillMaxWidth().height(180.dp),
                shape = RoundedCornerShape(16.dp),
                backgroundColor = Background.copy(alpha = 0.85f),
                borderColor = Outline
            ) {
                LazyColumn {
                    item {
                        Text(
                            text = screenContext ?: "No active screen data. Tap 'Start Sharing Screen' or enable Accessibility in Settings.",
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = TextSecondary
                            )
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}
