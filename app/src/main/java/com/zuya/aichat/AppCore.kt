package com.zuya.aichat

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// ===== Model AI =====

data class AiModel(val displayName: String, val apiString: String)

object ModelCatalog {
    val builtIn = listOf(
        AiModel("Llama 3 8B (Gratis)", "meta-llama/llama-3-8b-instruct:free"),
        AiModel("Gemma 2 9B (Gratis)", "google/gemma-2-9b-it:free"),
        AiModel("Mistral 7B (Gratis)", "mistralai/mistral-7b-instruct:free"),
        AiModel("Claude 3 Haiku", "anthropic/claude-3-haiku"),
    )
}

// ===== Pesan chat =====

data class ChatMessage(
    val role: String, // "user" atau "assistant"
    val text: String,
    val isError: Boolean = false,
)

// ===== Penyimpanan pengaturan =====

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("zuya_ai_settings", Context.MODE_PRIVATE)

    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_API_KEY, value).apply()

    var baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL
        set(value) = prefs.edit().putString(KEY_BASE_URL, value).apply()

    var modelApiString: String
        get() = prefs.getString(KEY_MODEL, ModelCatalog.builtIn.first().apiString)
            ?: ModelCatalog.builtIn.first().apiString
        set(value) = prefs.edit().putString(KEY_MODEL, value).apply()

    var systemPrompt: String
        get() = prefs.getString(KEY_SYSTEM_PROMPT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SYSTEM_PROMPT, value).apply()

    var maxTokens: Int
        get() = prefs.getInt(KEY_MAX_TOKENS, 1024)
        set(value) = prefs.edit().putInt(KEY_MAX_TOKENS, value).apply()

    companion object {
        private const val KEY_API_KEY = "api_key"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_MODEL = "model"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"
        private const val KEY_MAX_TOKENS = "max_tokens"
        
        // URL Default sekarang diarahkan ke OpenRouter
        const val DEFAULT_BASE_URL = "https://openrouter.ai/api/v1/chat/completions"
    }
}

// ===== Pemanggil API =====

class AiClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    class ApiException(message: String) : Exception(message)

    fun sendMessage(
        apiKey: String,
        baseUrl: String,
        model: String,
        systemPrompt: String,
        maxTokens: Int,
        history: List<ChatMessage>,
    ): String {
        if (apiKey.isBlank()) throw ApiException("API key belum diisi. Buka Pengaturan dulu.")

        val messagesJson = JSONArray()
        
        // OpenRouter membutuhkan system prompt di dalam array messages
        if (systemPrompt.isNotBlank()) {
            val sysEntry = JSONObject()
            sysEntry.put("role", "system")
            sysEntry.put("content", systemPrompt)
            messagesJson.put(sysEntry)
        }

        for (message in history) {
            val entry = JSONObject()
            entry.put("role", message.role)
            entry.put("content", message.text)
            messagesJson.put(entry)
        }

        val body = JSONObject()
        body.put("model", model)
        body.put("max_tokens", maxTokens)
        body.put("messages", messagesJson)

        val request = Request.Builder()
            .url(baseUrl)
            .addHeader("Authorization", "Bearer $apiKey") // OpenRouter pakai Bearer
            .addHeader("HTTP-Referer", "https://github.com/indonesiaserverindon9-spec/ZuyaAI-Baru")
            .addHeader("X-Title", "ZuyaAI")
            .addHeader("content-type", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val reason = try {
                    JSONObject(raw).optJSONObject("error")?.optString("message")
                } catch (parseError: Exception) {
                    null
                }
                throw ApiException("HTTP ${response.code}: ${reason ?: raw.take(200)}")
            }
            return extractText(raw)
        }
    }

    private fun extractText(rawJson: String): String {
        val root = JSONObject(rawJson)
        // Format OpenRouter membalas dengan "choices"
        val choicesArray = root.optJSONArray("choices") ?: return ""
        if (choicesArray.length() > 0) {
            return choicesArray.getJSONObject(0)
                .optJSONObject("message")
                ?.optString("content") ?: ""
        }
        return ""
    }
}

// ===== ViewModel =====

class ChatViewModel(private val settings: SettingsStore) : ViewModel() {
    private val client = AiClient()

    var messages = mutableStateOf<List<ChatMessage>>(emptyList())
        private set
    var isSending by mutableStateOf(false)
        private set

    fun send(userText: String) {
        if (userText.isBlank() || isSending) return
        val userMessage = ChatMessage(role = "user", text = userText)
        messages.value = messages.value + userMessage
        isSending = true

        val historySnapshot = messages.value
        val apiKey = settings.apiKey
        val baseUrl = settings.baseUrl
        val model = settings.modelApiString
        val systemPrompt = settings.systemPrompt
        val maxTokens = settings.maxTokens

        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    client.sendMessage(
                        apiKey = apiKey,
                        baseUrl = baseUrl,
                        model = model,
                        systemPrompt = systemPrompt,
                        maxTokens = maxTokens,
                        history = historySnapshot,
                    )
                }
            }
            result.onSuccess { reply ->
                messages.value = messages.value + ChatMessage(role = "assistant", text = reply)
            }.onFailure { error ->
                messages.value = messages.value + ChatMessage(
                    role = "assistant",
                    text = "Gagal: ${error.message}",
                    isError = true,
                )
            }
            isSending = false
        }
    }
}

class ChatViewModelFactory(private val settings: SettingsStore) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        @Suppress("UNCHECKED_CAST")
        return ChatViewModel(settings) as T
    }
}

// ===== Application =====

class ZuyaApp : Application() {
    lateinit var settings: SettingsStore
        private set

    override fun onCreate() {
        super.onCreate()
        settings = SettingsStore(this)
    }
}
