package com.example.agent

import android.content.Context
import com.example.api.ApiExecutionResult
import com.example.api.ApiSystem
import com.example.memory.okf.OkfMemoryTools
import com.example.orchestrator.CeoAiOrchestrator
import com.example.orchestrator.PendingConfirmationRequest
import com.example.orchestrator.ScreenObservationCoordinator
import com.example.utils.CommandRouter
import com.example.vision.VisionTechRegistry
import com.example.vision.VisualizationArtifact
import com.example.vision.VisualizationEntrySource
import com.example.vision.VisualizationOrchestrator
import com.example.visual.JarvisGuidanceEngine
import com.example.visual.JarvisOrbState
import com.example.visual.JarvisOverlayController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

enum class PipelineStage(val label: String) {
    IDLE("Idle"),
    CLASSIFYING("Classifying intent"),
    VISION_STUDIO("Generating visualization"),
    DEVICE_AUTOMATION("Executing device task"),
    MEMORY_LOOKUP("Checking memory"),
    PUBLIC_API("Querying live API"),
    MULTI_AGENT("Running dynamic agents"),
    STREAMING_LLM("Streaming AI response")
}

/**
 * Result of routing a user prompt through the single authoritative [KavyaCommandPipeline].
 * Either returns a completed [directResponse] (handled by Vision Studio, CeoAiOrchestrator,
 * Memory, or UnifiedAgentOrchestrator) OR hands off enriched context (`apiContextStr`,
 * `isFastChat`, `isJarvisScreenExplain`) to the streaming LLM turn.
 */
data class PipelineDispatchResult(
    val handled: Boolean = false,
    val directResponse: String = "",
    val actionType: String? = null,
    val actionParam: String? = null,
    val recordCommandHistory: Boolean = false,
    val shouldSpeakDirectResponse: Boolean = false,
    val speakEnqueue: Boolean = false,
    val isFastChat: Boolean = false,
    val apiContextStr: String = "",
    val isJarvisScreenExplain: Boolean = false
)

/**
 * Single authoritative command-routing & orchestration pipeline for Kavya AI.
 *
 * Consolidates competing dispatch paths across:
 * - [VisualizationOrchestrator] (on-device 2D/3D charts & diagrams)
 * - [CeoAiOrchestrator] + [CommandRouter] (AI-authorized device automation)
 * - [MemoryEngine] + [OkfMemoryTools] (explicit memory save/recall/search)
 * - [ApiSystem] / [com.example.api.IntentRouter] (public API live data)
 * - [UnifiedAgentOrchestrator] (multi-agent research, connected KUCP services, schedules)
 * - [JarvisGuidanceEngine] (explicit screen explanation)
 */
