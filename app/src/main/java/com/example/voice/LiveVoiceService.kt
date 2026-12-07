package com.example.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.ai.GeminiModelRegistry
import com.example.ai.SystemPrompt
import com.example.utils.AppPreferences
import com.example.utils.PermissionsManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class LiveVoiceStatus {
    IDLE,
    CONNECTING,
    LISTENING,
    SPEAKING,
    PAUSED,
    RECONNECTING,
    ERROR
}

data class LiveVoiceUiState(
    val status: LiveVoiceStatus = LiveVoiceStatus.IDLE,
    val micLevel: Float = 0f,
    val voiceName: String = GeminiModelRegistry.DEFAULT_LIVE_VOICE,
    val noiseSensitivity: NoiseSensitivity = NoiseSensitivity.MEDIUM,
    val activeModel: String = GeminiModelRegistry.LIVE_VOICE_PRIMARY_MODEL,
    val liveUserTranscript: String = "",
    val liveAssistantTranscript: String = "",
    val completedTurnSequence: Long = 0L,
    val completedUserText: String = "",
    val completedAssistantText: String = "",
    val errorMessage: String? = null
) {
    val isActive: Boolean
        get() = status == LiveVoiceStatus.CONNECTING ||
            status == LiveVoiceStatus.LISTENING ||
            status == LiveVoiceStatus.SPEAKING ||
            status == LiveVoiceStatus.PAUSED ||
            status == LiveVoiceStatus.RECONNECTING
}

/**
 * Dedicated microphone foreground service managing the real-time Gemini Live voice session.
 *
 * Lifecycle guarantees:
 * - Strictly user-triggered; never silently started on boot or app launch.
 * - Single active session guard (prevents duplicate AudioRecord or duplicate WebSockets).
 * - Continues operating smoothly in background / locked screen while foreground notification is active.
 * - Completely independent of ScreenCaptureService and KavyaAccessibilityService.
 */
class LiveVoiceService : Service() {

    companion object {
        private const val TAG = "LiveVoiceService"
        private const val CHANNEL_ID = "kavya_live_voice_channel"
        private const val NOTIFICATION_ID = 4108

        const val ACTION_START = "com.example.voice.ACTION_START"
        const val ACTION_PAUSE = "com.example.voice.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.voice.ACTION_RESUME"
        const val ACTION_STOP = "com.example.voice.ACTION_STOP"
        const val ACTION_RELOAD_SETTINGS = "com.example.voice.ACTION_RELOAD_SETTINGS"

        private val _uiState = MutableStateFlow(LiveVoiceUiState())
        val uiState: StateFlow<LiveVoiceUiState> = _uiState.asStateFlow()

        private val turnSequenceCounter = AtomicLong(0L)

        fun start(context: Context) {
            val appCtx = context.applicationContext
            if (!PermissionsManager.hasRecordAudioPermission(appCtx)) {
                _uiState.update {
                    it.copy(
                        status = LiveVoiceStatus.ERROR,
                        errorMessage = "Microphone permission is required to start live voice."
                    )
                }
                return
            }
            if (AppPreferences.isOfflineFallbackEnabled(appCtx)) {
                _uiState.update {
                    it.copy(
                        status = LiveVoiceStatus.ERROR,
                        errorMessage = "Disable Offline Mode to use Gemini Live Voice."
                    )
                }
                return
            }
            if (AppPreferences.getEffectiveApiKey(appCtx).isBlank()) {
                _uiState.update {
                    it.copy(
                        status = LiveVoiceStatus.ERROR,
                        errorMessage = "Add your Gemini API key in Settings before starting live voice."
                    )
                }
                return
            }

            val intent = Intent(appCtx, LiveVoiceService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(appCtx, intent)
        }

        fun pause(context: Context) {
            if (!_uiState.value.isActive) return
            val intent = Intent(context.applicationContext, LiveVoiceService::class.java).apply {
                action = ACTION_PAUSE
            }
            context.applicationContext.startService(intent)
        }

        fun resume(context: Context) {
            if (!_uiState.value.isActive) {
                start(context)
                return
            }
            val intent = Intent(context.applicationContext, LiveVoiceService::class.java).apply {
                action = ACTION_RESUME
            }
            context.applicationContext.startService(intent)
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            if (_uiState.value.isActive) {
                val intent = Intent(appCtx, LiveVoiceService::class.java).apply {
                    action = ACTION_STOP
                }
                runCatching { appCtx.startService(intent) }
            }
            _uiState.update {
                it.copy(
                    status = LiveVoiceStatus.IDLE,
                    micLevel = 0f,
                    liveUserTranscript = "",
                    liveAssistantTranscript = "",
                    errorMessage = null
                )
            }
        }

        fun reloadSettings(context: Context) {
            val appCtx = context.applicationContext
            val voice = AppPreferences.getLiveVoiceName(appCtx)
            val sensitivity = NoiseSensitivity.fromPreference(AppPreferences.getLiveNoiseSensitivity(appCtx))
            _uiState.update {
                it.copy(voiceName = voice, noiseSensitivity = sensitivity)
            }
            if (_uiState.value.isActive) {
                val intent = Intent(appCtx, LiveVoiceService::class.java).apply {
                    action = ACTION_RELOAD_SETTINGS
                }
                runCatching { appCtx.startService(intent) }
            }
        }

        fun clearError() {
            _uiState.update { state ->
                if (state.status == LiveVoiceStatus.ERROR) {
                    state.copy(status = LiveVoiceStatus.IDLE, errorMessage = null)
                } else {
                    state.copy(errorMessage = null)
                }
            }
        }

        internal fun resetStateForTesting() {
            _uiState.value = LiveVoiceUiState()
        }
    }

    private val sessionActive = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)

