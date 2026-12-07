package com.example.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * User-configurable noise rejection & microphone sensitivity level.
 * Controls both on-device adaptive VAD gating and Gemini Live automaticActivityDetection hints.
 */
enum class NoiseSensitivity(
    val label: String,
    val speechRmsMultiplier: Double,
    val minSpeechRms: Double,
    val bargeInRmsMultiplier: Double,
    val bargeInConsecutiveFrames: Int,
    val geminiStartSensitivity: String,
    val geminiEndSensitivity: String,
    val silenceDurationMs: Int
) {
    LOW(
        label = "Low",
        speechRmsMultiplier = 3.1,
        minSpeechRms = 420.0,
        bargeInRmsMultiplier = 4.2,
        bargeInConsecutiveFrames = 4,
        geminiStartSensitivity = "START_SENSITIVITY_LOW",
        geminiEndSensitivity = "END_SENSITIVITY_HIGH",
        silenceDurationMs = 550
    ),
    MEDIUM(
        label = "Medium",
        speechRmsMultiplier = 2.25,
        minSpeechRms = 240.0,
        bargeInRmsMultiplier = 3.2,
        bargeInConsecutiveFrames = 3,
        geminiStartSensitivity = "START_SENSITIVITY_HIGH",
        geminiEndSensitivity = "END_SENSITIVITY_HIGH",
        silenceDurationMs = 650
    ),
    HIGH(
        label = "High",
        speechRmsMultiplier = 1.65,
        minSpeechRms = 145.0,
        bargeInRmsMultiplier = 2.5,
        bargeInConsecutiveFrames = 2,
        geminiStartSensitivity = "START_SENSITIVITY_HIGH",
        geminiEndSensitivity = "END_SENSITIVITY_LOW",
        silenceDurationMs = 800
    );

    companion object {
        fun fromPreference(raw: String?): NoiseSensitivity {
            val normalized = raw?.trim()?.uppercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.name == normalized } ?: MEDIUM
        }
    }
}

/**
 * Result of filtering one 20ms mono 16kHz PCM16 microphone frame.
 */
data class VoiceFrameDecision(
    val framesToSend: List<ByteArray>,
    val isSpeechActive: Boolean,
    val isLocalBargeIn: Boolean,
    val normalizedLevel: Float,
    val rms: Double,
    val noiseFloorRms: Double
)

/**
 * Pure, deterministic on-device adaptive noise gate & VAD with pre-roll and hangover buffering.
 *
 * Designed to sit behind Android hardware AEC/NS/AGC:
 * - Tracks steady ambient noise (fan, AC, road hum) slowly without ratcheting up during speech.
 * - Rejects isolated single-frame impulsive spikes (desk taps, pops) using consecutive-frame confirmation.
 * - Preserves 240ms of pre-roll audio so the start of words is never clipped.
 * - Preserves 500ms of hangover audio so quiet endings of words are never cut off.
 * - Raises the threshold while Kavya's speaker is actively playing to prevent speaker-echo self-interruption
 *   while still allowing clear deliberate human barge-in.
 */
