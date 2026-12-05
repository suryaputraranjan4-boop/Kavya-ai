package com.example.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.example.data.MemoryEntity
import com.example.memory.obsidian.ObsidianVaultManager
import com.example.ui.components.GlassCard
import com.example.ui.theme.*
import com.example.viewmodel.KavyaViewModel
import kotlinx.coroutines.launch

@Composable
fun MemoryScreen(navController: NavController, viewModel: KavyaViewModel) {
    val coroutineScope = rememberCoroutineScope()
    var selectedCategory by remember { mutableStateOf("ALL") }
    var searchQuery by remember { mutableStateOf("") }

    val allMemories by viewModel.memoryEngine.getAllMemoriesFlow().collectAsState(initial = emptyList())
    val obsidianSyncState by viewModel.obsidianVaultManager.syncState.collectAsState()

    val obsidianVaultLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            viewModel.obsidianVaultManager.connectVault(uri)
            viewModel.syncMemoriesToObsidian()
        }
    }

    var showAddDialog by remember { mutableStateOf(false) }
    var editingMemory by remember { mutableStateOf<MemoryEntity?>(null) }
    var newKey by remember { mutableStateOf("") }
    var newContent by remember { mutableStateOf("") }
    var newCategory by remember { mutableStateOf("PREFERENCE") }
    var newImportance by remember { mutableIntStateOf(3) }

    val filteredMemories = allMemories.filter { mem ->
        val catMatches = selectedCategory == "ALL" || mem.category.equals(selectedCategory, ignoreCase = true)
        val queryMatches = searchQuery.isBlank() ||
            mem.key.contains(searchQuery, ignoreCase = true) ||
            mem.content.contains(searchQuery, ignoreCase = true)
        catMatches && queryMatches
    }

    SimpleScreen(
        title = "Assistant Memory & Recall",
        navController = navController,
        actions = {
            IconButton(onClick = {
                newKey = ""
                newContent = ""
                newCategory = "PREFERENCE"
                newImportance = 3
                showAddDialog = true
            }) {
                Icon(Icons.Default.Add, contentDescription = "Add Memory", tint = PrimaryLight)
            }
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Spacer(modifier = Modifier.height(4.dp))

            GlassCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier.size(32.dp).clip(CircleShape).background(Primary.copy(alpha = 0.2f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.Memory, contentDescription = null, tint = PrimaryLight, modifier = Modifier.size(18.dp))
                            }
                            Text(
                                text = "Kavya Neural Core",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, fontSize = 15.sp),
                                color = TextPrimary
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = Primary.copy(alpha = 0.15f),
                            border = BorderStroke(1.dp, Primary.copy(alpha = 0.4f))
                        ) {
                            Text(
                                text = "Active 4-Tier Hub",
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                                color = PrimaryLight
                            )
                        }
                    }

                    HorizontalDivider(color = GlassBorder, thickness = 1.dp)

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                coroutineScope.launch {
                                    viewModel.memoryEngine.insertCustomMemory(
                                        "Personality & Tone",
                                        "User prefers a friendly, casual, and warm tone in all responses.",
                                        "PERSONALITY",
                                        5
                                    )
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Primary),
                            modifier = Modifier.weight(1f).height(36.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Friendly Tone", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                        }
                        Button(
                            onClick = {
                                coroutineScope.launch {
                                    viewModel.memoryEngine.insertCustomMemory(
                                        "Language & Style",
                                        "User prefers fluent Hinglish responses with professional insight.",
                                        "PREFERENCE",
                                        4
                                    )
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = SurfaceGlass),
                            modifier = Modifier.weight(1f).height(36.dp),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, GlassBorder)
                        ) {
                            Text("Fluent Hinglish", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary)
                        }
                    }
                }
            }

            val isVaultConnected = viewModel.obsidianVaultManager.isVaultConnected()
            val vaultName = viewModel.obsidianVaultManager.getVaultName()

            GlassCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier.size(32.dp).clip(CircleShape).background(AccentCyan.copy(alpha = 0.2f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.Folder, contentDescription = null, tint = AccentCyan, modifier = Modifier.size(18.dp))
                            }
                            Column {
                                Text(
                                    text = "Obsidian Vault Sync",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, fontSize = 14.sp),
                                    color = TextPrimary
                                )
                                Text(
                                    text = if (isVaultConnected) (vaultName ?: "Connected") else "Markdown Notes Sync",
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                    color = TextSecondary
                                )
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = if (isVaultConnected) SuccessGreen.copy(alpha = 0.15f) else SurfaceGlass,
                            border = BorderStroke(1.dp, if (isVaultConnected) SuccessGreen.copy(alpha = 0.4f) else GlassBorder)
                        ) {
                            Text(
                                text = if (isVaultConnected) "Connected" else "SAF Offline",
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                                color = if (isVaultConnected) SuccessGreenGlow else TextSecondary
                            )
                        }
                    }

                    when (val state = obsidianSyncState) {
                        is ObsidianVaultManager.SyncState.Syncing -> {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = PrimaryLight)
                                Text("Synchronizing with Obsidian Vault...", fontSize = 11.sp, color = PrimaryLight)
                            }
                        }
                        is ObsidianVaultManager.SyncState.Success -> {
                            Text("Synced: ${state.message}", fontSize = 11.sp, color = SuccessGreenGlow)
                        }
                        is ObsidianVaultManager.SyncState.Error -> {
                            Text("Sync error: ${state.error}", fontSize = 11.sp, color = Error)
                        }
                        else -> Unit
                    }

                    if (!isVaultConnected) {
                        Button(
                            onClick = { obsidianVaultLauncher.launch(null) },
                            modifier = Modifier.fillMaxWidth().height(38.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Primary)
                        ) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp), tint = Color.White)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Select Obsidian Vault Folder", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                        }
                    } else {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { viewModel.syncMemoriesToObsidian() },
                                modifier = Modifier.weight(1f).height(36.dp),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Primary)
                            ) {
                                Text("Sync", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                            }
                            Button(
                                onClick = { viewModel.importMemoriesFromObsidian() },
                                modifier = Modifier.weight(1f).height(36.dp),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = SurfaceGlass),
                                border = BorderStroke(1.dp, GlassBorder)
                            ) {
                                Text("Import", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary)
                            }
                            OutlinedButton(
                                onClick = { viewModel.obsidianVaultManager.disconnectVault() },
                                modifier = Modifier.height(36.dp),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp)
                            ) {
                                Text("Disconnect", fontSize = 11.sp, color = TextTertiary)
                            }
                        }
                    }
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Search memories, personality, facts...", fontSize = 13.sp, color = TextTertiary) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(18.dp)) },
                trailingIcon = {
                    if (searchQuery.isNotBlank()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Clear, contentDescription = "Clear", tint = TextSecondary, modifier = Modifier.size(16.dp))
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("ALL", "PERSONALITY", "PREFERENCE", "IMPORTANT", "CRITICAL", "CONTEXT").forEach { cat ->
                    val isSelected = selectedCategory == cat
                    FilterChip(
                        selected = isSelected,
                        onClick = { selectedCategory = cat },
                        label = {
                            Text(
                                text = if (cat == "ALL") "All (${allMemories.size})" else cat.lowercase().replaceFirstChar { it.uppercase() },
                                fontSize = 11.sp
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = Primary.copy(alpha = 0.25f),
                            selectedLabelColor = PrimaryLight,
                            containerColor = SurfaceGlass,
                            labelColor = TextSecondary
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = isSelected,
                            borderColor = if (isSelected) Primary else GlassBorder
                        )
                    )
                }
            }

            if (filteredMemories.isEmpty()) {
                Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            modifier = Modifier.size(56.dp).clip(CircleShape).background(SurfaceGlass).border(1.dp, GlassBorder, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.Memory, contentDescription = null, tint = TextTertiary, modifier = Modifier.size(28.dp))
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = if (searchQuery.isNotBlank()) "No matching memories found" else "No persistent memories saved yet",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = TextPrimary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("Tell Kavya 'Remember that...' or tap + to add one.", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 16.dp)
                ) {
                    items(filteredMemories.size, key = { filteredMemories[it].id }) { index ->
                        val mem = filteredMemories[index]
                        val categoryBadgeColor = when (mem.category.uppercase()) {
                            "CRITICAL" -> Error
                            "PREFERENCE" -> Primary
                            "IMPORTANT" -> AccentPurpleLight
                            else -> AccentCyan
                        }

                        GlassCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(categoryBadgeColor.copy(alpha = 0.15f)).padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                text = mem.category,
                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 9.sp, color = categoryBadgeColor)
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(mem.key, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = TextPrimary)
                                    }

                                    Row {
                                        IconButton(
                                            onClick = {
                                                editingMemory = mem
                                                newKey = mem.key
                                                newContent = mem.content
                                                newCategory = mem.category
                                                newImportance = mem.importance
                                            },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(Icons.Default.Edit, contentDescription = "Edit", tint = TextSecondary, modifier = Modifier.size(16.dp))
                                        }
                                        IconButton(
                                            onClick = {
                                                coroutineScope.launch { viewModel.memoryEngine.deleteMemoryById(mem.id) }
                                            },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(Icons.Default.Delete, contentDescription = "Forget", tint = TextTertiary, modifier = Modifier.size(16.dp))
                                        }
                                    }
                                }

                                if (mem.content.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(mem.content, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                                }

                                Spacer(modifier = Modifier.height(6.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Importance: " + "★".repeat(mem.importance.coerceIn(0, 5)) + "☆".repeat((5 - mem.importance).coerceIn(0, 5)),
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                        color = PrimaryLight
                                    )
                                    if (mem.confidence < 1.0f) {
                                        Text("Auto-learned", style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp), color = TextTertiary)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (allMemories.isNotEmpty()) {
                OutlinedButton(
                    onClick = { coroutineScope.launch { viewModel.memoryEngine.clearAll() } },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 80.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Error)
                ) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Clear All Saved Memories")
                }
            }
        }

        if (showAddDialog || editingMemory != null) {
            val isEdit = editingMemory != null
            AlertDialog(
                onDismissRequest = {
                    showAddDialog = false
                    editingMemory = null
                },
                containerColor = SurfaceVariant,
                title = { Text(if (isEdit) "Edit Memory" else "Add Custom Memory", color = TextPrimary, fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = newKey,
                            onValueChange = { newKey = it },
                            label = { Text("Topic / Title (e.g. Language, Project)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = newContent,
                            onValueChange = { newContent = it },
                            label = { Text("Content / Details") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Category:", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                            listOf("PREFERENCE", "IMPORTANT", "CRITICAL").forEach { c ->
                                FilterChip(
                                    selected = newCategory == c,
                                    onClick = { newCategory = c },
                                    label = { Text(c.take(4), fontSize = 10.sp) }
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (newKey.isNotBlank()) {
                                coroutineScope.launch {
                                    if (isEdit && editingMemory != null) {
                                        viewModel.memoryEngine.updateMemory(
                                            editingMemory!!.copy(
                                                key = newKey.trim(),
                                                content = newContent.trim(),
                                                category = newCategory,
                                                importance = newImportance,
                                                lastUsedAt = System.currentTimeMillis()
                                            )
                                        )
                                    } else {
                                        viewModel.memoryEngine.insertCustomMemory(
                                            key = newKey.trim(),
                                            content = newContent.trim(),
                                            category = newCategory,
                                            importance = newImportance
                                        )
                                    }
                                    showAddDialog = false
                                    editingMemory = null
                                }
                            }
                        }
                    ) {
                        Text("Save", color = PrimaryLight, fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        showAddDialog = false
                        editingMemory = null
                    }) {
                        Text("Cancel", color = TextTertiary)
                    }
                }
            )
        }
    }
}
