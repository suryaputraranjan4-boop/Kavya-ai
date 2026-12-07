package com.example.ui.screens

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.navigation.NavController
import com.example.services.KavyaAccessibilityService
import com.example.ui.components.GlassCard
import com.example.ui.components.StatusBadge
import com.example.ui.theme.*
import com.example.utils.AppPreferences
import com.example.utils.PermissionsManager
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.rememberMultiplePermissionsState

@OptIn(ExperimentalPermissionsApi::class, ExperimentalMaterial3Api::class)
@Composable
fun PermissionsScreen(navController: NavController, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var micGranted by remember { mutableStateOf(PermissionsManager.hasRecordAudioPermission(context)) }
    var notifGranted by remember { mutableStateOf(AppPreferences.hasNotificationPermission(context)) }
    var accessibilityGranted by remember { mutableStateOf(PermissionsManager.isAccessibilityServiceEnabled(context, KavyaAccessibilityService::class.java)) }
    var overlayGranted by remember { mutableStateOf(PermissionsManager.canDrawOverlays(context)) }
    var usageStatsGranted by remember { mutableStateOf(PermissionsManager.hasUsageStatsPermission(context)) }
    var notifListenerGranted by remember { mutableStateOf(PermissionsManager.hasNotificationListenerPermission(context)) }

    fun refreshAll() {
        micGranted = PermissionsManager.hasRecordAudioPermission(context)
        notifGranted = AppPreferences.hasNotificationPermission(context)
        accessibilityGranted = PermissionsManager.isAccessibilityServiceEnabled(context, KavyaAccessibilityService::class.java)
        overlayGranted = PermissionsManager.canDrawOverlays(context)
        usageStatsGranted = PermissionsManager.hasUsageStatsPermission(context)
        notifListenerGranted = PermissionsManager.hasNotificationListenerPermission(context)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        refreshAll()
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        refreshAll()
    }

    val permissionsToRequest = remember {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        list
    }
    val permissionState = rememberMultiplePermissionsState(permissionsToRequest) {
        refreshAll()
    }

    SimpleScreen("Permissions & Status", navController) {
        LazyColumn(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            contentPadding = PaddingValues(top = 12.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Text(
                    text = "System Access for Screen Perception & In-App Assistance",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary
                )
                Spacer(modifier = Modifier.height(4.dp))
            }

            item {
                PermissionGlassCard(
                    icon = Icons.Default.Mic,
                    title = "Live Voice Microphone",
                    description = "Used only when you explicitly start a real-time Gemini Live voice conversation with Kavya.",
                    isGranted = micGranted,
                    onClick = {
                        if (micGranted) {
                            PermissionsManager.openAppSettings(context)
                        } else {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                )
            }

            item {
                PermissionGlassCard(
                    icon = Icons.Default.Accessibility,
                    title = "Accessibility & Vision Service",
                    description = "Enables Kavya to inspect on-screen UI nodes, read app content, and execute requested taps and searches.",
                    isGranted = accessibilityGranted,
                    onClick = { PermissionsManager.requestAccessibilityPermission(context) }
                )
            }

            item {
                PermissionGlassCard(
                    icon = Icons.Default.Notifications,
                    title = "Background Alerts & Status",
                    description = "Displays live companion status, ongoing task progress, and scheduled reminder alerts.",
                    isGranted = notifGranted,
                    onClick = {
                        if (permissionsToRequest.isNotEmpty()) {
                            permissionState.launchMultiplePermissionRequest()
                        } else {
                            PermissionsManager.openAppSettings(context)
                        }
                    }
                )
            }

            item {
                PermissionGlassCard(
                    icon = Icons.AutoMirrored.Filled.OpenInNew,
                    title = "Overlay & Visual Reticle",
                    description = "Allows Kavya to display floating companion indicators and 'Shows You How' interactive guidance over apps.",
                    isGranted = overlayGranted,
                    onClick = { PermissionsManager.requestOverlayPermission(context) }
                )
            }

            item {
                PermissionGlassCard(
                    icon = Icons.Default.RestartAlt,
                    title = "App Usage Stats & Context",
                    description = "Enables context-aware assistance by detecting foreground applications and study/work patterns.",
                    isGranted = usageStatsGranted,
                    onClick = { PermissionsManager.requestUsageStatsPermission(context) }
                )
            }

            item {
                PermissionGlassCard(
                    icon = Icons.Default.Notifications,
                    title = "Notification Listener",
                    description = "Allows reading and summarizing incoming notifications (e.g. WhatsApp messages) when requested.",
                    isGranted = notifListenerGranted,
                    onClick = { PermissionsManager.requestNotificationListenerPermission(context) }
                )
            }

            item {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = { refreshAll() },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("Refresh Status", fontSize = 12.sp, color = TextPrimary)
                    }

                    Button(
                        onClick = { PermissionsManager.openAppSettings(context) },
                        modifier = Modifier
                            .weight(1.2f)
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Primary)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("App Settings", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionGlassCard(
    icon: ImageVector,
    title: String,
    description: String,
    isGranted: Boolean,
    onClick: () -> Unit
) {
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        backgroundColor = SurfaceGlass.copy(alpha = 0.8f),
        borderColor = if (isGranted) SuccessGreen.copy(alpha = 0.3f) else GlassBorder,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (isGranted) SuccessGreen.copy(alpha = 0.15f) else Primary.copy(alpha = 0.12f)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (isGranted) SuccessGreen else PrimaryLight,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = TextPrimary)
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(description, style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 16.sp), color = TextSecondary)
            }
            Spacer(modifier = Modifier.width(12.dp))
            Switch(
                checked = isGranted,
                onCheckedChange = { onClick() },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = SuccessGreen,
                    uncheckedThumbColor = TextTertiary,
                    uncheckedTrackColor = SurfaceVariant
                )
            )
        }
    }
}
