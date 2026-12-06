package com.example.agent

import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Production-grade Voice Activity Detector (VAD) for 16 kHz, Mono, PCM 16-bit audio.
 *
 * Key Features:
 * 1. Adaptive Noise Floor Tracking (handles quiet rooms and noisy environments).
 * 2. Pre-roll & Post-roll Buffering (prevents clipping speech onset and trailing consonants).
 * 3. Minimum Speech & Silence Duration Gating (filters out short acoustic pops/clicks).
 * 4. Language-Independent Signal Analysis (ideal for Hindi, English, Hinglish).
 * 5. Zero physical microphone ownership (pure signal processing engine).
 */
class VoiceActivityDetector(
    private val sampleRate: Int = 16000,
    private val speechStartRmsThreshold: Float = 340.0f,
    private val speechEndRmsThreshold: Float = 200.0f,
    private val minSpeechDurationMs: Long = 260L,
    private val silenceDurationMs: Long = 850L,
    private val preRollMs: Long = 300L,
    private val postRollMs: Long = 200L
) {
    companion object {
        private const val TAG = "KavyaVAD"
        private const val MIN_NOISE_FLOOR = 40.0f
        // A loud room must not raise the adaptive gate beyond normal speaking volume.
        private const val MAX_NOISE_FLOOR = 250.0f
        private const val MAX_UTTERANCE_DURATION_MS = 20000L // 20s hard cap
        private const val MIN_VOICED_FRAMES_FOR_UTTERANCE = 3
    }

    var timeProvider: () -> Long = System::currentTimeMillis

    var onSpeechStart: (() -> Unit)? = null
    var onSpeechActiveFrame: ((ByteArray) -> Unit)? = null
    var onSpeechEnd: ((ByteArray) -> Unit)? = null
    var onUserInterruption: (() -> Unit)? = null

    private val stateLock = Any()

    @Volatile private var isGated: Boolean = false
    @Volatile private var isAssistantSpeaking: Boolean = false
    @Volatile private var isSpeechDetected: Boolean = false

    private var noiseFloor: Float = 120.0f
    private var speechStartTimeMs: Long = 0L
    private var lastSpeechTimeMs: Long = 0L
    private var silenceStartTimeMs: Long = 0L

    // Pre-roll circular buffer storing raw PCM frames
    private val preRollBuffer = java.util.ArrayDeque<ByteArray>()
    private val bytesPerMs = (sampleRate * 2) / 1000 // 16kHz 16-bit mono = 32 bytes/ms
    private val maxPreRollBytes = (preRollMs * bytesPerMs).toInt()
    private var currentPreRollBytes = 0

    // Utterance accumulator
    private val utteranceStream = ByteArrayOutputStream()

    data class FrameAcousticMetrics(
        val rms: Float,
        val peak: Float,
        val crestFactor: Float,
        val zeroCrossingRate: Float,
        val zeroMeanRms: Float,
        val speechBandEnergyRatio: Float,
        val isImpulsiveClickOrPop: Boolean,
        val isBroadbandNoise: Boolean,
        val isLowFreqWindOrRumble: Boolean,
        val isSpeechLike: Boolean
    )

    private var consecutiveSpeechLikeFrames: Int = 0
    private var voicedFramesInUtterance: Int = 0
    private var peakUtteranceRms: Float = 0f

    /**
     * Explicit user mute gate.
     */
    fun setGated(gated: Boolean) {
        synchronized(stateLock) {
            if (this.isGated != gated) {
                this.isGated = gated
                if (gated) {
                    resetUtterance()
                }
            }
        }
    }

    /**
     * Informs VAD whether assistant is currently speaking for full-duplex interruption detection.
     */
    fun setAssistantSpeaking(speaking: Boolean) {
        synchronized(stateLock) {
            this.isAssistantSpeaking = speaking
            if (!speaking && isSpeechDetected && silenceStartTimeMs > 0L) {
                // Re-evaluate silence window after assistant finishes speaking
                silenceStartTimeMs = timeProvider()
            }
        }
    }

    fun isSpeechActive(): Boolean = isSpeechDetected

    fun getNoiseFloor(): Float = synchronized(stateLock) { noiseFloor }

    /**
     * Evaluates an assembled 16-bit PCM utterance and returns a real acoustic speech confidence [0f..1f].
     * Pure silence, all-zero buffers, impulsive claps/taps/applause, broadband fan noise, or steady
     * low-energy ambient hum score < 0.20f and are rejected before ever hitting STT transcription.
     */
    fun computeUtteranceConfidence(pcmData: ByteArray): Float {
        if (pcmData.size < (minSpeechDurationMs * bytesPerMs)) return 0f
        val frameBytes = (sampleRate * 2 / 25).coerceAtLeast(640) // 40ms chunks
        var totalFrames = 0
        var speechLikeFrames = 0
        var impulsiveFrames = 0
        var broadbandFrames = 0
        var currentConsecutiveSpeechFrames = 0
        var maxConsecutiveSpeechFrames = 0
        var maxRms = 0f
        var speechRmsSum = 0f
        val effectiveFloor = maxOf(getNoiseFloor(), MIN_NOISE_FLOOR)
        var offset = 0
        while (offset + frameBytes <= pcmData.size) {
            val slice = pcmData.copyOfRange(offset, offset + frameBytes)
            val m = analyzeFrameAcoustics(slice, slice.size)
            totalFrames++
            if (m.rms > maxRms) maxRms = m.rms
            if (m.isImpulsiveClickOrPop && m.rms > effectiveFloor * 1.4f) {
                impulsiveFrames++
            }
            if (m.isBroadbandNoise && m.rms > effectiveFloor * 1.4f) {
                broadbandFrames++
            }
            if (m.isSpeechLike && m.rms > maxOf(speechEndRmsThreshold, effectiveFloor * 1.45f)) {
                speechLikeFrames++
                speechRmsSum += m.rms
                currentConsecutiveSpeechFrames++
                if (currentConsecutiveSpeechFrames > maxConsecutiveSpeechFrames) {
                    maxConsecutiveSpeechFrames = currentConsecutiveSpeechFrames
                }
            } else {
                currentConsecutiveSpeechFrames = 0
            }
            offset += frameBytes
        }
        if (totalFrames == 0 || speechLikeFrames < MIN_VOICED_FRAMES_FOR_UTTERANCE) return 0f
        // Require sustained contiguous voiced speech-band continuity (rejects isolated claps/applause bursts)
        if (maxConsecutiveSpeechFrames < MIN_VOICED_FRAMES_FOR_UTTERANCE) return 0f
        // Reject utterances dominated by percussive claps/taps or steady broadband hiss/fan noise
        if (impulsiveFrames > 0 && impulsiveFrames * 2 >= speechLikeFrames) return 0.05f
        if (broadbandFrames > speechLikeFrames) return 0.05f

        val meanSpeechRms = speechRmsSum / speechLikeFrames
        val snr = meanSpeechRms / effectiveFloor
        val voicedRatio = speechLikeFrames.toFloat() / totalFrames.toFloat()
        if (maxRms < speechStartRmsThreshold * 0.75f || snr < 1.25f) return 0.15f
        val snrScore = ((snr - 1.0f) / 2.5f).coerceIn(0f, 1f)
        val ratioScore = (voicedRatio / 0.35f).coerceIn(0f, 1f)
        return (0.65f * snrScore + 0.35f * ratioScore).coerceIn(0f, 1f)
    }

    /**
     * Processes a single 16-bit PCM mono audio frame.
     * State mutations are protected by [stateLock], while all external callbacks are invoked
     * strictly outside [stateLock] to prevent deadlocks or audio-thread stalls.
     */
    fun processFrame(frame: ByteArray, length: Int) {
        if (isGated || length <= 0) return

        val metrics = analyzeFrameAcoustics(frame, length)
        val rms = metrics.rms
        val now = timeProvider()
        val frameCopy = frame.copyOf(length)

        var triggerInterruption = false
        var triggerSpeechStart = false
        var activeFramePayload: ByteArray? = null
        var completedUtterancePayload: ByteArray? = null

        synchronized(stateLock) {
            if (isGated) return

            // Adaptive noise floor update (only when no active speech is detected and assistant is silent)
            // Impulsive clicks/pops must never inflate the steady-state ambient noise floor.
            if (!isSpeechDetected && !isAssistantSpeaking && !metrics.isImpulsiveClickOrPop) {
                if (!metrics.isSpeechLike || rms < (noiseFloor * 1.8f)) {
                    noiseFloor = if (rms <= noiseFloor) {
                        (0.95f * noiseFloor + 0.05f * rms).coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
                    } else {
                        val clampedTarget = minOf(rms, noiseFloor * 2.5f)
                        (0.985f * noiseFloor + 0.015f * clampedTarget).coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
                    }
                }
            }

            // When assistant is speaking, raise onset threshold to prevent speaker echo false-starts
            // Hardware AEC/NoiseSuppressor already reduce speaker echo. Do not raise
            // the software gate so high that normal user speech cannot interrupt TTS.
            val startMultiplier = if (isAssistantSpeaking) 1.45f else 1.55f
            val dynamicStartThreshold = maxOf(
                speechStartRmsThreshold * (if (isAssistantSpeaking) 0.85f else 0.90f),
                noiseFloor * startMultiplier
            )
            val dynamicEndThreshold = maxOf(speechEndRmsThreshold * 0.85f, noiseFloor * 1.20f)

            val isValidSpeechFrame = rms > dynamicStartThreshold && metrics.isSpeechLike

            if (!isSpeechDetected) {
                // Buffer pre-roll frames
                preRollBuffer.addLast(frameCopy)
                currentPreRollBytes += length
                while (currentPreRollBytes > maxPreRollBytes && preRollBuffer.isNotEmpty()) {
                    val removed = preRollBuffer.removeFirst()
                    currentPreRollBytes -= removed.size
                }

                if (isValidSpeechFrame) {
                    consecutiveSpeechLikeFrames++
                    val effectiveMinSpeechMs = if (isAssistantSpeaking) 160L else minSpeechDurationMs
                    if (speechStartTimeMs == 0L) {
                        speechStartTimeMs = now
                    } else if (consecutiveSpeechLikeFrames >= 3 && now - speechStartTimeMs >= effectiveMinSpeechMs) {
                        // Confirmed sustained human speech start
                        isSpeechDetected = true
                        lastSpeechTimeMs = now
                        silenceStartTimeMs = 0L
                        voicedFramesInUtterance = consecutiveSpeechLikeFrames
                        peakUtteranceRms = rms
                        Log.d(
                            TAG,
                            "Speech START detected (RMS=%.1f, Floor=%.1f, ZCR=%.3f, Crest=%.2f, AssistantSpeaking=%b)".format(
                                rms,
                                noiseFloor,
                                metrics.zeroCrossingRate,
                                metrics.crestFactor,
                                isAssistantSpeaking
                            )
                        )

                        // Flush pre-roll buffer into utterance stream
                        utteranceStream.reset()
                        for (bufferedFrame in preRollBuffer) {
                            utteranceStream.write(bufferedFrame)
                        }
                        preRollBuffer.clear()
                        currentPreRollBytes = 0

                        if (isAssistantSpeaking) {
                            Log.i(TAG, "User interrupted assistant speaking!")
                            triggerInterruption = true
                        }
                        triggerSpeechStart = true
                    }
                } else {
                    consecutiveSpeechLikeFrames = 0
                    speechStartTimeMs = 0L
                }
            } else {
                // Active speech state
                utteranceStream.write(frameCopy)
                activeFramePayload = frameCopy
                if (rms > peakUtteranceRms) peakUtteranceRms = rms

                if (rms > dynamicEndThreshold && metrics.isSpeechLike) {
                    voicedFramesInUtterance++
                    lastSpeechTimeMs = now
                    silenceStartTimeMs = 0L
                } else {
                    if (silenceStartTimeMs == 0L) {
                        silenceStartTimeMs = now
                    }
                }

                val currentUtteranceDurationMs = now - (speechStartTimeMs.takeIf { it > 0 } ?: now)
                val elapsedSilenceMs = if (silenceStartTimeMs > 0L) now - silenceStartTimeMs else 0L

                if (elapsedSilenceMs >= silenceDurationMs || currentUtteranceDurationMs >= MAX_UTTERANCE_DURATION_MS) {
                    val voicedCount = voicedFramesInUtterance
                    val peakRms = peakUtteranceRms
                    val completedUtterance = utteranceStream.toByteArray()
                    resetUtterance()

                    val hasSubstantialSpeech = completedUtterance.size >= (minSpeechDurationMs * bytesPerMs) &&
                        voicedCount >= MIN_VOICED_FRAMES_FOR_UTTERANCE &&
                        peakRms >= speechStartRmsThreshold
                    if (hasSubstantialSpeech) {
                        Log.d(TAG, "Speech END accepted (duration=${currentUtteranceDurationMs}ms, voicedFrames=$voicedCount, peakRms=$peakRms)")
                        completedUtterancePayload = completedUtterance
                    } else {
                        Log.d(TAG, "Discarded low-energy/short non-speech segment (voicedFrames=$voicedCount, peakRms=$peakRms)")
                    }
                }
            }
        }

        // Dispatch callbacks strictly outside stateLock
        if (triggerInterruption) {
            onUserInterruption?.invoke()
        }
        if (triggerSpeechStart) {
            onSpeechStart?.invoke()
        }
        activeFramePayload?.let { onSpeechActiveFrame?.invoke(it) }
        completedUtterancePayload?.let { onSpeechEnd?.invoke(it) }
    }

    fun reset() {
        synchronized(stateLock) {
            resetUtterance()
            noiseFloor = 120.0f
        }
    }

    private fun resetUtterance() {
        isSpeechDetected = false
        consecutiveSpeechLikeFrames = 0
        voicedFramesInUtterance = 0
        peakUtteranceRms = 0f
        speechStartTimeMs = 0L
        lastSpeechTimeMs = 0L
        silenceStartTimeMs = 0L
        preRollBuffer.clear()
        currentPreRollBytes = 0
        utteranceStream.reset()
    }

    /**
     * Computes RMS, Peak, Crest Factor, Zero-Crossing Rate (ZCR), intra-frame attack/decay envelope,
     * and first-difference speech-band energy ratio to reject claps, applause, keyboard clicks,
     * mic pops, broadband white/fan noise, and low-frequency wind.
     */
    fun analyzeFrameAcoustics(pcmBytes: ByteArray, length: Int = pcmBytes.size): FrameAcousticMetrics {
        val sampleCount = length / 2
        if (sampleCount <= 1) {
            return FrameAcousticMetrics(
                rms = 0f,
                peak = 0f,
                crestFactor = 0f,
                zeroCrossingRate = 0f,
                zeroMeanRms = 0f,
                speechBandEnergyRatio = 0f,
                isImpulsiveClickOrPop = false,
                isBroadbandNoise = false,
                isLowFreqWindOrRumble = false,
                isSpeechLike = false
            )
        }

        val buffer = ByteBuffer.wrap(pcmBytes, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        var sumSquares = 0.0
        var sumSamples = 0.0
        var peakAbs = 0f
        var zeroCrossings = 0
        var diffSquares = 0.0
        var prevSample = 0f

        val samples = FloatArray(sampleCount)
        for (i in 0 until sampleCount) {
            val s = buffer.short.toFloat()
            samples[i] = s
            sumSamples += s
            sumSquares += (s * s).toDouble()
            val absS = kotlin.math.abs(s)
            if (absS > peakAbs) peakAbs = absS
            if (i > 0) {
                if ((s >= 0f && prevSample < 0f) || (s < 0f && prevSample >= 0f)) {
                    zeroCrossings++
                }
                val diff = s - prevSample
                diffSquares += (diff * diff).toDouble()
            }
            prevSample = s
        }

        val rms = sqrt(sumSquares / sampleCount).toFloat()
        val mean = (sumSamples / sampleCount).toFloat()
        var acSumSquares = 0.0
        for (i in 0 until sampleCount) {
            val centered = samples[i] - mean
            acSumSquares += (centered * centered).toDouble()
        }
        val zeroMeanRms = sqrt(acSumSquares / sampleCount).toFloat()
        val crestFactor = if (rms > 1f) peakAbs / rms else 1f
        val zcr = zeroCrossings.toFloat() / (sampleCount - 1).coerceAtLeast(1)
        val diffRms = sqrt(diffSquares / (sampleCount - 1).coerceAtLeast(1)).toFloat()
        val speechBandEnergyRatio = if (zeroMeanRms > 1f) diffRms / zeroMeanRms else 1f

        // Detect sharp intra-frame percussive attack/decay envelope (hand claps, finger snaps, desk taps)
        var hasPercussiveEnvelope = false
        if (sampleCount >= 32 && zeroMeanRms > 50f) {
            val subCount = 4
            val subLen = sampleCount / subCount
            var minSubRms = Float.MAX_VALUE
            var maxSubRms = 0f
            for (q in 0 until subCount) {
                val startIdx = q * subLen
                val endIdx = startIdx + subLen
                var subSq = 0.0
                for (i in startIdx until endIdx) {
                    val centered = samples[i] - mean
                    subSq += (centered * centered).toDouble()
                }
                val subRms = sqrt(subSq / subLen).toFloat()
                if (subRms < minSubRms) minSubRms = subRms
                if (subRms > maxSubRms) maxSubRms = subRms
            }
            val envelopeRatio = maxSubRms / minSubRms.coerceAtLeast(1f)
            hasPercussiveEnvelope = maxSubRms > 120f && envelopeRatio > 5.0f && crestFactor > 2.4f
        }

        // High-frequency sharp transient burst (clap snap / crisp tap)
        val hasHighFreqTransientSpike = zeroMeanRms > 50f && speechBandEnergyRatio > 1.35f && crestFactor > 2.6f

        // 1. Impulsive transient (hand clap, keyboard click, tap, mic pop)
        val isClickOrPop = crestFactor > 3.6f || hasPercussiveEnvelope || hasHighFreqTransientSpike

        // 2. Broadband unvoiced noise / static / fan hiss
        val isBroadbandNoise = zcr > 0.45f || (zeroMeanRms > 50f && zcr > 0.36f && speechBandEnergyRatio > 1.25f)

        // 3. Low-frequency wind / breath rumble on mic: AC signal with very low ZCR (<0.018) and sluggish derivative
        // Keep the diagnostic flag, but do not discard low-pitch human voices as wind.
        val isLowFreqWind = zeroMeanRms > 50f && zcr < 0.012f && speechBandEnergyRatio < 0.08f

        val isSpeechLike = rms > 1f && !isClickOrPop && !isBroadbandNoise

        return FrameAcousticMetrics(
            rms = rms,
            peak = peakAbs,
            crestFactor = crestFactor,
            zeroCrossingRate = zcr,
            zeroMeanRms = zeroMeanRms,
            speechBandEnergyRatio = speechBandEnergyRatio,
            isImpulsiveClickOrPop = isClickOrPop,
            isBroadbandNoise = isBroadbandNoise,
            isLowFreqWindOrRumble = isLowFreqWind,
            isSpeechLike = isSpeechLike
        )
    }
}
