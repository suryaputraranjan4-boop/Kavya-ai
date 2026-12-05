package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.example.ui.components.GlassCard
import com.example.ui.components.StatusBadge
import com.example.ui.components.TimelineItem
import com.example.ui.theme.*
import com.example.viewmodel.KavyaViewModel
import kotlinx.coroutines.launch
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SimpleScreen(
    title: String,
    navController: NavController,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable () -> Unit
) {
    Scaffold(
        containerColor = Background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = TextPrimary
                    )
                },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = TextPrimary)
                    }
                },
                actions = actions,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Background)
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .padding(innerPadding)
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Background, BackgroundGradientEnd)
                    )
                )
        ) {
            content()
        }
    }
}

@Composable
fun ActivityScreen(navController: NavController, viewModel: KavyaViewModel) {
    val history by viewModel.commandHistory.collectAsState()
    val isSharing by viewModel.isScreenSharing.collectAsState()
    var selectedFilter by remember { mutableStateOf("All") }

    SimpleScreen("Activity Timeline", navController) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            contentPadding = PaddingValues(top = 12.dp, bottom = 100.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text(
                    text = "Interaction History & System Events",
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                    color = TextSecondary
                )
                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("All", "Voice", "Screen Vision", "Actions").forEach { filter ->
                        FilterChip(
                            selected = selectedFilter == filter,
                            onClick = { selectedFilter = filter },
                            label = { Text(filter, fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Primary.copy(alpha = 0.25f),
                                selectedLabelColor = PrimaryLight,
                                containerColor = SurfaceGlass,
                                labelColor = TextSecondary
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = selectedFilter == filter,
                                borderColor = if (selectedFilter == filter) Primary else GlassBorder
                            )
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            if (isSharing && (selectedFilter == "All" || selectedFilter == "Screen Vision")) {
                item {
                    GlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        backgroundColor = SurfaceGlass.copy(alpha = 0.9f),
                        borderColor = SuccessGreen.copy(alpha = 0.4f),
                        onClick = { navController.navigate("screenshare") }
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(SuccessGreen.copy(alpha = 0.15f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.ScreenShare, contentDescription = null, tint = SuccessGreen, modifier = Modifier.size(20.dp))
                            }
                            Spacer(modifier = Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Live Screen Session Active", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = TextPrimary)
                                Text("Observing foreground apps & elements", style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp), color = SuccessGreenGlow)
                            }
                            StatusBadge("Live", isActive = true, activeColor = SuccessGreen)
                        }
                    }
                }
            }

            if (history.isEmpty() && (!isSharing || selectedFilter == "Actions")) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(CircleShape)
                                .background(SurfaceGlass)
                                .border(1.dp, GlassBorder, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.Timeline, contentDescription = null, tint = TextTertiary, modifier = Modifier.size(32.dp))
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        Text("No recent interactions", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = TextPrimary)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("Execute voice commands or share screen to see activity log.", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                }
            } else {
                items(history.size) { index ->
                    val item = history[index]
                    val diag = item.diagnostic
                    val isPass = diag?.verification?.startsWith("PASS") != false

                    GlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        backgroundColor = SurfaceGlass.copy(alpha = 0.8f)
                    ) {
                        TimelineItem(
                            icon = if (isPass) Icons.Default.CheckCircle else Icons.Default.Error,
                            iconTint = if (isPass) SuccessGreen else Error,
                            iconBgColor = (if (isPass) SuccessGreen else Error).copy(alpha = 0.12f),
                            time = "Result: ${item.result}",
                            action = item.command,
                            subText = if (diag != null) "Target: ${diag.resolvedApp}" else null
                        )

                        if (diag != null) {
                            Spacer(modifier = Modifier.height(10.dp))
                            HorizontalDivider(color = OutlineVariant)
                            Spacer(modifier = Modifier.height(10.dp))

                            Text("Diagnostic Trace:", style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold, color = PrimaryLight))
                            Spacer(modifier = Modifier.height(4.dp))
                            Text("• Package: ${diag.packageName}", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = TextSecondary))
                            Text("• Verification: ${diag.verification}", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = if (isPass) SuccessGreenGlow else Error))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun FavouritesScreen(navController: NavController, viewModel: KavyaViewModel) {
    var favourites by remember { mutableStateOf(listOf("Open YouTube", "Open Spotify", "Open Camera", "Open Settings", "Open Chrome")) }
    var showDialog by remember { mutableStateOf(false) }
    var newCmd by remember { mutableStateOf("") }

    SimpleScreen("Favourites", navController, actions = {
        IconButton(onClick = { showDialog = true }) {
            Icon(Icons.Default.Add, contentDescription = "Add Favourite", tint = PrimaryLight)
        }
    }) {
        Column(modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp)) {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(favourites.size) { index ->
                    GlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        onClick = {
                            viewModel.sendMessage(favourites[index])
                            navController.navigate("chat")
                        }
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Star, contentDescription = null, tint = Color(0xFFFFC107), modifier = Modifier.size(20.dp))
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(favourites[index], style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
                            }
                            IconButton(onClick = { favourites = favourites.filterIndexed { i, _ -> i != index } }) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete", tint = TextTertiary, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }

            if (showDialog) {
                AlertDialog(
                    onDismissRequest = { showDialog = false },
                    containerColor = Surface,
                    title = { Text("Add Favourite Command", color = TextPrimary) },
                    text = {
                        OutlinedTextField(
                            value = newCmd,
                            onValueChange = { newCmd = it },
                            label = { Text("Command (e.g. Open YouTube)") }
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            if (newCmd.isNotBlank()) {
                                favourites = favourites + newCmd
                                newCmd = ""
                            }
                            showDialog = false
                        }) {
                            Text("Add", color = PrimaryLight)
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showDialog = false }) { Text("Cancel", color = TextTertiary) }
                    }
                )
            }
        }
    }
}