class AdaptiveVoiceActivityFilter(
    initialSensitivity: NoiseSensitivity = NoiseSensitivity.MEDIUM,
    private val preRollFrames: Int = 12,     // 12 * 20ms = 240ms pre-roll
    private val hangoverFrames: Int = 25     // 25 * 20ms = 500ms hangover
) {
    @Volatile
    var sensitivity: NoiseSensitivity = initialSensitivity

    private val preRollBuffer = ArrayDeque<ByteArray>(preRollFrames + 2)
    private var noiseFloorRms: Double = 140.0
    private var noiseInitialized: Boolean = false
    private var consecutiveVoicedFrames: Int = 0
    private var consecutiveBargeInFrames: Int = 0
    private var hangoverRemaining: Int = 0
    private var inSpeech: Boolean = false
    private var smoothedLevel: Float = 0f

    fun reset() {
        preRollBuffer.clear()
        noiseFloorRms = 140.0
        noiseInitialized = false
        consecutiveVoicedFrames = 0
        consecutiveBargeInFrames = 0
        hangoverRemaining = 0
        inSpeech = false
        smoothedLevel = 0f
    }

    fun processFrame(pcm16LeFrame: ByteArray, isAssistantSpeaking: Boolean): VoiceFrameDecision {
        val metrics = analyzePcm16(pcm16LeFrame)
        val rms = metrics.rms
        val zcr = metrics.zcr
        val crest = metrics.crestFactor

        if (!noiseInitialized) {
            noiseFloorRms = rms.coerceIn(70.0, 900.0)
            noiseInitialized = true
        }

        val currentSensitivity = sensitivity
        val speechThreshold = maxOf(
            currentSensitivity.minSpeechRms,
            noiseFloorRms * currentSensitivity.speechRmsMultiplier
        )
        val bargeInThreshold = maxOf(
            currentSensitivity.minSpeechRms * 1.9,
            noiseFloorRms * currentSensitivity.bargeInRmsMultiplier,
            speechThreshold * 1.45
        )

        // Human speech at 16 kHz sits mostly in ZCR [0.012 .. 0.42] and moderate crest factor (< 9.5).
        // Extreme single-frame impulses (claps, mic bumps) exhibit high crest + sharp non-sustained spikes.
        val plausibleVoiceBand = zcr in 0.010..0.48 && crest < 11.5
        val isVoicedCandidate = rms >= speechThreshold && plausibleVoiceBand
        val isBargeInCandidate = rms >= bargeInThreshold && plausibleVoiceBand

        val outputFrames = mutableListOf<ByteArray>()
        var localBargeIn = false

        if (isAssistantSpeaking) {
            // While Kavya is speaking, guard against acoustic echo leakage triggering false interrupts.
            hangoverRemaining = 0
            inSpeech = false
            consecutiveVoicedFrames = 0

            if (isBargeInCandidate) {
                consecutiveBargeInFrames++
            } else {
                consecutiveBargeInFrames = (consecutiveBargeInFrames - 1).coerceAtLeast(0)
            }

            if (consecutiveBargeInFrames >= currentSensitivity.bargeInConsecutiveFrames) {
                localBargeIn = true
                inSpeech = true
                hangoverRemaining = hangoverFrames
                consecutiveBargeInFrames = 0
                while (preRollBuffer.isNotEmpty()) {
                    outputFrames.add(preRollBuffer.removeFirst())
                }
                outputFrames.add(pcm16LeFrame.copyOf())
            } else {
                pushPreRoll(pcm16LeFrame)
            }
        } else {
            consecutiveBargeInFrames = 0

            if (isVoicedCandidate) {
                consecutiveVoicedFrames++
            } else {
                consecutiveVoicedFrames = 0
            }

            if (!inSpeech) {
                // Require 2 consecutive voiced frames (40ms) to filter transient taps/clicks.
                if (consecutiveVoicedFrames >= 2) {
                    inSpeech = true
                    hangoverRemaining = hangoverFrames
                    while (preRollBuffer.isNotEmpty()) {
                        outputFrames.add(preRollBuffer.removeFirst())
                    }
                    outputFrames.add(pcm16LeFrame.copyOf())
                } else {
                    pushPreRoll(pcm16LeFrame)
                    // Update noise floor slowly only on steady non-speech frames.
                    if (rms < speechThreshold * 1.15) {
                        val alpha = if (rms < noiseFloorRms) 0.08 else 0.025
                        noiseFloorRms = ((1.0 - alpha) * noiseFloorRms + alpha * rms)
                            .coerceIn(60.0, 2200.0)
                    }
                }
            } else {
                outputFrames.add(pcm16LeFrame.copyOf())
                if (isVoicedCandidate || rms >= speechThreshold * 0.72) {
                    hangoverRemaining = hangoverFrames
                } else {
                    hangoverRemaining--
                    if (hangoverRemaining <= 0) {
                        inSpeech = false
                        consecutiveVoicedFrames = 0
                    }
                }
            }
        }

        // Smooth logarithmic level in 0f..1f for fluid UI mic visualization.
        val rawNorm = if (rms <= 40.0) {
            0f
        } else {
            ((ln(rms / 40.0) / ln(6500.0 / 40.0)).toFloat()).coerceIn(0f, 1f)
        }
        smoothedLevel = if (rawNorm > smoothedLevel) {
            smoothedLevel * 0.45f + rawNorm * 0.55f
        } else {
            smoothedLevel * 0.78f + rawNorm * 0.22f
        }

        return VoiceFrameDecision(
            framesToSend = outputFrames,
            isSpeechActive = inSpeech || localBargeIn,
            isLocalBargeIn = localBargeIn,
            normalizedLevel = if (isAssistantSpeaking && !localBargeIn) (smoothedLevel * 0.35f) else smoothedLevel,
            rms = rms,
            noiseFloorRms = noiseFloorRms
        )
    }

    private fun pushPreRoll(frame: ByteArray) {
        if (preRollFrames <= 0) return
        while (preRollBuffer.size >= preRollFrames) {
            preRollBuffer.removeFirst()
        }
        preRollBuffer.addLast(frame.copyOf())
    }

    internal data class PcmMetrics(
        val rms: Double,
        val zcr: Double,
        val crestFactor: Double
    )

    companion object {
        internal fun analyzePcm16(pcm16Le: ByteArray): PcmMetrics {
            val sampleCount = pcm16Le.size / 2
            if (sampleCount <= 0) return PcmMetrics(0.0, 0.0, 0.0)

            var sumSq = 0.0
            var peak = 0
            var zeroCrossings = 0
            var prevSample = 0

            var i = 0
            while (i + 1 < pcm16Le.size) {
                val lo = pcm16Le[i].toInt() and 0xFF
                val hi = pcm16Le[i + 1].toInt()
                val sample = (hi shl 8) or lo
                val absSample = abs(sample)
                if (absSample > peak) peak = absSample
                sumSq += sample.toDouble() * sample.toDouble()
                if (i > 0 && ((sample >= 0 && prevSample < 0) || (sample < 0 && prevSample >= 0))) {
                    zeroCrossings++
                }
                prevSample = sample
                i += 2
            }

            val rms = sqrt(sumSq / sampleCount)
            val zcr = zeroCrossings.toDouble() / sampleCount.toDouble()
            val crest = if (rms > 1.0) peak.toDouble() / rms else 0.0
            return PcmMetrics(rms = rms, zcr = zcr, crestFactor = crest)
        }
    }
}

