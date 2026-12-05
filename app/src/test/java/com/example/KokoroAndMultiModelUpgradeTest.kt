package com.example

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import com.example.agent.AnalyzedNode
import com.example.agent.FreshScreenState
import com.example.ai.offline.GemmaModelManager
import com.example.ai.offline.ModelCatalog
import com.example.ai.offline.ModelDownloadCoordinator
import com.example.ai.offline.ModelLifecycleState
import com.example.ai.offline.OfflineStorageProfile
import com.example.ai.offline.OnDeviceVisionOrchestrator
import com.example.ai.tts.VoiceEngine
import com.example.ai.tts.VoiceEngineManager
import com.example.visual.ExplanationStepController
import com.example.visual.GraphChartType
import com.example.visual.JarvisGuidanceEngine
import com.example.visual.JarvisIntelligencePlanner
import com.example.visual.JarvisMode
import com.example.visual.PreActionVerifier
import com.example.visual.ScreenAnnotationManager
import com.example.visual.ScreenAnnotationStep
import com.example.visual.ScreenLayoutZones
import com.example.visual.ScreenSharePresentationLevel
import com.example.visual.SemanticElement
import com.example.visual.SemanticElementType
import com.example.visual.SemanticScreenMap
import com.example.visual.VisualCardType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokoroAndMultiModelUpgradeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        GemmaModelManager.setStorageProfile(context, OfflineStorageProfile.STRICT_2GB)
        ScreenAnnotationManager.clearAllAnnotations()
    }

    // =========================================================================
    // 1. VOICE ENGINE BILINGUAL SEGMENTER & ZERO-DOWNLOAD ENGINE TESTS
    // =========================================================================

    @Test
    fun voiceEngineManager_segmentsBilingualHindiAndEnglishClausesCleanly() {
        val mixed = "नमस्ते! Kavya ready hai. Please open the Settings menu now."
        val segments = VoiceEngineManager.segmentBilingualText(mixed)
        assertTrue("Expected >= 2 bilingual segments", segments.size >= 2)
        assertTrue("Expected at least one Devanagari Hindi segment", segments.any { it.second })
        assertTrue("Expected at least one Latin/English segment", segments.any { !it.second })
    }

    @Test
    fun voiceEngineManager_switchesBetweenGeminiAndBuiltInOfflineSystemTts() {
        val voiceMgr = VoiceEngineManager.getInstance(context)
        voiceMgr.setActiveEngine(VoiceEngine.SYSTEM_TTS)
        assertEquals(VoiceEngine.SYSTEM_TTS, voiceMgr.getActiveEngine())
        assertTrue(voiceMgr.getActiveEngine().isOffline)

        voiceMgr.setActiveEngine(VoiceEngine.GEMINI_VOICE)
        assertEquals(VoiceEngine.GEMINI_VOICE, voiceMgr.getActiveEngine())
    }

    // =========================================================================
    // 2. MODEL CATALOG, LIFECYCLE & BATCH DOWNLOAD BUDGET TESTS
    // =========================================================================

    @Test
    fun modelCatalog_replacesLegacy12OnnxWith12VisualizationTechnologiesAndPreservesVoiceAndVlm() {
        assertTrue(ModelCatalog.LIGHTWEIGHT_VISION_DESCRIPTORS.isEmpty())
        assertEquals(12, com.example.vision.VisionTechRegistry.core12Technologies.size)
        assertEquals(8, ModelCatalog.EXCLUDED_MODELS.size)
        assertEquals(10, ModelLifecycleState.entries.size)

        val excludedIds = ModelCatalog.EXCLUDED_MODELS.map { it.modelId }
        assertTrue("apple/FastVLM-0.5B" in excludedIds)
        assertTrue("qualcomm/FastViT" in excludedIds)
        assertTrue("qualcomm/SqueezeNet-1_1" in excludedIds)

        // Ensure no old synthetic revision hashes appear in any remaining catalog descriptor (Voice + Advanced Vision)
        assertTrue(ModelCatalog.allDescriptors().isNotEmpty())
        for (desc in ModelCatalog.allDescriptors()) {
            assertFalse(desc.manifest.pinnedRevision.equals("e7a562f6f09e5a65b28eb82c7d7803fb627da05c", ignoreCase = true))
            for (art in desc.manifest.artifacts) {
                assertTrue(art.downloadUrl.startsWith("https://huggingface.co/"))
                if (art.expectedSha256.isNotBlank()) {
                    assertEquals(64, art.expectedSha256.length)
                }
            }
        }
    }

    @Test
    fun modelDownloadCoordinator_previewBatchBudgetEnforcesStorageAndHeadroom() {
        val prevAbis = Build.SUPPORTED_ABIS
        org.robolectric.util.ReflectionHelpers.setStaticField(
            Build::class.java,
            "SUPPORTED_ABIS",
            arrayOf("arm64-v8a", "armeabi-v7a")
        )
        try {
            val baseDir = tempFolder.newFolder("budget_check")
            val coordinator = ModelDownloadCoordinator.getInstance(context)
            val recommendedIds = ModelCatalog.getSpeechRecognitionDescriptors().map { it.manifest.modelId }

            val okPreview = coordinator.previewBatchBudget(
                modelIds = recommendedIds,
                baseDir = baseDir,
                availableDiskBytes = 2L * 1024L * 1024L * 1024L
            )
            assertTrue(okPreview.fitsBudget)

            // Rejects when disk space is smaller than pending + 128 MB headroom
            val lowDiskPreview = coordinator.previewBatchBudget(
                modelIds = recommendedIds,
                baseDir = baseDir,
                availableDiskBytes = 50L * 1024L * 1024L
            )
            assertFalse(lowDiskPreview.fitsBudget)
            assertTrue(lowDiskPreview.reason.contains("STORAGE_INSUFFICIENT"))

            // Allows Voice + Florence-2 + SmolVLM2 when real free disk space is sufficient (no artificial 2 GB/4 GB ceiling)
            val allModelIds = ModelCatalog.allDescriptors().map { it.manifest.modelId }
            val multiModelPreview = coordinator.previewBatchBudget(
                modelIds = allModelIds,
                baseDir = baseDir,
                availableDiskBytes = 12L * 1024L * 1024L * 1024L
            )
            assertTrue("All catalog models must be allowed when real device free disk space is sufficient", multiModelPreview.fitsBudget)
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(
                Build::class.java,
                "SUPPORTED_ABIS",
                prevAbis
            )
        }
    }

    // =========================================================================
    // 3. ON-DEVICE VISION ORCHESTRATOR NMS & JARVIS VISUAL PLANNER TESTS
    // =========================================================================

    @Test
    fun visionOrchestrator_nonMaxSuppressionFiltersOverlappingDetections() {
        val candidates = listOf(
            Triple(Rect(100, 100, 300, 300), 0.92f, "Button A"),
            Triple(Rect(110, 110, 305, 305), 0.78f, "Button A Dup"), // high IoU -> suppressed
            Triple(Rect(600, 800, 900, 950), 0.85f, "Search Bar")   // distinct -> kept
        )
        val kept = OnDeviceVisionOrchestrator.nonMaxSuppression(candidates, iouThreshold = 0.45f)
        assertEquals(2, kept.size)
        assertEquals("Button A", kept[0].third)
        assertEquals("Search Bar", kept[1].third)
    }

    @Test
    fun jarvisPlanner_preservesZeroChartMetricsAndSupportsPieAndFlowchartCards() {
        val button = SemanticElement(
            type = SemanticElementType.ACTION_BUTTON,
            bounds = Rect(80, 400, 500, 520),
            text = "Continue",
            contentDescription = "Continue Button",
            isClickable = true
        )
        val screenMap = SemanticScreenMap(
            packageName = "com.example.demo",
            elements = listOf(button),
            primaryHeading = null,
            actionButtons = listOf(button),
            inputFields = emptyList(),
            contentBlocks = emptyList(),
            mediaRegions = emptyList(),
            layoutZones = ScreenLayoutZones(1080, 2400)
        )

        // Pie chart preserves exact zero counts (0f, NEVER coerced to 1f!)
        val piePlan = JarvisIntelligencePlanner.createPlan(
            userQuery = "Show pie chart breakdown of this screen",
            screenMap = screenMap,
            forcedMode = JarvisMode.EXPLAINS_ANYTHING
        )
        val chartCard = piePlan.cards.find { it.type == VisualCardType.CANVAS_GRAPH }
        assertNotNull(chartCard)
        assertEquals(GraphChartType.PIE_CHART, chartCard!!.graphData!!.type)
        assertEquals(listOf(1f, 0f, 0f, 0f), chartCard.graphData!!.values)

        // Flowchart card creation
        val flowPlan = JarvisIntelligencePlanner.createPlan(
            userQuery = "Explain flowchart diagram of this screen workflow",
            screenMap = screenMap,
            forcedMode = JarvisMode.EXPLAINS_ANYTHING
        )
        val flowCard = flowPlan.cards.find { it.type == VisualCardType.FLOWCHART }
        assertNotNull(flowCard)
        assertTrue(flowCard!!.flowchartNodes.size >= 2)
        assertTrue(flowCard.flowchartEdges.isNotEmpty())
    }

    @Test
    fun jarvisGuidance_hindiHinglishLevelsAndVerifiedTransitionAdvanceOnlyOnChange() {
        assertEquals(ScreenSharePresentationLevel.BASIC, JarvisGuidanceEngine.inferExplanationLevelFromQuery("Aasan bhasha mein samjhao"))
        assertEquals(ScreenSharePresentationLevel.ADVANCED, JarvisGuidanceEngine.inferExplanationLevelFromQuery("Vistar aur technical detail mein batao"))
        assertEquals(ScreenSharePresentationLevel.STANDARD, JarvisGuidanceEngine.inferExplanationLevelFromQuery("Explain this screen"))

        val step1 = ScreenAnnotationStep(
            stepNumber = 1,
            totalSteps = 2,
            title = "Step 1",
            label = "Tap Input",
            spokenExplanation = "Tap the box",
            bounds = Rect(50, 200, 500, 300)
        )
        val step2 = ScreenAnnotationStep(
            stepNumber = 2,
            totalSteps = 2,
            title = "Step 2",
            label = "Tap Submit",
            spokenExplanation = "Tap Submit",
            bounds = Rect(50, 500, 500, 600)
        )
        ExplanationStepController.startSequence(listOf(step1, step2), autoAdvance = false)
        assertEquals(0, ExplanationStepController.currentStepIndex.value)

        val nodeA = AnalyzedNode(
            node = AccessibilityNodeInfo.obtain(),
            text = "Input",
            contentDescription = "Input",
            resourceId = "id/input",
            className = "android.widget.EditText",
            bounds = Rect(50, 200, 500, 300),
            isClickable = true,
            isEditable = true,
            isScrollable = false
        )
        val beforeScreen = FreshScreenState(
            root = null,
            foregroundPackage = "com.example.app",
            nodes = listOf(nodeA),
            visibleTexts = listOf("Input"),
            summaryString = "Before",
            isLoading = false,
            searchFields = emptyList(),
            searchButtons = emptyList(),
            organicContentResults = emptyList(),
            adNodes = emptyList()
        )

        // Same screen -> NOT verified -> step index stays 0
        val sameRes = JarvisGuidanceEngine.verifyStepTransitionAndAdvance(beforeScreen, beforeScreen)
        assertFalse(sameRes.transitionVerified)
        assertEquals(0, ExplanationStepController.currentStepIndex.value)

        // Genuinely transitioned screen -> verified -> step advances to 1
        val nodeB = nodeA.copy(text = "Confirmation", resourceId = "id/confirm", bounds = Rect(50, 500, 500, 600))
        val afterScreen = beforeScreen.copy(nodes = listOf(nodeB), visibleTexts = listOf("Confirmation"))
        val changedRes = JarvisGuidanceEngine.verifyStepTransitionAndAdvance(beforeScreen, afterScreen)
        assertTrue(changedRes.transitionVerified)
        assertEquals(1, ExplanationStepController.currentStepIndex.value)
    }
}
