package com.example.ai.offline

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.example.ai.OfflinePrivacyGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.min

enum class UnifiedTransferPhase {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    COMPLETED,
    CANCELLED,
    ERROR
}

data class UnifiedTransferRecord(
    val id: String,
    val namespace: String,
    val title: String,
    val phase: UnifiedTransferPhase = UnifiedTransferPhase.QUEUED,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val attempt: Int = 1,
    val message: String = "",
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

data class UnifiedDownloadRequest(
    val id: String,
    val namespace: String,
    val title: String,
    val url: String,
    val destinationFile: File,
    val partFile: File = File(destinationFile.parentFile, "${destinationFile.name}.part"),
    val expectedSizeBytes: Long = 0L,
    val minExpectedSizeBytes: Long = 1L,
    val expectedSha256: String? = null,
    val expectedSri: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val headroomBytes: Long = UnifiedDownloadEngine.DEFAULT_STORAGE_HEADROOM_BYTES,
    val maxRetries: Int = UnifiedDownloadEngine.DEFAULT_MAX_RETRIES,
    val rejectHtmlPayload: Boolean = true,
    val allowResume: Boolean = true
)

sealed class UnifiedDownloadResult {
    data class Success(
        val file: File,
        val bytesWritten: Long,
        val sha256: String,
        val contentType: String?
    ) : UnifiedDownloadResult()

    data class Paused(val bytesDownloaded: Long, val totalBytes: Long) : UnifiedDownloadResult()
    data class Cancelled(val reason: String = "Cancelled by user") : UnifiedDownloadResult()
    data class Failure(
        val code: String,
        val message: String,
        val retryable: Boolean = false
    ) : UnifiedDownloadResult()
}

/**
 * Single authoritative download engine shared by both [ModelDownloadCoordinator]
 * (local LLM / ASR / vision models) and [com.example.vision.VisionTechnologyDownloadManager]
 * (on-demand visualization bundles).
 *
 * Guarantees:
 * - Single shared concurrency gate & OkHttp download client
 * - Strict disk headroom validation via [StatFs] before starting
 * - Range-resumable `.part` / `.zip.part` streaming with `Content-Range` & `416` handling
 * - HTML error-page detection (never saves login/404 pages as model weights or JS bundles)
 * - Exponential retry backoff on transient network errors (`429`, `5xx`, timeouts)
 * - SHA-256 / SRI (SHA-256/384/512) integrity verification before atomic rename
 * - Deterministic `.part` cleanup on cancel/error and preservation on explicit pause
 */
class UnifiedDownloadEngine private constructor(private val appContext: Context) {

    companion object {
        private const val TAG = "UnifiedDownloadEngine"
        const val DEFAULT_STORAGE_HEADROOM_BYTES = 128L * 1024L * 1024L
        const val DEFAULT_MAX_RETRIES = 3
        private const val BASE_RETRY_DELAY_MS = 1_500L
        private const val MAX_RETRY_DELAY_MS = 12_000L
        private const val BUFFER_SIZE = 32 * 1024
        private const val PROGRESS_EMIT_INTERVAL_MS = 180L
        private const val DEFAULT_USER_AGENT = "KavyaAI-Android/2.0"

        @Volatile
        private var instance: UnifiedDownloadEngine? = null

        fun getInstance(context: Context): UnifiedDownloadEngine {
            return instance ?: synchronized(this) {
                instance ?: UnifiedDownloadEngine(context.applicationContext).also { instance = it }
            }
        }
    }

    private val engineJob = SupervisorJob()
    private val engineScope = CoroutineScope(Dispatchers.IO + engineJob)
    private val concurrencySemaphore = Semaphore(permits = 2)

    private val _transfers = MutableStateFlow<Map<String, UnifiedTransferRecord>>(emptyMap())
    val transfers: StateFlow<Map<String, UnifiedTransferRecord>> = _transfers.asStateFlow()

    val httpClient: OkHttpClient by lazy {
        OfflinePrivacyGuard.registerCloudClient(
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .addInterceptor(
                    com.example.ai.StrictOfflineInterceptor(
                        context = appContext,
                        operationTag = "UnifiedDownloadEngine",
                        isModelDownloadClient = true
                    )
                )
                .followRedirects(true)
                .followSslRedirects(true)
                .retryOnConnectionFailure(true)
                .build()
        )
    }

    fun availableStorageBytes(directory: File): Long {
        return try {
            val target = if (directory.exists()) directory else (directory.parentFile ?: appContext.filesDir)
            if (!target.exists()) target.mkdirs()
            StatFs(target.absolutePath).availableBytes
        } catch (_: Throwable) {
            Long.MAX_VALUE
        }
    }

    fun hasSufficientStorage(
        directory: File,
        requiredBytes: Long,
        headroomBytes: Long = DEFAULT_STORAGE_HEADROOM_BYTES
    ): Boolean {
        if (requiredBytes <= 0L) return true
        val available = availableStorageBytes(directory)
        return available >= (requiredBytes + headroomBytes)
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    fun cleanupPartFile(partFile: File) {
        try {
            if (partFile.exists()) partFile.delete()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed deleting temp file ${partFile.name}: ${t.message}")
        }
    }

    fun computeDigestHex(file: File, algorithm: String = "SHA-256"): String {
        val digest = MessageDigest.getInstance(algorithm)
        FileInputStream(file).use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySriIntegrity(file: File, expectedSri: String): Boolean {
        val trimmed = expectedSri.trim()
        if (trimmed.isBlank()) return true
        val parts = trimmed.split("-", limit = 2)
        if (parts.size != 2) return false
        val algo = when (parts[0].lowercase(Locale.US)) {
            "sha256" -> "SHA-256"
            "sha384" -> "SHA-384"
            "sha512" -> "SHA-512"
            "sha1" -> "SHA-1"
            else -> return false
        }
        val digest = MessageDigest.getInstance(algo)
        FileInputStream(file).use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        val computedB64 = android.util.Base64.encodeToString(digest.digest(), android.util.Base64.NO_WRAP)
        return computedB64 == parts[1].trim()
    }

    /**
     * Executes a single resumable, verified download with retry backoff and guaranteed cleanup.
     * Callers provide [isPaused] / [isCancelled] predicates to integrate with their own queue/UI controls.
     */
    suspend fun downloadFile(
        request: UnifiedDownloadRequest,
        isPaused: () -> Boolean = { false },
        isCancelled: () -> Boolean = { false },
        onProgress: (bytesDownloaded: Long, totalBytes: Long, speedBytesPerSec: Long) -> Unit = { _, _, _ -> },
        onVerifying: () -> Unit = {}
    ): UnifiedDownloadResult = withContext(Dispatchers.IO) {
        // 1. Offline privacy check before any network socket is opened
        val offlineCheck = OfflinePrivacyGuard.checkModelDownloadAllowed(appContext, request.id, request.url)
        if (offlineCheck.isFailure) {
            val offlineBlock = offlineCheck.exceptionOrNull()?.message
                ?: "Strict Offline Mode is active; disable it to download ${request.title}."
            recordTransfer(request, UnifiedTransferPhase.ERROR, 0L, request.expectedSizeBytes, 0L, 1, offlineBlock)
            return@withContext UnifiedDownloadResult.Failure("OFFLINE_BLOCKED", offlineBlock, retryable = false)
        }

        val parentDir = request.destinationFile.parentFile ?: appContext.filesDir
        if (!parentDir.exists()) parentDir.mkdirs()

        // 2. Storage headroom check
        val existingPartLen = if (request.allowResume && request.partFile.exists()) request.partFile.length() else 0L
        val remainingEstimate = (request.expectedSizeBytes - existingPartLen).coerceAtLeast(0L)
        if (request.expectedSizeBytes > 0L && !hasSufficientStorage(parentDir, remainingEstimate, request.headroomBytes)) {
            val availStr = formatBytes(availableStorageBytes(parentDir))
            val needStr = formatBytes(remainingEstimate + request.headroomBytes)
            val msg = "Insufficient storage: need $needStr free, only $availStr available."
            recordTransfer(request, UnifiedTransferPhase.ERROR, existingPartLen, request.expectedSizeBytes, 0L, 1, msg)
            return@withContext UnifiedDownloadResult.Failure("INSUFFICIENT_STORAGE", msg, retryable = false)
        }

        recordTransfer(request, UnifiedTransferPhase.QUEUED, existingPartLen, request.expectedSizeBytes, 0L, 1, "Queued")

        concurrencySemaphore.withPermit {
            var lastFailure: UnifiedDownloadResult.Failure? = null
            val maxAttempts = request.maxRetries.coerceAtLeast(1)

            for (attempt in 1..maxAttempts) {
                if (!isActive || isCancelled()) {
                    cleanupPartFile(request.partFile)
                    recordTransfer(request, UnifiedTransferPhase.CANCELLED, 0L, request.expectedSizeBytes, 0L, attempt, "Cancelled")
                    return@withPermit UnifiedDownloadResult.Cancelled()
                }
                if (isPaused()) {
                    val saved = request.partFile.takeIf { it.exists() }?.length() ?: 0L
                    recordTransfer(request, UnifiedTransferPhase.PAUSED, saved, request.expectedSizeBytes, 0L, attempt, "Paused")
                    return@withPermit UnifiedDownloadResult.Paused(saved, request.expectedSizeBytes)
                }

                try {
                    val outcome = executeSingleAttempt(
                        request = request,
                        attempt = attempt,
                        isPaused = isPaused,
                        isCancelled = isCancelled,
                        onProgress = onProgress,
                        onVerifying = onVerifying
                    )
                    when (outcome) {
                        is UnifiedDownloadResult.Success -> {
                            recordTransfer(
                                request,
                                UnifiedTransferPhase.COMPLETED,
                                outcome.bytesWritten,
                                outcome.bytesWritten,
                                0L,
                                attempt,
                                "Verified"
                            )
                            return@withPermit outcome
                        }
                        is UnifiedDownloadResult.Paused -> {
                            recordTransfer(request, UnifiedTransferPhase.PAUSED, outcome.bytesDownloaded, outcome.totalBytes, 0L, attempt, "Paused")
                            return@withPermit outcome
                        }
                        is UnifiedDownloadResult.Cancelled -> {
                            cleanupPartFile(request.partFile)
                            recordTransfer(request, UnifiedTransferPhase.CANCELLED, 0L, request.expectedSizeBytes, 0L, attempt, outcome.reason)
                            return@withPermit outcome
                        }
                        is UnifiedDownloadResult.Failure -> {
                            lastFailure = outcome
                            if (!outcome.retryable || attempt >= maxAttempts) {
                                if (!outcome.retryable) cleanupPartFile(request.partFile)
                                recordTransfer(request, UnifiedTransferPhase.ERROR, 0L, request.expectedSizeBytes, 0L, attempt, outcome.message)
                                return@withPermit outcome
                            }
                            val backoffMs = min(BASE_RETRY_DELAY_MS * (1L shl (attempt - 1)), MAX_RETRY_DELAY_MS)
                            Log.w(TAG, "[${request.id}] Attempt $attempt failed (${outcome.code}): ${outcome.message}. Retrying in ${backoffMs}ms")
                            recordTransfer(request, UnifiedTransferPhase.DOWNLOADING, request.partFile.length(), request.expectedSizeBytes, 0L, attempt, "Retrying (${attempt + 1}/$maxAttempts)...")
                            delay(backoffMs)
                        }
                    }
                } catch (ce: CancellationException) {
                    if (isPaused()) {
                        val saved = request.partFile.takeIf { it.exists() }?.length() ?: 0L
                        recordTransfer(request, UnifiedTransferPhase.PAUSED, saved, request.expectedSizeBytes, 0L, attempt, "Paused")
                        return@withPermit UnifiedDownloadResult.Paused(saved, request.expectedSizeBytes)
                    }
                    cleanupPartFile(request.partFile)
                    recordTransfer(request, UnifiedTransferPhase.CANCELLED, 0L, request.expectedSizeBytes, 0L, attempt, "Cancelled")
                    throw ce
                } catch (e: SocketTimeoutException) {
                    lastFailure = UnifiedDownloadResult.Failure("TIMEOUT", "Download timed out: ${e.message ?: "network timeout"}", retryable = true)
                    if (attempt >= maxAttempts) {
                        recordTransfer(request, UnifiedTransferPhase.ERROR, request.partFile.length(), request.expectedSizeBytes, 0L, attempt, lastFailure.message)
                        return@withPermit lastFailure
                    }
                    delay(min(BASE_RETRY_DELAY_MS * (1L shl (attempt - 1)), MAX_RETRY_DELAY_MS))
                } catch (e: IOException) {
                    val offlineNow = OfflinePrivacyGuard.checkModelDownloadAllowed(appContext, request.id, request.url)
                    if (offlineNow.isFailure) {
                        val offlineMsg = offlineNow.exceptionOrNull()?.message
                            ?: "Strict Offline Mode blocked download."
                        recordTransfer(request, UnifiedTransferPhase.ERROR, request.partFile.length(), request.expectedSizeBytes, 0L, attempt, offlineMsg)
                        return@withPermit UnifiedDownloadResult.Failure("OFFLINE_BLOCKED", offlineMsg, retryable = false)
                    }
                    lastFailure = UnifiedDownloadResult.Failure("IO_ERROR", "Network I/O error: ${e.message ?: "connection interrupted"}", retryable = true)
                    if (attempt >= maxAttempts) {
                        recordTransfer(request, UnifiedTransferPhase.ERROR, request.partFile.length(), request.expectedSizeBytes, 0L, attempt, lastFailure.message)
                        return@withPermit lastFailure
                    }
                    delay(min(BASE_RETRY_DELAY_MS * (1L shl (attempt - 1)), MAX_RETRY_DELAY_MS))
                } catch (e: Exception) {
                    cleanupPartFile(request.partFile)
                    val msg = e.message ?: "Unexpected download error"
                    recordTransfer(request, UnifiedTransferPhase.ERROR, 0L, request.expectedSizeBytes, 0L, attempt, msg)
                    return@withPermit UnifiedDownloadResult.Failure("UNEXPECTED", msg, retryable = false)
                }
            }

            val finalFail = lastFailure ?: UnifiedDownloadResult.Failure("UNKNOWN", "Download failed after $maxAttempts attempts")
            recordTransfer(request, UnifiedTransferPhase.ERROR, 0L, request.expectedSizeBytes, 0L, maxAttempts, finalFail.message)
            finalFail
        }
    }

    private suspend fun executeSingleAttempt(
        request: UnifiedDownloadRequest,
        attempt: Int,
        isPaused: () -> Boolean,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long, Long) -> Unit,
        onVerifying: () -> Unit
    ): UnifiedDownloadResult {
        var existingBytes = if (request.allowResume && request.partFile.exists()) request.partFile.length() else 0L
        if (!request.allowResume && request.partFile.exists()) {
            cleanupPartFile(request.partFile)
            existingBytes = 0L
        }

        val reqBuilder = Request.Builder()
            .url(request.url)
            .header("User-Agent", DEFAULT_USER_AGENT)
            .header("Accept-Encoding", "identity")
        request.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        httpClient.newCall(reqBuilder.build()).execute().use { response ->
            val code = response.code
            if (code == 416 && existingBytes > 0L) {
                // Local .part is larger than or misaligned with remote resource; wipe and retry cleanly
                cleanupPartFile(request.partFile)
                return UnifiedDownloadResult.Failure("RANGE_RESET", "Resetting stale partial file (HTTP 416)", retryable = true)
            }
            if (code == 429 || code in 500..599) {
                return UnifiedDownloadResult.Failure("HTTP_$code", "Server temporarily unavailable (HTTP $code)", retryable = true)
            }
            if (!response.isSuccessful && code != 206) {
                val hint = when (code) {
                    401, 403 -> "Access denied (HTTP $code). Verify token/credentials if this repository is gated."
                    404 -> "Remote file not found (HTTP 404)."
                    else -> "Download failed with HTTP $code."
                }
                return UnifiedDownloadResult.Failure("HTTP_$code", hint, retryable = false)
            }

            val contentType = response.header("Content-Type")?.lowercase(Locale.US)
            if (request.rejectHtmlPayload && contentType != null && contentType.contains("text/html")) {
                cleanupPartFile(request.partFile)
                return UnifiedDownloadResult.Failure(
                    "HTML_PAYLOAD",
                    "Remote endpoint returned an HTML page instead of the requested artifact.",
                    retryable = false
                )
            }

            val isPartial = (code == 206)
            var appendMode = isPartial && existingBytes > 0L
            val contentRangeHeader = response.header("Content-Range")
            if (isPartial && existingBytes > 0L && contentRangeHeader != null) {
                // Validate Content-Range starts at existingBytes
                val expectedPrefix = "bytes $existingBytes-"
                if (!contentRangeHeader.startsWith(expectedPrefix, ignoreCase = true)) {
                    cleanupPartFile(request.partFile)
                    return UnifiedDownloadResult.Failure(
                        "RANGE_MISMATCH",
                        "Server Content-Range '$contentRangeHeader' did not match offset $existingBytes.",
                        retryable = true
                    )
                }
            }
            if (!isPartial && existingBytes > 0L) {
                // Server ignored Range header and sent full body; restart cleanly
                cleanupPartFile(request.partFile)
                existingBytes = 0L
                appendMode = false
            }

            val body = response.body
                ?: return UnifiedDownloadResult.Failure("EMPTY_BODY", "Empty HTTP response body.", retryable = true)
            val contentLen = body.contentLength()
            val totalBytes = when {
                isPartial && contentRangeHeader != null && contentRangeHeader.contains("/") -> {
                    contentRangeHeader.substringAfterLast("/").toLongOrNull() ?: (existingBytes + contentLen.coerceAtLeast(0L))
                }
                contentLen > 0L -> if (appendMode) existingBytes + contentLen else contentLen
                request.expectedSizeBytes > 0L -> request.expectedSizeBytes
                else -> 0L
            }

            // Re-verify storage headroom now that real Content-Length is known
            val parentDir = request.destinationFile.parentFile ?: appContext.filesDir
            val bytesNeededNow = (totalBytes - existingBytes).coerceAtLeast(0L)
            if (bytesNeededNow > 0L && !hasSufficientStorage(parentDir, bytesNeededNow, request.headroomBytes)) {
                return UnifiedDownloadResult.Failure(
                    "INSUFFICIENT_STORAGE",
                    "Insufficient storage for download (${formatBytes(bytesNeededNow)} needed).",
                    retryable = false
                )
            }

            var bytesWritten = if (appendMode) existingBytes else 0L
            val startTimeMs = System.currentTimeMillis()
            var lastEmitMs = 0L
            var checkedHeaderBytes = appendMode

            recordTransfer(request, UnifiedTransferPhase.DOWNLOADING, bytesWritten, totalBytes, 0L, attempt, "Downloading...")

            body.byteStream().use { input ->
                FileOutputStream(request.partFile, appendMode).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        if (isCancelled()) {
                            return UnifiedDownloadResult.Cancelled()
                        }
                        if (isPaused()) {
                            output.flush()
                            return UnifiedDownloadResult.Paused(bytesWritten, totalBytes)
                        }
                        val read = input.read(buffer)
                        if (read == -1) break

                        if (!checkedHeaderBytes && read > 0) {
                            checkedHeaderBytes = true
                            if (request.rejectHtmlPayload && looksLikeHtmlHeader(buffer, read)) {
                                return UnifiedDownloadResult.Failure(
                                    "HTML_PAYLOAD",
                                    "Downloaded payload started with HTML markup instead of binary/script data.",
                                    retryable = false
                                )
                            }
                        }

                        output.write(buffer, 0, read)
                        bytesWritten += read

                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= PROGRESS_EMIT_INTERVAL_MS || (totalBytes > 0L && bytesWritten >= totalBytes)) {
                            lastEmitMs = now
                            val elapsedSec = ((now - startTimeMs).coerceAtLeast(1L)) / 1000.0
                            val delta = (bytesWritten - existingBytes).coerceAtLeast(0L)
                            val speed = (delta / elapsedSec).toLong().coerceAtLeast(0L)
                            recordTransfer(request, UnifiedTransferPhase.DOWNLOADING, bytesWritten, totalBytes, speed, attempt, "Downloading...")
                            onProgress(bytesWritten, totalBytes, speed)
                        }
                    }
                    output.flush()
                }
            }

            // Verify completeness
            if (contentLen > 0L && bytesWritten < (if (appendMode) existingBytes + contentLen else contentLen)) {
                return UnifiedDownloadResult.Failure(
                    "TRUNCATED",
                    "Stream closed early ($bytesWritten / $totalBytes bytes).",
                    retryable = true
                )
            }
            if (bytesWritten < request.minExpectedSizeBytes) {
                cleanupPartFile(request.partFile)
                return UnifiedDownloadResult.Failure(
                    "FILE_TOO_SMALL",
                    "Downloaded artifact is unexpectedly small (${formatBytes(bytesWritten)}).",
                    retryable = false
                )
            }

            // Verification phase
            recordTransfer(request, UnifiedTransferPhase.VERIFYING, bytesWritten, totalBytes.coerceAtLeast(bytesWritten), 0L, attempt, "Verifying integrity...")
            onVerifying()

            val computedSha256 = computeDigestHex(request.partFile, "SHA-256")
            val expectedSha = request.expectedSha256?.trim()?.lowercase(Locale.US)
            if (!expectedSha.isNullOrBlank() && computedSha256 != expectedSha) {
                cleanupPartFile(request.partFile)
                return UnifiedDownloadResult.Failure(
                    "SHA256_MISMATCH",
                    "SHA-256 checksum mismatch (expected ${expectedSha.take(12)}..., got ${computedSha256.take(12)}...).",
                    retryable = false
                )
            }

            val expectedSri = request.expectedSri?.trim()
            if (!expectedSri.isNullOrBlank() && !verifySriIntegrity(request.partFile, expectedSri)) {
                cleanupPartFile(request.partFile)
                return UnifiedDownloadResult.Failure(
                    "SRI_MISMATCH",
                    "Subresource Integrity (SRI) verification failed for ${request.title}.",
                    retryable = false
                )
            }

            // Atomic move to destination
            if (request.destinationFile.exists()) {
                request.destinationFile.delete()
            }
            val moved = request.partFile.renameTo(request.destinationFile)
            if (!moved) {
                request.partFile.copyTo(request.destinationFile, overwrite = true)
                cleanupPartFile(request.partFile)
            }

            return UnifiedDownloadResult.Success(
                file = request.destinationFile,
                bytesWritten = bytesWritten,
                sha256 = computedSha256,
                contentType = contentType
            )
        }
    }

    private fun looksLikeHtmlHeader(buf: ByteArray, length: Int): Boolean {
        val sample = String(buf, 0, length.coerceAtMost(256), Charsets.UTF_8)
            .trimStart()
            .lowercase(Locale.US)
        return sample.startsWith("<!doctype html") || sample.startsWith("<html") || sample.startsWith("<head")
    }

    private fun recordTransfer(
        request: UnifiedDownloadRequest,
        phase: UnifiedTransferPhase,
        bytesDownloaded: Long,
        totalBytes: Long,
        speedBytesPerSec: Long,
        attempt: Int,
        message: String
    ) {
        val key = "${request.namespace}:${request.id}"
        _transfers.update { current ->
            current + (key to UnifiedTransferRecord(
                id = request.id,
                namespace = request.namespace,
                title = request.title,
                phase = phase,
                bytesDownloaded = bytesDownloaded,
                totalBytes = totalBytes,
                speedBytesPerSec = speedBytesPerSec,
                attempt = attempt,
                message = message,
                updatedAtMs = System.currentTimeMillis()
            ))
        }
    }

    fun clearTransferRecord(namespace: String, id: String) {
        _transfers.update { it - "$namespace:$id" }
    }

    fun shutdown() {
        engineScope.cancel()
        try {
            httpClient.dispatcher.cancelAll()
        } catch (_: Throwable) {}
    }
}
