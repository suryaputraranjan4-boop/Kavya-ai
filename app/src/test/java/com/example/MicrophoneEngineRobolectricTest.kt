package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.agent.MicrophoneEngine
import com.example.agent.PcmFrameProcessor
import com.example.agent.VoiceActivityDetector
import com.example.ai.GeminiLiveClient
import com.example.ai.KavyaAI
import com.example.ai.asr.OfflineSpeechRecognizer
import com.example.services.KavyaAssistantInteractionService
import com.example.services.KavyaVoiceService
import com.example.utils.SpeechSanitizer
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MicrophoneEngineRobolectricTest {

    private fun generateVoicedSpeechPcm(
        durationMs: Int,
        targetRms: Float,
        sampleRate: Int = 16000
    ): ByteArray {
        val sampleCount = (sampleRate * durationMs) / 1000
        val raw = DoubleArray(sampleCount)
        var sumSq = 0.0
        for (i in 0 until sampleCount) {
            val t = i.toDouble() / sampleRate.toDouble()
            // Voiced human formant-like harmonics (220Hz + 440Hz + 660Hz)
            val s = 0.65 * sin(2.0 * PI * 220.0 * t) +
                0.25 * sin(2.0 * PI * 440.0 * t) +
                0.10 * sin(2.0 * PI * 660.0 * t)
            raw[i] = s
            sumSq += s * s
        }
        val currentRms = kotlin.math.sqrt(sumSq / sampleCount).coerceAtLeast(1e-6)
        val scale = targetRms / currentRms
        val out = ByteArray(sampleCount * 2)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val clamped = (raw[i] * scale).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            bb.putShort(clamped.toShort())
        }
        return out
    }

    private fun generateClapBurstPcm(
        clapCount: Int,
        sampleRate: Int = 16000
    ): ByteArray {
        // Each clap: 12ms sharp percussive transient spike + exponential decay followed by 188ms gap
        val samplesPerClapCycle = (sampleRate * 200) / 1000
        val totalSamples = samplesPerClapCycle * clapCount
        val out = ByteArray(totalSamples * 2)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val rng = Random(42L)
        for (c in 0 until clapCount) {
            for (i in 0 until samplesPerClapCycle) {
                val sampleVal = if (i < 160) { // 10ms percussive burst
                    val env = exp(-i / 24.0)
                    val burst = (rng.nextDouble() * 2.0 - 1.0) * 24000.0 * env
                    burst.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                } else {
                    0
                }
                bb.putShort(sampleVal.toShort())
            }
        }
        return out
    }

    private fun generateBroadbandFanNoisePcm(
        durationMs: Int,
        amplitude: Int = 1600,
        sampleRate: Int = 16000
    ): ByteArray {
        val sampleCount = (sampleRate * durationMs) / 1000
        val out = ByteArray(sampleCount * 2)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val rng = Random(99L)
        for (i in 0 until sampleCount) {
            // Uncorrelated white/fan noise (high ZCR ~0.50, broadband spectrum)
            val s = ((rng.nextDouble() * 2.0 - 1.0) * amplitude).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            bb.putShort(s.toShort())
        }
        return out
    }

    @Test
    fun testVoiceActivityDetector_SpeechStartAndEnd() {
        var speechStarted = false
        var speechEnded = false
        var capturedUtteranceSize = 0
        var currentTime = 1000L

        val vad = VoiceActivityDetector(
            sampleRate = 16000,
            speechStartRmsThreshold = 300.0f,
            speechEndRmsThreshold = 200.0f,
            minSpeechDurationMs = 100L,
            silenceDurationMs = 300L
        )
        vad.timeProvider = { currentTime }

        vad.onSpeechStart = { speechStarted = true }
        vad.onSpeechEnd = { pcm ->
            speechEnded = true
            capturedUtteranceSize = pcm.size
        }

        // Generate silence frame (RMS = 0)
        val silenceFrame = ByteArray(640) // 20ms at 16kHz

        // Generate speech frame with high amplitude (RMS ~ 1000)
        val speechFrame = ByteArray(640)
        val buffer = ByteBuffer.wrap(speechFrame).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 320) {
            buffer.putShort(1000)
        }

        // 1. Send silence
        for (i in 0 until 10) {
            currentTime += 20L
            vad.processFrame(silenceFrame, silenceFrame.size)
        }
        assertFalse("Speech should not start on silence", speechStarted)

        // 2. Send active speech frames (> 100ms)
        for (i in 0 until 10) {
            currentTime += 20L
            vad.processFrame(speechFrame, speechFrame.size)
        }
        assertTrue("Speech start callback should fire on active speech", speechStarted)

        // 3. Send silence frames to trigger speech end (> 300ms)
        for (i in 0 until 20) {
            currentTime += 20L
            vad.processFrame(silenceFrame, silenceFrame.size)
        }
        assertTrue("Speech end callback should fire on trailing silence", speechEnded)
        assertTrue("Utterance buffer should contain captured speech", capturedUtteranceSize > 0)
    }

    @Test
    fun testVoiceActivityDetector_PlaybackGateSuppressesSpeech() {
        var speechStarted = false
        val vad = VoiceActivityDetector(speechStartRmsThreshold = 300.0f)
        vad.onSpeechStart = { speechStarted = true }

        // Enable TTS playback gate
        vad.setGated(true)

        val speechFrame = ByteArray(640)
        val buffer = ByteBuffer.wrap(speechFrame).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 320) {
            buffer.putShort(2000)
        }

        for (i in 0 until 15) {
            vad.processFrame(speechFrame, speechFrame.size)
        }

        assertFalse("Gated VAD must suppress speech detection during TTS playback", speechStarted)
    }

    @Test
    fun testPcmFrameProcessor_SubscriberDistribution() {
        val vad = VoiceActivityDetector()
        val processor = PcmFrameProcessor(vad)

        var frameReceivedCount = 0
        var receivedBytes = 0

        processor.registerSubscriber("test_sub") { frame ->
            frameReceivedCount++
            receivedBytes += frame.size
        }

        assertTrue("Processor should report active subscribers", processor.hasSubscribers())

        val testFrame = ByteArray(320) { 0x1F }
        processor.processRawFrame(testFrame, testFrame.size)

        // Give async coroutine task brief time to deliver
        Thread.sleep(50)

        assertEquals("Frame subscriber should receive frame", 1, frameReceivedCount)
        assertEquals("Frame byte count should match", 320, receivedBytes)

        processor.unregisterSubscriber("test_sub")
        assertFalse("Processor should report no active subscribers after unregister", processor.hasSubscribers())
        processor.close()
    }

    @Test
    fun testPcmFrameProcessor_StrictFifoOrderAcross60Frames() {
        val vad = VoiceActivityDetector()
        val processor = PcmFrameProcessor(vad)
        val totalFrames = 60
        val receivedOrder = Collections.synchronizedList(mutableListOf<Int>())
        val latch = CountDownLatch(totalFrames)

        processor.registerSubscriber("fifo_sub") { frame ->
            val seq = ByteBuffer.wrap(frame, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
            receivedOrder.add(seq)
            latch.countDown()
        }

        for (seq in 0 until totalFrames) {
            val frame = ByteArray(640)
            ByteBuffer.wrap(frame, 0, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(seq)
            processor.processRawFrame(frame, frame.size)
            // Keep producer paced well inside bounded capacity=32 while exercising async FIFO delivery
            if (seq % 12 == 11) {
                Thread.sleep(15)
            }
        }

        assertTrue("All $totalFrames frames should be delivered in time", latch.await(3, TimeUnit.SECONDS))
        assertEquals("Frames must arrive in strict ascending FIFO order", (0 until totalFrames).toList(), receivedOrder)

        processor.close()
        val countAfterClose = receivedOrder.size
        val extraFrame = ByteArray(640)
        processor.processRawFrame(extraFrame, extraFrame.size)
        Thread.sleep(30)
        assertEquals("Closed processor must not deliver additional frames", countAfterClose, receivedOrder.size)
    }

    @Test
    fun testVadAndConfidence_RejectClapsApplauseAndBroadbandFanNoise() {
        val vad = VoiceActivityDetector(sampleRate = 16000)
        var currentTime = 2000L
        vad.timeProvider = { currentTime }

        var triggeredSpeechEnd = 0
        vad.onSpeechEnd = { triggeredSpeechEnd++ }

        // 1. Single & repeated hand-claps / applause bursts
        val clapPcm = generateClapBurstPcm(clapCount = 6)
        assertTrue(
            "Claps/applause bursts must score below 0.20 confidence",
            vad.computeUtteranceConfidence(clapPcm) < 0.20f
        )

        val frameBytes = 1280 // 40ms
        var offset = 0
        while (offset + frameBytes <= clapPcm.size) {
            currentTime += 40L
            vad.processFrame(clapPcm.copyOfRange(offset, offset + frameBytes), frameBytes)
            offset += frameBytes
        }
        // Trailing silence
        val silence = ByteArray(frameBytes)
        repeat(25) {
            currentTime += 40L
            vad.processFrame(silence, silence.size)
        }
        assertEquals("Claps/applause must never trigger speech-end utterance", 0, triggeredSpeechEnd)

        // 2. Steady broadband fan / white noise
        vad.reset()
        val fanNoisePcm = generateBroadbandFanNoisePcm(durationMs = 1200, amplitude = 1600)
        assertTrue(
            "Steady broadband fan noise must score below 0.20 confidence",
            vad.computeUtteranceConfidence(fanNoisePcm) < 0.20f
        )
        offset = 0
        while (offset + frameBytes <= fanNoisePcm.size) {
            currentTime += 40L
            vad.processFrame(fanNoisePcm.copyOfRange(offset, offset + frameBytes), frameBytes)
            offset += frameBytes
        }
        repeat(25) {
            currentTime += 40L
            vad.processFrame(silence, silence.size)
        }
        assertEquals("Broadband fan noise must never trigger speech-end utterance", 0, triggeredSpeechEnd)
    }

    @Test
    fun testVadAndOfflineStt_AcceptSoftNormalSpeechRms380To600() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val vad = VoiceActivityDetector(sampleRate = 16000)
        var currentTime = 5000L
        vad.timeProvider = { currentTime }

        var capturedUtterance: ByteArray? = null
        vad.onSpeechEnd = { pcm -> capturedUtterance = pcm }

        // Soft speech with RMS ~ 440 (well inside 380..600 target range)
        val softSpeechPcm = generateVoicedSpeechPcm(durationMs = 600, targetRms = 440f)
        val confidence = vad.computeUtteranceConfidence(softSpeechPcm)
        assertTrue("Soft voiced speech (RMS~440) must achieve confidence >= 0.20 (was $confidence)", confidence >= 0.20f)

        val frameBytes = 1280 // 40ms
        val silence = ByteArray(frameBytes)
        repeat(6) {
            currentTime += 40L
            vad.processFrame(silence, silence.size)
        }
        var offset = 0
        while (offset + frameBytes <= softSpeechPcm.size) {
            currentTime += 40L
            vad.processFrame(softSpeechPcm.copyOfRange(offset, offset + frameBytes), frameBytes)
            offset += frameBytes
        }
        repeat(25) {
            currentTime += 40L
            vad.processFrame(silence, silence.size)
        }

        assertNotNull("Soft speech (RMS~440) must fire onSpeechEnd", capturedUtterance)
        val capturedConfidence = vad.computeUtteranceConfidence(capturedUtterance!!)
        assertTrue("Captured soft speech utterance must pass confidence gate ($capturedConfidence)", capturedConfidence >= 0.20f)

        // Verify preferOffline forwards soft speech directly to local OfflineSpeechRecognizer
        val offlineAsr = OfflineSpeechRecognizer.getInstance(context)
        val previousHook = offlineAsr.testCustomPcmTranscriber
        try {
            offlineAsr.testCustomPcmTranscriber = { _, _, _ ->
                com.example.ai.asr.OfflineAsrResult.Success(
                    transcript = "open music softly",
                    engineName = "TestWhisper",
                    languageTag = "en-US",
                    latencyMs = 12L
                )
            }
            val kavyaAI = KavyaAI(context)
            val transcript = kavyaAI.transcribeAudio(
                pcmData = capturedUtterance!!,
                sampleRate = 16000,
                languageHint = "en-US",
                preferOffline = true
            )
            assertEquals("Soft speech utterance must transcribe cleanly via preferOffline", "open music softly", transcript)
        } finally {
            offlineAsr.testCustomPcmTranscriber = previousHook
        }
    }

    @Test
    fun testRecognitionSequencing_RepeatingExactSamePhraseTwiceSucceedsBothTimes() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val engine = MicrophoneEngine.getInstance(context)
        engine.resetTranscriptDeduplicationForTesting()
        engine.setSleeping(false)

        val firstStartSeq = engine.currentTranscriptSequence()
        val firstWait = async {
            withTimeoutOrNull(2_000L) {
                engine.transcriptEvents.first { (seq, text) -> seq > firstStartSeq && text.isNotBlank() }
            }
        }
        Thread.sleep(30)
        assertTrue(engine.processRecognizedTranscript("open settings", confidence = 0.95f, nowMs = 10_000L))
        val firstEvent = firstWait.await()
        assertNotNull("First recognition must emit sequenced event", firstEvent)
        assertEquals("open settings", firstEvent!!.second)

        // Second consecutive identical spoken command (>1.1s later) must also emit a new sequence & never hang
        val secondStartSeq = engine.currentTranscriptSequence()
        val secondWait = async {
            withTimeoutOrNull(2_000L) {
                engine.transcriptEvents.first { (seq, text) -> seq > secondStartSeq && text.isNotBlank() }
            }
        }
        Thread.sleep(30)
        assertTrue(engine.processRecognizedTranscript("open settings", confidence = 0.95f, nowMs = 13_000L))
        val secondEvent = secondWait.await()
        assertNotNull("Repeated identical command must emit new sequenced event", secondEvent)
        assertEquals("open settings", secondEvent!!.second)
        assertTrue("Second sequence ID must be strictly greater than first", secondEvent.first > firstEvent.first)
    }

    @Test
    fun testSpeechSanitizer_StripsClapApplauseAndTappingTags() {
        val noiseOnlyTags = listOf(
            "[clap]",
            "[clapping]",
            "[hand clap]",
            "[applause]",
            "(applause)",
            "(clapping)",
            "[snapping]",
            "[finger snap]",
            "[tap]",
            "[tapping]",
            "(tapping)"
        )
        for (tag in noiseOnlyTags) {
            assertEquals("Pure percussive tag '$tag' must sanitize to empty", "", SpeechSanitizer.sanitize(tag))
            assertFalse("Pure percussive tag '$tag' must be rejected as command", SpeechSanitizer.isValidCommandTranscript(tag))
        }
        assertEquals(
            "Mixed command with clap/applause tags must retain clean speech",
            "play music",
            SpeechSanitizer.sanitize("play music [clap] (applause) [tapping]")
        )
    }

    @Test
    fun testAssistantSessionAllowsMicrophoneForegroundServiceOnAndroid12Plus() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(
            "Explicit fromAssistantSession=true must permit microphone FGS start",
            KavyaVoiceService.canStartMicrophoneForegroundService(context, fromAssistantSession = true)
        )
        KavyaAssistantInteractionService.setAssistantSessionActive(true)
        try {
            assertTrue(
                "Active VoiceInteractionSession must permit microphone FGS start",
                KavyaVoiceService.canStartMicrophoneForegroundService(context, fromAssistantSession = false)
            )
        } finally {
            KavyaAssistantInteractionService.setAssistantSessionActive(false)
        }
    }

    @Test
    fun testMicrophoneEngineStateAndSpeakingGate() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val engine = MicrophoneEngine.getInstance(context)

        assertEquals("Initial state should be IDLE", MicrophoneEngine.State.IDLE, engine.engineState.value)

        // Test assistant speaking gate
        engine.setAssistantSpeaking(true)
        assertEquals("State should switch to TTS_PLAYBACK when assistant speaks", MicrophoneEngine.State.TTS_PLAYBACK, engine.engineState.value)

        engine.setAssistantSpeaking(false)
        assertEquals("State should revert to IDLE when assistant finishes speaking", MicrophoneEngine.State.IDLE, engine.engineState.value)
    }

    @Test
    fun testGeminiLiveClientSubscriptionLifecycle() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val client = GeminiLiveClient(context)

        assertFalse("Client should start disconnected", client.connectionState.value)

        client.startLiveSession("test_api_key")
        assertTrue("Client state should be active after start", client.connectionState.value)

        client.stopLiveSession()
        assertFalse("Client state should be inactive after stop", client.connectionState.value)
        client.release()
    }

    @Test
    fun testMicrophoneEngine_FullDuplexBargeInInterruptsAssistantSpeech() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val engine = MicrophoneEngine.getInstance(context)
        engine.setMuted(false)

        var bargeInTriggered = false
        engine.setUserInterruptionListener {
            bargeInTriggered = true
        }

        // Simulate assistant TTS playback active
        engine.setAssistantSpeaking(true)
        assertEquals(MicrophoneEngine.State.TTS_PLAYBACK, engine.engineState.value)

        // Generate strong user speech frame (RMS ~ 2200, exceeding elevated 1.5x barge-in threshold)
        val loudSpeechFrame = ByteArray(640)
        val buffer = ByteBuffer.wrap(loudSpeechFrame).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 320) {
            buffer.putShort(2200)
        }

        // Inject frames across >150ms so VAD speech duration threshold is met during playback
        for (i in 0 until 12) {
            engine.injectPcmFrameForTest(loudSpeechFrame)
            Thread.sleep(20)
        }

        assertTrue("Full-duplex barge-in must trigger userInterruptionListener when user speaks over TTS", bargeInTriggered)
        assertEquals(
            "MicrophoneEngine must transition from TTS_PLAYBACK to SPEECH_DETECTED on barge-in",
            MicrophoneEngine.State.SPEECH_DETECTED,
            engine.engineState.value
        )

        engine.setUserInterruptionListener(null)
        engine.setAssistantSpeaking(false)
    }

    @Test
    fun testMicrophoneEngine_MuteAndUnmuteBehavior() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val engine = MicrophoneEngine.getInstance(context)

        var receivedFramesWhileMuted = 0
        engine.registerFrameSubscriber("mute_test_sub") {
            receivedFramesWhileMuted++
        }

        engine.setMuted(true)
        val speechFrame = ByteArray(640) { 0x2A }
        engine.injectPcmFrameForTest(speechFrame)
        Thread.sleep(30)
        assertEquals("No frames should be processed while microphone is muted", 0, receivedFramesWhileMuted)

        engine.setMuted(false)
        engine.injectPcmFrameForTest(speechFrame)
        Thread.sleep(30)
        assertEquals("Frames must resume flowing immediately after unmute", 1, receivedFramesWhileMuted)

        engine.unregisterFrameSubscriber("mute_test_sub")
    }
}
