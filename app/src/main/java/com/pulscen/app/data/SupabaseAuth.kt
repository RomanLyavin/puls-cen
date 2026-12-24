package com.pulscen.app.data

import com.pulscen.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

data class SupabaseSession(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMillis: Long,
    val email: String
)

class SupabaseAuthException(message: String, val code: String? = null) : Exception(message)

/**
 * Минимальный REST-клиент Supabase Auth (GoTrue): регистрация с подтверждением
 * почты кодом, вход по паролю, обновление сессии, смена пароля, выход.
 * В приложение попадает только publishable key.
 */
class SupabaseAuth(private val store: AccountStore) {
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    fun hasSessionFor(email: String): Boolean {
        val session = storedSession() ?: return false
        return session.email == CryptoBox.normalizeEmail(email)
    }

    fun storedSession(): SupabaseSession? {
        val raw = store.supabaseSessionJson() ?: return null
        return runCatching {
            val json = JSONObject(raw)
            SupabaseSession(
                accessToken = json.getString("accessToken"),
                refreshToken = json.getString("refreshToken"),
                expiresAtMillis = json.optLong("expiresAtMillis", 0L),
                email = CryptoBox.normalizeEmail(json.optString("email"))
            )
        }.getOrNull()
    }

    private fun saveSession(json: JSONObject, fallbackEmail: String) {
        val session = parseSession(json, fallbackEmail) ?: return
        store.saveSupabaseSession(
            JSONObject()
                .put("accessToken", session.accessToken)
                .put("refreshToken", session.refreshToken)
                .put("expiresAtMillis", session.expiresAtMillis)
                .put("email", session.email)
                .toString()
        )
    }

    /** Возвращает true, если после регистрации нужно подтверждение почты кодом. */
    suspend fun signUp(email: String, password: String): Boolean = withContext(Dispatchers.IO) {
        ensureConfigured()
        val normalized = CryptoBox.normalizeEmail(email)
        val body = JSONObject()
            .put("email", normalized)
            .put("password", password)
            .toString()
        val response = request(
            method = "POST",
            path = "/signup",
            body = body,
            bearer = BuildConfig.SUPABASE_PUBLISHABLE_KEY
        )
        if (!response.ok) throw authError(response.code, response.body)
        val root = runCatching { JSONObject(response.body) }.getOrNull()
            ?: throw SupabaseAuthException("Сервис авторизации вернул некорректный ответ")
        val user = root.optJSONObject("user") ?: root
        val identities = user.optJSONArray("identities")
        if (identities != null && identities.length() == 0) {
            throw SupabaseAuthException(
                "Аккаунт с таким email уже зарегистрирован — войдите",
                "user_already_exists"
            )
        }
        val sessionJson = root.optJSONObject("session") ?: root
        if (sessionJson.optString("access_token").isNotBlank() &&
            sessionJson.optString("refresh_token").isNotBlank()
        ) {
            saveSession(sessionJson, normalized)
            return@withContext false
        }
        true
    }

    suspend fun verifySignup(email: String, code: String): SupabaseSession = withContext(Dispatchers.IO) {
        ensureConfigured()
        val normalized = CryptoBox.normalizeEmail(email)
        val body = JSONObject()
            .put("type", "signup")
            .put("email", normalized)
            .put("token", code.trim())
            .toString()
        val response = request(
            method = "POST",
            path = "/verify",
            body = body,
            bearer = BuildConfig.SUPABASE_PUBLISHABLE_KEY
        )
        if (!response.ok) throw authError(response.code, response.body)
        val root = JSONObject(response.body)
        val session = parseSession(root, normalized)
            ?: throw SupabaseAuthException("Не удалось подтвердить email. Запросите новый код.")
        store.saveSupabaseSession(
            JSONObject()
                .put("accessToken", session.accessToken)
                .put("refreshToken", session.refreshToken)
                .put("expiresAtMillis", session.expiresAtMillis)
                .put("email", session.email)
                .toString()
        )
        session
    }

