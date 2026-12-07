package com.example

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.example.ai.GeminiModelRegistry
import com.example.ai.SystemPrompt
import com.example.utils.AppPreferences
import com.example.voice.AdaptiveVoiceActivityFilter
import com.example.voice.GeminiLiveEvent
import com.example.voice.GeminiLiveSessionClient
import com.example.voice.LiveVoiceAudioEngine
import com.example.voice.LiveVoiceService
import com.example.voice.LiveVoiceStatus
import com.example.voice.NoiseSensitivity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LiveVoiceSystemTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        LiveVoiceService.resetStateForTesting()
    }

    @After
    fun tearDown() {
        LiveVoiceService.resetStateForTesting()
    }

    private fun generateSinePcm16(
        freqHz: Double,
        amplitude: Int,
        sampleRate: Int = 16_000,
        samples: Int = 320
    ): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (sin(2.0 * PI * freqHz * i / sampleRate) * amplitude).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun generateImpulsePcm16(peakAmplitude: Int, samples: Int = 320): ByteArray {
        val out = ByteArray(samples * 2)
        // Single sharp impulsive spike (desk tap / mic bump)
        val v = peakAmplitude.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        out[20] = (v and 0xFF).toByte()
        out[21] = ((v shr 8) and 0xFF).toByte()
        return out
    }

    @Test
    fun setupJson_usesVerifiedGeminiLiveProtocolAndSingleAudioModality() {
        val jsonStr = GeminiLiveSessionClient.buildSetupJson(
            model = GeminiModelRegistry.LIVE_VOICE_PRIMARY_MODEL,
            voiceName = "Aoede",
            systemInstruction = SystemPrompt.buildLiveVoiceSystemPrompt("hi"),
            noiseSensitivity = NoiseSensitivity.MEDIUM,
            resumptionHandle = "handle_abc_123"
        )
        val root = JSONObject(jsonStr)
        val setup = root.getJSONObject("setup")

        assertEquals("models/gemini-3.1-flash-live-preview", setup.getString("model"))

        val genConfig = setup.getJSONObject("generationConfig")
        val modalities = genConfig.getJSONArray("responseModalities")
        assertEquals("Live API must request AUDIO-only modality", 1, modalities.length())
        assertEquals("AUDIO", modalities.getString(0))

        val voiceName = genConfig
            .getJSONObject("speechConfig")
            .getJSONObject("voiceConfig")
            .getJSONObject("prebuiltVoiceConfig")
            .getString("voiceName")
        assertEquals("Aoede", voiceName)

        val rtConfig = setup.getJSONObject("realtimeInputConfig")
        assertEquals("START_OF_ACTIVITY_INTERRUPTS", rtConfig.getString("activityHandling"))
        val vad = rtConfig.getJSONObject("automaticActivityDetection")
        assertFalse(vad.getBoolean("disabled"))
        assertEquals(NoiseSensitivity.MEDIUM.silenceDurationMs, vad.getInt("silenceDurationMs"))

        assertTrue(setup.has("inputAudioTranscription"))
        assertTrue(setup.has("outputAudioTranscription"))
        assertEquals("handle_abc_123", setup.getJSONObject("sessionResumption").getString("handle"))
    }

    @Test
    fun realtimeAudioJson_uses16kHzPcmMimeAndValidBase64() {
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6)
        val payload = JSONObject(GeminiLiveSessionClient.buildRealtimeAudioJson(pcm))
        val audio = payload.getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
        val decoded = Base64.decode(audio.getString("data"), Base64.DEFAULT)
        assertArrayEquals(pcm, decoded)
    }

    @Test
    fun parseServerMessage_handlesSetupAudioInterruptTranscriptsAndResumption() {
        val samplePcm = byteArrayOf(10, 20, 30, 40)
        val encoded = Base64.encodeToString(samplePcm, Base64.NO_WRAP)

        val combinedMsg = JSONObject().apply {
            put("setupComplete", JSONObject())
            put("sessionResumptionUpdate", JSONObject().put("newHandle", "resume_token_9"))
            put("goAway", JSONObject().put("timeLeft", "30s"))
            put("serverContent", JSONObject().apply {
                put("interrupted", true)
                put("turnComplete", true)
                put("inputTranscription", JSONObject().put("text", "Kavya मौसम कैसा है?"))
                put("outputTranscription", JSONObject().put("text", "आज मौसम काफी साफ है।"))
                put("modelTurn", JSONObject().put("parts", org.json.JSONArray().put(
                    JSONObject().put("inlineData", JSONObject().apply {
                        put("mimeType", "audio/pcm;rate=24000")
                        put("data", encoded)
                    })
                )))
            })
        }.toString()

        val events = GeminiLiveSessionClient.parseServerMessage(
            rawJson = combinedMsg,
            activeModel = GeminiModelRegistry.LIVE_VOICE_PRIMARY_MODEL
        )

        assertTrue(events.any { it is GeminiLiveEvent.Connected && it.model == GeminiModelRegistry.LIVE_VOICE_PRIMARY_MODEL })
        assertTrue(events.any { it is GeminiLiveEvent.SessionResumptionUpdate && it.newHandle == "resume_token_9" })
        assertTrue(events.any { it is GeminiLiveEvent.GoAway && it.timeLeft == "30s" })
        assertTrue(events.any { it is GeminiLiveEvent.Interrupted })
        assertTrue(events.any { it is GeminiLiveEvent.TurnComplete })
        assertTrue(events.any { it is GeminiLiveEvent.InputTranscript && it.text.contains("मौसम") })
        assertTrue(events.any { it is GeminiLiveEvent.OutputTranscript && it.text.contains("साफ") })

        val chunk = events.filterIsInstance<GeminiLiveEvent.AudioChunk>().firstOrNull()
        assertNotNull(chunk)
        assertEquals(24_000, chunk?.sampleRateHz)
        assertArrayEquals(samplePcm, chunk?.pcmBytes)
    }

    @Test
    fun sanitizeErrorMessage_neverExposesApiKey() {
        val fakeKey = "AIzaSyD1234567890ABCDEFGHIJKLMNOPQRST"
        val raw = "WebSocket failed for https://example.com?key=$fakeKey token=$fakeKey"
        val sanitized = GeminiLiveSessionClient.sanitizeErrorMessage(raw, fakeKey)
        assertFalse("Sanitized message must never include raw API key", sanitized.contains(fakeKey))
        assertTrue(sanitized.contains("[REDACTED]"))
    }

    @Test
    fun adaptiveVad_rejectsQuietAmbientNoiseAndSingleFrameImpulses() {
        val vad = AdaptiveVoiceActivityFilter(NoiseSensitivity.MEDIUM)
        val quietHum = generateSinePcm16(freqHz = 120.0, amplitude = 95)

        // Feed steady low ambient noise (fan/room tone)
        repeat(15) {
            val decision = vad.processFrame(quietHum, isAssistantSpeaking = false)
            assertFalse("Steady ambient hum must not trigger speech", decision.isSpeechActive)
            assertTrue("Ambient noise should not transmit frames", decision.framesToSend.isEmpty())
        }

        // Single sharp impulsive tap should also be rejected (requires consecutive voiced frames + non-extreme crest)
        val impulse = generateImpulsePcm16(peakAmplitude = 18_000)
        val impulseDecision = vad.processFrame(impulse, isAssistantSpeaking = false)
        assertFalse("Single impulsive spike must not trigger speech", impulseDecision.isSpeechActive)
    }

    @Test
    fun adaptiveVad_capturesSpeechWithPreRollAndHangoverWithoutClipping() {
        val vad = AdaptiveVoiceActivityFilter(NoiseSensitivity.MEDIUM, preRollFrames = 4, hangoverFrames = 3)
        val ambient = generateSinePcm16(freqHz = 110.0, amplitude = 80)
        val speech = generateSinePcm16(freqHz = 320.0, amplitude = 1800)

        // Prime pre-roll buffer with 4 ambient frames
        repeat(4) { vad.processFrame(ambient, isAssistantSpeaking = false) }

        // Frame 1 of speech (buffered for 2-frame onset confirmation)
        val d1 = vad.processFrame(speech, isAssistantSpeaking = false)
        assertFalse(d1.isSpeechActive)

        // Frame 2 of speech triggers onset and flushes pre-roll + current frame (5 frames total)
        val d2 = vad.processFrame(speech, isAssistantSpeaking = false)
        assertTrue(d2.isSpeechActive)
        assertTrue("Onset must flush pre-roll frames to avoid word-start clipping", d2.framesToSend.size >= 4)

        // Quiet tail stays active during hangover frames to avoid word-end clipping
        val tail1 = vad.processFrame(ambient, isAssistantSpeaking = false)
        assertTrue(tail1.isSpeechActive)
        assertEquals(1, tail1.framesToSend.size)
    }

    @Test
    fun adaptiveVad_blocksLowSpeakerEchoDuringPlaybackAndTriggersBargeInOnStrongSpeech() {
        val vad = AdaptiveVoiceActivityFilter(NoiseSensitivity.MEDIUM, preRollFrames = 3)
        val ambient = generateSinePcm16(freqHz = 100.0, amplitude = 90)
        repeat(5) { vad.processFrame(ambient, isAssistantSpeaking = false) }

        // Low/moderate speaker residual while assistant is speaking must NOT false-interrupt
        val speakerLeak = generateSinePcm16(freqHz = 300.0, amplitude = 320)
        repeat(8) {
            val d = vad.processFrame(speakerLeak, isAssistantSpeaking = true)
            assertFalse("Low speaker echo must not trigger false barge-in", d.isLocalBargeIn)
        }

        // Deliberate loud human interruption triggers local barge-in after consecutive frames
        val userInterrupt = generateSinePcm16(freqHz = 280.0, amplitude = 4200)
        var triggered = false
        repeat(5) {
            val d = vad.processFrame(userInterrupt, isAssistantSpeaking = true)
            if (d.isLocalBargeIn) triggered = true
        }
        assertTrue("Deliberate human speech during playback must trigger local barge-in", triggered)
    }

    @Test
    fun audioEngine_interruptPlaybackNowIncrementsEpochImmediately() {
        var speakingCallbackCount = 0
        val engine = LiveVoiceAudioEngine(
            context = context,
            initialSensitivity = NoiseSensitivity.MEDIUM,
            onSpeechFrames = {},
            onLocalBargeIn = {},
            onMicLevel = {},
            onPlaybackStateChanged = { speakingCallbackCount++ },
            onCaptureError = {}
        )
        val before = engine.currentPlaybackEpoch()
        val after = engine.interruptPlaybackNow()
        assertEquals(before + 1L, after)
        assertFalse(engine.isAssistantCurrentlySpeaking())
        engine.release()
    }

    @Test
    fun preferences_persistLiveVoiceAndNoiseSensitivityAcrossLegacyCleanup() {
        assertEquals(GeminiModelRegistry.DEFAULT_LIVE_VOICE, AppPreferences.getLiveVoiceName(context))
        assertEquals("MEDIUM", AppPreferences.getLiveNoiseSensitivity(context))

        AppPreferences.setLiveVoiceName(context, "Leda")
        AppPreferences.setLiveNoiseSensitivity(context, "LOW")

        // Ensure legacy cleanup never wipes the new Gemini Live voice preferences
        AppPreferences.cleanupLegacyVoiceData(context)

        assertEquals("Leda", AppPreferences.getLiveVoiceName(context))
        assertEquals("LOW", AppPreferences.getLiveNoiseSensitivity(context))

        // Invalid values fall back safely
        AppPreferences.setLiveVoiceName(context, "NonExistentVoice")
        AppPreferences.setLiveNoiseSensitivity(context, "EXTREME")
        assertEquals(GeminiModelRegistry.DEFAULT_LIVE_VOICE, AppPreferences.getLiveVoiceName(context))
        assertEquals("MEDIUM", AppPreferences.getLiveNoiseSensitivity(context))
    }

    @Test
    fun liveVoiceService_rejectsStartGracefullyWhenPermissionOrOfflineGuardFails() {
        // Without RECORD_AUDIO granted in Robolectric sandbox, start() must not crash and must report clear ERROR.
        LiveVoiceService.start(context)
        val state = LiveVoiceService.uiState.value
        assertEquals(LiveVoiceStatus.ERROR, state.status)
        assertTrue(state.errorMessage?.contains("Microphone permission", ignoreCase = true) == true)

        LiveVoiceService.clearError()
        assertEquals(LiveVoiceStatus.IDLE, LiveVoiceService.uiState.value.status)
    }
}
