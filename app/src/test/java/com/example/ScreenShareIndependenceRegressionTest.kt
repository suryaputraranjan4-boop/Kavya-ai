package com.example

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.example.services.ScreenShareManager
import com.example.ui.components.AssistantActivityState
import com.example.ui.components.PreflightCheckId
import com.example.ui.components.ScreenSharePreflightEvaluator
import com.example.utils.AppPreferences
import com.example.visual.JarvisOrbState
import com.example.visual.JarvisOverlayController
import com.example.visual.ScreenSharePresentationLevel
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScreenShareIndependenceRegressionTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ScreenShareManager.resetToIdle()
        JarvisOverlayController.stopOverlay(context)
    }

    @After
    fun tearDown() {
        ScreenShareManager.resetToIdle()
        JarvisOverlayController.stopOverlay(context)
    }

    @Test
    fun screenSharePreflight_hasZeroMicrophoneOrVoiceDependencies() {
        val snapshot = ScreenSharePreflightEvaluator.evaluate(
            overlayGranted = true,
            notificationGranted = true,
            mediaProjectionGranted = false,
            accessibilityGranted = false,
            usageAccessGranted = false,
            notificationListenerGranted = false,
            androidSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        )

        assertTrue(snapshot.canStartMediaProjection)
        assertEquals(
            setOf(
                PreflightCheckId.OVERLAY,
                PreflightCheckId.NOTIFICATION,
                PreflightCheckId.MEDIA_PROJECTION
            ),
            snapshot.allRequiredChecks.map { it.id }.toSet()
        )
        assertEquals(
            setOf(
                PreflightCheckId.ACCESSIBILITY,
                PreflightCheckId.USAGE_ACCESS,
                PreflightCheckId.NOTIFICATION_LISTENER
            ),
            snapshot.optionalChecks.map { it.id }.toSet()
        )
    }

    @Test
    fun screenSharePresentationLevels_switchCleanlyAndSyncUnifiedStage() {
        JarvisOverlayController.setExplanationLevel(ScreenSharePresentationLevel.BASIC)
        assertEquals(ScreenSharePresentationLevel.BASIC, JarvisOverlayController.activeExplanationLevel.value)

        JarvisOverlayController.setExplanationLevel(ScreenSharePresentationLevel.STANDARD)
        assertEquals(ScreenSharePresentationLevel.STANDARD, JarvisOverlayController.activeExplanationLevel.value)

        JarvisOverlayController.setExplanationLevel(ScreenSharePresentationLevel.ADVANCED)
        assertEquals(ScreenSharePresentationLevel.ADVANCED, JarvisOverlayController.activeExplanationLevel.value)
    }

    @Test
    fun overlayController_syncsAssistantActivityStateWithoutAudioSubsystem() {
        JarvisOverlayController.syncWithAssistantState(
            assistantState = AssistantActivityState.THINKING,
            isScreenSharingActive = true
        )
        assertEquals(JarvisOrbState.THINKING, JarvisOverlayController.orbState.value)

        JarvisOverlayController.syncWithAssistantState(
            assistantState = AssistantActivityState.IDLE,
            isScreenSharingActive = true
        )
        assertEquals(JarvisOrbState.SCREEN_SHARE_ACTIVE, JarvisOverlayController.orbState.value)

        JarvisOverlayController.syncWithAssistantState(
            assistantState = AssistantActivityState.IDLE,
            isScreenSharingActive = false
        )
        assertEquals(JarvisOrbState.IDLE, JarvisOverlayController.orbState.value)
    }

    @Test
    fun cleanupLegacyVoiceData_purgesObsoleteVoicePrefsAndFilesWhilePreservingApiKeys() {
        // Seed unrelated app state that MUST be preserved
        AppPreferences.setCustomApiKey(context, "AIzaTestPreserveKey12345")
        AppPreferences.setFloatingOrbEnabled(context, true)

        // Seed legacy voice/mic keys and files that MUST be purged
        val mainPrefs = context.getSharedPreferences("kavya_app_preferences", Context.MODE_PRIVATE)
        mainPrefs.edit()
            .putString("key_speech_engine", "CHATTERBOX")
            .putString("key_chatterbox_backend_url", "http://127.0.0.1:8004")
            .putBoolean("key_kavya_mic_enabled", true)
            .putString("key_active_voice_profile_id", "legacy_profile_1")
            .apply()

        val legacyProfilePrefs = context.getSharedPreferences("kavya_voice_profiles_prefs", Context.MODE_PRIVATE)
        legacyProfilePrefs.edit().putString("profiles_json", "[{\"id\":\"legacy\"}]").apply()

        val voiceSamplesDir = File(context.filesDir, "voice_studio_samples").apply { mkdirs() }
        val sampleFile = File(voiceSamplesDir, "sample.wav").apply { writeText("legacy") }
        val chatterboxDir = File(context.filesDir, "chatterbox_models").apply { mkdirs() }
        val modelFile = File(chatterboxDir, "model.bin").apply { writeText("legacy") }

        assertTrue(sampleFile.exists())
        assertTrue(modelFile.exists())

        AppPreferences.cleanupLegacyVoiceData(context)

        // Legacy voice/mic data removed
        assertFalse(mainPrefs.contains("key_speech_engine"))
        assertFalse(mainPrefs.contains("key_chatterbox_backend_url"))
        assertFalse(mainPrefs.contains("key_kavya_mic_enabled"))
        assertFalse(mainPrefs.contains("key_active_voice_profile_id"))
        assertTrue(legacyProfilePrefs.all.isEmpty())
        assertFalse(voiceSamplesDir.exists())
        assertFalse(chatterboxDir.exists())

        // Unrelated user settings preserved
        assertEquals("AIzaTestPreserveKey12345", AppPreferences.getCustomApiKey(context))
        assertTrue(AppPreferences.isFloatingOrbEnabled(context))
    }
}