    suspend fun resendSignup(email: String): Unit = withContext(Dispatchers.IO) {
        ensureConfigured()
        val body = JSONObject()
            .put("type", "signup")
            .put("email", CryptoBox.normalizeEmail(email))
            .toString()
        val response = request(
            method = "POST",
            path = "/resend",
            body = body,
            bearer = BuildConfig.SUPABASE_PUBLISHABLE_KEY
        )
        if (!response.ok) throw authError(response.code, response.body)
    }

    suspend fun signIn(email: String, password: String): SupabaseSession = withContext(Dispatchers.IO) {
        ensureConfigured()
        val normalized = CryptoBox.normalizeEmail(email)
        val body = JSONObject()
            .put("email", normalized)
            .put("password", password)
            .toString()
        val response = request(
            method = "POST",
            path = "/token?grant_type=password",
            body = body,
            bearer = BuildConfig.SUPABASE_PUBLISHABLE_KEY
        )
        if (!response.ok) throw authError(response.code, response.body)
        val root = JSONObject(response.body)
        val session = parseSession(root, normalized)
            ?: throw SupabaseAuthException("Не удалось войти. Проверьте email и пароль.")
        store.saveSupabaseSession(
            JSONObject()
                .put("accessToken", session.accessToken)
                .put("refreshToken", session.refreshToken)
                .put("expiresAtMillis", session.expiresAtMillis)
                .put("email", session.email)
                .toString()
        )
        session
    }

