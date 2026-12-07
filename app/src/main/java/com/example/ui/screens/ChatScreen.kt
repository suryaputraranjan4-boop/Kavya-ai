package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.navigation.NavController
import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.pdf.PdfDocument
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import com.example.ui.components.AttachmentOptionItem
import com.example.ui.components.ChatBar
import com.example.ui.components.GlassCard
import com.example.ui.components.ScreenShareSheet
import com.example.ui.components.StatusBadge
import com.example.ui.components.glassPanel
import com.example.ui.theme.*
import com.example.utils.InstalledApp
import com.example.viewmodel.ChatMessage
import com.example.viewmodel.KavyaViewModel

import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import android.provider.OpenableColumns

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(navController: NavController, viewModel: KavyaViewModel) {
    val messages by viewModel.messages.collectAsState()
    val allChats by viewModel.allChats.collectAsState(initial = emptyList())
    val currentChatId by viewModel.currentChatId.collectAsState()
    val isScreenSharing by viewModel.isScreenSharing.collectAsState()
    val liveVoiceState by viewModel.liveVoiceState.collectAsState()
    val orchestrationState by viewModel.orchestrationState.collectAsState()
    val agentActionStatus by viewModel.agentActionStatus.collectAsState()
    val pendingConfirmation by viewModel.pendingConfirmation.collectAsState()

    val context = LocalContext.current
    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        if (granted) {
            viewModel.startLiveVoice()
        } else {
            Toast.makeText(context, "Microphone permission is required for Live Voice.", Toast.LENGTH_SHORT).show()
        }
    }
    val triggerLiveVoiceToggle = {
        if (liveVoiceState.isActive) {
            viewModel.stopLiveVoice()
        } else if (com.example.utils.PermissionsManager.hasRecordAudioPermission(context)) {
            viewModel.startLiveVoice()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    var showHistory by remember { mutableStateOf(false) }
    var showScreenShareSheet by remember { mutableStateOf(false) }
    var showAttachmentPopup by remember { mutableStateOf(false) }
    var showLiveCameraModal by remember { mutableStateOf(false) }
    var showDocScannerModal by remember { mutableStateOf(false) }
    var initialScannedBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }

    // Option 1: Camera Photo Analysis
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview()
    ) { bitmap: Bitmap? ->
        if (bitmap != null) {
            viewModel.analyzeImage(
                bitmap = bitmap,
                sourceName = "Camera Photo",
                customPrompt = "Analyze this camera photo and describe its contents accurately."
            )
        }
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            cameraLauncher.launch(null)
        } else {
            Toast.makeText(context, "Camera permission required to capture photos", Toast.LENGTH_SHORT).show()
        }
    }

    val liveCameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            showLiveCameraModal = true
        } else {
            Toast.makeText(context, "Camera permission required for Live Camera Vision", Toast.LENGTH_SHORT).show()
        }
    }

    // Option 2: Multi-Page PDF Document Scanner
    val pdfScanLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview()
    ) { bitmap: Bitmap? ->
        initialScannedBitmap = bitmap
        showDocScannerModal = true
    }
    val pdfScanPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            initialScannedBitmap = null
            showDocScannerModal = true
        } else {
            Toast.makeText(context, "Camera permission required for document scanning", Toast.LENGTH_SHORT).show()
        }
    }

    // Option 4: Gallery Photo Picker (Connected to real Gemini Vision / KavyaViewModel.analyzeImage)
    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            try {
                var displayName = "gallery_image.jpg"
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                    }
                }
                val bitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
                    android.graphics.BitmapFactory.decodeStream(stream)
                }
                if (bitmap != null && bitmap.width > 0 && bitmap.height > 0) {
                    viewModel.analyzeImage(bitmap, displayName)
                } else {
                    Toast.makeText(context, "Selected image could not be decoded.", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(context, "Failed to load image: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // Option 5: PDF Files Picker (Connected to real PdfRenderer / KavyaViewModel.analyzePdf)
    val pdfFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                var displayName = "document.pdf"
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                    }
                }
                val safeFileName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val tempPdfFile = File(context.cacheDir, "picked_${System.currentTimeMillis()}_$safeFileName")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tempPdfFile).use { output ->
                        input.copyTo(output)
                    }
                }
                if (tempPdfFile.exists() && tempPdfFile.length() > 0L) {
                    viewModel.analyzePdf(tempPdfFile, displayName)
                } else {
                    Toast.makeText(context, "Selected PDF file is empty or unreadable.", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(context, "Failed to read PDF: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // Option 6: Documents Picker with bounded multi-chunk text extraction + PDF routing
    val docFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                var displayName = "document"
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                    }
                }
                val mimeType = context.contentResolver.getType(uri) ?: ""
                val isPdf = mimeType.equals("application/pdf", ignoreCase = true) || displayName.endsWith(".pdf", ignoreCase = true)
                val isText = mimeType.startsWith("text/") ||
                        displayName.endsWith(".txt", true) ||
                        displayName.endsWith(".md", true) ||
                        displayName.endsWith(".csv", true) ||
                        displayName.endsWith(".json", true) ||
                        displayName.endsWith(".xml", true) ||
                        displayName.endsWith(".log", true) ||
                        displayName.endsWith(".html", true)

                if (isPdf) {
                    val safeFileName = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    val tempPdfFile = File(context.cacheDir, "doc_${System.currentTimeMillis()}_$safeFileName")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(tempPdfFile).use { output ->
                            input.copyTo(output)
                        }
                    }
                    if (tempPdfFile.exists() && tempPdfFile.length() > 0L) {
                        viewModel.analyzePdf(tempPdfFile, displayName)
                    }
                } else if (isText) {
                    val rawText = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                    viewModel.analyzeTextDocument(displayName, rawText)
                } else {
                    Toast.makeText(
                        context,
                        "Unsupported file format ($mimeType). Please select a PDF or text/markdown/CSV/JSON document.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                Toast.makeText(context, "Document could not be read: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }
    }

    val currentChatTitle = allChats.find { it.id == currentChatId }?.title ?: "Conversation"

    Scaffold(
        containerColor = Background,
        topBar = {
            CenterAlignedTopAppBar(
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = TextPrimary)
                    }
                },
                title = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = currentChatTitle,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = TextPrimary,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(if (isScreenSharing) SuccessGreen else Primary)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = if (isScreenSharing) "Screen Share Active" else "Ready",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                color = if (isScreenSharing) SuccessGreenGlow else TextSecondary
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { showScreenShareSheet = true }) {
                        Icon(
                            imageVector = if (isScreenSharing) Icons.Default.ScreenShare else Icons.Default.MobileScreenShare,
                            contentDescription = "Share Screen",
                            tint = if (isScreenSharing) SuccessGreen else TextSecondary
                        )
                    }
                    IconButton(onClick = { viewModel.startNewChat() }) {
                        Icon(Icons.Default.Add, contentDescription = "New Chat", tint = TextSecondary)
                    }
                    IconButton(onClick = { showHistory = true }) {
                        Icon(Icons.Default.History, contentDescription = "History", tint = TextSecondary)
                    }
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "More options", tint = TextSecondary)
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        modifier = Modifier
                            .background(Color(0xF0151A25))
                            .border(1.dp, com.example.ui.components.AppleGlassBorderBrush, RoundedCornerShape(14.dp))
                    ) {
                        DropdownMenuItem(
                            text = { Text("Screen Share & Vision", color = TextPrimary) },
                            leadingIcon = { Icon(Icons.Default.ScreenShare, contentDescription = null, tint = PrimaryLight, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                showScreenShareSheet = true
                                menuExpanded = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Live Camera Vision", color = TextPrimary) },
                            leadingIcon = { Icon(Icons.Default.Videocam, contentDescription = null, tint = AccentCyan, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                menuExpanded = false
                                if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                    showLiveCameraModal = true
                                } else {
                                    liveCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                }
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Delete Conversation", color = Error) },
                            leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = Error, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                viewModel.deleteCurrentChat()
                                menuExpanded = false
                            }
                        )
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = Background
                )
            )
        },
        bottomBar = {
            ChatBar(
                onSend = { viewModel.sendMessage(it) },
                onPlusClick = { showAttachmentPopup = !showAttachmentPopup },
                onLiveVoiceClick = triggerLiveVoiceToggle,
                isLiveVoiceActive = liveVoiceState.isActive,
                liveMicLevel = liveVoiceState.micLevel,
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .navigationBarsPadding()
                    .imePadding()
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(
                modifier = Modifier.fillMaxSize()
            ) {
                // Screen Share Active Privacy Ribbon Banner + EXPLAIN SCREEN Quick Action
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Primary.copy(alpha = 0.18f),
                        modifier = Modifier
                            .heightIn(min = 42.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .border(1.dp, PrimaryLight.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                            .clickable { viewModel.explainCurrentScreen("Explain this screen") }
                            .testTag("chat_explain_screen_button")
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Visibility,
                                contentDescription = "Explain Screen",
                                tint = PrimaryLight,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "EXPLAIN SCREEN",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = 0.5.sp
                                ),
                                color = TextPrimary
                            )
                        }
                    }

                    if (isScreenSharing) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .glassPanel(
                                    shape = RoundedCornerShape(14.dp),
                                    backgroundColor = SurfaceGlass.copy(alpha = 0.9f),
                                    borderColor = SuccessGreen.copy(alpha = 0.35f)
                                )
                                .clickable { showScreenShareSheet = true }
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(SuccessGreen)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        "Screen Shared",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                        color = SuccessGreenGlow,
                                        maxLines = 1
                                    )
                                }
                                Text(
                                    "STOP",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontWeight = FontWeight.Bold,
                                        color = Error
                                    ),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { viewModel.stopScreenShare() }
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                        .testTag("chat_stop_screen_share_button")
                                )
                            }
                        }
                    }
                }

                AnimatedVisibility(visible = liveVoiceState.isActive || !liveVoiceState.errorMessage.isNullOrBlank()) {
                    val isErr = !liveVoiceState.errorMessage.isNullOrBlank() && !liveVoiceState.isActive
                    val isVoicePaused = liveVoiceState.status == com.example.voice.LiveVoiceStatus.PAUSED
                    val ribbonText = when {
                        isErr -> liveVoiceState.errorMessage.orEmpty()
                        liveVoiceState.status == com.example.voice.LiveVoiceStatus.CONNECTING -> "Connecting to Gemini Live…"
                        liveVoiceState.status == com.example.voice.LiveVoiceStatus.LISTENING -> "Listening • ${liveVoiceState.voiceName}"
                        liveVoiceState.status == com.example.voice.LiveVoiceStatus.SPEAKING -> "Speaking • Speak anytime to interrupt"
                        liveVoiceState.status == com.example.voice.LiveVoiceStatus.PAUSED -> "Live Voice paused"
                        liveVoiceState.status == com.example.voice.LiveVoiceStatus.RECONNECTING -> "Reconnecting Live Voice…"
                        else -> "Live Voice"
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                            .glassPanel(
                                shape = RoundedCornerShape(14.dp),
                                backgroundColor = if (isErr) Error.copy(alpha = 0.16f) else SurfaceGlass.copy(alpha = 0.92f),
                                borderColor = if (isErr) Error.copy(alpha = 0.55f) else AccentCyan.copy(alpha = 0.45f)
                            )
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .testTag("chat_live_voice_ribbon")
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(if (isErr) Error else if (isVoicePaused) TextTertiary else AccentCyan)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = ribbonText,
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                    color = if (isErr) Color(0xFFFFB4AB) else TextPrimary,
                                    maxLines = 2
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            if (isErr) {
                                Text(
                                    text = "DISMISS",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = TextPrimary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { viewModel.clearLiveVoiceError() }
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            } else {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        text = if (isVoicePaused) "RESUME" else "PAUSE",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = PrimaryLight,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable {
                                                if (isVoicePaused) viewModel.resumeLiveVoice() else viewModel.pauseLiveVoice()
                                            }
                                            .padding(horizontal = 6.dp, vertical = 4.dp)
                                    )
                                    Text(
                                        text = "STOP",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = Error,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable { viewModel.stopLiveVoice() }
                                            .padding(horizontal = 6.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }

            // Live CEO Orchestration Status HUD
            com.example.ui.components.CeoOrchestrationHud(
                snapshot = orchestrationState,
                fallbackStatus = agentActionStatus,
                onPause = { viewModel.pauseAutomation("Paused from chat") },
                onResume = { viewModel.resumeAutomation() },
                onCancel = { viewModel.cancelAutomation("Cancelled from chat") },
                onEmergencyStop = { viewModel.emergencyStop("User tapped STOP in chat") },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
            )

            // JARVIS Visual Explanation Card Banner
            val jarvisExplanation by com.example.visual.JarvisGuidanceEngine.activeExplanation.collectAsState()
            jarvisExplanation?.let { exp ->
                com.example.ui.components.JarvisExplanationCardView(
                    card = exp,
                    onDismiss = { com.example.visual.JarvisGuidanceEngine.dismissExplanation() },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                reverseLayout = true
            ) {
                item { Spacer(modifier = Modifier.height(16.dp)) }
                items(messages.reversed(), key = { it.id }) { msg ->
                    MessageBubble(
                        message = msg,
                        onSelectCandidate = { app, orig -> viewModel.selectCandidateApp(app, orig) }
                    )
                }
                item { Spacer(modifier = Modifier.height(16.dp)) }
            }
        }

        // Dark Apple Liquid Glass Attachment Popup anchored above ChatBar
        if (showAttachmentPopup) {
            Popup(
                alignment = Alignment.BottomStart,
                offset = IntOffset(
                    x = with(LocalDensity.current) { 16.dp.roundToPx() },
                    y = with(LocalDensity.current) { (-8).dp.roundToPx() }
                ),
                onDismissRequest = { showAttachmentPopup = false },
                properties = PopupProperties(
                    focusable = true,
                    dismissOnBackPress = true,
                    dismissOnClickOutside = true
                )
            ) {
                Surface(
                    modifier = Modifier
                        .width(296.dp)
                        .shadow(
                            elevation = 22.dp,
                            shape = RoundedCornerShape(24.dp),
                            spotColor = Color(0x70000000),
                            ambientColor = Color(0x33000000)
                        )
                        .border(
                            border = BorderStroke(1.dp, com.example.ui.components.AppleGlassBorderBrush),
                            shape = RoundedCornerShape(24.dp)
                        ),
                    color = Color(0xEE141925),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Attach & Share",
                                style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.sp),
                                color = TextSecondary,
                                modifier = Modifier.padding(start = 4.dp)
                            )
                            IconButton(
                                onClick = { showAttachmentPopup = false },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Close attachments",
                                    tint = TextSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // Row 1: Camera, PDF Scanner, Live Screen
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            AttachmentOptionItem(
                                icon = Icons.Default.PhotoCamera,
                                label = "Camera",
                                accentColor = PrimaryLight,
                                onClick = {
                                    showAttachmentPopup = false
                                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                        cameraLauncher.launch(null)
                                    } else {
                                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                }
                            )
                            AttachmentOptionItem(
                                icon = Icons.Default.DocumentScanner,
                                label = "PDF Scan",
                                accentColor = AccentCyan,
                                onClick = {
                                    showAttachmentPopup = false
                                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                        initialScannedBitmap = null
                                        showDocScannerModal = true
                                    } else {
                                        pdfScanPermissionLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                }
                            )
                            AttachmentOptionItem(
                                icon = Icons.Default.ScreenShare,
                                label = "Live Screen",
                                accentColor = SuccessGreen,
                                onClick = {
                                    showAttachmentPopup = false
                                    showScreenShareSheet = true
                                }
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // Row 2: Gallery, PDF Files, Documents
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            AttachmentOptionItem(
                                icon = Icons.Default.PhotoLibrary,
                                label = "Gallery",
                                accentColor = AccentPurpleLight,
                                onClick = {
                                    showAttachmentPopup = false
                                    galleryLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                }
                            )
                            AttachmentOptionItem(
                                icon = Icons.Default.PictureAsPdf,
                                label = "PDF Files",
                                accentColor = Error,
                                onClick = {
                                    showAttachmentPopup = false
                                    pdfFileLauncher.launch(arrayOf("application/pdf"))
                                }
                            )
                            AttachmentOptionItem(
                                icon = Icons.Default.FolderOpen,
                                label = "Documents",
                                accentColor = AccentYellow,
                                onClick = {
                                    showAttachmentPopup = false
                                    docFileLauncher.launch(arrayOf("*/*"))
                                }
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // Row 3: Live Camera Vision
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            AttachmentOptionItem(
                                icon = Icons.Default.Videocam,
                                label = "Live Camera",
                                accentColor = PrimaryLight,
                                onClick = {
                                    showAttachmentPopup = false
                                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                        showLiveCameraModal = true
                                    } else {
                                        liveCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }

        com.example.ui.components.CeoConfirmationDialog(
            pending = pendingConfirmation,
            onAllow = { viewModel.confirmPendingAction() },
            onDeny = { viewModel.cancelPendingAction() }
        )

        if (showScreenShareSheet) {
            ScreenShareSheet(
                viewModel = viewModel,
                onDismiss = { showScreenShareSheet = false },
                onNavigateToChat = { showScreenShareSheet = false }
            )
        }

        if (showLiveCameraModal) {
            com.example.ui.components.LiveCameraVisionModal(
                onDismiss = { showLiveCameraModal = false },
                onAnalyzeFrame = { bitmap, customPrompt ->
                    viewModel.analyzeImage(
                        bitmap = bitmap,
                        sourceName = "Live Camera Frame",
                        customPrompt = customPrompt
                    )
                }
            )
        }

        if (showDocScannerModal) {
            com.example.ui.components.MultiPageDocumentScannerModal(
                initialBitmap = initialScannedBitmap,
                onDismiss = {
                    showDocScannerModal = false
                    initialScannedBitmap = null
                },
                onExportAndAnalyzePdf = { pdfFile, fileName ->
                    viewModel.analyzePdf(pdfFile, fileName)
                }
            )
        }

        if (showHistory) {
            ModalBottomSheet(
                onDismissRequest = { showHistory = false },
                containerColor = Surface,
                contentColor = TextPrimary,
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
            ) {
                Column(
                    modifier = Modifier
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                        .fillMaxWidth()
                ) {
                    Text(
                        "Chat History",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = TextPrimary)
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(allChats) { chat ->
                            GlassCard(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                                backgroundColor = SurfaceGlass,
                                onClick = {
                                    viewModel.loadChat(chat.id)
                                    showHistory = false
                                }
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = chat.title,
                                        style = MaterialTheme.typography.bodyMedium.copy(color = TextPrimary),
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(
                                        onClick = { viewModel.deleteChat(chat.id) },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(Icons.Default.Delete, contentDescription = "Delete", tint = TextTertiary, modifier = Modifier.size(18.dp))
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

@Composable
fun MessageBubble(
    message: ChatMessage,
    onSelectCandidate: (InstalledApp, String) -> Unit
) {
    val isUser = message.isUser
    val isLoading = message.isLoading
    val isError = message.isError

    val bubbleShape = if (isUser) {
        RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp)
    } else {
        RoundedCornerShape(20.dp, 20.dp, 20.dp, 4.dp)
    }

    var showDiagnosticDetails by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 320.dp)
                .clip(bubbleShape)
                .background(
                    if (isUser) {
                        Brush.linearGradient(
                            listOf(
                                BrandGradientStart.copy(alpha = 0.85f),
                                BrandGradientEnd.copy(alpha = 0.85f)
                            )
                        )
                    } else if (isError) {
                        Brush.linearGradient(
                            listOf(
                                ErrorContainer,
                                SurfaceGlass
                            )
                        )
                    } else {
                        Brush.linearGradient(
                            listOf(
                                SurfaceGlass.copy(alpha = 0.95f),
                                SurfaceVariant.copy(alpha = 0.95f)
                            )
                        )
                    }
                )
                .border(
                    1.dp,
                    if (isUser) Color.White.copy(alpha = 0.25f) else GlassBorder,
                    bubbleShape
                )
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Column {
                if (isLoading) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            color = PrimaryLight,
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = message.text,
                            color = TextSecondary,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                } else {
                    val displayMessageText = remember(message.text) {
                        message.text.replace(Regex("^\\[VOICE_MESSAGE:[^\\]]+\\]\\n?"), "").trim()
                    }

                    Text(
                        text = displayMessageText,
                        color = if (isUser) Color.White else TextPrimary,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 14.5.sp,
                            lineHeight = 21.sp
                        )
                    )

                    // Multiple app disambiguation
                    if (message.isAmbiguous && message.candidateApps.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            "Which one did you mean?",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = PrimaryLight
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            message.candidateApps.forEach { candidate ->
                                OutlinedButton(
                                    onClick = { onSelectCandidate(candidate, message.actionParam ?: message.text) },
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        containerColor = SurfaceElevated.copy(alpha = 0.8f),
                                        contentColor = TextPrimary
                                    ),
                                    border = ButtonDefaults.outlinedButtonBorder.copy(brush = Brush.linearGradient(listOf(Outline, GlassBorder))),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Apps, contentDescription = null, modifier = Modifier.size(16.dp), tint = PrimaryLight)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                                        Text(candidate.appName, style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium))
                                        Text(candidate.packageName, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = TextTertiary)
                                    }
                                }
                            }
                        }
                    }

                    // Action outcome badge
                    if (message.actionType != null && message.actionParam != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(SurfaceElevated.copy(alpha = 0.9f))
                                .border(1.dp, GlassBorder, RoundedCornerShape(10.dp))
                                .padding(8.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.CheckCircle, contentDescription = null, tint = SuccessGreen, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text(message.actionType, style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, color = PrimaryLight))
                                    Text(message.actionParam, style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, color = TextSecondary))
                                }
                            }
                        }
                    }

                    // Diagnostic info details
                    if (message.diagnostic != null) {
                        val diag = message.diagnostic
                        Spacer(modifier = Modifier.height(8.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Background.copy(alpha = 0.8f))
                                .border(1.dp, Outline, RoundedCornerShape(8.dp))
                                .padding(8.dp)
                        ) {
                            Column {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { showDiagnosticDetails = !showDiagnosticDetails },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            if (diag.verification.startsWith("PASS")) Icons.Default.CheckCircle else Icons.Default.Error,
                                            contentDescription = null,
                                            tint = if (diag.verification.startsWith("PASS")) SuccessGreen else Error,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            "Verification: ${diag.verification.substringBefore(" -")}",
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, color = TextSecondary)
                                        )
                                    }
                                    Text(
                                        if (showDiagnosticDetails) "Hide" else "Trace",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, color = PrimaryLight)
                                    )
                                }

                                if (showDiagnosticDetails) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    HorizontalDivider(color = OutlineVariant)
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text("• Target: ${diag.requestedApp}", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextSecondary))
                                    Text("• Resolved: ${diag.resolvedApp}", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextSecondary))
                                    Text("• Package: ${diag.packageName}", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextSecondary))
                                    Text("• Intent: ${diag.launchIntent}", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = TextSecondary))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}


