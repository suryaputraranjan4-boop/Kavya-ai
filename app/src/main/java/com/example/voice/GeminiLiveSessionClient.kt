package com.example.voice

import android.util.Base64
import android.util.Log
import com.example.ai.GeminiModelRegistry
import com.example.ai.RetrofitClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Typed events emitted by the official Gemini Live API (`BidiGenerateContent` WebSocket).
 */
sealed class GeminiLiveEvent {
    data class Connected(val model: String) : GeminiLiveEvent()
    data class AudioChunk(val pcmBytes: ByteArray, val sampleRateHz: Int = 24_000) : GeminiLiveEvent()
    data object Interrupted : GeminiLiveEvent()
    data object TurnComplete : GeminiLiveEvent()
    data class InputTranscript(val text: String) : GeminiLiveEvent()
    data class OutputTranscript(val text: String) : GeminiLiveEvent()
    data class SessionResumptionUpdate(val newHandle: String) : GeminiLiveEvent()
    data class GoAway(val timeLeft: String?) : GeminiLiveEvent()
    data class Reconnecting(val attempt: Int, val reason: String) : GeminiLiveEvent()
    data class FatalError(val message: String) : GeminiLiveEvent()
}

/**
 * Official Gemini Live API bidirectional WebSocket client.
 *
 * Protocol reference (`ai.google.dev/api/live`):
 * - Endpoint: `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent`
 * - Auth: `x-goog-api-key` HTTP header (never placed in URL query params or logs).
 * - Audio in: 16 kHz mono 16-bit PCM (`audio/pcm;rate=16000`) via `realtimeInput.audio`.
 * - Audio out: 24 kHz mono 16-bit PCM via `serverContent.modelTurn.parts[].inlineData`.
 * - Barge-in: `START_OF_ACTIVITY_INTERRUPTS` + `serverContent.interrupted`.
 * - Multi-turn continuity: `sessionResumption` handle persisted across `goAway` / transient reconnects.
 */