    suspend fun refreshSession(): SupabaseSession? = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext null
        val current = storedSession() ?: return@withContext null
        val body = JSONObject().put("refresh_token", current.refreshToken).toString()
        val response = request(
            method = "POST",
            path = "/token?grant_type=refresh_token",
            body = body,
            bearer = BuildConfig.SUPABASE_PUBLISHABLE_KEY
        )
        if (!response.ok) {
            store.clearSupabaseSession()
            return@withContext null
        }
        val root = runCatching { JSONObject(response.body) }.getOrNull()
            ?: return@withContext null
        val refreshed = parseSession(root, current.email) ?: return@withContext null
        store.saveSupabaseSession(
            JSONObject()
                .put("accessToken", refreshed.accessToken)
                .put("refreshToken", refreshed.refreshToken)
                .put("expiresAtMillis", refreshed.expiresAtMillis)
                .put("email", refreshed.email)
                .toString()
        )
        refreshed
    }

    suspend fun accessToken(forceRefresh: Boolean = false): String? {
        val session = storedSession() ?: return null
        val expiringSoon = session.expiresAtMillis - System.currentTimeMillis() < 60_000L
        if (forceRefresh || expiringSoon) {
            val refreshed = runCatching { refreshSession() }.getOrNull()
            if (refreshed != null) return refreshed.accessToken
            if (forceRefresh) return null
        }
        return session.accessToken
    }

    suspend fun updatePassword(newPassword: String): Unit = withContext(Dispatchers.IO) {
        ensureConfigured()
        val body = JSONObject().put("password", newPassword).toString()
        var token = accessToken() ?: throw SupabaseAuthException("Сессия истекла. Войдите заново.")
        var response = request(method = "PUT", path = "/user", body = body, bearer = token)
        if (response.code == 401) {
            token = accessToken(forceRefresh = true)
                ?: throw SupabaseAuthException("Сессия истекла. Войдите заново.")
            response = request(method = "PUT", path = "/user", body = body, bearer = token)
        }
        if (!response.ok) throw authError(response.code, response.body)
    }

    suspend fun signOut() {
        withContext(Dispatchers.IO) {
            if (isConfigured) {
                val token = storedSession()?.accessToken
                if (!token.isNullOrBlank()) {
                    runCatching {
                        request(method = "POST", path = "/logout", body = "", bearer = token)
                    }
                }
            }
        }
        store.clearSupabaseSession()
    }

    private fun ensureConfigured() {
        if (!isConfigured) {
            throw SupabaseAuthException(
                "Сервис подтверждения почты не настроен в сборке приложения.",
                "not_configured"
            )
        }
    }

    private data class HttpResult(val code: Int, val body: String) {
        val ok: Boolean get() = code in 200..299
    }

    private fun request(method: String, path: String, body: String?, bearer: String): HttpResult {
        val builder = Request.Builder()
            .url(BuildConfig.SUPABASE_URL.trimEnd('/') + "/auth/v1" + path)
            .header("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY)
            .header("Authorization", "Bearer $bearer")
            .header("Accept", "application/json")
        if (method == "GET") {
            builder.get()
        } else {
            builder.method(method, (body ?: "").toRequestBody(jsonType))
        }
        HttpClients.api.newCall(builder.build()).execute().use { response ->
            return HttpResult(response.code, response.body?.string().orEmpty())
        }
    }

    private fun parseSession(json: JSONObject, fallbackEmail: String): SupabaseSession? {
        val access = json.optString("access_token")
        val refresh = json.optString("refresh_token")
        if (access.isBlank() || refresh.isBlank()) return null
        val expiresIn = json.optLong("expires_in", 3600L).coerceAtLeast(0L)
        val rawExpiresAt = json.optLong("expires_at", 0L)
        val expiresAtMillis = when {
            rawExpiresAt > 10_000_000_000L -> rawExpiresAt
            rawExpiresAt > 0L -> rawExpiresAt * 1000L
            else -> System.currentTimeMillis() + expiresIn * 1000L
        }
        val user = json.optJSONObject("user")
        val email = CryptoBox.normalizeEmail(user?.optString("email").orEmpty())
            .ifBlank { fallbackEmail }
        return SupabaseSession(access, refresh, expiresAtMillis, email)
    }

    private fun authError(httpCode: Int, body: String): SupabaseAuthException {
        val json = runCatching { JSONObject(body) }.getOrNull()
        val code = json?.optString("error_code").orEmpty()
            .ifBlank { json?.optString("error").orEmpty() }
        val rawMessage = json?.optString("msg").orEmpty()
            .ifBlank { json?.optString("message").orEmpty() }
            .ifBlank { json?.optString("error_description").orEmpty() }
        val message = when {
            code.contains("invalid_credentials") || code.contains("invalid_grant") ->
                "Неверный email или пароль"
            code.contains("email_not_confirmed") ->
                "Email не подтверждён. Введите код из письма."
            code.contains("user_already_exists") || code.contains("email_exists") ->
                "Аккаунт с таким email уже зарегистрирован — войдите"
            code.contains("weak_password") -> "Слишком простой пароль"
            code.contains("over_email_send_rate_limit") || code.contains("over_request_rate_limit") ||
                httpCode == 429 -> "Слишком много попыток. Попробуйте позже."
            code.contains("otp_expired") || code.contains("expired_token") || code.contains("token_expired") ->
                "Код истёк. Запросите новый."
            code.contains("invalid_otp") || code.contains("otp_invalid") ->
                "Неверный код подтверждения"
            code.contains("email_address_not_authorized") ->
                "Отправка писем не настроена: адрес не входит в список разрешённых."
            code.contains("signup_disabled") -> "Регистрация отключена в сервисе"
            code.contains("not_configured") -> rawMessage.ifBlank { "Сервис подтверждения почты не настроен" }
            rawMessage.isNotBlank() -> rawMessage
            else -> "Ошибка сервиса авторизации (код $httpCode)"
        }
        return SupabaseAuthException(message, code.ifBlank { null })
    }

    companion object {
        val isConfigured: Boolean
            get() = BuildConfig.SUPABASE_URL.isNotBlank() &&
                BuildConfig.SUPABASE_PUBLISHABLE_KEY.isNotBlank()
    }
}
