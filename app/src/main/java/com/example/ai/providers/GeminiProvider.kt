package com.example.ai.providers

import android.content.Context
import android.util.Log
import com.example.ai.*
import com.example.security.SecureStorage
import com.example.utils.AppPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Requirement 1: Gemini AI Provider — The primary orchestrator of Kavya.
 * Implements real network requests, streaming, and error handling.
 */
class GeminiProvider(
    private val apiServiceProvider: () -> GeminiApiService = { RetrofitClient.service },
    private val okHttpClientProvider: () -> okhttp3.OkHttpClient = { RetrofitClient.okHttpClient }
) : AIProvider {

    companion object {
        private const val TAG = "KavyaGeminiProvider"
        const val PROVIDER_ID = "gemini"

        val VERIFIED_MODELS = listOf(
            ProviderModelInfo(
                GeminiModelRegistry.DEFAULT_AGENT_MODEL,
                "Gemini 3.5 Flash Lite",
                ProviderType.GEMINI,
                listOf("reasoning", "general", "vision", "fast"),
                1048576,
                "Current default multimodal Flash Lite model",
                true
            ),
            ProviderModelInfo(
                GeminiModelRegistry.PRO_REASONING_MODEL,
                "Gemini 3.5 Pro",
                ProviderType.GEMINI,
                listOf("reasoning", "coding", "analysis", "vision"),
                1048576,
                "Flagship Gemini 3.5 model for higher-complexity reasoning",
                false
            )
        )
    }

    override val providerId: String = PROVIDER_ID
    override val displayName: String = "Google Gemini"
    override val providerType: ProviderType = ProviderType.GEMINI
    override val isPrimaryOrchestrator: Boolean = true

    override fun isConfigured(context: Context): Boolean {
        val key = getApiKey(context)
        return key.isNotBlank()
    }

    private fun getApiKey(context: Context): String {
        val secureKey = SecureStorage.getSecret(context, "gemini_api_key")
        if (secureKey.isNotBlank()) return secureKey
        return AppPreferences.getEffectiveApiKey(context)
    }

    override suspend fun validateCredentials(context: Context): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (OfflinePrivacyGuard.isStrictOfflineMode(context)) {
            return@withContext Pair(false, "Strict Offline Mode is active. Cloud credential validation is blocked.")
        }
        val key = getApiKey(context)
        if (key.isBlank()) {
            return@withContext Pair(false, "Gemini API key is not configured. Please enter your API key.")
        }
        return@withContext AppPreferences.validateGeminiApiKey(key)
    }

    override suspend fun getModels(context: Context): List<ProviderModelInfo> {
        return VERIFIED_MODELS
    }

    override suspend fun generate(
        prompt: String,
        systemInstruction: String?,
        context: Context
    ): AIProviderResult = withContext(Dispatchers.IO) {
        if (OfflinePrivacyGuard.isStrictOfflineMode(context)) {
            return@withContext AIProviderResult(
                success = false,
                text = "Strict Offline Mode is active. Cloud Gemini requests are blocked.",
                providerId = providerId,
                model = GeminiModelRegistry.DEFAULT_AGENT_MODEL,
                error = "STRICT_OFFLINE_BLOCKED"
            )
        }
        val apiKey = getApiKey(context)
        if (apiKey.isBlank()) {
            return@withContext AIProviderResult(
                success = false,
                text = "This provider is not configured. Missing Gemini API key.",
                providerId = providerId,
                model = GeminiModelRegistry.DEFAULT_AGENT_MODEL,
                error = "This provider is not configured."
            )
        }

        val models = GeminiModelRegistry.resolveApiModelFallbackChain(AppPreferences.getGeminiModel(context))

        val contents = listOf(Content(role = "user", parts = listOf(Part(text = prompt))))
        val request = GenerateContentRequest(
            contents = contents,
            systemInstruction = if (!systemInstruction.isNullOrBlank()) {
                Content(parts = listOf(Part(text = systemInstruction)))
            } else null
        )

        var lastError: String? = null
        val startTime = System.currentTimeMillis()
        val apiService = apiServiceProvider()

        for (model in models) {
            try {
                val response = apiService.generateContent(
                    model = model,
                    apiKey = apiKey,
                    request = request
                )
                val text = response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text
                val latency = System.currentTimeMillis() - startTime
                if (!text.isNullOrBlank()) {
                    return@withContext AIProviderResult(
                        success = true,
                        text = text.trim(),
                        providerId = providerId,
                        model = model,
                        latencyMs = latency
                    )
                }
            } catch (e: retrofit2.HttpException) {
                val code = e.code()
                val errBody = try { e.response()?.errorBody()?.string() } catch (_: Exception) { null }
                lastError = handleError(code, errBody)
                Log.w(TAG, "Gemini $model request failed with HTTP $code.")
                if (code == 401 || code == 403) {
                    // Authentication failure shouldn't blindly retry subsequent models
                    break
                }
            } catch (e: Exception) {
                lastError = handleError(-1, e.localizedMessage)
                Log.w(TAG, "Gemini $model request failed (${e.javaClass.simpleName}).")
            }
        }

        val latency = System.currentTimeMillis() - startTime
        return@withContext AIProviderResult(
            success = false,
            text = lastError ?: "Gemini could not generate a response.",
            providerId = providerId,
            model = models.first(),
            error = lastError,
            latencyMs = latency
        )
    }

    /**
     * Requirement 16: Real streaming using Gemini's streamGenerateContent SSE endpoint.
     */
    override fun streamGenerate(
        prompt: String,
        systemInstruction: String?,
        context: Context,
        modelOverride: String?
    ): Flow<String> = flow {
        if (OfflinePrivacyGuard.isStrictOfflineMode(context)) {
            emit("Strict Offline Mode is active. Cloud Gemini streaming is blocked.")
            return@flow
        }
        val apiKey = getApiKey(context)
        if (apiKey.isBlank()) {
            emit("This provider is not configured. Missing Gemini API key.")
            return@flow
        }

        val requestedModel = modelOverride?.ifBlank { null } ?: AppPreferences.getGeminiModel(context)
        val models = GeminiModelRegistry.resolveApiModelFallbackChain(requestedModel)

        val contentsArray = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().apply {
                    put(JSONObject().apply { put("text", prompt) })
                })
            })
        }

        val payload = JSONObject().apply {
            put("contents", contentsArray)
            if (!systemInstruction.isNullOrBlank()) {
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().apply { put("text", systemInstruction) })
                    })
                })
            }
        }

        val mediaType = "application/json; charset=utf-8".toMediaType()
        val payloadString = payload.toString()
        val client = okHttpClientProvider()
        var lastError: String? = null

        for ((index, model) in models.withIndex()) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse"
            val request = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
                .header("Accept", "text/event-stream")
                .post(payloadString.toRequestBody(mediaType))
                .build()

            try {
                var shouldRetryNextModel = false
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val code = response.code
                        val errBody = response.body?.string()
                        lastError = handleError(code, errBody)
                        val isModelNotFound = code == 404 ||
                            (code == 400 && (
                                errBody?.contains("model", ignoreCase = true) == true ||
                                    errBody?.contains("not found", ignoreCase = true) == true ||
                                    errBody?.contains("not supported", ignoreCase = true) == true
                                ))
                        if (isModelNotFound && index < models.lastIndex) {
                            Log.w(TAG, "Gemini stream $model returned HTTP $code; falling back to next model.")
                            shouldRetryNextModel = true
                            return@use
                        }
                        emit(lastError!!)
                        return@flow
                    }

                    val stream = response.body?.byteStream()
                    if (stream != null) {
                        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                            var line: String?
                            while (reader.readLine().also { line = it } != null) {
                                val l = line?.trim() ?: continue
                                if (l.startsWith("data:")) {
                                    val data = l.removePrefix("data:").trim()
                                    if (data.isBlank() || data == "[DONE]") continue
                                    try {
                                        val json = JSONObject(data)
                                        val candidates = json.optJSONArray("candidates")
                                        val first = candidates?.optJSONObject(0)
                                        val content = first?.optJSONObject("content")
                                        val parts = content?.optJSONArray("parts")
                                        if (parts != null && parts.length() > 0) {
                                            val sb = StringBuilder()
                                            for (idx in 0 until parts.length()) {
                                                val partText = parts.optJSONObject(idx)?.optString("text", "") ?: ""
                                                if (partText.isNotEmpty()) sb.append(partText)
                                            }
                                            if (sb.isNotEmpty()) {
                                                emit(sb.toString())
                                            }
                                        }
                                    } catch (ignored: Exception) {
                                        Log.w(TAG, "Skipped malformed SSE chunk: ${ignored.message}")
                                    }
                                }
                            }
                        }
                    }
                    return@flow
                }
                if (shouldRetryNextModel) continue
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                lastError = handleError(-1, e.localizedMessage)
                Log.w(TAG, "Gemini stream $model failed (${e.javaClass.simpleName}): ${e.message}")
                if (index == models.lastIndex) {
                    emit(lastError!!)
                    return@flow
                }
            }
        }

        if (!lastError.isNullOrBlank()) {
            emit(lastError!!)
        }
    }.flowOn(Dispatchers.IO)

    override fun handleError(code: Int, errorBody: String?): String {
        return when (code) {
            400 -> "Invalid API request or unsupported model parameters (400)."
            401, 403 -> "Invalid API credentials. Please verify your Gemini API key (403)."
            404 -> "Requested Gemini model was not found (404)."
            429 -> "Provider rate limit reached. Trying configured fallback if compatible."
            500, 503 -> "Google Gemini server is temporarily overloaded. Please retry."
            else -> {
                if (errorBody != null && (errorBody.contains("timeout", ignoreCase = true) || errorBody.contains("timed out", ignoreCase = true))) {
                    "Provider timed out."
                } else {
                    super.handleError(code, errorBody)
                }
            }
        }
    }
}
