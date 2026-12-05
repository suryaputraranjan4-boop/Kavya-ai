package com.example.vision

import android.content.Context
import android.util.Log
import com.example.ai.OfflinePrivacyGuard
import com.example.ai.offline.UnifiedDownloadEngine
import com.example.ai.offline.UnifiedDownloadRequest
import com.example.ai.offline.UnifiedDownloadResult
import com.example.utils.AppPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Distinct, honest lifecycle stages separating downloaded, installed, configured,
 * and end-to-end verified functional states.
 */
enum class TechnologyInstallStage(val label: String) {
    NOT_DOWNLOADED("Not Downloaded"),
    QUEUED("Queued"),
    RESOLVING_REGISTRY("Checking Registry"),
    DOWNLOADING("Downloading"),
    PAUSED("Paused"),
    VERIFYING("Verifying Integrity"),
    DOWNLOADED("Downloaded"),
    INSTALLED("Installed"),
    CONFIGURED("Configured"),
    FUNCTIONAL("Functional"),
    ERROR("Error");

    val isActiveTransfer: Boolean
        get() = this == QUEUED || this == RESOLVING_REGISTRY || this == DOWNLOADING || this == VERIFYING
}

data class TechnologyDownloadState(
    val techId: VisionTechId,
    val stage: TechnologyInstallStage = TechnologyInstallStage.NOT_DOWNLOADED,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val resolvedVersion: String = "",
    val resolvedLicense: String = "",
    val packageSizeBytes: Long = 0L,
    val installedSizeBytes: Long = 0L,
    val integrityAlgorithm: String = "",
    val integrityVerified: Boolean = false,
    val bundledRuntimeAvailable: Boolean = false,
    val runtimeVerified: Boolean = false,
    val workerConfigured: Boolean = false,
    val workerReachable: Boolean = false,
    val extractedFilesCount: Int = 0,
    val licenseNoticePath: String? = null,
    val statusMessage: String = "",
    val errorMessage: String? = null,
    val lastUpdatedMs: Long = System.currentTimeMillis()
) {
    val progressFraction: Float
        get() = when {
            stage == TechnologyInstallStage.INSTALLED ||
                stage == TechnologyInstallStage.DOWNLOADED ||
                stage == TechnologyInstallStage.FUNCTIONAL -> 1f
            totalBytes > 0L -> (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }

    val progressPercent: Int
        get() = (progressFraction * 100f).toInt().coerceIn(0, 100)

    val hasDownloadedAssets: Boolean
        get() = installedSizeBytes > 0L || extractedFilesCount > 0 ||
            stage == TechnologyInstallStage.DOWNLOADED ||
            stage == TechnologyInstallStage.INSTALLED ||
            (stage == TechnologyInstallStage.FUNCTIONAL && installedSizeBytes > 0L)
}

data class TechnologyStorageSummary(
    val availableDeviceBytes: Long = 0L,
    val downloadedLibraryBytes: Long = 0L,
    val installedCount: Int = 0,
    val functionalCount: Int = 0,
    val activeDownloadsCount: Int = 0,
    val hasSufficientHeadroom: Boolean = true
)

/**
 * Centralized, real In-App Download & Integration Manager for the 12 Visualization Technologies.
 *
 * - Downloads real packages from official registries (registry.npmjs.org, pypi.org, huggingface.co/stabilityai/TripoSR).
 * - Never simulates downloads or displays fabricated progress.
 * - Supports individual downloads, Download All for supported WebView libraries, HTTP Range pause/resume,
 *   cancel/retry, duplicate-download prevention, StatFs storage checks, cryptographic integrity verification
 *   (SHA-512 / SHA-256 / SHA-1), selective extraction with license preservation, and safe removal.
 * - Never marks a technology FUNCTIONAL solely because files exist on disk; requires genuine runtime/worker verification.
 */
class VisionTechnologyDownloadManager private constructor(private val appContext: Context) {

    companion object {
        private const val TAG = "VisionTechDownloader"
        private const val MIN_FREE_STORAGE_HEADROOM_BYTES = 100L * 1024L * 1024L // 100 MB safety headroom
        private const val INSTALL_RECORD_FILE = "install_record.json"
        private const val LICENSE_NOTICE_FILE = "LICENSE_NOTICE.txt"
        private const val PREF_RUNTIME_VERIFIED = "kavya_vision_tech_runtime_verified"

        @Volatile
        private var instance: VisionTechnologyDownloadManager? = null

        fun getInstance(context: Context): VisionTechnologyDownloadManager {
            val appCtx = context.applicationContext
            val existing = instance
            if (existing != null && existing.appContext === appCtx) return existing
            return synchronized(this) {
                val current = instance
                if (current != null && current.appContext === appCtx) {
                    current
                } else {
                    VisionTechnologyDownloadManager(appCtx).also {
                        instance = it
                    }
                }
            }
        }
    }

    private val scopeJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + scopeJob)
    private val unifiedEngine: UnifiedDownloadEngine by lazy { UnifiedDownloadEngine.getInstance(appContext) }
    private val queueLock = Any()
    private val downloadQueue = ArrayDeque<VisionTechId>()
    private val activeJobs = ConcurrentHashMap<VisionTechId, Job>()
    private val pausedByUser = ConcurrentHashMap<VisionTechId, Boolean>()
    private val cancelledByUser = ConcurrentHashMap<VisionTechId, Boolean>()

    private val _states = MutableStateFlow<Map<VisionTechId, TechnologyDownloadState>>(emptyMap())
    val states: StateFlow<Map<VisionTechId, TechnologyDownloadState>> = _states.asStateFlow()

    private val _storageSummary = MutableStateFlow(TechnologyStorageSummary())
    val storageSummary: StateFlow<TechnologyStorageSummary> = _storageSummary.asStateFlow()

    init {
        refreshAllStates()
    }

    fun getTechnologyRootDir(techId: VisionTechId): File =
        File(VisionPackageManager.getCacheDirectory(appContext), techId.wireId).apply { mkdirs() }

    fun getAvailableDeviceBytes(): Long =
        unifiedEngine.availableStorageBytes(appContext.filesDir)

    fun hasSufficientStorageFor(requiredBytes: Long): Boolean =
        unifiedEngine.hasSufficientStorage(
            directory = appContext.filesDir,
            requiredBytes = requiredBytes.coerceAtLeast(1024L * 1024L),
            headroomBytes = MIN_FREE_STORAGE_HEADROOM_BYTES
        )

    fun shutdown() {
        synchronized(queueLock) {
            downloadQueue.clear()
            activeJobs.values.forEach { it.cancel(CancellationException("MANAGER_SHUTDOWN")) }
            activeJobs.clear()
        }
        scope.cancel()
    }

    fun refreshAllStates() {
        val pkgDiagnostics = VisionPackageManager.refreshAllDiagnostics(appContext, verifyShaHashes = false)
        val runtimePrefs = appContext.getSharedPreferences(PREF_RUNTIME_VERIFIED, Context.MODE_PRIVATE)
        val existing = _states.value
        val updated = LinkedHashMap<VisionTechId, TechnologyDownloadState>()

        for (spec in VisionTechRegistry.core12Technologies) {
            val prev = existing[spec.id]
            // Preserve active download states verbatim while transfer is running
            if (prev != null && activeJobs.containsKey(spec.id) && prev.stage.isActiveTransfer) {
                updated[spec.id] = prev
                continue
            }
            updated[spec.id] = inspectSingleTechnologyState(spec, pkgDiagnostics[spec.id], runtimePrefs, prev)
        }
        _states.value = updated
        recomputeStorageSummary(updated)
    }

    private fun inspectSingleTechnologyState(
        spec: VisionTechnologySpec,
        diag: VisionRuntimeDiagnostics?,
        runtimePrefs: android.content.SharedPreferences,
        prev: TechnologyDownloadState?
    ): TechnologyDownloadState {
        val techDir = File(VisionPackageManager.getCacheDirectory(appContext), spec.id.wireId)
        val recordFile = File(techDir, INSTALL_RECORD_FILE)
        val partFiles = techDir.listFiles()?.filter { it.isFile && it.name.endsWith(".part") }.orEmpty()
        val partialBytes = partFiles.sumOf { it.length() }

        val record = if (recordFile.isFile) {
            runCatching { JSONObject(recordFile.readText(Charsets.UTF_8)) }.getOrNull()
        } else {
            null
        }

        val installedBytes = if (techDir.isDirectory) {
            techDir.walkTopDown().filter { it.isFile && !it.name.endsWith(".part") }.sumOf { it.length() }
        } else {
            0L
        }
        val recordValid = record != null && record.optBoolean("integrityVerified", false)
        val resolvedVersion = record?.optString("version").orEmpty().ifBlank { prev?.resolvedVersion.orEmpty().ifBlank { spec.version } }
        val resolvedLicense = record?.optString("license").orEmpty().ifBlank { spec.licenseName }
        val extractedCount = record?.optInt("extractedFilesCount", 0) ?: 0
        val integrityAlgo = record?.optString("integrityAlgorithm", "").orEmpty()
        val licenseNoticePath = record?.optString("licenseNoticePath", "").orEmpty().ifBlank { null }
        val packageSize = record?.optLong("packageSizeBytes", 0L)?.takeIf { it > 0L }
            ?: diag?.verifiedBytes?.takeIf { it > 0L }
            ?: prev?.packageSizeBytes?.takeIf { it > 0L }
            ?: spec.estimatedPackageSizeBytes

        val bundledAvailable = diag?.bundledAssetPresent == true && diag.webGlAvailable
        val liveRuntimeVerified = runtimePrefs.getBoolean("verified_${spec.id.wireId}", false)

        if (spec.runtimeType == VisionRuntimeType.REMOTE_PYTHON_WORKER) {
            val configured = diag?.backendEndpointConfigured == true
            val reachable = diag?.backendReachable == true
            val stage = when {
                reachable -> TechnologyInstallStage.FUNCTIONAL
                configured -> TechnologyInstallStage.CONFIGURED
                recordValid -> TechnologyInstallStage.DOWNLOADED
                partialBytes > 0L -> TechnologyInstallStage.PAUSED
                else -> TechnologyInstallStage.NOT_DOWNLOADED
            }
            val msg = when (stage) {
                TechnologyInstallStage.FUNCTIONAL ->
                    if (recordValid) "Worker verified online & local artifacts verified (${formatSize(installedBytes)})."
                    else "Python worker verified online — ready for live execution."
                TechnologyInstallStage.CONFIGURED ->
                    "Worker URL configured — run Verify / Test Connection to confirm live readiness."
                TechnologyInstallStage.DOWNLOADED ->
                    "Official ${spec.displayName} package/weights verified locally (${formatSize(installedBytes)}). Configure Python worker URL to execute."
                TechnologyInstallStage.PAUSED ->
                    "Download paused (${formatSize(partialBytes)} retained). Tap Resume to continue."
                else -> spec.androidLimitationNote
            }
            return TechnologyDownloadState(
                techId = spec.id,
                stage = stage,
                downloadedBytes = if (recordValid) installedBytes else partialBytes,
                totalBytes = packageSize,
                resolvedVersion = resolvedVersion,
                resolvedLicense = resolvedLicense,
                packageSizeBytes = packageSize,
                installedSizeBytes = if (recordValid) installedBytes else 0L,
                integrityAlgorithm = integrityAlgo,
                integrityVerified = recordValid,
                bundledRuntimeAvailable = false,
                runtimeVerified = reachable,
                workerConfigured = configured,
                workerReachable = reachable,
                extractedFilesCount = extractedCount,
                licenseNoticePath = licenseNoticePath,
                statusMessage = msg,
                errorMessage = if (diag?.availabilityStatus == VisionAvailabilityStatus.BACKEND_UNREACHABLE) diag.statusDetail else null
            )
        }

        // WebView JS Library (10 technologies)
        val webGlOk = diag?.webGlAvailable != false
        val stage = when {
            spec.requiresWebGl && !webGlOk -> TechnologyInstallStage.ERROR
            recordValid && liveRuntimeVerified -> TechnologyInstallStage.FUNCTIONAL
            recordValid -> TechnologyInstallStage.INSTALLED
            partialBytes > 0L -> TechnologyInstallStage.PAUSED
            bundledAvailable && liveRuntimeVerified -> TechnologyInstallStage.FUNCTIONAL
            else -> TechnologyInstallStage.NOT_DOWNLOADED
        }
        val msg = when (stage) {
            TechnologyInstallStage.FUNCTIONAL ->
                if (recordValid) "Installed v$resolvedVersion ($integrityAlgo verified) & WebView runtime verified."
                else "WebView runtime verified (bundled offline); tap Download to install official npm package."
            TechnologyInstallStage.INSTALLED ->
                "Official npm '${spec.packageName}@$resolvedVersion' installed ($extractedCount files, $integrityAlgo verified). Tap Open/Use to run live verification."
            TechnologyInstallStage.PAUSED ->
                "Download paused (${formatSize(partialBytes)} retained). Tap Resume to continue."
            TechnologyInstallStage.ERROR ->
                "WebGL 2.0 is unavailable on this device."
            else ->
                if (bundledAvailable) "Base WebView bundle ready; tap Download to fetch official npm '${spec.packageName}' package & verify integrity."
                else "Not downloaded. Tap Download to install official npm '${spec.packageName}'."
        }

        return TechnologyDownloadState(
            techId = spec.id,
            stage = stage,
            downloadedBytes = if (recordValid) installedBytes else partialBytes,
            totalBytes = packageSize,
            resolvedVersion = resolvedVersion,
            resolvedLicense = resolvedLicense,
            packageSizeBytes = packageSize,
            installedSizeBytes = if (recordValid) installedBytes else 0L,
            integrityAlgorithm = integrityAlgo,
            integrityVerified = recordValid,
            bundledRuntimeAvailable = bundledAvailable,
            runtimeVerified = liveRuntimeVerified,
            workerConfigured = false,
            workerReachable = false,
            extractedFilesCount = extractedCount,
            licenseNoticePath = licenseNoticePath,
            statusMessage = msg,
            errorMessage = if (stage == TechnologyInstallStage.ERROR) "WEBGL_UNSUPPORTED" else null
        )
    }

    /**
     * Starts or resumes a real download for a single technology, preventing duplicate downloads.
     */
    fun startOrResumeDownload(techId: VisionTechId): Boolean {
        val spec = VisionTechRegistry.getSpec(techId)
        val offlineCheck = OfflinePrivacyGuard.checkModelDownloadAllowed(
            context = appContext,
            modelId = spec.id.wireId,
            url = spec.registryMetadataUrl
        )
        if (offlineCheck.isFailure) {
            val msg = offlineCheck.exceptionOrNull()?.message
                ?: "Strict Offline Mode is active; disable Strict Offline Mode to download ${spec.displayName}."
            updateState(techId) {
                it.copy(
                    stage = TechnologyInstallStage.ERROR,
                    errorMessage = msg,
                    statusMessage = msg
                )
            }
            return false
        }
        synchronized(queueLock) {
            if (activeJobs.containsKey(techId) || downloadQueue.contains(techId)) {
                return false
            }
            pausedByUser.remove(techId)
            cancelledByUser.remove(techId)
            val current = _states.value[techId]
            if (current != null && current.integrityVerified && current.installedSizeBytes > 0L &&
                current.stage != TechnologyInstallStage.ERROR
            ) {
                return false
            }
            downloadQueue.addLast(techId)
            updateState(techId) {
                it.copy(
                    stage = TechnologyInstallStage.QUEUED,
                    errorMessage = null,
                    statusMessage = "Queued official ${spec.displayName} download..."
                )
            }
        }
        pumpQueue()
        return true
    }

    /**
     * Queues all supported WebView JavaScript visualization libraries (10 packages)
     * that are not yet downloaded/active. TripoSR (~1.6 GB GPU weights) and Manim (Python wheel)
     * remain individually downloadable with explicit runtime notes.
     */
    fun downloadAllSupported(): Int {
        val offlineCheck = OfflinePrivacyGuard.checkModelDownloadAllowed(
            context = appContext,
            modelId = "vision_all_supported",
            url = "https://registry.npmjs.org"
        )
        if (offlineCheck.isFailure) {
            return 0
        }
        var queued = 0
        val webSupported = VisionTechRegistry.core12Technologies.filter {
            it.downloadKind == VisionDownloadKind.NPM_WEBVIEW_PACKAGE
        }
        synchronized(queueLock) {
            for (spec in webSupported) {
                val cur = _states.value[spec.id]
                val alreadyInstalled = cur?.integrityVerified == true && cur.installedSizeBytes > 0L
                val alreadyActive = activeJobs.containsKey(spec.id) || downloadQueue.contains(spec.id)
                if (!alreadyInstalled && !alreadyActive) {
                    pausedByUser.remove(spec.id)
                    cancelledByUser.remove(spec.id)
                    downloadQueue.addLast(spec.id)
                    updateState(spec.id) {
                        it.copy(
                            stage = TechnologyInstallStage.QUEUED,
                            errorMessage = null,
                            statusMessage = "Queued in Download All batch..."
                        )
                    }
                    queued++
                }
            }
        }
        if (queued > 0) pumpQueue()
        return queued
    }

    fun pauseDownload(techId: VisionTechId) {
        synchronized(queueLock) {
            downloadQueue.remove(techId)
            pausedByUser[techId] = true
            activeJobs.remove(techId)?.cancel(CancellationException("USER_PAUSED"))
        }
        val techDir = File(VisionPackageManager.getCacheDirectory(appContext), techId.wireId)
        val partialBytes = techDir.listFiles()?.filter { it.isFile && it.name.endsWith(".part") }?.sumOf { it.length() } ?: 0L
        updateState(techId) {
            it.copy(
                stage = TechnologyInstallStage.PAUSED,
                downloadedBytes = maxOf(partialBytes, it.downloadedBytes),
                errorMessage = null,
                statusMessage = "Paused (${formatSize(maxOf(partialBytes, it.downloadedBytes))} saved). Tap Resume to continue."
            )
        }
        pumpQueue()
    }

    fun cancelDownload(techId: VisionTechId) {
        synchronized(queueLock) {
            downloadQueue.remove(techId)
            pausedByUser.remove(techId)
            cancelledByUser[techId] = true
            activeJobs.remove(techId)?.cancel(CancellationException("USER_CANCELLED"))
        }
        val techDir = File(VisionPackageManager.getCacheDirectory(appContext), techId.wireId)
        techDir.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { unifiedEngine.cleanupPartFile(it) }
        unifiedEngine.clearTransferRecord("vision", techId.wireId)
        refreshAllStates()
        pumpQueue()
    }

    fun retryDownload(techId: VisionTechId) {
        pausedByUser.remove(techId)
        cancelledByUser.remove(techId)
        startOrResumeDownload(techId)
    }

    /**
     * Safely deletes downloaded package/weight artifacts for a single technology and resets state.
     */
    fun removeDownloadedAssets(techId: VisionTechId): Long {
        synchronized(queueLock) {
            downloadQueue.remove(techId)
            pausedByUser.remove(techId)
            activeJobs.remove(techId)?.cancel(CancellationException("USER_REMOVED"))
        }
        val techDir = File(VisionPackageManager.getCacheDirectory(appContext), techId.wireId)
        val freed = if (techDir.isDirectory) {
            techDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } else {
            0L
        }
        if (techDir.exists()) {
            techDir.deleteRecursively()
        }
        appContext.getSharedPreferences(PREF_RUNTIME_VERIFIED, Context.MODE_PRIVATE)
            .edit()
            .remove("verified_${techId.wireId}")
            .apply()
        refreshAllStates()
        return freed
    }

    /**
     * Called by VisionWebViewHost when an actual WebView engine emits EngineReady / RenderComplete / RenderError.
     */
    fun recordLiveWebViewVerification(techId: VisionTechId, verified: Boolean, detail: String = "") {
        appContext.getSharedPreferences(PREF_RUNTIME_VERIFIED, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("verified_${techId.wireId}", verified)
            .apply()
        refreshAllStates()
        if (detail.isNotBlank()) {
            updateState(techId) { st ->
                st.copy(
                    runtimeVerified = verified,
                    statusMessage = if (verified) detail else st.statusMessage,
                    errorMessage = if (!verified) detail else null
                )
            }
        }
    }

    /**
     * Verifies real integration health for a technology:
     * - For Python workers (TripoSR & Manim Community): executes live HTTP /health check against configured worker URL.
     * - For WebView JS technologies: verifies SHA-256 of bundled/cached assets + WebGL capability + engine registration.
     */
    suspend fun verifyTechnologyIntegration(techId: VisionTechId): TechnologyDownloadState = withContext(Dispatchers.IO) {
        val spec = VisionTechRegistry.getSpec(techId)
        if (spec.runtimeType == VisionRuntimeType.REMOTE_PYTHON_WORKER) {
            val workerStatus = TripoSrAndManimWorkers.testWorkerHealth(appContext, techId)
            refreshAllStates()
            val cur = _states.value[techId] ?: TechnologyDownloadState(techId = techId)
            val updated = cur.copy(
                workerReachable = workerStatus.isReachable,
                runtimeVerified = workerStatus.isReachable,
                statusMessage = workerStatus.detailMessage,
                errorMessage = if (workerStatus.isReachable) null else workerStatus.detailMessage
            )
            updateState(techId) { updated }
            return@withContext updated
        }

        val diagMap = VisionPackageManager.verifyAllAsync(appContext)
        val diag = diagMap[techId]
        val webGlOk = !spec.requiresWebGl || (diag?.webGlAvailable != false)
        val assetsOk = diag?.sha256Verified == true
        val rendererDeclared = verifyWebViewRendererRegistered(spec.id)
        val allVerified = webGlOk && assetsOk && rendererDeclared

        appContext.getSharedPreferences(PREF_RUNTIME_VERIFIED, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("verified_${techId.wireId}", allVerified)
            .apply()
        refreshAllStates()
        _states.value[techId] ?: TechnologyDownloadState(techId = techId)
    }

    internal fun verifyWebViewRendererRegistered(techId: VisionTechId): Boolean {
        val engineScripts = listOf(
            "vision/engines/spatial_3d.js",
            "vision/engines/diagrams.js",
            "vision/engines/charts_and_motion.js"
        )
        val needle = "'${techId.wireId}'"
        for (path in engineScripts) {
            val content = VisionPackageManager.openAssetOrFallback(appContext, path)?.use {
                it.bufferedReader(Charsets.UTF_8).readText()
            } ?: continue
            if (content.contains("registerRenderer($needle") || content.contains("registerRenderer(\"$needle\"")) {
                return true
            }
        }
        return false
    }

    private fun pumpQueue() {
        val nextId = synchronized(queueLock) {
            if (activeJobs.isNotEmpty()) return
            downloadQueue.removeFirstOrNull() ?: return
        }
        val job = scope.launch {
            try {
                executeDownloadPipeline(nextId)
            } finally {
                activeJobs.remove(nextId)
                pumpQueue()
            }
        }
        activeJobs[nextId] = job
    }

    private suspend fun executeDownloadPipeline(techId: VisionTechId) {
        val spec = VisionTechRegistry.getSpec(techId)
        updateState(techId) {
            it.copy(
                stage = TechnologyInstallStage.RESOLVING_REGISTRY,
                errorMessage = null,
                statusMessage = "Resolving official package from ${spec.registryMetadataUrl.substringAfter("https://").substringBefore("/")}..."
            )
        }

        try {
            val resolved = resolveOfficialPackage(spec)
                ?: throw IllegalStateException("Could not resolve official package metadata from ${spec.registryMetadataUrl}")

            val requiredBytes = maxOf(resolved.totalSizeBytes, spec.estimatedPackageSizeBytes)
            if (!hasSufficientStorageFor(requiredBytes)) {
                val needMb = (requiredBytes / (1024 * 1024)).coerceAtLeast(1)
                val freeMb = (getAvailableDeviceBytes() / (1024 * 1024))
                throw IllegalStateException("Insufficient device storage: need ~${needMb} MB + 100 MB headroom, only ${freeMb} MB free.")
            }

            val techDir = getTechnologyRootDir(techId)
            val downloadedFiles = mutableListOf<Pair<File, ResolvedRemoteArtifact>>()
            var cumulativeTotal = resolved.artifacts.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            var cumulativeDownloaded = 0L

            for (artifact in resolved.artifacts) {
                val targetFile = File(techDir, artifact.fileName)
                val partFile = File(techDir, "${artifact.fileName}.part")

                val authHeaders = buildMap {
                    if (artifact.downloadUrl.contains("huggingface.co", ignoreCase = true)) {
                        val hfToken = AppPreferences.getHuggingFaceApiKey(appContext).trim()
                        if (hfToken.isNotBlank() && !AppPreferences.isPlaceholderKey(hfToken)) {
                            put("Authorization", "Bearer $hfToken")
                        }
                    }
                }

                updateState(techId) {
                    it.copy(
                        stage = TechnologyInstallStage.DOWNLOADING,
                        resolvedVersion = resolved.version,
                        resolvedLicense = resolved.license,
                        totalBytes = maxOf(cumulativeTotal, cumulativeDownloaded + artifact.sizeBytes),
                        packageSizeBytes = if (cumulativeTotal > 0L) cumulativeTotal else it.packageSizeBytes,
                        statusMessage = "Downloading ${artifact.fileName}..."
                    )
                }

                val dlOutcome = unifiedEngine.downloadFile(
                    request = UnifiedDownloadRequest(
                        id = "${techId.wireId}:${artifact.fileName}",
                        namespace = "vision",
                        title = "${spec.displayName} (${artifact.fileName})",
                        url = artifact.downloadUrl,
                        destinationFile = targetFile,
                        partFile = partFile,
                        expectedSizeBytes = artifact.sizeBytes,
                        expectedSha256 = artifact.sha256Hex.takeIf { it.isNotBlank() },
                        expectedSri = artifact.sha512Sri.takeIf { it.isNotBlank() },
                        headers = authHeaders,
                        headroomBytes = MIN_FREE_STORAGE_HEADROOM_BYTES,
                        maxRetries = 3
                    ),
                    isPaused = { pausedByUser[techId] == true },
                    isCancelled = { cancelledByUser[techId] == true },
                    onProgress = { written, total, _ ->
                        val totalNow = cumulativeDownloaded + written
                        val batchTotal = maxOf(cumulativeTotal, cumulativeDownloaded + total, totalNow)
                        updateState(techId) {
                            it.copy(
                                stage = TechnologyInstallStage.DOWNLOADING,
                                downloadedBytes = totalNow,
                                totalBytes = batchTotal,
                                statusMessage = "Downloading ${artifact.fileName} (${formatSize(totalNow)} / ${formatSize(batchTotal)})"
                            )
                        }
                    },
                    onVerifying = {
                        updateState(techId) {
                            it.copy(
                                stage = TechnologyInstallStage.VERIFYING,
                                statusMessage = "Verifying cryptographic integrity of ${artifact.fileName}..."
                            )
                        }
                    }
                )

                when (dlOutcome) {
                    is UnifiedDownloadResult.Success -> {
                        // Also validate SHA-1 fallback if neither SHA-256 nor SHA-512 SRI was provided
                        if (artifact.sha256Hex.isBlank() && artifact.sha512Sri.isBlank() && artifact.sha1Hex.isNotBlank()) {
                            val (ok, algoOrError) = VisionPackageArchiveUtils.verifyArtifactIntegrity(targetFile, artifact)
                            if (!ok) {
                                targetFile.delete()
                                throw IllegalStateException(algoOrError)
                            }
                        }
                        cumulativeDownloaded += targetFile.length()
                        if (cumulativeTotal < cumulativeDownloaded) cumulativeTotal = cumulativeDownloaded
                        downloadedFiles.add(targetFile to artifact)
                    }
                    is UnifiedDownloadResult.Paused -> {
                        throw CancellationException("USER_PAUSED")
                    }
                    is UnifiedDownloadResult.Cancelled -> {
                        throw CancellationException("USER_CANCELLED")
                    }
                    is UnifiedDownloadResult.Failure -> {
                        throw IllegalStateException(dlOutcome.message)
                    }
                }
            }

            // Post-download installation / extraction step (separated cleanly by runtime type)
            var extractedCount = downloadedFiles.size
            var licensePath: String? = null
            var primaryAlgo = "SHA-256"

            when (spec.downloadKind) {
                VisionDownloadKind.NPM_WEBVIEW_PACKAGE -> {
                    val (tgzFile, art) = downloadedFiles.first()
                    primaryAlgo = if (art.sha512Sri.isNotBlank()) "SHA-512" else if (art.sha1Hex.isNotBlank()) "SHA-1" else "SIZE"
                    updateState(techId) {
                        it.copy(
                            stage = TechnologyInstallStage.VERIFYING,
                            statusMessage = "Extracting official runtime assets & preserving license..."
                        )
                    }
                    val installDir = File(techDir, "installed")
                    if (installDir.exists()) installDir.deleteRecursively()
                    val extraction = VisionPackageArchiveUtils.extractNpmTarballSelective(tgzFile, installDir)
                    extractedCount = extraction.extractedFilesCount
                    licensePath = extraction.licenseFilePath ?: writeLicenseNotice(techDir, spec, resolved)
                    // Remove raw archive after successful extraction to save device storage
                    tgzFile.delete()
                }

                VisionDownloadKind.PYTHON_MODEL_WEIGHTS_AND_WORKER -> {
                    primaryAlgo = "SHA-256"
                    licensePath = writeLicenseNotice(techDir, spec, resolved)
                    writeTripoSrWorkerRecipe(techDir, resolved)
                }

                VisionDownloadKind.PYTHON_RENDER_PACKAGE_AND_WORKER -> {
                    primaryAlgo = "SHA-256"
                    licensePath = writeLicenseNotice(techDir, spec, resolved)
                    writeManimWorkerRecipe(techDir, resolved)
                }
            }

            val totalDiskBytes = techDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val recordJson = JSONObject().apply {
                put("techId", spec.id.wireId)
                put("packageName", resolved.packageName)
                put("version", resolved.version)
                put("license", resolved.license)
                put("sourceRegistry", resolved.sourceRegistry)
                put("integrityVerified", true)
                put("integrityAlgorithm", primaryAlgo)
                put("packageSizeBytes", totalDiskBytes)
                put("extractedFilesCount", extractedCount)
                put("licenseNoticePath", licensePath ?: "")
                put("installedAtMs", System.currentTimeMillis())
            }
            File(techDir, INSTALL_RECORD_FILE).writeText(recordJson.toString(2), Charsets.UTF_8)

            // Refresh state honestly (INSTALLED for JS, DOWNLOADED/CONFIGURED for Python workers; never falsely FUNCTIONAL)
            refreshAllStates()
        } catch (ce: CancellationException) {
            if (pausedByUser[techId] == true) {
                Log.i(TAG, "Download paused by user for ${spec.displayName}")
            } else {
                val techDir = File(VisionPackageManager.getCacheDirectory(appContext), techId.wireId)
                techDir.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { unifiedEngine.cleanupPartFile(it) }
            }
            throw ce
        } catch (e: Exception) {
            Log.e(TAG, "Download failed for ${spec.displayName}: ${e.message}", e)
            updateState(techId) {
                it.copy(
                    stage = TechnologyInstallStage.ERROR,
                    errorMessage = e.localizedMessage ?: "Download failed",
                    statusMessage = "Failed: ${e.localizedMessage ?: "Network or verification error"}"
                )
            }
        } finally {
            // Guarantee no technology can remain stuck in an active transfer stage once its job terminates.
            val currentStage = _states.value[techId]?.stage
            if (currentStage != null && currentStage.isActiveTransfer) {
                if (pausedByUser[techId] == true) {
                    updateState(techId) {
                        it.copy(
                            stage = TechnologyInstallStage.PAUSED,
                            statusMessage = "Paused. Tap Resume to continue."
                        )
                    }
                } else {
                    refreshAllStates()
                }
            }
        }
    }

    private fun resolveOfficialPackage(spec: VisionTechnologySpec): ResolvedRegistryPackage? {
        val url = spec.registryMetadataUrl
        if (url.isBlank()) return null
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "KavyaAI-Android/2.0")
            .header("Accept", "application/json")

        if (url.contains("huggingface.co", ignoreCase = true)) {
            val hfToken = AppPreferences.getHuggingFaceApiKey(appContext).trim()
            if (hfToken.isNotBlank() && !AppPreferences.isPlaceholderKey(hfToken)) {
                reqBuilder.header("Authorization", "Bearer $hfToken")
            }
        }

        val bodyStr = unifiedEngine.httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Official registry returned HTTP ${resp.code} for ${spec.packageName}")
            }
            resp.body?.string().orEmpty()
        }

        return when (spec.downloadKind) {
            VisionDownloadKind.NPM_WEBVIEW_PACKAGE ->
                VisionPackageArchiveUtils.parseNpmRegistryLatestJson(bodyStr, spec.packageName)
            VisionDownloadKind.PYTHON_RENDER_PACKAGE_AND_WORKER ->
                VisionPackageArchiveUtils.parsePypiManimJson(bodyStr)
            VisionDownloadKind.PYTHON_MODEL_WEIGHTS_AND_WORKER ->
                VisionPackageArchiveUtils.parseHuggingFaceTripoSrTree(bodyStr)
        }
    }

    private fun writeLicenseNotice(
        techDir: File,
        spec: VisionTechnologySpec,
        resolved: ResolvedRegistryPackage
    ): String {
        val file = File(techDir, LICENSE_NOTICE_FILE)
        file.writeText(
            buildString {
                appendLine("Technology: ${spec.displayName}")
                appendLine("Official Package: ${resolved.packageName}@${resolved.version}")
                appendLine("License: ${resolved.license}")
                appendLine("Official Docs: ${spec.docsUrl}")
                appendLine("Official Source: ${spec.officialSourceUrl}")
                appendLine("Registry Source: ${resolved.sourceRegistry}")
                appendLine("Notice: ${spec.licenseNote}")
            },
            Charsets.UTF_8
        )
        return file.absolutePath
    }

    private fun writeTripoSrWorkerRecipe(techDir: File, resolved: ResolvedRegistryPackage) {
        File(techDir, "TRIPOSR_RUNTIME_REQUIREMENTS.txt").writeText(
            """
            TripoSR Official Repository: https://github.com/VAST-AI-Research/TripoSR
            Model Weights: ${resolved.packageName} (${resolved.version})
            
            Android Platform Limitation:
            TripoSR requires Python 3.8+, PyTorch with CUDA GPU, and native torchmcubes.
            These cannot execute natively inside an Android APK.
            
            Server / LAN GPU Worker Requirements:
            - python>=3.8, torch (CUDA), torchvision, trimesh, rembg, einops, omegaconf, torchmcubes
            - Expose POST /reconstruct (multipart 'image') and GET /health
            - Enter your Worker URL in Kavya Vision -> TripoSR -> Docs & Setup.
            """.trimIndent(),
            Charsets.UTF_8
        )
    }

    private fun writeManimWorkerRecipe(techDir: File, resolved: ResolvedRegistryPackage) {
        File(techDir, "MANIM_RUNTIME_REQUIREMENTS.txt").writeText(
            """
            Manim Community Docs: https://docs.manim.community/
            Official Source: https://github.com/ManimCommunity/manim
            Downloaded Distribution: ${resolved.packageName} ${resolved.version} (${resolved.sourceRegistry})
            
            Android Platform Limitation:
            Manim Community requires Python 3.9+, Cairo/Pango, FFmpeg, and LaTeX (texlive/dvisvgm).
            These cannot execute natively inside an Android APK.
            
            Server / LAN Render Worker Requirements:
            - pip install manim==${resolved.version}
            - System packages: ffmpeg, libcairo2-dev, libpango1.0-dev, texlive-full (or dvisvgm)
            - Expose POST /render and GET /health
            - Enter your Worker URL in Kavya Vision -> Manim Community -> Docs & Setup.
            """.trimIndent(),
            Charsets.UTF_8
        )
    }

    private fun updateState(techId: VisionTechId, transform: (TechnologyDownloadState) -> TechnologyDownloadState) {
        val currentMap = _states.value.toMutableMap()
        val prev = currentMap[techId] ?: TechnologyDownloadState(techId = techId)
        currentMap[techId] = transform(prev).copy(lastUpdatedMs = System.currentTimeMillis())
        _states.value = currentMap
        recomputeStorageSummary(currentMap)
    }

    private fun recomputeStorageSummary(map: Map<VisionTechId, TechnologyDownloadState>) {
        val avail = getAvailableDeviceBytes()
        val downloadedBytes = map.values.sumOf { it.installedSizeBytes }
        val installedCount = map.values.count {
            it.stage == TechnologyInstallStage.DOWNLOADED ||
                it.stage == TechnologyInstallStage.INSTALLED ||
                it.stage == TechnologyInstallStage.CONFIGURED ||
                it.stage == TechnologyInstallStage.FUNCTIONAL
        }
        val functionalCount = map.values.count { it.stage == TechnologyInstallStage.FUNCTIONAL }
        val activeCount = map.values.count { it.stage.isActiveTransfer }
        _storageSummary.value = TechnologyStorageSummary(
            availableDeviceBytes = avail,
            downloadedLibraryBytes = downloadedBytes,
            installedCount = installedCount,
            functionalCount = functionalCount,
            activeDownloadsCount = activeCount,
            hasSufficientHeadroom = avail >= MIN_FREE_STORAGE_HEADROOM_BYTES
        )
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return "Unknown size"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(java.util.Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(java.util.Locale.US, "%.1f MB", mb)
            else -> String.format(java.util.Locale.US, "%.0f KB", kb.coerceAtLeast(1.0))
        }
    }
}