    @Volatile private var audioEngine: LiveVoiceAudioEngine? = null
    @Volatile private var geminiClient: GeminiLiveSessionClient? = null
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val transcriptLock = Any()
    private val userTranscriptBuffer = StringBuilder()
    private val assistantTranscriptBuffer = StringBuilder()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSessionAndSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                handlePause()
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                handleResume()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_SETTINGS -> {
                handleReloadSettings()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                handleStart()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        teardownSession(clearError = false)
        super.onDestroy()
    }

    private fun handleStart() {
        if (!PermissionsManager.hasRecordAudioPermission(this)) {
            publishError("Microphone permission is required for live voice.")
            stopSelf()
            return
        }

        if (AppPreferences.isOfflineFallbackEnabled(this)) {
            publishError("Disable Offline Mode to use Gemini Live Voice.")
            stopSelf()
            return
        }

        val apiKey = AppPreferences.getEffectiveApiKey(this)
        if (apiKey.isBlank()) {
            publishError("Add your Gemini API key in Settings before starting live voice.")
            stopSelf()
            return
        }

        val voiceName = AppPreferences.getLiveVoiceName(this)
        val sensitivity = NoiseSensitivity.fromPreference(AppPreferences.getLiveNoiseSensitivity(this))

        if (!promoteToForeground(LiveVoiceStatus.CONNECTING, voiceName)) {
            publishError("Microphone foreground service could not start. Verify Microphone permission.")
            stopSelf()
            return
        }

        // Strict single-session guard: if already running and paused, resume; if active, keep running.
        if (!sessionActive.compareAndSet(false, true)) {
            if (isPaused.get()) {
                handleResume()
            }
            return
        }

        isPaused.set(false)
        clearTranscriptBuffers()
        _uiState.update {
            it.copy(
                status = LiveVoiceStatus.CONNECTING,
                micLevel = 0f,
                voiceName = voiceName,
                noiseSensitivity = sensitivity,
                activeModel = GeminiModelRegistry.LIVE_VOICE_PRIMARY_MODEL,
                liveUserTranscript = "",
                liveAssistantTranscript = "",
                errorMessage = null
            )
        }

        registerNetworkCallback()

        val systemInstruction = SystemPrompt.buildLiveVoiceSystemPrompt(
            preferredLanguageCode = AppPreferences.getLanguage(this)
        )

        val client = GeminiLiveSessionClient(
            apiKey = apiKey,
            voiceName = voiceName,
            systemInstruction = systemInstruction,
            noiseSensitivity = sensitivity,
            onEvent = ::handleGeminiEvent
        )
        geminiClient = client

        val engine = LiveVoiceAudioEngine(
            context = this,
            initialSensitivity = sensitivity,
            onSpeechFrames = { frames ->
                if (!isPaused.get()) {
                    frames.forEach { pcm -> geminiClient?.sendPcm16k(pcm) }
                }
            },
            onLocalBargeIn = {
                if (!isPaused.get()) {
                    _uiState.update { state ->
                        if (state.status == LiveVoiceStatus.SPEAKING) {
                            state.copy(status = LiveVoiceStatus.LISTENING)
                        } else {
                            state
                        }
                    }
                    updateNotification(LiveVoiceStatus.LISTENING)
                }
            },
            onMicLevel = { level ->
                _uiState.update { it.copy(micLevel = if (isPaused.get()) 0f else level) }
            },
            onPlaybackStateChanged = { speaking ->
                if (!sessionActive.get() || isPaused.get()) return@LiveVoiceAudioEngine
                val targetStatus = if (speaking) LiveVoiceStatus.SPEAKING else LiveVoiceStatus.LISTENING
                _uiState.update { state ->
                    if (state.status == LiveVoiceStatus.LISTENING || state.status == LiveVoiceStatus.SPEAKING) {
                        state.copy(status = targetStatus)
                    } else {
                        state
                    }
                }
                updateNotification(targetStatus)
            },
            onCaptureError = { errorMsg ->
                publishError(errorMsg)
                stopSessionAndSelf(preserveError = true)
            }
        )
        audioEngine = engine

        if (!engine.start()) {
            stopSessionAndSelf(preserveError = true)
            return
        }

        client.connect()
    }

