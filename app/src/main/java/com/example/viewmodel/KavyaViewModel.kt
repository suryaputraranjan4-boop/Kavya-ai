package com.example.viewmodel

import kotlinx.coroutines.CancellationException

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import com.example.agent.TaskPhase
import com.example.agent.ActionEvent
import com.example.agent.ActionEventBus
import com.example.agent.CommandCategory
import com.example.agent.ExecutionPhase
import com.example.agent.TaskExecutionContext
import com.example.agent.UserCommandClassifier
import com.example.agent.ClassifiedCommand
import com.example.agent.AndroidAgent
import com.example.agent.ContextEngine
import com.example.agent.DiagnosticEngine
import com.example.agent.MemoryEngine
import com.example.agent.ScreenInspector
import com.example.agent.TapEngine
import com.example.agent.TaskPlanner
import com.example.agent.UniversalActionType
import com.example.agent.VerificationEngine
import com.example.services.KavyaAccessibilityService
import com.example.ai.KavyaAI
import com.example.data.AppDatabase
import com.example.data.ChatEntity
import com.example.data.MemoryEntity
import com.example.data.MessageEntity
import com.example.memory.okf.OkfCategory
import com.example.memory.okf.OkfMemoryRepository
import com.example.memory.okf.OkfMemoryTools
import com.example.memory.okf.OkfProvenance
import com.example.ui.components.AssistantActivityState
import com.example.utils.AppLaunchDiagnostic
import com.example.utils.CommandRouter
import com.example.utils.InstalledApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import java.util.UUID

data class ChatMessage(
    val id: String,
    val text: String,
    val isUser: Boolean,
    val isLoading: Boolean = false,
    val isError: Boolean = false,
    val actionType: String? = null,
    val actionParam: String? = null,
    val isAmbiguous: Boolean = false,
    val candidateApps: List<InstalledApp> = emptyList(),
    val diagnostic: AppLaunchDiagnostic? = null
)

data class CommandHistoryItem(
    val command: String,
    val result: String,
    val timestamp: Long,
    val diagnostic: AppLaunchDiagnostic? = null
)

data class PendingConfirmation(
    val title: String,
    val description: String,
    val actionType: com.example.agent.UniversalActionType,
    val onConfirm: suspend () -> Unit,
    val onCancel: () -> Unit = {}
)

class KavyaViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private const val TAG = "KavyaViewModel"
    }

    private val aiClient = com.example.ai.AIModelRouter(application)
    private val _assistantState = MutableStateFlow(AssistantActivityState.IDLE)
    val assistantState: StateFlow<AssistantActivityState> = _assistantState.asStateFlow()

    private val _emotionState = MutableStateFlow(com.example.ui.components.EmotionState.NEUTRAL)
    val emotionState: StateFlow<com.example.ui.components.EmotionState> = _emotionState.asStateFlow()

    fun setEmotionState(state: com.example.ui.components.EmotionState) {
        _emotionState.value = state
    }

    private val _latestKavyaCaption = MutableStateFlow<String?>(null)
    val latestKavyaCaption: StateFlow<String?> = _latestKavyaCaption.asStateFlow()

    private val database = AppDatabase.getDatabase(application)
    private val chatDao = database.chatDao()
    val memoryDao = database.memoryDao()
    val commandRouter = CommandRouter(application)

    // Master Architecture Engines (Context, Session Search, Durable Tasks, Scheduler)
    val sessionSearchEngine = com.example.agent.SessionSearchEngine(chatDao)
    val contextManager = com.example.agent.ConversationContextManager(sessionSearchEngine)
    val durableTaskEngine = com.example.agent.DurableTaskEngine(application, database.taskDao())
    val schedulerEngine = com.example.scheduler.SchedulerEngine(application, database.taskDao())

    // Universal Agent & Memory Engines
    val memoryEngine = MemoryEngine(application)
    val obsidianVaultManager = com.example.memory.obsidian.ObsidianVaultManager(application)
    val okfRepository: OkfMemoryRepository get() = memoryEngine.okfRepository
    val okfTools: OkfMemoryTools get() = memoryEngine.okfTools
    val contextEngine = ContextEngine()
    val screenInspector = ScreenInspector()
    val verificationEngine = VerificationEngine(screenInspector)
    val taskPlanner = TaskPlanner()
    val androidAgent = AndroidAgent(application, commandRouter.appResolver, contextEngine, screenInspector, verificationEngine)
    val visualActionEngine = androidAgent.visualActionEngine
    val visualEngineStatus = visualActionEngine.engineStatus
    val agentOrchestrator = com.example.ai.providers.AgentOrchestrator(
        accessibilityProvider = com.example.ai.providers.AndroidAccessibilityToolProvider(androidAgent)
    )
    val apiSystem = com.example.api.ApiSystem()
    val ceoOrchestrator = com.example.orchestrator.CeoAiOrchestrator(application)
    val commandPipeline = com.example.agent.KavyaCommandPipeline(
        appContext = application,
        commandRouter = commandRouter,
        ceoOrchestrator = ceoOrchestrator,
        memoryEngine = memoryEngine,
        okfTools = okfTools,
        apiSystem = apiSystem,
        androidAgent = androidAgent
    )
    val pipelineStage: StateFlow<com.example.agent.PipelineStage> = commandPipeline.stage
    val orchestrationState: StateFlow<com.example.orchestrator.OrchestrationSnapshot> =
        com.example.orchestrator.TaskOrchestrationStateMachine.snapshot

    private val recentAssistantResponses = mutableListOf<String>()

    private fun checkAndFilterRepetition(response: String): String {
        val trimmed = response.trim()
        if (trimmed.isBlank()) return trimmed
        recentAssistantResponses.add(trimmed)
        if (recentAssistantResponses.size > 5) recentAssistantResponses.removeAt(0)
        return trimmed
    }

    fun pauseAutomation(reason: String = "Paused by user") {
        ceoOrchestrator.pauseActiveTask(reason)
        _agentActionStatus.value = "Paused: $reason"
    }

    fun resumeAutomation() {
        ceoOrchestrator.resumePausedTask()
        _agentActionStatus.value = "Resuming with fresh screen check..."
    }

    fun cancelAutomation(reason: String = "Cancelled by user") {
        ceoOrchestrator.cancelActiveTask(reason)
        androidAgent.stopExecution(reason)
        _pendingConfirmation.value?.onCancel?.invoke()
        _pendingConfirmation.value = null
        _isProcessing.value = false
        _agentActionStatus.value = null
    }

    fun emergencyStop(reason: String = "User requested stop") {
        stopLiveVoice()
        ceoOrchestrator.emergencyStop(reason)
        androidAgent.stopExecution(reason)
        _pendingConfirmation.value?.onCancel?.invoke()
        _pendingConfirmation.value = null
        com.example.visual.ScreenAnnotationManager.clearAllAnnotations()
        com.example.visual.JarvisGuidanceEngine.dismissExplanation()
        _isProcessing.value = false
        _agentActionStatus.value = "Action stopped."
        _latestKavyaCaption.value = "रुक गई हूँ। Action रोक दिया गया है।"
        com.example.state.KavyaStateManager.updateTaskState(com.example.state.TaskState.STOPPED, reason)
    }

    fun clearErrorState() {
        _latestKavyaCaption.value = null
        com.example.voice.LiveVoiceService.clearError()
        com.example.ai.AiErrorClassifier.clearLastError()
        com.example.state.KavyaStateManager.setGeminiState("IDLE", null)
    }

    // =========================================================================
    // Real-Time Gemini Live Voice Controls
    // =========================================================================
    val liveVoiceState: StateFlow<com.example.voice.LiveVoiceUiState> =
        com.example.voice.LiveVoiceService.uiState

    private var lastPersistedVoiceTurnSeq: Long = 0L

    fun startLiveVoice() {
        com.example.voice.LiveVoiceService.start(getApplication())
    }

    fun pauseLiveVoice() {
        com.example.voice.LiveVoiceService.pause(getApplication())
    }

    fun resumeLiveVoice() {
        com.example.voice.LiveVoiceService.resume(getApplication())
    }

    fun stopLiveVoice() {
        com.example.voice.LiveVoiceService.stop(getApplication())
    }

    fun toggleLiveVoice() {
        val current = liveVoiceState.value
        if (current.isActive) {
            stopLiveVoice()
        } else {
            startLiveVoice()
        }
    }

    fun setLiveVoiceName(voiceName: String) {
        val ctx = getApplication<Application>()
        com.example.utils.AppPreferences.setLiveVoiceName(ctx, voiceName)
        com.example.voice.LiveVoiceService.reloadSettings(ctx)
    }

    fun setLiveNoiseSensitivity(sensitivity: com.example.voice.NoiseSensitivity) {
        val ctx = getApplication<Application>()
        com.example.utils.AppPreferences.setLiveNoiseSensitivity(ctx, sensitivity.name)
        com.example.voice.LiveVoiceService.reloadSettings(ctx)
    }

    fun clearLiveVoiceError() {
        com.example.voice.LiveVoiceService.clearError()
    }

    private fun isVisualInteractionIntent(prompt: String): Boolean {
        val lower = prompt.lowercase(java.util.Locale.ROOT).trim()
        val visualKeywords = listOf(
            "br start", "cs ranked", "free fire", "freefire", "start button", "game start",
            "tap on", "click on", "dabaao", "dabao", "button दबाओ", "click करो", "tap करो",
            "screen पर", "screen par", "dhundo", "ढूंढो",
            "scroll down", "scroll up", "swipe up", "swipe down", "swipe left", "swipe right"
        )
        return visualKeywords.any { lower.contains(it) }
    }

    // Proactive Conversational Engine
    val proactiveController = com.example.proactive.ProactiveController(
        context = application,
        memoryEngine = memoryEngine,
        screenInspector = screenInspector,
        onProactiveMessageReady = { proactiveText, reason ->
            handleProactiveSpeech(proactiveText, reason)
        }
    )

    init {
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                com.example.state.KavyaStateManager.state,
                com.example.services.ScreenShareManager.state
            ) { global, shareState ->
                Pair(global, shareState)
            }.collect { (global, shareState) ->
                _assistantState.value = global.assistantState
                val screenSharingLive = shareState is com.example.services.ScreenShareManager.ScreenShareState.Active ||
                    shareState is com.example.services.ScreenShareManager.ScreenShareState.StaleFrame ||
                    shareState is com.example.services.ScreenShareManager.ScreenShareState.Paused
                com.example.visual.JarvisOverlayController.syncWithAssistantState(
                    assistantState = global.assistantState,
                    isScreenSharingActive = screenSharingLive
                )
            }
        }

        com.example.orchestrator.AiAuthorityGateway.invalidateAllOnStartup()
        // Sync saved Live Voice preferences into observable state on startup (without starting mic).
        com.example.voice.LiveVoiceService.reloadSettings(application)
        viewModelScope.launch {
            liveVoiceState.collect { voiceState ->
                when (voiceState.status) {
                    com.example.voice.LiveVoiceStatus.LISTENING,
                    com.example.voice.LiveVoiceStatus.CONNECTING,
                    com.example.voice.LiveVoiceStatus.RECONNECTING -> {
                        com.example.state.KavyaStateManager.updateAssistantState(AssistantActivityState.UNDERSTANDING)
                    }
                    com.example.voice.LiveVoiceStatus.SPEAKING -> {
                        com.example.state.KavyaStateManager.updateAssistantState(AssistantActivityState.RESPONDING)
                    }
                    com.example.voice.LiveVoiceStatus.ERROR -> {
                        com.example.state.KavyaStateManager.updateAssistantState(AssistantActivityState.ERROR)
                    }
                    com.example.voice.LiveVoiceStatus.IDLE,
                    com.example.voice.LiveVoiceStatus.PAUSED -> {
                        if (!_isProcessing.value) {
                            com.example.state.KavyaStateManager.updateAssistantState(AssistantActivityState.IDLE)
                        }
                    }
                }

                if (voiceState.liveAssistantTranscript.isNotBlank()) {
                    _latestKavyaCaption.value = voiceState.liveAssistantTranscript
                }

                if (voiceState.completedTurnSequence > lastPersistedVoiceTurnSeq) {
                    lastPersistedVoiceTurnSeq = voiceState.completedTurnSequence
                    persistCompletedVoiceTurn(
                        userText = voiceState.completedUserText,
                        assistantText = voiceState.completedAssistantText
                    )
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                chatDao.sanitizeNoiseChatTitles()
                chatDao.deleteNoiseMessages()
            } catch (_: Exception) {}
            // NO USER COMMAND = NO AUTOMATION: do not autonomously execute due schedules on startup.
        }
    }

    private fun persistCompletedVoiceTurn(userText: String, assistantText: String) {
        val cleanUser = userText.trim()
        val cleanAssistant = assistantText.trim()
        if (cleanUser.isEmpty() && cleanAssistant.isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val now = System.currentTimeMillis()
                val chatId = _currentChatId.value ?: UUID.randomUUID().toString().also { newId ->
                    val title = (cleanUser.ifBlank { cleanAssistant }).take(36)
                    chatDao.insertChat(ChatEntity(id = newId, title = title, timestamp = now))
                    _currentChatId.value = newId
                }
                if (cleanUser.isNotEmpty()) {
                    chatDao.insertMessage(
                        MessageEntity(
                            id = UUID.randomUUID().toString(),
                            chatId = chatId,
                            text = cleanUser,
                            isUser = true,
                            timestamp = now
                        )
                    )
                }
                if (cleanAssistant.isNotEmpty()) {
                    chatDao.insertMessage(
                        MessageEntity(
                            id = UUID.randomUUID().toString(),
                            chatId = chatId,
                            text = cleanAssistant,
                            isUser = false,
                            timestamp = now + 1L
                        )
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Could not persist live voice transcript: ${t.message}")
            }
        }
    }

    val allChats = chatDao.getAllChats()

    private val _currentChatId = MutableStateFlow<String?>(null)
    val currentChatId = _currentChatId.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _isProcessing = MutableStateFlow(false)
    val isProcessing = _isProcessing.asStateFlow()
    
    private val _commandHistory = MutableStateFlow<List<CommandHistoryItem>>(emptyList())
    val commandHistory: StateFlow<List<CommandHistoryItem>> = _commandHistory.asStateFlow()

    private val _latestDiagnostic = MutableStateFlow<AppLaunchDiagnostic?>(null)
    val latestDiagnostic: StateFlow<AppLaunchDiagnostic?> = _latestDiagnostic.asStateFlow()

    private val _isScreenSharing = MutableStateFlow(false)
    val isScreenSharing: StateFlow<Boolean> = _isScreenSharing.asStateFlow()

    private val _isOfflineMode = MutableStateFlow(
        com.example.utils.AppPreferences.isOfflineFallbackEnabled(application) || com.example.utils.AppPreferences.getAiProvider(application) == "GEMMA_OFFLINE"
    )
    val isOfflineMode: StateFlow<Boolean> = _isOfflineMode.asStateFlow()

    val gemmaModelStatus = com.example.ai.offline.GemmaModelManager.status

    fun toggleOfflineMode() {
        val newMode = !_isOfflineMode.value
        aiClient.setOfflineMode(newMode)
        _isOfflineMode.value = newMode
    }

    private val _screenContextText = MutableStateFlow<String?>(null)
    val screenContextText: StateFlow<String?> = _screenContextText.asStateFlow()

    private val _pendingConfirmation = MutableStateFlow<PendingConfirmation?>(null)
    val pendingConfirmation: StateFlow<PendingConfirmation?> = _pendingConfirmation.asStateFlow()

    private val _agentActionStatus = MutableStateFlow<String?>(null)
    val agentActionStatus: StateFlow<String?> = _agentActionStatus.asStateFlow()

    fun confirmPendingAction() {
        val pending = _pendingConfirmation.value
        _pendingConfirmation.value = null
        if (pending != null) {
            viewModelScope.launch {
                pending.onConfirm()
            }
        }
    }

    fun cancelPendingAction() {
        val pending = _pendingConfirmation.value
        _pendingConfirmation.value = null
        pending?.onCancel?.invoke()
        _latestKavyaCaption.value = "Action cancelled for security."
    }

    private suspend fun requestUserConfirmation(
        req: com.example.orchestrator.PendingConfirmationRequest
    ): Boolean {
        val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
        _pendingConfirmation.value = PendingConfirmation(
            title = req.title,
            description = "${req.reason}\n\nTarget: ${req.action.target.description.ifBlank { req.action.action.name }}",
            actionType = com.example.agent.UniversalActionType.VERIFY,
            onConfirm = {
                if (!deferred.isCompleted) deferred.complete(true)
            },
            onCancel = {
                if (!deferred.isCompleted) deferred.complete(false)
            }
        )
        return try {
            deferred.await()
        } catch (cancelled: CancellationException) {
            _pendingConfirmation.value = null
            if (!deferred.isCompleted) deferred.complete(false)
            throw cancelled
        }
    }

    private suspend fun requestKucpToolConfirmation(
        toolName: String,
        riskLabel: String,
        argsSummary: String
    ): Boolean {
        val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
        _pendingConfirmation.value = PendingConfirmation(
            title = "Confirm Integration Tool ($riskLabel)",
            description = "Allow Kavya to run '$toolName'?\n\nArguments: ${argsSummary.ifBlank { "(none)" }}",
            actionType = com.example.agent.UniversalActionType.VERIFY,
            onConfirm = {
                if (!deferred.isCompleted) deferred.complete(true)
            },
            onCancel = {
                if (!deferred.isCompleted) deferred.complete(false)
            }
        )
        return try {
            deferred.await()
        } catch (cancelled: CancellationException) {
            _pendingConfirmation.value = null
            if (!deferred.isCompleted) deferred.complete(false)
            throw cancelled
        }
    }

    private var messagesJob: kotlinx.coroutines.Job? = null
    // Keep the latest user command instead of silently dropping it while another turn is running.
    @Volatile private var queuedPrompt: String? = null

    fun setAssistantState(state: AssistantActivityState) {
        _assistantState.value = state
        com.example.state.KavyaStateManager.updateAssistantState(state)
    }

    private fun handleProactiveSpeech(text: String?, reason: String) {
        // NO USER COMMAND = NO AUTOMATION: proactive background triggers are disabled.
        Log.d(TAG, "Ignored proactive trigger ($reason): explicit user command required.")
        return
    }

    private fun cleanAssistantResponseText(raw: String): String {
        return raw
            .replace(Regex("<ACTION:[^>]+>"), "")
            .replace(Regex("<KUCP_TOOL[^>]*>[\\s\\S]*?</KUCP_TOOL>"), "")
            .replace(Regex("^\\s*\\[(neutral|happy|excited|curious|thoughtful|surprised|confused|concerned|sad|calm|playful|proud|embarrassed|tired)]\\s*", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    val screenShareState: StateFlow<com.example.services.ScreenShareManager.ScreenShareState> =
        com.example.services.ScreenShareManager.state

    fun startScreenShareConsent(ctx: Context): Intent? {
        return com.example.services.ScreenShareManager.createConsentIntent(ctx)
    }

    fun onScreenShareConsentResult(ctx: Context, resultCode: Int, data: Intent?) {
        com.example.services.ScreenShareManager.handleConsentResult(ctx, resultCode, data)
    }

    fun stopScreenShare() {
        com.example.services.ScreenShareManager.stopScreenShare(getApplication())
        _isScreenSharing.value = false
        _screenContextText.value = null
    }

    fun toggleScreenSharing(enabled: Boolean? = null) {
        val target = enabled ?: !com.example.services.ScreenShareManager.isScreenSharingActive
        if (!target) {
            stopScreenShare()
        }
    }

    fun refreshScreenContext() {
        val liveContext = com.example.services.KavyaAccessibilityService.instance?.getScreenContext()
        val perceptionSnapshot = com.example.visual.VisionPipeline.getUnifiedPerceptionSnapshot()
        val hasAccessibility = !liveContext.isNullOrBlank() && !liveContext.contains("Root node is null")
        _screenContextText.value = when {
            hasAccessibility && perceptionSnapshot.isVisualCaptureActive ->
                "$liveContext\n[Vision: Real-time screen capture feed active]"
            hasAccessibility ->
                liveContext
            perceptionSnapshot.isVisualCaptureActive ->
                "[Vision: Real-time screen capture feed active]"
            else ->
                "Status: Screen Perception is inactive. Enable Screen Share or Accessibility Service to analyze live screen content."
        }
    }

    fun analyzeScreenWithKavya(prompt: String = "What's on my screen right now?") {
        refreshScreenContext()
        sendMessage(prompt)
    }

    fun analyzeScreen(prompt: String = "What's on my screen right now?") {
        analyzeScreenWithKavya(prompt)
    }

    /**
     * Dedicated Smart Screen Explanation entry point for the EXPLAIN SCREEN button
     * across Home, Chat, Floating Orb, and Voice Popup.
     * Automatically selects BASIC / STANDARD / ADVANCED explanation depth and fuses
     * live screenshot + OCR + installed ONNX models + Accessibility hierarchy + Vision LLM.
     */
    fun explainCurrentScreen(prompt: String = "Explain this screen") {
        refreshScreenContext()
        com.example.visual.JarvisGuidanceEngine.explainActiveScreenAsync(
            context = getApplication(),
            query = prompt,
            preferredLevel = null,
            openFullScreenExplainer = false
        )
    }

    init {
        viewModelScope.launch {
            com.example.services.ScreenShareManager.state.collect { state ->
                when (state) {
                    is com.example.services.ScreenShareManager.ScreenShareState.Active -> {
                        _isScreenSharing.value = true
                        refreshScreenContext()
                    }
                    is com.example.services.ScreenShareManager.ScreenShareState.StaleFrame,
                    is com.example.services.ScreenShareManager.ScreenShareState.Paused -> {
                        _isScreenSharing.value = true
                        refreshScreenContext()
                    }
                    is com.example.services.ScreenShareManager.ScreenShareState.Stopped -> {
                        _isScreenSharing.value = false
                        _screenContextText.value = null
                    }
                    is com.example.services.ScreenShareManager.ScreenShareState.PermissionDenied -> {
                        _isScreenSharing.value = false
                        _screenContextText.value = null
                        val chatId = _currentChatId.value
                        if (chatId != null) {
                            val denyMsg = ChatMessage(
                                id = UUID.randomUUID().toString(),
                                text = "Screen share permission was cancelled or denied.",
                                isUser = false
                            )
                            _messages.value = _messages.value + denyMsg
                        }
                    }
                    is com.example.services.ScreenShareManager.ScreenShareState.Error -> {
                        _isScreenSharing.value = false
                        _screenContextText.value = null
                        val chatId = _currentChatId.value
                        if (chatId != null) {
                            val errMsg = ChatMessage(
                                id = UUID.randomUUID().toString(),
                                text = "Screen share failed: ${state.message}",
                                isUser = false
                            )
                            _messages.value = _messages.value + errMsg
                        }
                    }
                    else -> {
                        _isScreenSharing.value = false
                    }
                }
            }
        }

        viewModelScope.launch {
            chatDao.getAllChats().collect { chats ->
                if (_currentChatId.value == null) {
                    if (chats.isNotEmpty()) {
                        loadChat(chats.first().id)
                    } else {
                        startNewChat()
                    }
                }
            }
        }
    }

    fun startNewChat() {
        val newChatId = UUID.randomUUID().toString()
        _currentChatId.value = newChatId
        _messages.value = emptyList()
        loadChat(newChatId)
        
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            chatDao.insertChat(ChatEntity(
                id = newChatId,
                title = "New Chat",
                timestamp = System.currentTimeMillis()
            ))
        }
    }

    fun syncMemoriesToObsidian() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val all = memoryDao.getAllMemories().toMutableList()
            val roomKeys = all.map { it.key.trim().lowercase(java.util.Locale.ROOT) }.toHashSet()

            // Include active OKF knowledge that does not yet have a Room row.
            // Room remains authoritative for keys already represented in both stores.
            val okfOnly = okfRepository.listKnowledge(limit = Int.MAX_VALUE)
                .filter { it.key.trim().lowercase(java.util.Locale.ROOT) !in roomKeys }
                .map { unit ->
                    MemoryEntity(
                        key = unit.key,
                        content = unit.content,
                        category = unit.category.name,
                        importance = unit.importance.coerceIn(1, 5),
                        createdAt = unit.createdAt,
                        lastUsedAt = unit.updatedAt,
                        sourceConversation = unit.provenance.source,
                        confidence = unit.confidence.coerceIn(0f, 1f),
                        userConfirmed = unit.provenance.author.equals("User", ignoreCase = true)
                    )
                }

            all.addAll(okfOnly)
            obsidianVaultManager.syncMemoriesToVault(all)
        }
    }

    fun importMemoriesFromObsidian() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val imported = obsidianVaultManager.importMemoriesFromVault()
                .distinctBy { it.key.trim().lowercase(java.util.Locale.ROOT) }
            val existingByKey = memoryDao.getAllMemories()
                .associateBy { it.key.trim().lowercase(java.util.Locale.ROOT) }

            for (mem in imported) {
                val normalizedKey = mem.key.trim().lowercase(java.util.Locale.ROOT)
                val existing = existingByKey[normalizedKey]
                if (existing != null) {
                    memoryEngine.updateMemory(
                        existing.copy(
                            content = mem.content,
                            category = mem.category,
                            importance = mem.importance.coerceIn(1, 5),
                            lastUsedAt = maxOf(existing.lastUsedAt, mem.lastUsedAt),
                            sourceConversation = mem.sourceConversation,
                            confidence = mem.confidence.coerceIn(0f, 1f),
                            userConfirmed = true
                        )
                    )
                } else {
                    memoryEngine.insertCustomMemory(
                        key = mem.key,
                        content = mem.content,
                        category = mem.category,
                        importance = mem.importance
                    )
                }
            }
        }
    }

    fun loadChat(chatId: String) {
        _currentChatId.value = chatId
        messagesJob?.cancel()
        messagesJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            chatDao.getMessagesForChat(chatId).collect { msgEntities ->
                _messages.value = msgEntities.map { 
                    ChatMessage(id = it.id, text = it.text, isUser = it.isUser)
                }
            }
        }
    }

    @Volatile private var lastAnalyzedImageBytes: ByteArray? = null

    /**
     * Sends actual image pixels to Gemini Vision instead of only sending a filename.
     * Images are never uploaded while explicit offline mode is enabled.
     */
    fun analyzeImage(
        bitmap: android.graphics.Bitmap,
        sourceName: String = "image",
        customPrompt: String? = null
    ) {
        if (bitmap.width <= 0 || bitmap.height <= 0) return
        if (_isOfflineMode.value || aiClient.isOfflineMode()) {
            sendMessage("Image analysis is not available in Offline Mode. Switch to Online Mode to send this image to Gemini Vision.")
            return
        }
        if (_isProcessing.value) {
            sendMessage("Please wait until the current response finishes before attaching another image.")
            return
        }
        val safeName = sourceName.replace(Regex("[\\r\\n]"), " ").take(120)
        _isProcessing.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val stream = java.io.ByteArrayOutputStream()
                bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, stream)
                lastAnalyzedImageBytes = stream.toByteArray()

                val chatId = _currentChatId.value ?: UUID.randomUUID().toString().also { id ->
                    _currentChatId.value = id
                    chatDao.insertChat(ChatEntity(id = id, title = "Image: " + safeName.take(20), timestamp = System.currentTimeMillis()))
                }
                val userText = if (!customPrompt.isNullOrBlank()) {
                    "📷 Image attached: $safeName (${bitmap.width} × ${bitmap.height})\nPrompt: $customPrompt"
                } else {
                    "📷 Image attached: $safeName (${bitmap.width} × ${bitmap.height})."
                }
                val userId = UUID.randomUUID().toString()
                chatDao.insertMessage(MessageEntity(userId, chatId, userText, true, System.currentTimeMillis()))
                _messages.value = _messages.value + ChatMessage(userId, userText, true)
                val loadingId = UUID.randomUUID().toString()
                _messages.value = _messages.value + ChatMessage(loadingId, "Analyzing image…", false, isLoading = true)
                try {
                    val effectivePrompt = customPrompt?.takeIf { it.isNotBlank() }
                        ?: "Carefully describe and analyze this user-provided image. Extract any visible text, numbers, labels, or objects. Answer questions about its contents. Distinguish visible facts from uncertainty and do not invent details."
                    val result = KavyaAI(getApplication<Application>()).analyzeVisualUI(
                        bitmap,
                        effectivePrompt
                    )
                    val answer = result.takeIf { it.isNotBlank() } ?: "I could not analyze this image. Please try another image."
                    val assistantId = UUID.randomUUID().toString()
                    _messages.value = _messages.value.filterNot { it.id == loadingId } + ChatMessage(assistantId, answer, false, isError = answer.startsWith("Visual parsing failed:") || answer.startsWith("Error:"))
                    chatDao.insertMessage(MessageEntity(assistantId, chatId, answer, false, System.currentTimeMillis()))
                    _latestKavyaCaption.value = answer
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    val answer = "Image analysis failed: " + (e.localizedMessage ?: "Unknown error")
                    val assistantId = UUID.randomUUID().toString()
                    _messages.value = _messages.value.filterNot { it.id == loadingId } + ChatMessage(assistantId, answer, false, isError = true)
                    chatDao.insertMessage(MessageEntity(assistantId, chatId, answer, false, System.currentTimeMillis()))
                }
            } finally {
                _isProcessing.value = false
            }
        }
    }

    /**
     * Processes a text document in bounded chunks so large documents are analyzed safely
     * without silent single-chunk truncation.
     */
    fun analyzeTextDocument(fileName: String, rawText: String) {
        val cleaned = rawText.trim()
        if (cleaned.isBlank()) {
            sendMessage("The selected document ($fileName) is empty or contains no readable text.")
            return
        }
        val chunkSize = 3500
        val maxChunks = 4
        val chunks = cleaned.chunked(chunkSize).take(maxChunks)
        val totalChars = cleaned.length
        val analyzedChars = chunks.sumOf { it.length }
        val structuredContent = buildString {
            append("Please analyze and summarize the attached document ($fileName, $totalChars characters):\n\n")
            chunks.forEachIndexed { idx, chunk ->
                append("--- Section ${idx + 1} of ${chunks.size} ---\n")
                append(chunk)
                append("\n\n")
            }
            if (totalChars > analyzedChars) {
                append("[Note: Showing first $analyzedChars of $totalChars characters across $maxChunks bounded chunks.]")
            }
        }
        sendMessage(structuredContent)
    }

    /**
     * Renders each page of a selected PDF and analyzes its actual visual content.
     * Works both online (cloud multimodal) and in strict offline mode (local SmolVLM2 / Florence-2 / ML Kit OCR).
     * Limits page count and render dimensions to keep memory use bounded.
     */
    fun analyzePdf(file: java.io.File, displayName: String = file.name) {
        if (!file.isFile || file.length() <= 0L) {
            sendMessage("The selected PDF could not be read.")
            return
        }
        if (_isProcessing.value) {
            sendMessage("Please wait until the current response finishes before attaching a PDF.")
            return
        }
        _isProcessing.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val chatId = _currentChatId.value ?: UUID.randomUUID().toString().also { id ->
                    _currentChatId.value = id
                    chatDao.insertChat(ChatEntity(id = id, title = "PDF: " + displayName.take(20), timestamp = System.currentTimeMillis()))
                }
                val userText = "PDF attached: " + displayName
                val userId = UUID.randomUUID().toString()
                chatDao.insertMessage(MessageEntity(userId, chatId, userText, true, System.currentTimeMillis()))
                _messages.value = _messages.value + ChatMessage(userId, userText, true)
                val loadingId = UUID.randomUUID().toString()
                _messages.value = _messages.value + ChatMessage(loadingId, "Reading PDF pages…", false, isLoading = true)
                try {
                    val pageResults = mutableListOf<String>()
                    val descriptor = android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                    descriptor.use { fileDescriptor ->
                        android.graphics.pdf.PdfRenderer(fileDescriptor).use { renderer ->
                            if (renderer.pageCount == 0) throw IllegalArgumentException("PDF contains no pages.")
                            val pageLimit = minOf(renderer.pageCount, 20)
                            for (index in 0 until pageLimit) {
                                renderer.openPage(index).use { page ->
                                    val scale = minOf(1f, 1400f / maxOf(page.width, page.height).toFloat())
                                    val width = (page.width * scale).toInt().coerceAtLeast(1)
                                    val height = (page.height * scale).toInt().coerceAtLeast(1)
                                    val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
                                    page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    try {
                                        val analysis = KavyaAI(getApplication<Application>()).analyzeVisualUI(
                                            bitmap,
                                            "Analyze page " + (index + 1) + " of PDF " + displayName + ". Extract all readable text, tables, headings, diagrams and important details. Clearly state anything unreadable."
                                        )
                                        pageResults.add("Page " + (index + 1) + ":\n" + analysis)
                                    } finally {
                                        bitmap.recycle()
                                    }
                                }
                            }
                            if (renderer.pageCount > pageLimit) {
                                pageResults.add("Only the first " + pageLimit + " of " + renderer.pageCount + " pages were analyzed to protect device memory and request limits.")
                            }
                        }
                    }
                    val answer = pageResults.joinToString("\n\n").ifBlank { "No readable PDF pages were found." }
                    val assistantId = UUID.randomUUID().toString()
                    _messages.value = _messages.value.filterNot { it.id == loadingId } + ChatMessage(assistantId, answer, false)
                    chatDao.insertMessage(MessageEntity(assistantId, chatId, answer, false, System.currentTimeMillis()))
                    _latestKavyaCaption.value = "PDF analysis complete."
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    val answer = "PDF analysis failed: " + (e.localizedMessage ?: "Unable to render this PDF.")
                    val assistantId = UUID.randomUUID().toString()
                    _messages.value = _messages.value.filterNot { it.id == loadingId } + ChatMessage(assistantId, answer, false, isError = true)
                    chatDao.insertMessage(MessageEntity(assistantId, chatId, answer, false, System.currentTimeMillis()))
                }
            } finally {
                _isProcessing.value = false
            }
        }
    }

    fun sendMessage(text: String) {
        val trimmedPrompt = text.trim()
        if (trimmedPrompt.isBlank()) {
            return
        }

        val normalized = trimmedPrompt.lowercase(java.util.Locale.ROOT)
        val stopCommand = normalized == "stop kavya" || normalized == "kavya stop" || normalized == "stop kavia" || normalized == "kavya ruko" || normalized == "ruko kavya"

        if (stopCommand || visualActionEngine.safetyController.isStopCommand(trimmedPrompt)) {
            emergencyStop("Stop command: $trimmedPrompt")
            return
        }

        // Queue the latest command instead of silently dropping it during an active turn.
        if (_isProcessing.value) {
            queuedPrompt = trimmedPrompt
            return
        }

        val chatId = _currentChatId.value ?: run {
            val newId = java.util.UUID.randomUUID().toString()
            _currentChatId.value = newId
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                chatDao.insertChat(com.example.data.ChatEntity(
                    id = newId,
                    title = "New Chat",
                    timestamp = System.currentTimeMillis()
                ))
            }
            newId
        }

        // Check for Silence / Resume / Proactive control commands
        val silenceCheck = com.example.proactive.SilenceCommandDetector.evaluate(trimmedPrompt)
        if (silenceCheck.detected) {
            when (silenceCheck.action) {
                com.example.proactive.SilenceAction.TURN_OFF_PROACTIVE -> {
                    proactiveController.setProactiveMode(false)
                }
                com.example.proactive.SilenceAction.TURN_ON_PROACTIVE -> {
                    proactiveController.setProactiveMode(true)
                    proactiveController.clearSilence()
                }
                com.example.proactive.SilenceAction.TEMPORARY_SILENCE -> {
                    proactiveController.setTemporarySilence(silenceCheck.silenceDurationMs)
                }
                com.example.proactive.SilenceAction.DECREASE_FREQUENCY -> {
                    proactiveController.setFrequency(com.example.proactive.ProactiveFrequency.QUIET)
                }
                com.example.proactive.SilenceAction.INCREASE_FREQUENCY -> {
                    proactiveController.setFrequency(com.example.proactive.ProactiveFrequency.CHATTY)
                }
                com.example.proactive.SilenceAction.NONE -> {}
            }

            val userMsgId = UUID.randomUUID().toString()
            val userMsgEntity = MessageEntity(
                id = userMsgId,
                chatId = chatId,
                text = trimmedPrompt,
                isUser = true,
                timestamp = System.currentTimeMillis()
            )
            _messages.value = _messages.value + ChatMessage(id = userMsgId, text = trimmedPrompt, isUser = true)

            val modelMsgId = UUID.randomUUID().toString()
            val modelMsg = ChatMessage(id = modelMsgId, text = silenceCheck.confirmationText, isUser = false)
            _messages.value = _messages.value + modelMsg
            _latestKavyaCaption.value = silenceCheck.confirmationText

            viewModelScope.launch {
                chatDao.insertMessage(userMsgEntity)
                chatDao.insertMessage(
                    MessageEntity(
                        id = modelMsgId,
                        chatId = chatId,
                        text = silenceCheck.confirmationText,
                        isUser = false,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }
            return
        }

        val userMsgId = UUID.randomUUID().toString()
        val userMsgEntity = MessageEntity(
            id = userMsgId,
            chatId = chatId,
            text = trimmedPrompt,
            isUser = true,
            timestamp = System.currentTimeMillis()
        )

        val userMsg = ChatMessage(id = userMsgId, text = trimmedPrompt, isUser = true)
        _messages.value = _messages.value + userMsg

        processAgentLoop(chatId, userMsgEntity, trimmedPrompt, recursionDepth = 0)
    }

    fun selectCandidateApp(app: InstalledApp, originalQuery: String) {
        // Save preference as user alias, then route through the central AI authority pipeline (Phase 10)
        commandRouter.appResolver.saveUserAlias(originalQuery, app.packageName)
        sendMessage("Open ${app.appName}")
    }
    
    private fun processAgentLoop(
        chatId: String, 
        userMsgEntity: MessageEntity?, 
        prompt: String,
        recursionDepth: Int
    ) {
        val loadingMsgId = UUID.randomUUID().toString()
        val loadingMsg = ChatMessage(id = loadingMsgId, text = "...", isUser = false, isLoading = true)
        _messages.value = _messages.value + loadingMsg
        
        _isProcessing.value = true
        _assistantState.value = AssistantActivityState.EXECUTING
        com.example.state.KavyaStateManager.updateAssistantState(AssistantActivityState.EXECUTING)
        com.example.state.KavyaStateManager.setGeminiState("PROCESSING")
        _latestKavyaCaption.value = null

        viewModelScope.launch {
            var cleanResponse = ""
            var shouldRecurse = false
            try {
                if (userMsgEntity != null) {
                    chatDao.insertMessage(userMsgEntity)
                    if (_messages.value.size <= 2) {
                        val cleanForTitle = prompt.trim()
                        val derivedTitle = if (cleanForTitle.isNotBlank()) {
                            cleanForTitle.take(28).replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                        } else {
                            "Conversation"
                        }
                        chatDao.updateChatTitle(chatId, derivedTitle)
                    }
                }
                
                var aType: String? = null
                var aParam: String? = null
                var isAmbiguous = false
                var candidateApps: List<InstalledApp> = emptyList()
                var launchDiagnostic: AppLaunchDiagnostic? = null
                var executionResultStr = ""

                // 0. Text-driven Screen Share & JARVIS Guidance Controls
                val lowerPromptTrimmed = prompt.lowercase(java.util.Locale.ROOT).trim()
                val isStartScreenShare = lowerPromptTrimmed in listOf(
                    "start screen share", "screen share start karo", "screen share chalu karo",
                    "screen share on karo", "share my screen", "screen share karo", "स्क्रीन शेयर चालू करो"
                )
                val isStopScreenShare = lowerPromptTrimmed in listOf(
                    "stop screen share", "screen share band karo", "screen share off karo",
                    "screen share roko", "स्क्रीन शेयर बंद करो"
                )
                val isPauseScreenShare = lowerPromptTrimmed in listOf(
                    "pause screen share", "screen share pause karo"
                )
                val isResumeScreenShare = lowerPromptTrimmed in listOf(
                    "resume screen share", "screen share resume karo"
                )

                if (isStartScreenShare) {
                    com.example.services.ScreenShareManager.requestMediaProjectionConsentFromCommand(getApplication())
                    cleanResponse = if (com.example.services.ScreenShareManager.isScreenSharingActive) {
                        "Screen Share and the Unified JARVIS Live Overlay are already active."
                    } else {
                        "Opening Screen Share permission prompt. Tap Start Now to share your screen with the Unified JARVIS Live Overlay."
                    }
                } else if (isStopScreenShare) {
                    stopScreenShare()
                    cleanResponse = "Screen Share has been stopped."
                } else if (isPauseScreenShare) {
                    com.example.services.ScreenShareManager.setUserPaused(true)
                    cleanResponse = "Screen Share paused for privacy."
                } else if (isResumeScreenShare) {
                    com.example.services.ScreenShareManager.setUserPaused(false)
                    cleanResponse = "Screen Share resumed."
                } else {
                    val jarvisControlReply = com.example.visual.JarvisGuidanceEngine.handleGuidanceControlCommand(
                        getApplication(),
                        prompt
                    )
                    if (jarvisControlReply != null) {
                        cleanResponse = jarvisControlReply
                    }
                }

                // 0a. Master Intent Gate
                val gateDecision = com.example.agent.IntentGate.evaluate(prompt, commandRouter.appResolver)
                val isConversationalTurn = gateDecision.category in listOf(
                    com.example.agent.IntentCategory.CHAT,
                    com.example.agent.IntentCategory.QUESTION,
                    com.example.agent.IntentCategory.EXPLANATION
                )

                com.example.agent.AutomationEventLogger.parsed("Input='$prompt', GateCategory=${gateDecision.category}, Target=${gateDecision.targetApp}, Reasoning=${gateDecision.reasoning}")

                if (cleanResponse.isNotBlank()) {
                    // Already handled by Screen Share or JARVIS step control above
                } else if (gateDecision.category == com.example.agent.IntentCategory.STOP || gateDecision.category == com.example.agent.IntentCategory.CANCEL) {
                    com.example.agent.TaskStateMachine.update(
                        phase = com.example.agent.TaskPhase.INTERRUPTED,
                        lastAction = "STOP",
                        actionResult = "User stopped automation"
                    )
                    com.example.agent.AutomationEventLogger.task("Automation halted by user request.")
                    emergencyStop("User requested stop")
                    cleanResponse = "Stopped, sir."
                } else if (gateDecision.category == com.example.agent.IntentCategory.SLEEP) {
                    com.example.agent.TaskStateMachine.update(
                        phase = com.example.agent.TaskPhase.SLEEP,
                        lastAction = "SLEEP",
                        actionResult = "Entering standby mode"
                    )
                    com.example.agent.AutomationEventLogger.task("Entering standby mode.")
                    val app = getApplication<Application>()
                    com.example.utils.AppPreferences.setKavyaState(app, "SLEEP")
                    cleanResponse = "Entering standby mode. Send a message whenever you need me."
                } else if (gateDecision.category == com.example.agent.IntentCategory.SCHEDULE) {
                    cleanResponse = "Autonomous scheduled background automation is disabled under AI-only explicit command policy. Type a command whenever you want the selected AI to perform an action."
                } else if (gateDecision.category == com.example.agent.IntentCategory.MEMORY_SAVE) {
                    val skill = com.example.skills.SkillsRegistry.findSkillForIntent(gateDecision)
                    val res = skill?.execute(gateDecision, getApplication())
                    cleanResponse = res?.outputMessage ?: "Memory saved."
                } else if (gateDecision.category == com.example.agent.IntentCategory.MEMORY_RECALL) {
                    val pastSnippets = sessionSearchEngine.searchPastConversations(prompt)
                    val storedMems = memoryEngine.retrieveRelevantMemories(prompt)
                    if (pastSnippets.isNotEmpty()) {
                        cleanResponse = "Pichli baat-cheet ke anusaar:\n" + pastSnippets.take(2).joinToString("\n") { "• ${it.formattedDate}: ${it.snippet}" }
                    } else if (storedMems.isNotEmpty()) {
                        cleanResponse = "Aapki saved preference: " + storedMems.first().content
                    }
                }

                // 0b. Single Authoritative Command & Orchestration Pipeline
                var isFastChat = false
                var apiContextStr = ""
                var isJarvisScreenExplain = false
                if (cleanResponse.isBlank()) {
                    val dispatch = commandPipeline.dispatchTurn(
                        prompt = prompt,
                        chatId = chatId,
                        recursionDepth = recursionDepth,
                        gateDecision = gateDecision,
                        isConversationalTurn = isConversationalTurn,
                        isVisualInteraction = isVisualInteractionIntent(prompt),
                        onAgentStatus = { status -> _agentActionStatus.value = status },
                        onLiveCaptionStatus = { status ->
                            _latestKavyaCaption.value = status
                            _messages.value = _messages.value.map { msg ->
                                if (msg.id == loadingMsgId) msg.copy(text = status, isLoading = true) else msg
                            }
                        },
                        onRequestConfirmation = { req -> requestUserConfirmation(req) }
                    )
                    isFastChat = dispatch.isFastChat
                    apiContextStr = dispatch.apiContextStr
                    isJarvisScreenExplain = dispatch.isJarvisScreenExplain
                    if (dispatch.handled) {
                        cleanResponse = dispatch.directResponse
                        if (dispatch.actionType != null) aType = dispatch.actionType
                        if (dispatch.actionParam != null) aParam = dispatch.actionParam
                        if (dispatch.recordCommandHistory) {
                            val historyItem = CommandHistoryItem(
                                command = prompt.take(80),
                                result = cleanResponse,
                                timestamp = System.currentTimeMillis()
                            )
                            _commandHistory.value = listOf(historyItem) + _commandHistory.value
                        }
                    }
                }

                // 5. Fallback to Gemini AI streaming with semantic memory retrieval
                if (cleanResponse.isBlank()) {
                    val historyEntities = _messages.value
                        .filter { !it.isLoading && !it.isError && it.id != (userMsgEntity?.id ?: "") && it.id != loadingMsgId }
                        .map { MessageEntity(it.id, chatId, it.text, it.isUser, 0) }
                    
                    val screenContext = if (!isFastChat) screenInspector.getScreenContextString() else ""
                    val liveScreenFrame = if (_isScreenSharing.value || com.example.services.ScreenShareManager.isScreenSharingActive || isJarvisScreenExplain) {
                        com.example.visual.VisionPipeline.getCompressedJpegFrame() ?: lastAnalyzedImageBytes
                    } else {
                        lastAnalyzedImageBytes
                    }
                    
                    // Retrieve only top relevant memories (semantic & keyword scored)
                    val relevantMemories = if (!isFastChat) memoryEngine.retrieveRelevantMemories(prompt, contextEngine.activeTargetAppName) else emptyList()
                    var memoryBlock = relevantMemories.joinToString("\n") { "[${it.category} - ${it.key}]: ${it.content}" }
                    if (!isFastChat) {
                        val kucpToolsBlock = com.example.kucp.KucpOrchestrationBridge.buildContextualToolsPromptBlock(
                            context = getApplication(),
                            userPrompt = prompt
                        )
                        if (kucpToolsBlock.isNotBlank()) {
                            memoryBlock += "\n$kucpToolsBlock"
                        }
                    }
                    if (apiContextStr.isNotBlank()) {
                        memoryBlock += "\n\nEXTERNAL API DATA:\nThe user requested data that was just fetched from a live public API. Summarize the following API JSON data naturally and conversationally in a short sentence or two, as if you just looked it up:\n$apiContextStr"
                    }
                    
                    var fullResponse = ""
                    var streamErrorChunk = ""
                    val cleanResponseBuilder = StringBuilder()

                    try {
                        aiClient.streamChat(
                            prompt = prompt, 
                            history = historyEntities, 
                            screenContext = screenContext, 
                            memoryContext = memoryBlock,
                            isProactiveMode = false,
                            imageBytes = liveScreenFrame
                        ).collect { chunk ->
                            if (chunk.startsWith("Error:")) {
                                streamErrorChunk = chunk
                            } else {
                                fullResponse += chunk
                                val cleanChunk = cleanAssistantResponseText(chunk)
                                if (cleanChunk.isNotBlank()) {
                                    cleanResponseBuilder.append(cleanChunk)
                                }
                                val liveText = cleanResponseBuilder.toString().trim()
                                if (liveText.isNotBlank()) {
                                    _assistantState.value = AssistantActivityState.RESPONDING
                                    com.example.state.KavyaStateManager.updateAssistantState(AssistantActivityState.RESPONDING)
                                    _latestKavyaCaption.value = liveText
                                    _messages.value = _messages.value.map { msg ->
                                        if (msg.id == loadingMsgId) {
                                            msg.copy(text = liveText, isLoading = false)
                                        } else msg
                                    }
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        val classified = com.example.ai.AiErrorClassifier.classifyThrowable(e)
                        streamErrorChunk = classified.toErrorPrefixString()
                        Log.w(TAG, "Streaming chat failed: ${classified.redactedLogSummary}")
                    }

                    // If streaming failed or was empty, fallback to non-streaming chat only if not a non-retryable auth/key/quota failure
                    val lastCat = com.example.ai.AiErrorClassifier.lastClassifiedError?.category
                    val isNonRetryableAuthOrQuota = lastCat in listOf(
                        com.example.ai.AiErrorCategory.MISSING_API_KEY,
                        com.example.ai.AiErrorCategory.INVALID_API_KEY,
                        com.example.ai.AiErrorCategory.AUTHENTICATION_FAILURE,
                        com.example.ai.AiErrorCategory.QUOTA_EXHAUSTED
                    )

                    if ((fullResponse.isBlank() || cleanResponseBuilder.isBlank()) && !isNonRetryableAuthOrQuota) {
                        try {
                            val chatResult = aiClient.chat(
                                prompt = prompt,
                                history = historyEntities,
                                screenContext = screenContext,
                                memoryContext = memoryBlock,
                                isProactiveMode = false,
                                imageBytes = liveScreenFrame
                            )
                            if (chatResult.startsWith("Error:")) {
                                streamErrorChunk = chatResult
                            } else {
                                fullResponse = chatResult
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            val classified = com.example.ai.AiErrorClassifier.classifyThrowable(e)
                            streamErrorChunk = classified.toErrorPrefixString()
                            Log.w(TAG, "Non-streaming chat fallback failed: ${classified.redactedLogSummary}")
                        }
                    }

                    // If blank, surface the exact classified AI error — NEVER invent local plans or silent offline fallbacks
                    if (fullResponse.isBlank()) {
                        fullResponse = if (streamErrorChunk.isNotBlank()) {
                            streamErrorChunk
                        } else {
                            com.example.ai.AiErrorClassifier.lastClassifiedError?.toErrorPrefixString()
                                ?: com.example.ai.AiClassifiedError(com.example.ai.AiErrorCategory.SERVICE_UNAVAILABLE).toErrorPrefixString()
                        }
                    }

                    // KUCP Dynamic Tool Execution Hook (never modifies SystemPrompt)
                    val kucpCall = com.example.kucp.KucpOrchestrationBridge.extractToolCall(fullResponse)
                    if (kucpCall != null && recursionDepth < 2) {
                        _agentActionStatus.value = "Running integration tool: ${kucpCall.toolIdOrName}..."
                        val kucpResult = com.example.kucp.KucpOrchestrationBridge.invokeFromAi(
                            context = getApplication(),
                            parsedCall = kucpCall,
                            onConfirmSensitiveTool = { tool, call ->
                                requestKucpToolConfirmation(
                                    toolName = tool.name,
                                    riskLabel = tool.riskLevel.label,
                                    argsSummary = call.arguments.entries.joinToString { "${it.key}=${it.value.take(40)}" }
                                )
                            }
                        )
                        _agentActionStatus.value = null
                        aType = "KUCP_TOOL"
                        aParam = kucpCall.toolIdOrName
                        val toolPayload = kucpResult.isolatedDataForLlm.ifBlank { kucpResult.outputData }
                        val toolFeedback = if (kucpResult.success) {
                            "KUCP_TOOL_RESULT (${kucpResult.toolId}):\n$toolPayload"
                        } else {
                            "KUCP_TOOL_ERROR (${kucpResult.errorCode}): ${kucpResult.errorMessage}"
                        }
                        val synthesisPrompt = "Summarize the integration result concisely and honestly for the user based on their request: \"$prompt\""
                        val synthesized = try {
                            aiClient.chat(
                                prompt = synthesisPrompt,
                                history = historyEntities,
                                screenContext = screenContext,
                                memoryContext = toolFeedback,
                                isProactiveMode = false,
                                imageBytes = null
                            )
                        } catch (e: Exception) {
                            if (kucpResult.success) toolPayload else "Integration tool error: ${kucpResult.errorMessage}"
                        }
                        if (synthesized.isNotBlank() && !synthesized.startsWith("Error:")) {
                            fullResponse = synthesized
                        } else if (!kucpResult.success) {
                            fullResponse = "Integration '${kucpCall.toolIdOrName}' could not complete: ${kucpResult.errorMessage}"
                        }
                    }

                    val extractedClean = cleanAssistantResponseText(fullResponse)
                    cleanResponse = if (extractedClean.isNotBlank()) extractedClean else cleanResponseBuilder.toString().ifBlank { fullResponse }
                    if (isJarvisScreenExplain && cleanResponse.isNotBlank() && !cleanResponse.startsWith("Error:")) {
                        val bulletLines = cleanResponse.lines()
                            .map { it.trim().trimStart('•', '-', '*') }
                            .filter { it.length > 8 }
                            .take(3)
                        com.example.visual.JarvisGuidanceEngine.publishExplanation(
                            title = "Screen Visual Analysis",
                            summary = cleanResponse.take(180),
                            bulletPoints = bulletLines.ifEmpty { listOf("Real-time screen & vision analysis complete") },
                            details = cleanResponse,
                            confidence = 0.95f
                        )
                    }
                }
                
                cleanResponse = checkAndFilterRepetition(cleanResponse)
                memoryEngine.autoLearnTaskProgress(prompt, cleanResponse)
                
                val isErrorResponse = com.example.ai.AiErrorClassifier.isErrorText(cleanResponse) ||
                    cleanResponse.startsWith("Unable to connect") ||
                    cleanResponse.startsWith("Gemini API Key is not configured")
                com.example.state.KavyaStateManager.setGeminiState(if (isErrorResponse) "ERROR" else "SUCCESS")
                
                val modelMsgEntity = MessageEntity(
                    id = loadingMsgId,
                    chatId = chatId,
                    text = cleanResponse,
                    isUser = false,
                    timestamp = System.currentTimeMillis()
                )
                chatDao.insertMessage(modelMsgEntity)
                
                _messages.value = _messages.value.map { 
                    if (it.id == loadingMsgId) {
                        it.copy(
                            text = cleanResponse,
                            isLoading = false,
                            isError = isErrorResponse,
                            actionType = aType,
                            actionParam = aParam,
                            isAmbiguous = isAmbiguous,
                            candidateApps = candidateApps,
                            diagnostic = launchDiagnostic
                        )
                    } else it 
                }

                if (cleanResponse.isNotBlank()) {
                    _latestKavyaCaption.value = cleanResponse
                }
                
                if (shouldRecurse && recursionDepth < 5) {
                    processAgentLoop(chatId, null, "Action executed successfully. Inspect the new screen and decide the next step.", recursionDepth + 1)
                }
                
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                val classified = com.example.ai.AiErrorClassifier.classifyThrowable(e)
                val safeError = classified.userFacingText
                Log.w(TAG, "Agent turn failed: ${classified.redactedLogSummary}")
                _messages.value = _messages.value.map {
                    if (it.id == loadingMsgId) it.copy(text = safeError, isLoading = false, isError = true) else it
                }
                _latestKavyaCaption.value = safeError
                com.example.state.KavyaStateManager.setGeminiState("ERROR")
            } finally {
                if (!shouldRecurse || recursionDepth >= 5) {
                    commandPipeline.markIdle()
                    _isProcessing.value = false
                    _agentActionStatus.value = null
                    _assistantState.value = AssistantActivityState.IDLE
                    com.example.state.KavyaStateManager.updateAssistantState(AssistantActivityState.IDLE)
                    proactiveController.onKavyaTurnFinished(cleanResponse)
                    val next = queuedPrompt
                    queuedPrompt = null
                    if (!next.isNullOrBlank()) {
                        viewModelScope.launch { sendMessage(next) }
                    }
                }
            }
        }
    }
    
    fun deleteCurrentChat() {
        val chatId = _currentChatId.value ?: return
        viewModelScope.launch {
            chatDao.deleteMessagesForChat(chatId)
            chatDao.deleteChatById(chatId)
            startNewChat()
        }
    }
    
    fun deleteChat(chatId: String) {
        viewModelScope.launch {
            chatDao.deleteMessagesForChat(chatId)
            chatDao.deleteChatById(chatId)
            if (_currentChatId.value == chatId) {
                startNewChat()
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        commandPipeline.cancelAllActiveWork()
        proactiveController.shutdown()
        memoryEngine.shutdown()
        commandRouter.shutdown()
    }
}