/**
 * Single cohesive full-duplex audio engine for Gemini Live Voice:
 * - Capture: 16 kHz mono PCM16 (`VOICE_COMMUNICATION`) with hardware AEC, NS, AGC + `AdaptiveVoiceActivityFilter`.
 * - Playback: 24 kHz mono PCM16 streaming `AudioTrack` with atomic epoch-based instant barge-in interruption.
 * - Routing: `AudioFocus` + dynamic `AudioDeviceCallback` supporting speakerphone, wired headsets, and Bluetooth.
 */
class LiveVoiceAudioEngine(
    private val context: Context,
    initialSensitivity: NoiseSensitivity = NoiseSensitivity.MEDIUM,
    private val onSpeechFrames: (List<ByteArray>) -> Unit,
    private val onLocalBargeIn: () -> Unit,
    private val onMicLevel: (Float) -> Unit,
    private val onPlaybackStateChanged: (Boolean) -> Unit,
    private val onCaptureError: (String) -> Unit
) {
    companion object {
        private const val TAG = "LiveVoiceAudioEngine"
        const val INPUT_SAMPLE_RATE = 16_000
        const val OUTPUT_SAMPLE_RATE = 24_000
        const val INPUT_FRAME_SAMPLES = 320      // 20 ms at 16 kHz
        const val INPUT_FRAME_BYTES = INPUT_FRAME_SAMPLES * 2
    }

    private data class PlaybackChunk(
        val epoch: Long,
        val pcm24k: ByteArray
    )

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val vadFilter = AdaptiveVoiceActivityFilter(initialSensitivity)

    private val captureRunning = AtomicBoolean(false)
    private val playbackRunning = AtomicBoolean(false)
    private val assistantSpeaking = AtomicBoolean(false)
    private val turnCompletePendingDrain = AtomicBoolean(false)

    // Epoch increments on every interruption so any queued/in-flight PCM from a cancelled turn is discarded.
    private val playbackEpoch = AtomicLong(1L)

    private val playbackChannel = Channel<PlaybackChunk>(
        capacity = 96,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val audioTrackLock = Any()
    private val audioRecordLock = Any()

    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile private var noiseSuppressor: NoiseSuppressor? = null
    @Volatile private var automaticGainControl: AutomaticGainControl? = null
    @Volatile private var captureJob: Job? = null
    @Volatile private var playbackJob: Job? = null
    @Volatile private var captureSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE

    private var savedAudioMode: Int = AudioManager.MODE_NORMAL
    private var savedSpeakerphoneOn: Boolean = false
    private var audioFocusGranted: Boolean = false
    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                interruptPlaybackNow()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                synchronized(audioTrackLock) {
                    runCatching { audioTrack?.setVolume(0.35f) }
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                synchronized(audioTrackLock) {
                    runCatching { audioTrack?.setVolume(1.0f) }
                }
            }
        }
    }

    fun setNoiseSensitivity(sensitivity: NoiseSensitivity) {
        vadFilter.sensitivity = sensitivity
    }

    fun currentPlaybackEpoch(): Long = playbackEpoch.get()

    fun isAssistantCurrentlySpeaking(): Boolean = assistantSpeaking.get()

    /**
     * Starts audio focus, communication routing, 24kHz playback consumer, and 16kHz microphone capture.
     * Safe against duplicate calls.
     */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        configureCommunicationAudioSession()
        startPlaybackPipeline()
        return startCaptureOnly()
    }

    /**
     * Starts only microphone capture (used on resume from Pause without tearing down audio focus).
     */
    @SuppressLint("MissingPermission")
    fun startCaptureOnly(): Boolean {
        if (!captureRunning.compareAndSet(false, true)) {
            return true
        }

        val minBuf = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf == AudioRecord.ERROR || minBuf == AudioRecord.ERROR_BAD_VALUE) {
            captureRunning.set(false)
            onCaptureError("Microphone audio buffer is unavailable on this device.")
            return false
        }

        val bufferSize = maxOf(minBuf * 2, INPUT_FRAME_BYTES * 8)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (se: SecurityException) {
            captureRunning.set(false)
            onCaptureError("Microphone permission was denied or revoked.")
            return false
        } catch (t: Throwable) {
            captureRunning.set(false)
            onCaptureError("Could not initialize microphone: ${t.message ?: t.javaClass.simpleName}")
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            captureRunning.set(false)
            onCaptureError("Microphone hardware failed to initialize.")
            return false
        }

        synchronized(audioRecordLock) {
            audioRecord = record
            captureSessionId = record.audioSessionId
            attachHardwareAudioEffects(record.audioSessionId)
        }

        vadFilter.reset()

        try {
            record.startRecording()
        } catch (t: Throwable) {
            captureRunning.set(false)
            releaseCaptureResourcesSync()
            onCaptureError("Microphone could not start recording: ${t.message ?: t.javaClass.simpleName}")
            return false
        }

        captureJob = scope.launch {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val frameBuffer = ByteArray(INPUT_FRAME_BYTES)
            var consecutiveReadErrors = 0

            try {
                while (isActive && captureRunning.get()) {
                    var offset = 0
                    while (offset < INPUT_FRAME_BYTES && isActive && captureRunning.get()) {
                        val read = record.read(frameBuffer, offset, INPUT_FRAME_BYTES - offset)
                        if (read > 0) {
                            offset += read
                            consecutiveReadErrors = 0
                        } else if (read == 0) {
                            // Avoid tight spin if AudioRecord returns 0 momentarily.
                            kotlinx.coroutines.delay(5)
                        } else {
                            consecutiveReadErrors++
                            Log.w(TAG, "AudioRecord.read returned error code $read")
                            if (consecutiveReadErrors >= 5) {
                                onCaptureError("Microphone capture was interrupted by the system.")
                                captureRunning.set(false)
                                break
                            }
                            kotlinx.coroutines.delay(25)
                        }
                    }

                    if (offset < INPUT_FRAME_BYTES || !captureRunning.get()) continue

                    val speakingNow = assistantSpeaking.get()
                    val decision = vadFilter.processFrame(frameBuffer, speakingNow)
                    onMicLevel(decision.normalizedLevel)

                    if (decision.isLocalBargeIn) {
                        interruptPlaybackNow()
                        onLocalBargeIn()
                    }

                    if (decision.framesToSend.isNotEmpty()) {
                        onSpeechFrames(decision.framesToSend)
                    }
                }
            } catch (_: CancellationException) {
                // Expected on pause/stop
            } catch (t: Throwable) {
                Log.e(TAG, "Capture loop error: ${t.message}")
                if (captureRunning.get()) {
                    onCaptureError("Microphone error: ${t.message ?: "unexpected failure"}")
                }
            } finally {
                onMicLevel(0f)
            }
        }
        return true
    }

    /**
     * Stops and releases `AudioRecord` cleanly (turns off system mic indicator when paused).
     * Joins the capture coroutine BEFORE calling `AudioRecord.release()` to prevent native crashes.
     */
    fun pauseCaptureOnly() {
        captureRunning.set(false)
        val job = captureJob
        captureJob = null
        synchronized(audioRecordLock) {
            runCatching { audioRecord?.stop() }
        }
        if (job != null) {
            runBlocking {
                withTimeoutOrNull(1200L) { job.cancelAndJoin() }
            }
        }
        releaseCaptureResourcesSync()
        onMicLevel(0f)
    }

    /**
     * Enqueues 24kHz mono PCM16 audio received from Gemini Live.
     * Tagged with the active playback epoch so stale chunks are never played after an interrupt.
     */
    fun enqueuePlaybackPcm(pcm24kBytes: ByteArray) {
        if (pcm24kBytes.isEmpty()) return
        turnCompletePendingDrain.set(false)
        val epoch = playbackEpoch.get()
        if (!playbackRunning.get()) {
            startPlaybackPipeline()
        }
        playbackChannel.trySend(PlaybackChunk(epoch, pcm24kBytes))
    }

    /**
     * Marks that Gemini finished generating the current audio turn; once queued chunks finish
     * writing, transitions speaking state cleanly back to false.
     */
    fun markModelTurnComplete() {
        turnCompletePendingDrain.set(true)
        if (!assistantSpeaking.get()) {
            onPlaybackStateChanged(false)
        }
    }

    /**
     * Immediately halts audible playback (barge-in or pause/stop):
     * increments the playback epoch, flushes queued chunks, and pauses+flushes AudioTrack.
     */
    fun interruptPlaybackNow(): Long {
        val nextEpoch = playbackEpoch.incrementAndGet()
        turnCompletePendingDrain.set(false)
        while (playbackChannel.tryReceive().isSuccess) {
            // Drain stale chunks immediately
        }
        synchronized(audioTrackLock) {
            val track = audioTrack
            if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                    }
                    track.flush()
                }
            }
        }
        if (assistantSpeaking.compareAndSet(true, false)) {
            onPlaybackStateChanged(false)
        }
        return nextEpoch
    }

    /**
     * Full shutdown: stops capture, stops playback, releases hardware effects, restores audio routing & focus.
     */
    fun release() {
        interruptPlaybackNow()
        pauseCaptureOnly()

        playbackRunning.set(false)
        val pJob = playbackJob
        playbackJob = null
        if (pJob != null) {
            runBlocking {
                withTimeoutOrNull(1200L) { pJob.cancelAndJoin() }
            }
        }
        synchronized(audioTrackLock) {
            runCatching {
                audioTrack?.stop()
                audioTrack?.release()
            }
            audioTrack = null
        }

        restoreAudioSession()
    }

    private fun startPlaybackPipeline() {
        if (!playbackRunning.compareAndSet(false, true)) return

        playbackJob = scope.launch {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            try {
                while (isActive && playbackRunning.get()) {
                    val chunk = withTimeoutOrNull(140L) {
                        playbackChannel.receive()
                    }

                    if (chunk == null) {
                        // Queue idle; if Gemini signaled turnComplete, conclude speaking cleanly.
                        if (turnCompletePendingDrain.get() && assistantSpeaking.compareAndSet(true, false)) {
                            turnCompletePendingDrain.set(false)
                            onPlaybackStateChanged(false)
                        }
                        continue
                    }

                    if (chunk.epoch != playbackEpoch.get()) {
                        // Stale audio from an interrupted turn — drop immediately.
                        continue
                    }

                    val track = ensureAudioTrack() ?: continue
                    if (assistantSpeaking.compareAndSet(false, true)) {
                        onPlaybackStateChanged(true)
                    }

                    synchronized(audioTrackLock) {
                        if (chunk.epoch != playbackEpoch.get()) return@synchronized
                        if (track.state == AudioTrack.STATE_INITIALIZED) {
                            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                runCatching { track.play() }
                            }
                            var written = 0
                            while (written < chunk.pcm24k.size &&
                                chunk.epoch == playbackEpoch.get() &&
                                playbackRunning.get()
                            ) {
                                val res = track.write(
                                    chunk.pcm24k,
                                    written,
                                    chunk.pcm24k.size - written,
                                    AudioTrack.WRITE_BLOCKING
                                )
                                if (res <= 0) break
                                written += res
                            }
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Expected on release
            } catch (t: Throwable) {
                Log.e(TAG, "Playback loop error: ${t.message}")
            } finally {
                if (assistantSpeaking.compareAndSet(true, false)) {
                    onPlaybackStateChanged(false)
                }
            }
        }
    }

    private fun ensureAudioTrack(): AudioTrack? {
        synchronized(audioTrackLock) {
            val existing = audioTrack
            if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) {
                return existing
            }
            val minBuf = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return null

            val bufferSize = maxOf(minBuf * 2, 4800) // ~100ms low-latency stream buffer
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(OUTPUT_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()

            val created = runCatching {
                AudioTrack(
                    attrs,
                    format,
                    bufferSize,
                    AudioTrack.MODE_STREAM,
                    AudioManager.AUDIO_SESSION_ID_GENERATE
                )
            }.getOrNull()

            if (created == null || created.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { created?.release() }
                return null
            }
            audioTrack = created
            return created
        }
    }

    private fun attachHardwareAudioEffects(sessionId: Int) {
        releaseHardwareEffectsSync()
        if (AcousticEchoCanceler.isAvailable()) {
            echoCanceler = runCatching {
                AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }.getOrNull()
        }
        if (NoiseSuppressor.isAvailable()) {
            noiseSuppressor = runCatching {
                NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }.getOrNull()
        }
        if (AutomaticGainControl.isAvailable()) {
            automaticGainControl = runCatching {
                AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }.getOrNull()
        }
        Log.d(
            TAG,
            "Hardware DSP attached: AEC=${echoCanceler?.enabled == true}, " +
                "NS=${noiseSuppressor?.enabled == true}, AGC=${automaticGainControl?.enabled == true}"
        )
    }

    private fun releaseHardwareEffectsSync() {
        runCatching { echoCanceler?.release() }
        runCatching { noiseSuppressor?.release() }
        runCatching { automaticGainControl?.release() }
        echoCanceler = null
        noiseSuppressor = null
        automaticGainControl = null
    }

    private fun releaseCaptureResourcesSync() {
        synchronized(audioRecordLock) {
            releaseHardwareEffectsSync()
            runCatching { audioRecord?.release() }
            audioRecord = null
            captureSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE
        }
    }

    private fun configureCommunicationAudioSession() {
        runCatching {
            savedAudioMode = audioManager.mode
            @Suppress("DEPRECATION")
            savedSpeakerphoneOn = audioManager.isSpeakerphoneOn

            if (!audioFocusGranted) {
                val focusResult = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                    val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(audioFocusListener)
                        .setWillPauseWhenDucked(false)
                        .build()
                    audioFocusRequest = req
                    audioManager.requestAudioFocus(req)
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.requestAudioFocus(
                        audioFocusListener,
                        AudioManager.STREAM_VOICE_CALL,
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                    )
                }
                audioFocusGranted = focusResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }

            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            updatePreferredAudioRoute()
            registerAudioDeviceCallback()
        }.onFailure {
            Log.w(TAG, "Audio session routing setup warning: ${it.message}")
        }
    }

    private fun registerAudioDeviceCallback() {
        if (audioDeviceCallback != null) return
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                updatePreferredAudioRoute()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                updatePreferredAudioRoute()
            }
        }
        audioDeviceCallback = callback
        runCatching { audioManager.registerAudioDeviceCallback(callback, null) }
    }

    private fun updatePreferredAudioRoute() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val available = audioManager.availableCommunicationDevices
                val preferred = available.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                } ?: available.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (preferred != null) {
                    audioManager.setCommunicationDevice(preferred)
                }
            } else {
                val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                val hasExternalHeadset = outputs.any {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                }
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = !hasExternalHeadset
            }
        }
    }

    private fun restoreAudioSession() {
        runCatching {
            audioDeviceCallback?.let { audioManager.unregisterAudioDeviceCallback(it) }
            audioDeviceCallback = null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = savedSpeakerphoneOn
            }
            audioManager.mode = savedAudioMode

            if (audioFocusGranted) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                    audioFocusRequest = null
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.abandonAudioFocus(audioFocusListener)
                }
                audioFocusGranted = false
            }
        }
    }
}