class KavyaCommandPipeline(
    private val appContext: Context,
    private val commandRouter: CommandRouter,
    private val ceoOrchestrator: CeoAiOrchestrator,
    private val memoryEngine: MemoryEngine,
    private val okfTools: OkfMemoryTools,
    private val apiSystem: ApiSystem,
    private val androidAgent: AndroidAgent
) {
    companion object {
        private val FAST_CHAT_PHRASES = listOf(
            "hi", "hello", "hey", "how are you", "what's up", "good morning",
            "good night", "thanks", "thank you", "okay", "yes", "no",
            "what is your name", "who are you"
        )
    }

    private val _stage = MutableStateFlow(PipelineStage.IDLE)
    val stage: StateFlow<PipelineStage> = _stage.asStateFlow()

    fun isFastGreeting(prompt: String): Boolean {
        val lower = prompt.lowercase(Locale.ROOT).trim()
        return FAST_CHAT_PHRASES.any {
            lower == it || lower.startsWith("$it ") || lower.endsWith(" $it")
        }
    }

    suspend fun dispatchTurn(
        prompt: String,
        chatId: String,
        recursionDepth: Int,
        gateDecision: IntentGateDecision,
        isConversationalTurn: Boolean,
        isVisualInteraction: Boolean,
        onAgentStatus: (String?) -> Unit,
        onLiveCaptionStatus: (String) -> Unit,
        onRequestConfirmation: suspend (PendingConfirmationRequest) -> Boolean
    ): PipelineDispatchResult {
        _stage.value = PipelineStage.CLASSIFYING
        try {
            // 1. Unified Visualization & Rendering Tool Router
            val vizDecision = VisualizationOrchestrator.classifyVisualizationRequest(prompt)
            val isControlCategory = gateDecision.category in listOf(
                IntentCategory.STOP,
                IntentCategory.CANCEL,
                IntentCategory.SLEEP,
                IntentCategory.SCHEDULE,
                IntentCategory.MEMORY_SAVE,
                IntentCategory.MEMORY_RECALL
            )
            if (vizDecision.isVisualizationIntent && !isControlCategory) {
                _stage.value = PipelineStage.VISION_STUDIO
                val chosenSpec = VisionTechRegistry.getSpec(vizDecision.primaryTech)
                JarvisOverlayController.setOrbState(JarvisOrbState.WORKING)
                val latch = CompletableDeferred<VisualizationArtifact?>()
                VisualizationOrchestrator.generateVisualizationAsync(
                    context = appContext,
                    prompt = prompt,
                    preferredTechId = vizDecision.primaryTech,
                    source = VisualizationEntrySource.JARVIS_ORB
                ) { generated ->
                    latch.complete(generated)
                }
                val builtArtifact = withTimeoutOrNull(8500L) { latch.await() }
                val text = if (builtArtifact != null) {
                    JarvisOverlayController.setOrbState(JarvisOrbState.EXPLAINING)
                    "Created '${builtArtifact.title}' with ${chosenSpec.displayName}. ${builtArtifact.summaryText}\nOpen Hamburger Menu -> Vision (or tap the Hub icon on the Jarvis Orb) to inspect and export."
                } else {
                    "Preparing '${chosenSpec.displayName}' visualization in Vision Studio for your request."
                }
                return PipelineDispatchResult(
                    handled = true,
                    directResponse = text,
                    actionType = "VISION_STUDIO",
                    actionParam = vizDecision.primaryTech.wireId,
                    shouldSpeakDirectResponse = true,
                    speakEnqueue = false
                )
            }

            // 2. CEO AI Orchestrator Routing (AI = ONLY Brain, Accessibility = Restricted Executor)
            val classified = if (!isConversationalTurn) {
                UserCommandClassifier.classify(prompt, commandRouter.appResolver)
            } else {
                ClassifiedCommand(CommandCategory.CONVERSATION, rawPrompt = prompt)
            }

            val isDeviceAutomationRequest = !isConversationalTurn && (
                gateDecision.category == IntentCategory.ACTION ||
                    gateDecision.category == IntentCategory.MULTI_STEP_TASK ||
                    gateDecision.category == IntentCategory.UNKNOWN_OR_AMBIGUOUS ||
                    classified.isMultiStep ||
                    classified.category in listOf(
                        CommandCategory.OPEN_APP,
                        CommandCategory.SEARCH_IN_APP,
                        CommandCategory.INTERACT_IN_APP,
                        CommandCategory.PLAY_MEDIA,
                        CommandCategory.CALL,
                        CommandCategory.SEND_MESSAGE,
                        CommandCategory.SYSTEM_ACTION
                    ) ||
                    isVisualInteraction
                )

            if (isDeviceAutomationRequest) {
                _stage.value = PipelineStage.DEVICE_AUTOMATION
                val outcome = ceoOrchestrator.runTask(
                    userCommand = prompt,
                    requiresScreenVision = true,
                    onStatusUpdate = { status -> onAgentStatus(status) },
                    onRequestConfirmation = onRequestConfirmation
                )
                onAgentStatus(null)
                return PipelineDispatchResult(
                    handled = true,
                    directResponse = outcome.finalMessage,
                    actionType = if (outcome.success) "CEO_ORCHESTRATED" else outcome.failureCode,
                    actionParam = "steps=${outcome.stepsExecuted}, verified=${outcome.verifiedSteps}",
                    recordCommandHistory = true,
                    shouldSpeakDirectResponse = true,
                    speakEnqueue = false
                )
            }

            // 3. Fast Chat & Intent Routing Check
            val isFastChat = isFastGreeting(prompt)
            val intentMatch = if (!isFastChat) apiSystem.router.routeIntent(prompt) else null

            // 4. Memory Extraction / Recall / Explicit OKF Commands
            if (!isFastChat && intentMatch == null) {
                _stage.value = PipelineStage.MEMORY_LOOKUP
                val memoryExtraction = memoryEngine.processAndExtractMemory(prompt, sourceConversation = prompt)
                if (memoryExtraction.detected && memoryExtraction.confirmationText.isNotBlank()) {
                    return PipelineDispatchResult(
                        handled = true,
                        directResponse = memoryExtraction.confirmationText,
                        shouldSpeakDirectResponse = true,
                        speakEnqueue = true
                    )
                }

                val recallAnswer = memoryEngine.handleConversationalRecall(prompt)
                if (recallAnswer != null) {
                    return PipelineDispatchResult(
                        handled = true,
                        directResponse = recallAnswer,
                        shouldSpeakDirectResponse = true,
                        speakEnqueue = true
                    )
                }

                val memoryToolResponse = handleExplicitMemoryCommand(prompt)
                if (memoryToolResponse != null) {
                    return PipelineDispatchResult(
                        handled = true,
                        directResponse = memoryToolResponse,
                        shouldSpeakDirectResponse = true,
                        speakEnqueue = true
                    )
                }
            }

            // 5. Public API Enrichment (fed into LLM for natural synthesis)
            var apiContextStr = ""
            if (!isFastChat) {
                _stage.value = PipelineStage.PUBLIC_API
                val apiResult = apiSystem.processRequest(prompt)
                if (apiResult is ApiExecutionResult.Success) {
                    apiContextStr = "API_RESULT: " + apiResult.data
                }
            }

            // 6. Explicit Screen Explanation Trigger
            val lowerForScreen = prompt.lowercase(Locale.ROOT)
            val isExplicitScreenQuery = lowerForScreen.contains("screen") ||
                lowerForScreen.contains("what is this") ||
                lowerForScreen.contains("explain this") ||
                JarvisGuidanceEngine.isStepByStepGuidanceQuery(prompt)
            var isJarvisScreenExplain = false
            if (!isFastChat && isExplicitScreenQuery) {
                isJarvisScreenExplain = true
                val freshObs = ScreenObservationCoordinator.captureFreshObservation(appContext)
                if (freshObs != null) {
                    JarvisGuidanceEngine.explainActiveScreenAsync(appContext, prompt)
                }
            }

            // 7. Unified Dynamic Agent Orchestrator (parallel research, connected services, schedules)
            if (recursionDepth == 0 && !isFastChat) {
                val unifiedOrchestrator = UnifiedAgentOrchestrator.getInstance(appContext)
                val route = unifiedOrchestrator.classifyRequest(prompt)
                if (route != OrchestrationRoute.DIRECT_CHAT) {
                    _stage.value = PipelineStage.MULTI_AGENT
                    val runSummary = unifiedOrchestrator.orchestrateFromChat(
                        prompt = prompt,
                        chatId = chatId.hashCode().toLong(),
                        androidAgent = androidAgent,
                        forcedRoute = route,
                        onStatusUpdate = onLiveCaptionStatus
                    )
                    return PipelineDispatchResult(
                        handled = true,
                        directResponse = runSummary.finalSummary,
                        isFastChat = false,
                        apiContextStr = apiContextStr,
                        isJarvisScreenExplain = isJarvisScreenExplain
                    )
                }
            }

            // 8. Fall through to Direct Streaming LLM Chat
            _stage.value = PipelineStage.STREAMING_LLM
            return PipelineDispatchResult(
                handled = false,
                isFastChat = isFastChat,
                apiContextStr = apiContextStr,
                isJarvisScreenExplain = isJarvisScreenExplain
            )
        } finally {
            if (_stage.value != PipelineStage.STREAMING_LLM) {
                _stage.value = PipelineStage.IDLE
            }
        }
    }

    fun markIdle() {
        _stage.value = PipelineStage.IDLE
    }

    fun cancelAllActiveWork() {
        val unified = UnifiedAgentOrchestrator.getInstance(appContext)
        unified.activeRuns.value.forEach { unified.cancelTask(it.taskId) }
        _stage.value = PipelineStage.IDLE
    }

    private suspend fun handleExplicitMemoryCommand(prompt: String): String? {
        val lower = prompt.lowercase(Locale.ROOT).trim()
        if (lower.startsWith("memory search ") || lower.startsWith("search memory ")) {
            val q = prompt.substringAfter("memory ").substringAfter("search ").trim()
            return okfTools.memorySearch(q)
        }
        if (lower == "memory list" || lower == "list memory" || lower == "list memories") {
            return okfTools.memoryList()
        }
        return null
    }
}
