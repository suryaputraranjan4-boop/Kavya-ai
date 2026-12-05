package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.example.ai.Candidate
import com.example.ai.Content
import com.example.ai.GeminiApiService
import com.example.ai.GeminiModelRegistry
import com.example.ai.GenerateContentRequest
import com.example.ai.GenerateContentResponse
import com.example.ai.Part
import com.example.ai.offline.LlamaCppEngine
import com.example.ai.providers.GeminiProvider
import com.example.data.AppDatabase
import com.example.kucp.auth.KucpOAuthManager
import com.example.kucp.model.AuthConfig
import com.example.kucp.model.AuthSchemeType
import com.example.kucp.model.ConnectorCategory
import com.example.kucp.model.ConnectorDefinition
import com.example.kucp.model.ConnectorProtocol
import com.example.kucp.security.SsrfPolicyValidator
import com.example.kucp.storage.KucpCredentialVault
import com.example.security.SecureStorage
import com.example.utils.AppPreferences
import com.example.vision.WebViewUrlAction
import com.example.vision.classifyWebViewUrl
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import java.security.UnrecoverableKeyException
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HardeningAndBugFixesTest {

    @After
    fun tearDown() {
        SecureStorage.resetForTest()
    }

    @Test
    fun geminiProviderGenerateFallsBackToOfficialModelOn404() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppPreferences.setOfflineModeEnabled(context, false)
        SecureStorage.saveSecret(context, "gemini_api_key", "AIzaSyTestFallbackKey1234567890")
        AppPreferences.setGeminiModel(context, GeminiModelRegistry.CHAT_MODEL_TIERS.first())

        val attemptedModels = mutableListOf<String>()
        val targetOfficialModel = GeminiModelRegistry.OFFICIAL_API_FALLBACK_MODELS.first()
        val fakeApiService = object : GeminiApiService {
            override suspend fun generateContent(
                model: String,
                apiKey: String,
                request: GenerateContentRequest
            ): GenerateContentResponse {
                attemptedModels.add(model)
                if (model != targetOfficialModel) {
                    val errorBody = """{"error":{"code":404,"message":"models/$model is not found"}}"""
                        .toResponseBody("application/json".toMediaType())
                    throw HttpException(retrofit2.Response.error<GenerateContentResponse>(404, errorBody))
                }
                return GenerateContentResponse(
                    candidates = listOf(
                        Candidate(
                            content = Content(
                                role = "model",
                                parts = listOf(Part(text = "Fallback success from $model"))
                            )
                        )
                    )
                )
            }

            override suspend fun generateAudioContent(
                model: String,
                apiKey: String,
                request: GenerateContentRequest
            ): GenerateContentResponse = generateContent(model, apiKey, request)

            override suspend fun generateAudioContentAlpha(
                model: String,
                apiKey: String,
                request: GenerateContentRequest
            ): GenerateContentResponse = generateContent(model, apiKey, request)
        }

        val provider = GeminiProvider(apiServiceProvider = { fakeApiService })
        val result = provider.generate("Hello Kavya", null, context)

        assertTrue("Expected fallback generation to succeed, got: ${result.error}", result.success)
        assertEquals(targetOfficialModel, result.model)
        assertEquals("Fallback success from $targetOfficialModel", result.text)
        assertTrue(
            "Expected provider to try configured primary model before falling back",
            attemptedModels.size >= 2 && attemptedModels.last() == targetOfficialModel
        )
    }

    @Test
    fun geminiProviderStreamGenerateFallsBackSilentlyOn404() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppPreferences.setOfflineModeEnabled(context, false)
        SecureStorage.saveSecret(context, "gemini_api_key", "AIzaSyTestStreamKey1234567890")
        AppPreferences.setGeminiModel(context, GeminiModelRegistry.CHAT_MODEL_TIERS.first())

        val targetOfficialModel = GeminiModelRegistry.OFFICIAL_API_FALLBACK_MODELS.first()
        val attemptedUrls = mutableListOf<String>()

        val mockHttpClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                attemptedUrls.add(url)
                if (url.contains("/models/$targetOfficialModel:")) {
                    val sse = """
                        data: {"candidates":[{"content":{"parts":[{"text":"Stream "}]}}]}

                        data: {"candidates":[{"content":{"parts":[{"text":"fallback OK"}]}}]}

                    """.trimIndent()
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(sse.toResponseBody("text/event-stream".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("""{"error":{"code":404,"message":"Model not found"}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()

        val provider = GeminiProvider(okHttpClientProvider = { mockHttpClient })
        val chunks = provider.streamGenerate("Stream hello", null, context).toList()
        val combined = chunks.joinToString("")

        assertEquals("Stream fallback OK", combined)
        assertFalse("Must not emit error text before trying fallback models", combined.contains("error", ignoreCase = true))
        assertTrue("Expected at least one 404 attempt before fallback succeeded", attemptedUrls.size >= 2)
    }

    @Test
    fun llamaCppEngineDecodesUtf8HindiAndFourByteEmojiBytesLosslessly() {
        val sample = "नमस्ते Kavya 🚀🧠✨ — हिन्दी UTF-8 परीक्षण 🇮🇳👨‍👩‍👧‍👦"
        val utf8Bytes = sample.toByteArray(Charsets.UTF_8)

        assertEquals(sample, LlamaCppEngine.decodeUtf8Bytes(utf8Bytes))
        assertEquals("", LlamaCppEngine.decodeUtf8Bytes(null))
        assertEquals("", LlamaCppEngine.decodeUtf8Bytes(ByteArray(0)))
    }

    @Test
    fun secureStorageRecoversViaFallbackWhenPrimaryKeyStoreFailsOrMismatches() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        SecureStorage.resetForTest()

        // Case 1: Primary KeyStore throws UnrecoverableKeyException
        SecureStorage.primaryKeyProviderOverride = {
            throw UnrecoverableKeyException("Simulated corrupted KeyStore alias")
        }
        val key1 = "test_keystore_unrecoverable_key"
        val secret1 = "sk-recovered-secret-value-12345"
        assertTrue(SecureStorage.saveSecret(context, key1, secret1))
        assertEquals(secret1, SecureStorage.getSecret(context, key1))

        // Case 2: Primary KeyStore encrypts with a transient key that mismatches on read-back,
        // forcing saveSecret() to recover directly via encryptWithFallback()
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        SecureStorage.primaryKeyProviderOverride = { keyGen.generateKey() }
        val key2 = "test_keystore_mismatch_key"
        val secret2 = "AIzaSyMismatchFallbackRecovery9876"
        assertTrue(SecureStorage.saveSecret(context, key2, secret2))
        assertEquals(secret2, SecureStorage.getSecret(context, key2))
    }

    @Test
    fun kucpOAuthManagerPersistsPkceSessionAcrossSimulatedProcessDeath() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppPreferences.setOfflineModeEnabled(context, false)

        val connector = ConnectorDefinition(
            id = "test_oauth_pkce_connector",
            name = "Test OAuth Connector",
            description = "PKCE persistence test connector",
            provider = "TestProvider",
            protocol = ConnectorProtocol.REST,
            category = ConnectorCategory.CUSTOM,
            baseUrl = "http://127.0.0.1:8080",
            authConfig = AuthConfig(
                AuthSchemeType.OAUTH2_PKCE,
                oauthAuthorizeUrl = "http://127.0.0.1:8080/oauth/authorize",
                oauthTokenUrl = "http://127.0.0.1:8080/oauth/token",
                oauthClientId = "test-client-id",
                oauthRedirectUri = "kavya://oauth/callback"
            ),
            isLocalDevAllowed = true
        )

        var capturedBody = ""
        val mockHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val buffer = okio.Buffer()
                req.body?.writeTo(buffer)
                capturedBody = buffer.readUtf8()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"access_token":"tok_persisted_123","refresh_token":"ref_456","expires_in":3600}""".toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        // Instance 1 creates PKCE session and persists it to SecureStorage
        val managerBeforeDeath = KucpOAuthManager(mockHttpClient, context)
        val session = managerBeforeDeath.createPkceSession(connector)

        // Simulate process death by creating a brand-new KucpOAuthManager with empty in-memory sessions
        val managerAfterRestart = KucpOAuthManager(mockHttpClient, context)
        val callbackUri = Uri.parse("kavya://oauth/callback?code=auth_code_xyz&state=${session.state}")
        val tokenResult = managerAfterRestart.handleCallbackAndExchangeCode(
            context = context,
            callbackUri = callbackUri,
            connectorResolver = { id -> if (id == connector.id) connector else null }
        )

        assertTrue("Expected PKCE exchange to succeed after restart, got error: ${tokenResult.error}", tokenResult.success)
        assertTrue(
            "Expected persisted code_verifier to be sent in token exchange request",
            capturedBody.contains("code_verifier=${session.codeVerifier}")
        )
        assertEquals(
            "tok_persisted_123",
            KucpCredentialVault.getCredential(context, connector.id, "oauth_access")
        )

        // State must be single-use (replay must fail)
        val replayResult = managerAfterRestart.handleCallbackAndExchangeCode(
            context = context,
            callbackUri = callbackUri,
            connectorResolver = { id -> if (id == connector.id) connector else null }
        )
        assertFalse("Replayed OAuth state must be rejected", replayResult.success)
    }

    @Test
    fun visionWebViewHostRejectsNonHttpSchemesAndRestrictsInternalAssetsHost() {
        assertEquals(
            WebViewUrlAction.ALLOW_INTERNAL,
            classifyWebViewUrl(Uri.parse("https://appassets.androidplatform.net/assets/vision/index.html"))
        )
        assertEquals(
            WebViewUrlAction.LAUNCH_EXTERNAL,
            classifyWebViewUrl(Uri.parse("https://example.com/docs"))
        )
        assertEquals(
            WebViewUrlAction.LAUNCH_EXTERNAL,
            classifyWebViewUrl(Uri.parse("http://example.com/guide"))
        )
        assertEquals(
            WebViewUrlAction.LAUNCH_EXTERNAL,
            classifyWebViewUrl(Uri.parse("http://appassets.androidplatform.net/assets/vision/index.html"))
        )
        assertEquals(
            WebViewUrlAction.BLOCK,
            classifyWebViewUrl(Uri.parse("intent://scan/#Intent;scheme=zxing;package=com.example;end"))
        )
        assertEquals(
            WebViewUrlAction.BLOCK,
            classifyWebViewUrl(Uri.parse("file:///data/data/com.aistudio.aiagent.kxmpzq/shared_prefs/kavya_encrypted_vault_meta.xml"))
        )
        assertEquals(
            WebViewUrlAction.BLOCK,
            classifyWebViewUrl(Uri.parse("javascript:alert(1)"))
        )
        assertEquals(
            WebViewUrlAction.BLOCK,
            classifyWebViewUrl(Uri.parse("tel:+15551234567"))
        )
        assertEquals(
            WebViewUrlAction.BLOCK,
            classifyWebViewUrl(Uri.parse("mailto:attacker@example.com"))
        )
        assertEquals(
            WebViewUrlAction.BLOCK,
            classifyWebViewUrl(Uri.parse("data:text/html,<script>alert(1)</script>"))
        )
        assertEquals(WebViewUrlAction.BLOCK, classifyWebViewUrl(null))
    }

    @Test
    fun ssrfPolicyValidatorFailsClosedWhenDnsResolutionFails() {
        val result = SsrfPolicyValidator.validateUrl(
            rawUrl = "https://definitely-unresolvable-host-kavya-ssrf-test.invalid/v1/tools",
            allowLocalDev = false,
            resolveDns = true
        )
        assertFalse("DNS resolution failure must fail closed", result.allowed)
        assertTrue(result.reason.contains("Unable to resolve", ignoreCase = true))
    }

    @Test
    fun roomMigration7To8AddsTimeZoneIdColumnAndPreservesExistingScheduledTasks() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_7_8_test_${System.nanoTime()}.db"

        val callback = object : SupportSQLiteOpenHelper.Callback(7) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS scheduled_tasks (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "title TEXT NOT NULL, " +
                        "promptOrAction TEXT NOT NULL, " +
                        "scheduleType TEXT NOT NULL, " +
                        "hour INTEGER NOT NULL, " +
                        "minute INTEGER NOT NULL, " +
                        "dayOfWeek INTEGER NOT NULL, " +
                        "isActive INTEGER NOT NULL, " +
                        "lastRunTimestamp INTEGER NOT NULL, " +
                        "nextRunTimestamp INTEGER NOT NULL, " +
                        "createdAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "INSERT INTO scheduled_tasks " +
                        "(id, title, promptOrAction, scheduleType, hour, minute, dayOfWeek, isActive, lastRunTimestamp, nextRunTimestamp, createdAt) " +
                        "VALUES ('sched-1', 'Morning Brief', 'AGENT_TASK:brief', 'AGENT_DAILY', 8, 30, -1, 1, 0, 1900000000000, 1700000000000)"
                )
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }

        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(callback)
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)

        try {
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_7_8.migrate(db)

            db.query("SELECT id, title, timeZoneId FROM scheduled_tasks WHERE id = 'sched-1'").use { cursor ->
                assertTrue("Existing scheduled_tasks row must be preserved across MIGRATION_7_8", cursor.moveToFirst())
                assertEquals("sched-1", cursor.getString(0))
                assertEquals("Morning Brief", cursor.getString(1))
                assertEquals("", cursor.getString(2))
            }

            db.execSQL(
                "INSERT INTO scheduled_tasks " +
                    "(id, title, promptOrAction, scheduleType, hour, minute, dayOfWeek, isActive, lastRunTimestamp, nextRunTimestamp, timeZoneId, createdAt) " +
                    "VALUES ('sched-2', 'IST Sync', 'AGENT_TASK:sync', 'AGENT_DAILY', 9, 0, -1, 1, 0, 1900000000000, 'Asia/Kolkata', 1700000000001)"
            )
            db.query("SELECT timeZoneId FROM scheduled_tasks WHERE id = 'sched-2'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Asia/Kolkata", cursor.getString(0))
            }
        } finally {
            helper.close()
            context.deleteDatabase(dbName)
        }
    }
}