    private fun handlePause() {
        if (!sessionActive.get() || isPaused.getAndSet(true)) return
        audioEngine?.interruptPlaybackNow()
        audioEngine?.pauseCaptureOnly()
        _uiState.update {
            it.copy(status = LiveVoiceStatus.PAUSED, micLevel = 0f)
        }
        updateNotification(LiveVoiceStatus.PAUSED)
    }

    private fun handleResume() {
        if (!sessionActive.get()) {
            handleStart()
            return
        }
        if (!PermissionsManager.hasRecordAudioPermission(this)) {
            publishError("Microphone permission was revoked.")
            stopSessionAndSelf(preserveError = true)
            return
        }
        if (!isPaused.compareAndSet(true, false)) return

        val started = audioEngine?.startCaptureOnly() == true
        if (!started) {
            stopSessionAndSelf(preserveError = true)
            return
        }
        _uiState.update {
            it.copy(status = LiveVoiceStatus.LISTENING, errorMessage = null)
        }
        updateNotification(LiveVoiceStatus.LISTENING)
    }

    private fun handleReloadSettings() {
        val voiceName = AppPreferences.getLiveVoiceName(this)
        val sensitivity = NoiseSensitivity.fromPreference(AppPreferences.getLiveNoiseSensitivity(this))
        val prevVoice = _uiState.value.voiceName

        audioEngine?.setNoiseSensitivity(sensitivity)
        _uiState.update {
            it.copy(voiceName = voiceName, noiseSensitivity = sensitivity)
        }

        if (sessionActive.get() && !prevVoice.equals(voiceName, ignoreCase = true)) {
            // Reconnect seamlessly with saved resumption handle to apply the newly chosen voice.
            audioEngine?.interruptPlaybackNow()
            _uiState.update { it.copy(status = LiveVoiceStatus.RECONNECTING) }
            updateNotification(LiveVoiceStatus.RECONNECTING)
            geminiClient?.reconnectWithNewConfig(newVoiceName = voiceName, newSensitivity = sensitivity)
        }
    }

