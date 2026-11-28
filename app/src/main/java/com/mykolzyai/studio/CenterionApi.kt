package com.mykolzyai.studio

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Native Android client for the Centerion Supabase Edge Function.
 * The publishable key is public client configuration; user access is enforced by Supabase Auth/JWT.
 */
object CenterionApi {
    private const val AUTH_PREFS = "centerion_supabase_session"
    private const val ACCESS_TOKEN = "access_token"
    private const val REFRESH_TOKEN = "refresh_token"
    private const val EXPIRES_AT = "expires_at"
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 45_000
    private val baseUrl = BuildConfig.SUPABASE_URL.trimEnd('/')
    private val publishableKey = BuildConfig.SUPABASE_PUBLISHABLE_KEY

    @Volatile private var appContext: Context? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    fun checkHealth(): Boolean {
        val response = request("$baseUrl/functions/v1/centerion/health", "GET", null, null)
        if (response.first !in 200..299) return false
        return runCatching { JSONObject(response.second).optString("status") == "ok" }.getOrDefault(false)
    }

    fun sendMessage(message: String): String {
        val context = requireContext()
        val payload = JSONObject()
            .put("message", message)
            .put("options", JSONObject().put("use_memory", true))
        val response = invoke(context, "/v1/chat", "POST", payload)
        return parseFunctionResponse(response.status, response.body)
    }

    fun sendPhoto(context: Context, uri: Uri, question: String): String {
        return "Сервер Supabase подключён, но анализ изображений пока не настроен. Текстовый API доступен отдельно."
    }

    fun sendFile(context: Context, uri: Uri, question: String): String {
        return "Загрузка и анализ файлов пока не подключены к серверной функции Центериона."
    }

    fun generateCode(task: String, language: String = "python"): String {
        val context = requireContext()
        val payload = JSONObject()
            .put("query", task)
            .put("context", JSONObject().put("language", language))
        val response = invoke(context, "/v1/kernels/programming", "POST", payload)
        return parseFunctionResponse(response.status, response.body)
    }

    fun rememberFact(fact: String): String {
        val context = requireContext()
        val payload = JSONObject()
            .put("title", "Заметка Центериона")
            .put("source_path", "android/" + UUID.randomUUID().toString())
            .put("content", fact)
        val response = invoke(context, "/v1/memory", "POST", payload)
        return parseFunctionResponse(response.status, response.body, "Заметка сохранена.")
    }

    private fun requireContext(): Context =
        appContext ?: throw IllegalStateException("Не инициализирован клиент Supabase.")

    private data class HttpResult(val status: Int, val body: String)

    private fun invoke(context: Context, path: String, method: String, payload: JSONObject): HttpResult {
        var token = accessToken(context)
        var response = request(
            "$baseUrl/functions/v1/centerion$path",
            method,
            token,
            payload.toString()
        )
        if (response.first == HttpURLConnection.HTTP_UNAUTHORIZED) {
            clearSession(context)
            token = accessToken(context)
            response = request(
                "$baseUrl/functions/v1/centerion$path",
                method,
                token,
                payload.toString()
            )
        }
        return HttpResult(response.first, response.second)
    }

    @Synchronized
    private fun accessToken(context: Context): String {
        val prefs = context.getSharedPreferences(AUTH_PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis() / 1000L
        val current = prefs.getString(ACCESS_TOKEN, null).orEmpty()
        val expiresAt = prefs.getLong(EXPIRES_AT, 0L)
        if (current.isNotBlank() && expiresAt > now + 60L) return current

        val refresh = prefs.getString(REFRESH_TOKEN, null).orEmpty()
        val result = if (refresh.isNotBlank()) {
            request(
                "$baseUrl/auth/v1/token?grant_type=refresh_token",
                "POST",
                null,
                JSONObject().put("refresh_token", refresh).toString()
            )
        } else {
            request(
                "$baseUrl/auth/v1/signup",
                "POST",
                null,
                JSONObject().put("data", JSONObject().put("client", "centerion-android")).toString()
            )
        }

        if (result.first !in 200..299) {
            val detail = safeError(result.second)
            throw IllegalStateException(
                if (detail.contains("anonymous", ignoreCase = true) ||
                    detail.contains("disabled", ignoreCase = true)) {
                    "В Supabase нужно включить Anonymous Sign-Ins в Authentication → Sign In / Providers."
                } else {
                    "Не удалось создать сессию Supabase: $detail"
                }
            )
        }

        val json = JSONObject(result.second)
        val access = json.optString("access_token")
        if (access.isBlank()) throw IllegalStateException("Supabase не вернул токен доступа.")
        val refreshToken = json.optString("refresh_token")
        val lifetime = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
        prefs.edit()
            .putString(ACCESS_TOKEN, access)
            .putString(REFRESH_TOKEN, refreshToken)
            .putLong(EXPIRES_AT, now + lifetime)
            .apply()
        return access
    }

    private fun clearSession(context: Context) {
        context.getSharedPreferences(AUTH_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun request(url: String, method: String, bearer: String?, body: String?): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = method
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("apikey", publishableKey)
            connection.setRequestProperty("Accept", "application/json")
            if (bearer != null) connection.setRequestProperty("Authorization", "Bearer $bearer")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
            }.orEmpty()
            status to text
        } finally {
            connection.disconnect()
        }
    }

    private fun parseFunctionResponse(status: Int, raw: String, successMessage: String? = null): String {
        if (status !in 200..299) {
            val code = runCatching {
                JSONObject(raw).optJSONObject("error")?.optString("code").orEmpty()
            }.getOrDefault("")
            return when {
                status == 503 || code == "model_unavailable" ->
                    "Supabase подключён и принимает запросы, но языковая модель Центериона пока не подключена. Сервер не будет выдавать фиктивные ответы."
                status == 401 -> "Сессия Supabase не прошла проверку. Перезапусти приложение и попробуй снова."
                status == 429 -> "Слишком много запросов. Подожди немного и повтори."
                else -> "Ошибка сервера Центериона (HTTP $status): ${safeError(raw)}"
            }
        }
        if (successMessage != null) return successMessage
        return runCatching {
            val json = JSONObject(raw)
            when {
                json.has("answer") -> json.optString("answer")
                json.has("result") -> json.optString("result")
                json.has("memory") -> "Заметка сохранена в памяти Центериона."
                else -> raw
            }
        }.getOrDefault(raw.ifBlank { "Центерион вернул пустой ответ." })
    }

    private fun safeError(raw: String): String = runCatching {
        val json = JSONObject(raw)
        json.optString("msg").ifBlank {
            json.optString("message").ifBlank { json.optString("error_description").ifBlank { "ошибка авторизации" } }
        }.take(220)
    }.getOrDefault("ошибка авторизации")
}
