package com.example

import com.example.agent.VoiceActivityDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class VoiceConversationRegressionTest {

    private fun generateSpeechPcm(durationMs: Int, targetRms: Float): ByteArray {
        val sampleRate = 16000
        val sampleCount = sampleRate * durationMs / 1000
        val raw = DoubleArray(sampleCount)
        var sumSquares = 0.0

        for (i in 0 until sampleCount) {
            val t = i.toDouble() / sampleRate
            val sample = 0.65 * sin(2.0 * PI * 220.0 * t) +
                0.25 * sin(2.0 * PI * 440.0 * t) +
                0.10 * sin(2.0 * PI * 660.0 * t)
            raw[i] = sample
            sumSquares += sample * sample
        }

        val sourceRms = sqrt(sumSquares / sampleCount).coerceAtLeast(1e-6)
        val scale = targetRms / sourceRms
        val output = ByteArray(sampleCount * 2)
        val buffer = ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in raw) {
            buffer.putShort(
                (sample * scale).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            )
        }
        return output
    }

    private fun feed20MsFrames(
        vad: VoiceActivityDetector,
        pcm: ByteArray,
        advanceClock: () -> Unit
    ) {
        val frameBytes = 640
        var offset = 0
        while (offset + frameBytes <= pcm.size) {
            advanceClock()
            vad.processFrame(pcm.copyOfRange(offset, offset + frameBytes), frameBytes)
            offset += frameBytes
        }
    }

    @Test
    fun softUserSpeechInterruptsTtsWithoutNeedingAHighVolumeVoice() {
        var now = 10_000L
        var interruptions = 0
        val vad = VoiceActivityDetector(sampleRate = 16000)
        vad.timeProvider = { now }
        vad.onUserInterruption = { interruptions++ }
        vad.setAssistantSpeaking(true)

        val speech = generateSpeechPcm(durationMs = 600, targetRms = 440f)
        feed20MsFrames(vad, speech) { now += 20L }

        assertEquals("Normal-volume user speech must interrupt assistant playback", 1, interruptions)
        assertTrue("The user utterance must remain active after barge-in", vad.isSpeechActive())
    }

    @Test
    fun twoSeparateUtterancesAreDetectedWithoutResettingTheDetector() {
        var now = 20_000L
        var completedUtterances = 0
        val vad = VoiceActivityDetector(sampleRate = 16000)
        vad.timeProvider = { now }
        vad.onSpeechEnd = { completedUtterances++ }

        val speech = generateSpeechPcm(durationMs = 600, targetRms = 440f)
        val silence = ByteArray(640)

        repeat(2) {
            feed20MsFrames(vad, speech) { now += 20L }
            repeat(55) {
                now += 20L
                vad.processFrame(silence, silence.size)
            }
        }

        assertEquals("The same live microphone session must accept a second user turn", 2, completedUtterances)
    }
}
