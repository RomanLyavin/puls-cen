package com.pulscen.app.data

import com.pulscen.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64

data class RemoteBytes(val bytes: ByteArray, val sha: String)

class GitHubException(message: String) : Exception(message)

class AccountAlreadyExistsException : Exception("Аккаунт уже существует")

/**
 * Клиент серверной функции Supabase, которая пишет зашифрованные бандлы в
 * GitHub. Токен GitHub хранится только в секретах Supabase и в APK не попадает.
 */
class GitHubClient(private val auth: SupabaseAuth) {
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private val endpoint: String
        get() = BuildConfig.SUPABASE_URL.trimEnd('/') + "/functions/v1/puls-cen-sync"

    suspend fun getFileBytes(path: String): RemoteBytes? = withContext(Dispatchers.IO) {
        ensureConfigured()
        val encodedPath = URLEncoder.encode(path, "UTF-8")
        val response = authorizedRequest { token ->
            Request.Builder()
                .url("$endpoint?path=$encodedPath")
                .header("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .get()
                .build()
        }
        if (response.code == 404) return@withContext null
        if (!response.ok) throw GitHubException(errorMessage(response.code, response.body))
        val json = runCatching { JSONObject(response.body) }.getOrNull()
            ?: throw GitHubException("Сервис синхронизации вернул некорректный ответ")
        val content = json.optString("contentBase64")
        val sha = json.optString("sha")
        if (content.isBlank() || sha.isBlank()) {
            throw GitHubException("Сервис синхронизации вернул неполные данные")
        }
        val bytes = runCatching { Base64.getDecoder().decode(content) }.getOrNull()
            ?: throw GitHubException("Не удалось декодировать данные синхронизации")
        RemoteBytes(bytes, sha)
    }

    suspend fun putFile(
        path: String,
        bytes: ByteArray,
        message: String,
        sha: String? = null,
        createOnly: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        ensureConfigured()
        val payload = JSONObject()
            .put("path", path)
            .put("contentBase64", Base64.getEncoder().encodeToString(bytes))
            .put("message", message.take(200))
        if (!sha.isNullOrBlank()) payload.put("sha", sha)
        val bodyText = payload.toString()
        val response = authorizedRequest { token ->
            Request.Builder()
                .url(endpoint)
                .header("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .put(bodyText.toRequestBody(jsonType))
                .build()
        }
        if (response.ok) {
            return@withContext runCatching {
                JSONObject(response.body).optString("sha")
            }.getOrDefault("")
        }
        val error = runCatching { JSONObject(response.body) }.getOrNull()
        val errorCode = error?.optString("error").orEmpty()
        val detail = error?.optString("message").orEmpty()
        if (response.code == 409 || response.code == 422) {
            if (createOnly && (errorCode == "exists" || detail.contains("существует", ignoreCase = true))) {
                throw AccountAlreadyExistsException()
            }
            throw GitHubException(
                "GitHub: конфликт версий файла. Повторите синхронизацию." +
                    if (detail.isNotBlank()) " $detail" else ""
            )
        }
        throw GitHubException(errorMessage(response.code, response.body))
    }

    private fun ensureConfigured() {
        if (!SupabaseAuth.isConfigured) {
            throw GitHubException(
                "Синхронизация не настроена в сборке приложения. Обратитесь к разработчику."
            )
        }
    }

    private data class HttpResult(val code: Int, val body: String) {
        val ok: Boolean get() = code in 200..299
    }

    private suspend fun authorizedRequest(build: (String) -> Request): HttpResult {
        var token = auth.accessToken()
            ?: throw GitHubException("Нужно войти в аккаунт, чтобы синхронизировать данные")
        var result = execute(build(token))
        if (result.code == 401) {
            val refreshed = auth.accessToken(forceRefresh = true)
                ?: throw GitHubException("Сессия истекла. Войдите в аккаунт заново.")
            token = refreshed
            result = execute(build(token))
        }
        return result
    }

    private fun execute(request: Request): HttpResult {
        HttpClients.api.newCall(request).execute().use { response ->
            return HttpResult(response.code, response.body?.string().orEmpty())
        }
    }

    private fun errorMessage(code: Int, body: String): String {
        val json = runCatching { JSONObject(body) }.getOrNull()
        val apiMessage = json?.optString("message").orEmpty()
            .ifBlank { json?.optString("error_description").orEmpty() }
            .ifBlank { json?.optString("error").orEmpty() }
        val detail = apiMessage.ifBlank { body.take(200) }
        return when (code) {
            401, 403 -> "Нет доступа к синхронизации. Войдите в аккаунт заново."
            404 -> "Сервис синхронизации не найден (404)."
            409, 422 -> "GitHub: конфликт версий файла. Повторите синхронизацию."
            413 -> "Файл данных слишком большой для синхронизации."
            429 -> "Слишком много запросов. Попробуйте позже."
            in 500..599 -> "Сервис синхронизации временно недоступен. Попробуйте позже."
            else -> "Ошибка синхронизации ($code): $detail"
        }
    }
}

fun bundlePath(uid: String): String = "data/u/$uid/bundle.enc"