@Composable
fun RoutinesScreen(navController: NavController, viewModel: KavyaViewModel? = null) {
    val coroutineScope = rememberCoroutineScope()
    val schedules = viewModel?.schedulerEngine?.allSchedulesFlow?.collectAsStateWithLifecycle(initialValue = emptyList())?.value ?: emptyList()
    SimpleScreen("Quick Automations", navController) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
            contentPadding = PaddingValues(top = 12.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Text("Automate multi-step device actions with a single tap or voice command.", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                Spacer(modifier = Modifier.height(6.dp))
            }
            item {
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        viewModel?.sendMessage("Open YouTube")
                        navController.navigate("chat")
                    }
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(modifier = Modifier.size(38.dp).clip(CircleShape).background(Primary.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.PlayCircle, contentDescription = null, tint = Primary, modifier = Modifier.size(20.dp))
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Open YouTube", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = TextPrimary)
                            Text("Launch YouTube app deterministically", style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp), color = TextTertiary)
                        }
                        Icon(Icons.Default.PlayArrow, contentDescription = null, tint = PrimaryLight)
                    }
                }
            }
            item {
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        viewModel?.sendMessage("Open Spotify")
                        navController.navigate("chat")
                    }
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(modifier = Modifier.size(38.dp).clip(CircleShape).background(SuccessGreen.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.MusicNote, contentDescription = null, tint = SuccessGreen, modifier = Modifier.size(20.dp))
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Open Spotify", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = TextPrimary)
                            Text("Launch music player", style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp), color = TextTertiary)
                        }
                        Icon(Icons.Default.PlayArrow, contentDescription = null, tint = PrimaryLight)
                    }
                }
            }
            item {
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        viewModel?.sendMessage("Open Camera")
                        navController.navigate("chat")
                    }
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(modifier = Modifier.size(38.dp).clip(CircleShape).background(AccentCyan.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.CameraAlt, contentDescription = null, tint = AccentCyan, modifier = Modifier.size(20.dp))
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Open Camera", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = TextPrimary)
                            Text("Launch device camera", style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp), color = TextTertiary)
                        }
                        Icon(Icons.Default.PlayArrow, contentDescription = null, tint = PrimaryLight)
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    "Offline Alarms & Reminders",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = TextPrimary
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    "Backed by native AlarmManager & Room. Works 100% offline across reboots.",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                    color = TextSecondary
                )
            }

            if (schedules.isEmpty()) {
                item {
                    GlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        backgroundColor = SurfaceGlass.copy(alpha = 0.5f)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(Icons.Default.Alarm, contentDescription = null, tint = TextTertiary, modifier = Modifier.size(28.dp))
                            Spacer(modifier = Modifier.height(6.dp))
                            Text("No active alarms or reminders", style = MaterialTheme.typography.bodySmall, color = TextTertiary)
                            Spacer(modifier = Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        coroutineScope.launch {
                                            viewModel?.schedulerEngine?.createSchedule("Morning Alarm", "Wake up call", "DAILY", 7, 0)
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Primary.copy(alpha = 0.8f))
                                ) {
                                    Text("+ 7:00 AM Daily", style = MaterialTheme.typography.labelSmall)
                                }
                                Button(
                                    onClick = {
                                        coroutineScope.launch {
                                            viewModel?.schedulerEngine?.createSchedule("Reminder", "Check tasks", "ONE_TIME", 9, 30)
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = AccentCyan.copy(alpha = 0.8f))
                                ) {
                                    Text("+ 9:30 AM Once", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            } else {
                items(items = schedules, key = { it.id }) { schedule ->
                    val timeStr = String.format(Locale.ROOT, "%02d:%02d", schedule.hour, schedule.minute)
                    GlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        backgroundColor = SurfaceGlass.copy(alpha = if (schedule.isActive) 0.85f else 0.45f)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier.size(40.dp).clip(CircleShape).background(
                                    if (schedule.isActive) Primary.copy(alpha = 0.16f) else TextTertiary.copy(alpha = 0.1f)
                                ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    Icons.Default.Alarm,
                                    contentDescription = null,
                                    tint = if (schedule.isActive) Primary else TextTertiary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    timeStr,
                                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                    color = if (schedule.isActive) TextPrimary else TextTertiary
                                )
                                Text(
                                    "${schedule.scheduleType} • ${schedule.title}",
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                    color = if (schedule.isActive) TextSecondary else TextTertiary
                                )
                            }
                            Switch(
                                checked = schedule.isActive,
                                onCheckedChange = { active ->
                                    coroutineScope.launch {
                                        viewModel?.schedulerEngine?.toggleActive(schedule.id, active)
                                    }
                                }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            IconButton(
                                onClick = {
                                    coroutineScope.launch {
                                        viewModel?.schedulerEngine?.deleteSchedule(schedule.id)
                                    }
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete alarm", tint = Error.copy(alpha = 0.7f), modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}