class GeminiLiveSessionClient(
    private val apiKey: String,
    private val voiceName: String,
    private val systemInstruction: String,
    private val noiseSensitivity: NoiseSensitivity,
    private val onEvent: (GeminiLiveEvent) -> Unit
) {
    companion object {
        private const val TAG = "GeminiLiveSession"
        const val LIVE_WEBSOCKET_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val MAX_RECONNECT_ATTEMPTS = 4

        fun buildSetupJson(
            model: String,
            voiceName: String,
            systemInstruction: String,
            noiseSensitivity: NoiseSensitivity,
            resumptionHandle: String? = null
        ): String {
            val resolvedVoice = GeminiModelRegistry.resolveLiveVoiceName(voiceName)
            val modelResource = if (model.startsWith("models/")) model else "models/$model"

            val speechConfig = JSONObject().put(
                "voiceConfig",
                JSONObject().put(
                    "prebuiltVoiceConfig",
                    JSONObject().put("voiceName", resolvedVoice)
                )
            )

            val generationConfig = JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", speechConfig)

            val autoVad = JSONObject()
                .put("disabled", false)
                .put("startOfSpeechSensitivity", noiseSensitivity.geminiStartSensitivity)
                .put("endOfSpeechSensitivity", noiseSensitivity.geminiEndSensitivity)
                .put("prefixPaddingMs", 200)
                .put("silenceDurationMs", noiseSensitivity.silenceDurationMs)

            val realtimeInputConfig = JSONObject()
                .put("automaticActivityDetection", autoVad)
                .put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")

            val sessionResumption = JSONObject().apply {
                if (!resumptionHandle.isNullOrBlank()) {
                    put("handle", resumptionHandle)
                }
            }

            val setup = JSONObject()
                .put("model", modelResource)
                .put("generationConfig", generationConfig)
                .put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemInstruction))
                    )
                )
                .put("realtimeInputConfig", realtimeInputConfig)
                .put("inputAudioTranscription", JSONObject())
                .put("outputAudioTranscription", JSONObject())
                .put("sessionResumption", sessionResumption)

            return JSONObject().put("setup", setup).toString()
        }

        fun buildRealtimeAudioJson(pcm16kBytes: ByteArray): String {
            val encoded = Base64.encodeToString(pcm16kBytes, Base64.NO_WRAP)
            return JSONObject().put(
                "realtimeInput",
                JSONObject().put(
                    "audio",
                    JSONObject()
                        .put("mimeType", "audio/pcm;rate=16000")
                        .put("data", encoded)
                )
            ).toString()
        }

        fun parseServerMessage(rawJson: String, activeModel: String, apiKeyToRedact: String = ""): List<GeminiLiveEvent> {
            val events = mutableListOf<GeminiLiveEvent>()
            val root = try {
                JSONObject(rawJson)
            } catch (_: Throwable) {
                return emptyList()
            }

            if (root.has("setupComplete")) {
                events.add(GeminiLiveEvent.Connected(activeModel))
            }

            root.optJSONObject("error")?.let { err ->
                val rawMsg = err.optString("message", "Gemini Live returned an error.")
                events.add(GeminiLiveEvent.FatalError(sanitizeErrorMessage(rawMsg, apiKeyToRedact)))
            }

            root.optJSONObject("sessionResumptionUpdate")?.let { update ->
                val handle = update.optString("newHandle", "").trim()
                if (handle.isNotEmpty()) {
                    events.add(GeminiLiveEvent.SessionResumptionUpdate(handle))
                }
            }

            root.optJSONObject("goAway")?.let { goAway ->
                val timeLeft = goAway.optString("timeLeft", "").ifBlank { null }
                events.add(GeminiLiveEvent.GoAway(timeLeft))
            }

            root.optJSONObject("serverContent")?.let { sc ->
                if (sc.optBoolean("interrupted", false)) {
                    events.add(GeminiLiveEvent.Interrupted)
                }

                sc.optJSONObject("inputTranscription")?.optString("text", "")?.let { text ->
                    if (text.isNotEmpty()) {
                        events.add(GeminiLiveEvent.InputTranscript(text))
                    }
                }

                sc.optJSONObject("outputTranscription")?.optString("text", "")?.let { text ->
                    if (text.isNotEmpty()) {
                        events.add(GeminiLiveEvent.OutputTranscript(text))
                    }
                }

                sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                    for (i in 0 until parts.length()) {
                        val part = parts.optJSONObject(i) ?: continue
                        val inlineData = part.optJSONObject("inlineData") ?: continue
                        val mimeType = inlineData.optString("mimeType", "")
                        val b64 = inlineData.optString("data", "")
                        if (b64.isNotEmpty() && (mimeType.isBlank() || mimeType.startsWith("audio/"))) {
                            val decoded = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                            if (decoded != null && decoded.isNotEmpty()) {
                                val rate = parseSampleRateFromMime(mimeType) ?: 24_000
                                events.add(GeminiLiveEvent.AudioChunk(decoded, rate))
                            }
                        }
                    }
                }

                if (sc.optBoolean("turnComplete", false)) {
                    events.add(GeminiLiveEvent.TurnComplete)
                }
            }

            return events
        }

        internal fun parseSampleRateFromMime(mimeType: String): Int? {
            val match = Regex("rate=(\\d+)").find(mimeType) ?: return null
            return match.groupValues.getOrNull(1)?.toIntOrNull()
        }

        fun sanitizeErrorMessage(raw: String?, apiKey: String = ""): String {
            var cleaned = raw?.trim().orEmpty()
            if (cleaned.isEmpty()) return "Live voice connection error."
            if (apiKey.isNotBlank()) {
                cleaned = cleaned.replace(apiKey, "[REDACTED]")
            }
            cleaned = cleaned.replace(Regex("AIza[0-9A-Za-z_\\-]{20,}"), "[REDACTED]")
            cleaned = cleaned.replace(Regex("([?&]key=)[^&\\s]+", RegexOption.IGNORE_CASE), "$1[REDACTED]")
            return cleaned
        }

        internal fun isModelUnsupportedClose(code: Int, reason: String): Boolean {
            val lower = reason.lowercase()
            return (code == 1007 || code == 1008 || code == 1003) &&
                (lower.contains("not found") ||
                    lower.contains("not supported") ||
                    lower.contains("model") ||
                    lower.contains("invalid argument"))
        }

        internal fun isAuthFailureReason(reason: String): Boolean {
            val lower = reason.lowercase()
            return lower.contains("api key") ||
                lower.contains("unauthorized") ||
                lower.contains("permission denied") ||
                lower.contains("401") ||
                lower.contains("403")
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendChannel = Channel<ByteArray>(
        capacity = 48,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val closedByUser = AtomicBoolean(false)
    private val setupReady = AtomicBoolean(false)
    private val modelIndex = AtomicInteger(0)
    private val reconnectAttempt = AtomicInteger(0)

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var resumptionHandle: String? = null
    @Volatile private var reconnectJob: Job? = null
    @Volatile private var activeVoiceName: String = GeminiModelRegistry.resolveLiveVoiceName(voiceName)
    @Volatile private var activeSensitivity: NoiseSensitivity = noiseSensitivity

    private val wsClient by lazy {
        RetrofitClient.okHttpClient.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    init {
        startSendWorker()
    }

    fun currentModel(): String {
        val models = GeminiModelRegistry.LIVE_VOICE_FALLBACK_MODELS
        return models[modelIndex.get().coerceIn(0, models.lastIndex)]
    }

    fun getResumptionHandle(): String? = resumptionHandle

    fun setResumptionHandle(handle: String?) {
        resumptionHandle = handle?.takeIf { it.isNotBlank() }
    }

    fun connect() {
        if (closedByUser.get()) return
        if (apiKey.isBlank()) {
            onEvent(GeminiLiveEvent.FatalError("Gemini API key is missing. Add your Gemini API key in Settings."))
            return
        }
        openWebSocketInternal()
    }

    /**
     * Sends a 16 kHz mono PCM16 chunk in strict FIFO order via the single send coroutine.
     * Drops cleanly if setup is not yet complete or client is closing.
     */
    fun sendPcm16k(pcmBytes: ByteArray) {
        if (closedByUser.get() || !setupReady.get() || pcmBytes.isEmpty()) return
        sendChannel.trySend(pcmBytes)
    }

    /**
     * Reconnects cleanly using the saved session resumption handle (e.g., on voice change or network return).
     */
    fun reconnectWithNewConfig(newVoiceName: String? = null, newSensitivity: NoiseSensitivity? = null) {
        if (closedByUser.get()) return
        if (!newVoiceName.isNullOrBlank()) {
            activeVoiceName = GeminiModelRegistry.resolveLiveVoiceName(newVoiceName)
        }
        if (newSensitivity != null) {
            activeSensitivity = newSensitivity
        }
        reconnectAttempt.set(0)
        reconnectJob?.cancel()
        setupReady.set(false)
        clearSendQueue()
        val oldSocket = webSocket
        webSocket = null
        runCatching { oldSocket?.close(1000, "reconfigure") }
        openWebSocketInternal()
    }

    fun onNetworkAvailable() {
        if (closedByUser.get() || setupReady.get()) return
        reconnectAttempt.set(0)
        reconnectJob?.cancel()
        openWebSocketInternal()
    }

    fun close() {
        if (!closedByUser.compareAndSet(false, true)) return
        setupReady.set(false)
        reconnectJob?.cancel()
        clearSendQueue()
        val socket = webSocket
        webSocket = null
        runCatching { socket?.close(1000, "user_stopped") }
        sendChannel.close()
        scope.cancel()
    }

    private fun startSendWorker() {
        scope.launch {
            try {
                for (pcm in sendChannel) {
                    if (!isActive || closedByUser.get()) break
                    val socket = webSocket ?: continue
                    if (!setupReady.get()) continue
                    val payload = buildRealtimeAudioJson(pcm)
                    val ok = runCatching { socket.send(payload) }.getOrDefault(false)
                    if (!ok) {
                        Log.w(TAG, "WebSocket send returned false; awaiting reconnect.")
                    }
                }
            } catch (_: CancellationException) {
                // Normal shutdown
            }
        }
    }

    private fun openWebSocketInternal() {
        if (closedByUser.get()) return
        val oldSocket = webSocket
        webSocket = null
        runCatching { oldSocket?.cancel() }

        val targetModel = currentModel()
        setupReady.set(false)

        val request = Request.Builder()
            .url(LIVE_WEBSOCKET_ENDPOINT)
            .addHeader("x-goog-api-key", apiKey)
            .build()

        webSocket = wsClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (closedByUser.get() || ws !== webSocket) {
                    runCatching { ws.close(1000, "stale") }
                    return
                }
                val setupPayload = buildSetupJson(
                    model = targetModel,
                    voiceName = activeVoiceName,
                    systemInstruction = systemInstruction,
                    noiseSensitivity = activeSensitivity,
                    resumptionHandle = resumptionHandle
                )
                ws.send(setupPayload)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (closedByUser.get() || ws !== webSocket) return
                dispatchParsedPayload(text, targetModel)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (closedByUser.get() || ws !== webSocket) return
                dispatchParsedPayload(bytes.utf8(), targetModel)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                runCatching { ws.close(1000, null) }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (closedByUser.get() || ws !== webSocket) return
                handleDisconnect(code, reason, wasSetupComplete = setupReady.getAndSet(false))
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (closedByUser.get() || ws !== webSocket) return
                val wasReady = setupReady.getAndSet(false)
                val httpCode = response?.code ?: 0
                val rawReason = buildString {
                    if (httpCode != 0) append("HTTP $httpCode: ")
                    append(t.message ?: t.javaClass.simpleName)
                }
                if (httpCode == 401 || httpCode == 403 || isAuthFailureReason(rawReason)) {
                    onEvent(
                        GeminiLiveEvent.FatalError(
                            "Gemini API key was rejected ($httpCode). Please check your Gemini API key in Settings."
                        )
                    )
                    return
                }
                if (rawReason.contains("Offline Mode", ignoreCase = true)) {
                    onEvent(GeminiLiveEvent.FatalError("Disable Offline Mode to use Gemini Live Voice."))
                    return
                }
                handleDisconnect(httpCode, rawReason, wasSetupComplete = wasReady)
            }
        })
    }

    private fun dispatchParsedPayload(rawJson: String, targetModel: String) {
        val events = parseServerMessage(rawJson, targetModel, apiKey)
        for (event in events) {
            when (event) {
                is GeminiLiveEvent.Connected -> {
                    setupReady.set(true)
                    reconnectAttempt.set(0)
                    onEvent(event)
                }
                is GeminiLiveEvent.SessionResumptionUpdate -> {
                    resumptionHandle = event.newHandle
                    onEvent(event)
                }
                is GeminiLiveEvent.GoAway -> {
                    onEvent(event)
                    scheduleReconnect("Refreshing live session…", immediate = true)
                }
                else -> onEvent(event)
            }
        }
    }

    private fun handleDisconnect(code: Int, rawReason: String, wasSetupComplete: Boolean) {
        if (closedByUser.get()) return
        val safeReason = sanitizeErrorMessage(rawReason, apiKey)

        if (isAuthFailureReason(safeReason)) {
            onEvent(GeminiLiveEvent.FatalError("Gemini API authentication failed. Check your Gemini API key in Settings."))
            return
        }

        // If the primary Live model was rejected before setupComplete, try the fallback official Live model.
        val models = GeminiModelRegistry.LIVE_VOICE_FALLBACK_MODELS
        if (!wasSetupComplete &&
            isModelUnsupportedClose(code, safeReason) &&
            modelIndex.get() < models.lastIndex
        ) {
            val nextIdx = modelIndex.incrementAndGet()
            Log.i(TAG, "Falling back to Gemini Live model: ${models[nextIdx]}")
            scheduleReconnect("Switching to compatible Gemini Live model…", immediate = true)
            return
        }

        // If a resumption handle became invalid/expired, clear it and reconnect fresh once.
        if (!wasSetupComplete && !resumptionHandle.isNullOrBlank() && code == 1008) {
            resumptionHandle = null
            scheduleReconnect("Starting fresh live session…", immediate = true)
            return
        }

        scheduleReconnect(safeReason, immediate = false)
    }

    private fun scheduleReconnect(reason: String, immediate: Boolean) {
        if (closedByUser.get()) return
        val attempt = if (immediate) 1 else reconnectAttempt.incrementAndGet()
        if (attempt > MAX_RECONNECT_ATTEMPTS) {
            onEvent(
                GeminiLiveEvent.FatalError(
                    "Live voice connection lost. Check your internet connection and tap Start Listening again."
                )
            )
            return
        }

        onEvent(GeminiLiveEvent.Reconnecting(attempt, reason))
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val backoffMs = if (immediate) 250L else (1000L shl (attempt - 1)).coerceAtMost(8_000L)
            delay(backoffMs)
            if (!closedByUser.get() && isActive) {
                openWebSocketInternal()
            }
        }
    }

    private fun clearSendQueue() {
        while (sendChannel.tryReceive().isSuccess) {
            // Drain stale outbound audio
        }
    }
}