    private fun handleGeminiEvent(event: GeminiLiveEvent) {
        if (!sessionActive.get()) return
        when (event) {
            is GeminiLiveEvent.Connected -> {
                val target = if (isPaused.get()) LiveVoiceStatus.PAUSED else LiveVoiceStatus.LISTENING
                _uiState.update {
                    it.copy(
                        status = target,
                        activeModel = event.model,
                        errorMessage = null
                    )
                }
                updateNotification(target)
            }
            is GeminiLiveEvent.AudioChunk -> {
                if (!isPaused.get()) {
                    audioEngine?.enqueuePlaybackPcm(event.pcmBytes)
                }
            }
            is GeminiLiveEvent.Interrupted -> {
                audioEngine?.interruptPlaybackNow()
                finalizeTranscriptTurnIfNeeded()
                if (!isPaused.get()) {
                    _uiState.update { it.copy(status = LiveVoiceStatus.LISTENING) }
                    updateNotification(LiveVoiceStatus.LISTENING)
                }
            }
            is GeminiLiveEvent.TurnComplete -> {
                audioEngine?.markModelTurnComplete()
                finalizeTranscriptTurnIfNeeded()
            }
            is GeminiLiveEvent.InputTranscript -> {
                val updated = synchronized(transcriptLock) {
                    userTranscriptBuffer.append(event.text)
                    userTranscriptBuffer.toString().trim()
                }
                _uiState.update { it.copy(liveUserTranscript = updated) }
            }
            is GeminiLiveEvent.OutputTranscript -> {
                val updated = synchronized(transcriptLock) {
                    assistantTranscriptBuffer.append(event.text)
                    assistantTranscriptBuffer.toString().trim()
                }
                _uiState.update { it.copy(liveAssistantTranscript = updated) }
            }
            is GeminiLiveEvent.SessionResumptionUpdate -> {
                // Handle stored internally by GeminiLiveSessionClient
            }
            is GeminiLiveEvent.GoAway -> {
                Log.i(TAG, "Gemini Live goAway received (timeLeft=${event.timeLeft}); refreshing session.")
            }
            is GeminiLiveEvent.Reconnecting -> {
                audioEngine?.interruptPlaybackNow()
                _uiState.update {
                    it.copy(status = LiveVoiceStatus.RECONNECTING)
                }
                updateNotification(LiveVoiceStatus.RECONNECTING)
            }
            is GeminiLiveEvent.FatalError -> {
                publishError(event.message)
                stopSessionAndSelf(preserveError = true)
            }
        }
    }

    private fun finalizeTranscriptTurnIfNeeded() {
        val (userText, assistantText) = synchronized(transcriptLock) {
            val u = userTranscriptBuffer.toString().trim()
            val a = assistantTranscriptBuffer.toString().trim()
            userTranscriptBuffer.setLength(0)
            assistantTranscriptBuffer.setLength(0)
            u to a
        }
        if (userText.isEmpty() && assistantText.isEmpty()) return

        val seq = turnSequenceCounter.incrementAndGet()
        _uiState.update {
            it.copy(
                completedTurnSequence = seq,
                completedUserText = userText,
                completedAssistantText = assistantText,
                liveUserTranscript = "",
                liveAssistantTranscript = assistantText
            )
        }
    }

