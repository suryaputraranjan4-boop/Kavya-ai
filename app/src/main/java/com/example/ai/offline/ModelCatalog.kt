package com.example.ai.offline

/**
 * Unified model lifecycle states across Lightweight Vision and Advanced Vision models.
 */
enum class ModelLifecycleState(val label: String) {
    NOT_INSTALLED("Not installed"),
    DOWNLOAD_QUEUED("Download queued"),
    DOWNLOADING("Downloading"),
    PAUSED("Paused"),
    RESUMING("Resuming"),
    VERIFYING("Verifying"),
    LOADING_RUNTIME("Loading runtime"),
    READY("Ready"),
    ERROR("Error"),
    UNSUPPORTED_DEVICE("Unsupported device")
}

/**
 * Explicit model integrity & verification progression so UI and diagnostics never conflate
 * "downloaded bytes exist" with "cryptographically SHA-256 verified" or "runtime executed".
 */
enum class ModelVerificationStage(val label: String) {
    NOT_DOWNLOADED("Not downloaded"),
    DOWNLOADED("Downloaded (unverified)"),
    STRUCTURALLY_VALID("Structurally valid"),
    CHECKSUM_VERIFIED("SHA-256 checksum verified"),
    LOADED("Runtime loaded"),
    EXECUTED("Inference verified")
}

enum class ModelCatalogGroup(val title: String) {
    LIGHTWEIGHT_VISION("Lightweight Vision"),
    ADVANCED_VISION("Advanced Vision")
}

enum class LightweightVisionCapability {
    UI_CLASSIFICATION,
    OBJECT_DETECTION,
    OCR_TEXT_DETECTION,
    OCR_TEXT_RECOGNITION,
    REGION_SEGMENTATION
}

data class ManagedModelDescriptor(
    val manifest: OfflineModelManifest,
    val displayName: String,
    val group: ModelCatalogGroup,
    val purposeSummary: String,
    val estimatedSizeBytes: Long,
    val minApiLevel: Int = 24,
    val requiredAbis: List<String> = emptyList(),
    val capability: LightweightVisionCapability? = null,
    val recommendedDefault: Boolean = false
)

/**
 * Authoritative catalog of verified Hugging Face open-weight models supported by this app.
 * Every SHA-256 included here is a verified LFS SHA-256 from Hugging Face; dynamically resolved
 * artifacts leave expectedSha256 blank until queried from Hugging Face `/api/models/.../tree/<rev>`
 * or `X-Linked-Etag` during download—zero synthetic or fabricated hashes.
 */
object ModelCatalog {

    /**
     * Legacy 12 lightweight ONNX vision model catalog has been removed and replaced by the
     * 12 Visualization Technologies catalog in [com.example.vision.VisionTechRegistry.core12Technologies]
     * managed by [com.example.vision.VisionTechnologyDownloadManager].
     */
    val LIGHTWEIGHT_VISION_DESCRIPTORS: List<ManagedModelDescriptor> = emptyList()

    val EXCLUDED_MODELS: List<ExcludedModelRecord> = listOf(
        GemmaModelManager.FASTVLM_EXCLUSION_RECORD,
        ExcludedModelRecord(
            modelId = "LFM3-VL-2B",
            excludedFromAndroidRuntime = true,
            technicalReasons = listOf(
                "No verified public ONNX or Android llama.cpp GGUF+mmproj release exists for LFM3-VL-2B on Hugging Face; requires Liquid/PyTorch runtime not bundled in Android ONNX Runtime."
            )
        ),
        ExcludedModelRecord(
            modelId = "ByteDance-Seed/UI-TARS-2B-SFT",
            excludedFromAndroidRuntime = true,
            technicalReasons = listOf(
                "Published primarily as PyTorch/Safetensors (~4.4 GB FP16) based on Qwen2-VL; requires >3.5 GB runtime RAM plus custom multimodal projector not natively supported by ONNX Runtime Mobile."
            )
        ),
        ExcludedModelRecord(
            modelId = "showlab/ShowUI-2B",
            excludedFromAndroidRuntime = true,
            technicalReasons = listOf(
                "Distributed as Qwen2-VL PyTorch/Safetensors weights without an official verified ONNX export or bundled Android multimodal GGUF projector."
            )
        ),
        ExcludedModelRecord(
            modelId = "VisionPsy-Nano-460M",
            excludedFromAndroidRuntime = true,
            technicalReasons = listOf(
                "No verified public Hugging Face repository or ONNX/GGUF artifact exists under this identifier; excluded to prevent broken downloads or dummy placeholders."
            )
        ),
        ExcludedModelRecord(
            modelId = "vikhyatk/moondream2",
            excludedFromAndroidRuntime = true,
            technicalReasons = listOf(
                "Moondream2-0.5B/2B uses custom Python/ONNX multi-stage SigLIP + Phi/custom decoder graphs requiring specialized tokenizer/KV-cache orchestration not compatible with single-graph lightweight vision runner; use SmolVLM2-2.2B (GGUF+mmproj) or Florence-2-base-ft (ONNX bundle) for advanced offline vision."
            )
        ),
        ExcludedModelRecord(
            modelId = "qualcomm/FastViT",
            excludedFromAndroidRuntime = true,
            technicalReasons = listOf(
                "Qualcomm AI Hub repository distributes compilation recipes/SDK exports rather than a direct standalone .onnx file on Hugging Face."
            )
        ),
        ExcludedModelRecord(
            modelId = "qualcomm/SqueezeNet-1_1",
            excludedFromAndroidRuntime = true,
            technicalReasons = listOf(
                "Qualcomm AI Hub repository distributes QNN/TFLite build recipes without a verified standalone .onnx artifact in Hugging Face tree."
            )
        )
    )

    fun getAdvancedVisionDescriptors(): List<ManagedModelDescriptor> = listOf(
        ManagedModelDescriptor(
            manifest = GemmaModelManager.SMOLVLM2_MANIFEST,
            displayName = "SmolVLM2 2.2B Agentic GUI (GGUF + mmproj)",
            group = ModelCatalogGroup.ADVANCED_VISION,
            purposeSummary = "Primary heavy offline multimodal GUI VLM (~1.97 GB total)",
            estimatedSizeBytes = GemmaModelManager.SMOLVLM2_MANIFEST.totalExpectedBytes,
            minApiLevel = 24,
            requiredAbis = listOf("arm64-v8a")
        ),
        ManagedModelDescriptor(
            manifest = GemmaModelManager.FLORENCE2_MANIFEST,
            displayName = "Florence-2-base-ft Q4F16 (ONNX Bundle)",
            group = ModelCatalogGroup.ADVANCED_VISION,
            purposeSummary = "Structured <OD>, <CAPTION>, and <OCR> ONNX vision bundle (~224 MB)",
            estimatedSizeBytes = 235_000_000L,
            minApiLevel = 24
        )
    )

    fun allDescriptors(): List<ManagedModelDescriptor> =
        LIGHTWEIGHT_VISION_DESCRIPTORS +
            getAdvancedVisionDescriptors()

    fun findById(modelId: String): ManagedModelDescriptor? =
        allDescriptors().firstOrNull { it.manifest.modelId == modelId }
}
