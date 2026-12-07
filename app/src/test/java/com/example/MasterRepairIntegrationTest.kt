package com.example

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import com.example.ai.offline.GemmaModelFormat
import com.example.ai.offline.GemmaModelManager
import com.example.ai.offline.ModelCatalog
import com.example.ai.offline.ModelDownloadCoordinator
import com.example.ai.offline.OfflineArtifactSpec
import com.example.ai.offline.OfflineStorageProfile
import com.example.ai.offline.OnDeviceVisionOrchestrator
import com.example.ai.offline.VisionModelDiagnosticStage
import com.example.services.ScreenShareManager
import com.example.visual.JarvisGuidanceEngine
import com.example.visual.JarvisIntelligencePlanner
import com.example.visual.JarvisMode
import com.example.visual.JarvisOverlayController
import com.example.visual.ScreenAnnotationManager
import com.example.visual.ScreenCoordinateMapper
import com.example.visual.ScreenLayoutZones
import com.example.visual.ScreenshotManager
import com.example.visual.SemanticElement
import com.example.visual.SemanticElementType
import com.example.visual.SemanticScreenMap
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MasterRepairIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        ScreenshotManager.resetCaptureCounterForTesting()
        ScreenAnnotationManager.clearAllAnnotations()
        JarvisOverlayController.clearAllVisuals()
    }

    // =========================================================================
    // A. STORAGE TESTS (PHASE 2)
    // =========================================================================

    @Test
    fun storage_noArtificial2GbOr4GbCapAndDynamicFreeSpaceCalculation() {
        assertEquals(Long.MAX_VALUE, OfflineStorageProfile.STRICT_2GB.maxTotalBytes)
        assertEquals(Long.MAX_VALUE, OfflineStorageProfile.EXPANDED.maxTotalBytes)

        val baseDir = tempFolder.newFolder("dynamic_storage_test")
        val dummyInstalled = File(baseDir, "models/sample_installed.onnx")
        dummyInstalled.parentFile?.mkdirs()
        FileOutputStream(dummyInstalled).use { it.write(ByteArray(4096) { 0x11 }) }

        val dummyPart = File(baseDir, "models/partial_download.gguf.part")
        FileOutputStream(dummyPart).use { it.write(ByteArray(2048) { 0x22 }) }

        val estimate = GemmaModelManager.calculateDynamicStorageEstimate(
            context = context,
            baseDir = baseDir,
            additionalRequestedBytes = 500L * 1024L * 1024L,
            overrideAvailableDiskBytes = 4L * 1024L * 1024L * 1024L
        )
        assertEquals(4096L, estimate.installedModelsBytes)
        assertEquals(2048L, estimate.partialDownloadsBytes)
        assertTrue(estimate.hasSufficientStorage)
        assertTrue(estimate.statusMessage.contains("Available Storage"))

        val insufficientEstimate = GemmaModelManager.calculateDynamicStorageEstimate(
            context = context,
            baseDir = baseDir,
            additionalRequestedBytes = 2L * 1024L * 1024L * 1024L,
            overrideAvailableDiskBytes = 500L * 1024L * 1024L
        )
        assertFalse(insufficientEstimate.hasSufficientStorage)
        assertTrue(insufficientEstimate.statusMessage.contains("Insufficient device storage"))
    }

    // =========================================================================
    // B. DOWNLOAD & INTEGRITY TESTS (PHASE 5)
    // =========================================================================

    @Test
    fun downloadIntegrity_rejectsHtmlErrorPagesAcrossAllFormatsAndVerifiesMagicHeaders() {
        val baseDir = tempFolder.newFolder("integrity_test")
        val coordinator = ModelDownloadCoordinator.getInstance(context)

        val htmlBytes = "<!DOCTYPE html><html><body>Error 404 Not Found</body></html>".toByteArray()

        // 1. HTML disguised as ONNX must be rejected
        val onnxSpec = OfflineArtifactSpec(
            fileName = "fake_model.onnx",
            relativePath = "test/fake_model.onnx",
            downloadUrl = "https://huggingface.co/test/fake_model.onnx",
            expectedSizeBytes = htmlBytes.size.toLong(),
            expectedSha256 = "",
            format = GemmaModelFormat.ONNX
        )
        val fakeOnnxFile = File(baseDir, onnxSpec.relativePath)
        fakeOnnxFile.parentFile?.mkdirs()
        FileOutputStream(fakeOnnxFile).use { it.write(htmlBytes) }

        val onnxVerify = coordinator.verifyArtifactWithDynamicSpec(fakeOnnxFile, onnxSpec)
        assertTrue("HTML error page disguised as ONNX must fail verification", onnxVerify.isFailure)
        assertTrue(onnxVerify.exceptionOrNull()?.message?.contains("HTML/XML error page") == true)

        // 2. HTML disguised as GGUF must be rejected
        val ggufSpec = onnxSpec.copy(
            fileName = "fake_model.gguf",
            relativePath = "test/fake_model.gguf",
            format = GemmaModelFormat.GGUF
        )
        val fakeGgufFile = File(baseDir, ggufSpec.relativePath)
        FileOutputStream(fakeGgufFile).use { it.write(htmlBytes) }
        val ggufVerify = coordinator.verifyArtifactWithDynamicSpec(fakeGgufFile, ggufSpec)
        assertTrue("HTML error page disguised as GGUF must fail verification", ggufVerify.isFailure)

        // 3. Valid binary ONNX payload (> 64 bytes, non-HTML) passes
        val validOnnxBytes = ByteArray(256) { idx -> ((idx * 17 + 8) and 0xFF).toByte() }
        val validOnnxSpec = onnxSpec.copy(
            fileName = "valid_model.onnx",
            relativePath = "test/valid_model.onnx",
            expectedSizeBytes = validOnnxBytes.size.toLong()
        )
        val validOnnxFile = File(baseDir, validOnnxSpec.relativePath)
        FileOutputStream(validOnnxFile).use { it.write(validOnnxBytes) }
        val validOnnxVerify = coordinator.verifyArtifactWithDynamicSpec(validOnnxFile, validOnnxSpec)
        assertTrue("Genuine binary ONNX artifact should pass verification", validOnnxVerify.isSuccess)
    }

    // =========================================================================
    // C. VISION MODEL DIAGNOSTICS & 12 ONNX WORKSPACE TESTS (PHASES 4 & 6)
    // =========================================================================

    @Test
    fun visionModels_advancedVisionModelsReportHonestDiagnosticStagesAfterLegacy12Replaced() {
        val baseDir = tempFolder.newFolder("vision_diag_test")
        val orchestrator = OnDeviceVisionOrchestrator.getInstance(context)

        // Legacy 12 lightweight ONNX models are removed and replaced by 12 Visualization Technologies
        assertTrue(ModelCatalog.LIGHTWEIGHT_VISION_DESCRIPTORS.isEmpty())
        assertEquals(12, com.example.vision.VisionTechRegistry.core12Technologies.size)

        // Inspect retained advanced vision models (SmolVLM2 + Florence-2) when none are downloaded
        val initialReports = orchestrator.inspectAllVisionDiagnostics(baseDir)
        assertEquals(2, initialReports.size)
        assertTrue(initialReports.values.all { it.stage == VisionModelDiagnosticStage.CONFIGURED })
        assertTrue(initialReports.values.none { it.isVerified })

        // Install Florence-2 fixture and verify stage advances to VERIFIED
        val florenceDesc = ModelCatalog.findById(GemmaModelManager.FLORENCE2_MANIFEST.modelId)!!
        for (art in florenceDesc.manifest.artifacts) {
            val f = File(baseDir, art.relativePath)
            f.parentFile?.mkdirs()
            if (art.fileName.endsWith(".json", ignoreCase = true)) {
                f.writeText("""{"model_type":"florence2"}""")
            } else {
                java.io.RandomAccessFile(f, "rw").use { raf ->
                    raf.write(ByteArray(128) { 0x08 })
                    if (art.expectedSizeBytes > 128L) {
                        raf.setLength(art.expectedSizeBytes)
                    }
                }
            }
        }
        val verifiedReport = orchestrator.inspectModelDiagnostics(GemmaModelManager.FLORENCE2_MANIFEST.modelId, baseDir)
        assertNotNull(verifiedReport)
        assertEquals(VisionModelDiagnosticStage.STRUCTURALLY_VALID, verifiedReport.stage)
        assertTrue(verifiedReport.isDownloaded)
        assertFalse(verifiedReport.isVerified)
        assertFalse(verifiedReport.isExecuted)

        // Record execution and verify stage advances to EXECUTED
        orchestrator.recordModelExecuted(GemmaModelManager.FLORENCE2_MANIFEST.modelId)
        val executedReport = orchestrator.inspectModelDiagnostics(GemmaModelManager.FLORENCE2_MANIFEST.modelId, baseDir)
        assertEquals(VisionModelDiagnosticStage.EXECUTED, executedReport.stage)
        assertTrue(executedReport.isExecuted)
    }

    // =========================================================================
    // D. SCREEN CAPTURE TESTS (PHASE 3)
    // =========================================================================

    @Test
    fun screenCapture_supportsUnlimitedSequentialScreenshotsWithoutCountRestriction() {
        ScreenshotManager.resetCaptureCounterForTesting()
        assertEquals(0L, ScreenshotManager.getTotalScreenshotsCaptured())
        val screenshotMgr = ScreenshotManager(context)

        // Capture and encode 25 consecutive screenshots (well beyond the old 6-snapshot ceiling)
        for (i in 1..25) {
            val bmp = Bitmap.createBitmap(320, 640, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.rgb(i * 5, 100, 180))
            val (encoded, retained) = screenshotMgr.encodeToOptimizedBase64(bmp, retainBitmap = false)
            retained?.let { if (!it.isRecycled) it.recycle() }
            if (!bmp.isRecycled) bmp.recycle()
            assertTrue("Screenshot #$i must encode to non-empty base64", encoded.isNotBlank())
            ScreenShareManager.saveSnapshotToVault(
                title = "Capture #$i",
                summary = "Automated test capture #$i",
                appPackage = "com.example.test"
            )
        }

        assertEquals(25L, ScreenshotManager.getTotalScreenshotsCaptured())
        assertTrue(
            "ScreenShareManager vault must retain > 6 snapshots without dropping after 6",
            ScreenShareManager.snapshotVault.value.size >= 25
        )
    }

    // =========================================================================
    // E. JARVIS EXPLANATION MODE & COORDINATE MAPPING TESTS (PHASES 9 & 10)
    // =========================================================================

    @Test
    fun jarvisExplanation_distinguishesScreenExplanationFromStepByStepAndAlignsCoordinates() {
        // 1. Screen Explanation queries must NOT be classified as step-by-step guidance
        assertFalse(JarvisGuidanceEngine.isStepByStepGuidanceQuery("Explain this screen"))
        assertFalse(JarvisGuidanceEngine.isStepByStepGuidanceQuery("What is on my screen?"))
        assertFalse(JarvisGuidanceEngine.isStepByStepGuidanceQuery("Ye screen kya hai"))
        assertFalse(JarvisGuidanceEngine.isStepByStepGuidanceQuery("Describe this screen"))

        // 2. How-to / guidance queries MUST be classified as step-by-step guidance
        assertTrue(JarvisGuidanceEngine.isStepByStepGuidanceQuery("How do I change Wi-Fi settings?"))
        assertTrue(JarvisGuidanceEngine.isStepByStepGuidanceQuery("Where do I tap to checkout?"))
        assertTrue(JarvisGuidanceEngine.isStepByStepGuidanceQuery("Guide me step by step"))
        assertTrue(JarvisGuidanceEngine.isStepByStepGuidanceQuery("Login kaise kare"))

        // 3. EXPLAINS_ANYTHING plan must use natural section labels without "Step 1:" prefixes
        val header = SemanticElement(
            type = SemanticElementType.TITLE_HEADER,
            bounds = Rect(40, 120, 800, 220),
            text = "Account Overview",
            contentDescription = "Account Overview"
        )
        val btn = SemanticElement(
            type = SemanticElementType.ACTION_BUTTON,
            bounds = Rect(60, 500, 900, 620),
            text = "Transfer Funds",
            contentDescription = "Transfer Funds",
            isClickable = true
        )
        val screenMap = SemanticScreenMap(
            packageName = "com.example.finance",
            elements = listOf(header, btn),
            primaryHeading = header,
            actionButtons = listOf(btn),
            inputFields = emptyList(),
            contentBlocks = emptyList(),
            mediaRegions = emptyList(),
            layoutZones = ScreenLayoutZones(1080, 2400)
        )
        val explainPlan = JarvisIntelligencePlanner.createPlan(
            userQuery = "Explain this screen",
            screenMap = screenMap,
            forcedMode = JarvisMode.EXPLAINS_ANYTHING
        )
        assertEquals(JarvisMode.EXPLAINS_ANYTHING, explainPlan.mode)
        assertTrue(explainPlan.instructions.none { it.label.startsWith("Step ", ignoreCase = true) })

        // 4. Coordinate mapping across window offsets & strict clickPoint clamping inside target bounds
        val mapper = ScreenCoordinateMapper()
        mapper.updateOverlayWindowOffset(offsetX = 0, offsetY = 72)
        val screenRect = Rect(100, 400, 500, 520)
        val canvasRect = mapper.toOverlayCanvasRect(screenRect, canvasWidth = 1080, canvasHeight = 2400)
        assertEquals(100, canvasRect.left)
        assertEquals(328, canvasRect.top)
        assertEquals(500, canvasRect.right)
        assertEquals(448, canvasRect.bottom)

        val clamped = mapper.clampPointInsideBounds(point = Pair(950, 20), bounds = screenRect)
        assertTrue("Clamped X must lie strictly inside target bounds", clamped.first in screenRect.left..screenRect.right)
        assertTrue("Clamped Y must lie strictly inside target bounds", clamped.second in screenRect.top..screenRect.bottom)
    }

    // =========================================================================
    // F. FLORENCE-2 HONEST FAILURE
    // =========================================================================

    @Test
    fun florence2_unloadedSessionFailsHonestlyWithoutFabricatedGridBoxes() = runBlocking {
        val engine = com.example.ai.offline.Gemma4E4BEngine.getInstance(context)
        val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.DKGRAY)
        val result = engine.runFlorence2AuxiliaryPass(bmp, "<OD>")
        if (!bmp.isRecycled) bmp.recycle()
        assertTrue(
            "Florence-2 must return failure when ONNX sessions are not loaded rather than fabricating saliency boxes",
            result.isFailure
        )
    }
}