    private fun clearTranscriptBuffers() {
        synchronized(transcriptLock) {
            userTranscriptBuffer.setLength(0)
            assistantTranscriptBuffer.setLength(0)
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (sessionActive.get() && !isPaused.get()) {
                    geminiClient?.onNetworkAvailable()
                }
            }

            override fun onLost(network: Network) {
                if (sessionActive.get()) {
                    _uiState.update {
                        if (it.isActive && it.status != LiveVoiceStatus.PAUSED) {
                            it.copy(status = LiveVoiceStatus.RECONNECTING)
                        } else {
                            it
                        }
                    }
                    updateNotification(LiveVoiceStatus.RECONNECTING)
                }
            }
        }
        networkCallback = callback
        runCatching {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, callback)
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(callback) }
    }

    private fun publishError(message: String) {
        _uiState.update {
            it.copy(
                status = LiveVoiceStatus.ERROR,
                micLevel = 0f,
                errorMessage = message
            )
        }
    }

    private fun stopSessionAndSelf(preserveError: Boolean = false) {
        teardownSession(clearError = !preserveError)
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    private fun teardownSession(clearError: Boolean) {
        sessionActive.set(false)
        isPaused.set(false)
        unregisterNetworkCallback()

        val client = geminiClient
        geminiClient = null
        runCatching { client?.close() }

        val engine = audioEngine
        audioEngine = null
        runCatching { engine?.release() }

        clearTranscriptBuffers()

        _uiState.update { state ->
            if (clearError) {
                state.copy(
                    status = LiveVoiceStatus.IDLE,
                    micLevel = 0f,
                    liveUserTranscript = "",
                    liveAssistantTranscript = "",
                    errorMessage = null
                )
            } else {
                state.copy(
                    status = if (state.errorMessage != null) LiveVoiceStatus.ERROR else LiveVoiceStatus.IDLE,
                    micLevel = 0f
                )
            }
        }
    }

    private fun promoteToForeground(status: LiveVoiceStatus, voiceName: String): Boolean {
        return try {
            val notification = buildNotification(status, voiceName)
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
            true
        } catch (se: SecurityException) {
            Log.e(TAG, "Foreground microphone start blocked: ${se.message}")
            false
        } catch (t: Throwable) {
            Log.e(TAG, "Foreground service start failed: ${t.message}")
            false
        }
    }

    private fun updateNotification(status: LiveVoiceStatus) {
        if (!sessionActive.get()) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            nm.notify(NOTIFICATION_ID, buildNotification(status, _uiState.value.voiceName))
        }
    }

    private fun buildNotification(status: LiveVoiceStatus, voiceName: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isCurrentlyPaused = status == LiveVoiceStatus.PAUSED
        val toggleActionIntent = Intent(this, LiveVoiceService::class.java).apply {
            action = if (isCurrentlyPaused) ACTION_RESUME else ACTION_PAUSE
        }
        val togglePending = PendingIntent.getService(
            this,
            1,
            toggleActionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopActionIntent = Intent(this, LiveVoiceService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            2,
            stopActionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = when (status) {
            LiveVoiceStatus.CONNECTING -> "Connecting to Kavya Live…"
            LiveVoiceStatus.LISTENING -> "Kavya is listening"
            LiveVoiceStatus.SPEAKING -> "Kavya is speaking"
            LiveVoiceStatus.PAUSED -> "Kavya Live Voice paused"
            LiveVoiceStatus.RECONNECTING -> "Reconnecting Kavya Live…"
            LiveVoiceStatus.ERROR -> "Kavya Live Voice error"
            LiveVoiceStatus.IDLE -> "Kavya Live Voice"
        }

        val subtitle = when (status) {
            LiveVoiceStatus.PAUSED -> "Microphone muted • Tap Resume to continue"
            LiveVoiceStatus.SPEAKING -> "Voice: $voiceName • Speak anytime to interrupt"
            LiveVoiceStatus.LISTENING -> "Voice: $voiceName • Live Gemini conversation active"
            else -> "Voice: $voiceName"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(
                0,
                if (isCurrentlyPaused) "Resume" else "Pause",
                togglePending
            )
            .addAction(
                0,
                "Stop",
                stopPending
            )
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Kavya Live Voice",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Active microphone and live voice session controls for Kavya"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }
}
