package com.pulscen.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant

private data class UnlockedBundle(
    val key: ByteArray,
    val salt: String,
    val iterations: Int,
    val format: String,
    val bundle: UserBundle
)

class AuthManager(
    private val repository: AppRepository,
    private val store: AccountStore,
    private val syncManager: SyncManager,
    private val supabase: SupabaseAuth
) {
    suspend fun register(email: String, password: String, confirm: String): String? {
        val normalized = CryptoBox.normalizeEmail(email)
        if (!CryptoBox.isValidEmail(normalized)) return "Введите корректный email"
        if (password.length < MIN_PASSWORD_LENGTH) {
            return "Пароль должен быть не короче $MIN_PASSWORD_LENGTH символов"
        }
        if (password != confirm) return "Пароли не совпадают"

        val local = store.localAccount()
        if (local != null && local.email == normalized) {
            val localEnvelope = store.readEnvelope()
            val unlockedLocal = localEnvelope?.let { unlock(it, password) }
            if (unlockedLocal == null || unlockedLocal.bundle.email != normalized) {
                return "Аккаунт уже сохранён на устройстве — войдите"
            }
            if (!SupabaseAuth.isConfigured) {
                return "Аккаунт уже сохранён на устройстве — войдите"
            }
            if (supabase.hasSessionFor(normalized)) {
                return "Аккаунт уже сохранён на устройстве — войдите"
            }
            // Миграция аккаунта старой версии: подтверждаем почту в Supabase,
            // локальные данные и ключ шифрования сохраняются.
            val duplicate = try {
                supabase.signUp(normalized, password)
            } catch (error: SupabaseAuthException) {
                return migrationError(error)
            } catch (error: Exception) {
                return "Не удалось отправить код: ${error.message ?: "сетевая ошибка"}"
            }
            if (!duplicate) {
                return completeVerifiedRegistration(
                    PendingRegistration(
                        email = normalized,
                        uid = local.uid,
                        salt = unlockedLocal.salt,
                        iterations = unlockedLocal.iterations,
                        format = unlockedLocal.format,
                        key = unlockedLocal.key,
                        viaEmail = true,
                        migrateExisting = true
                    ),
                    local.uid
                )
            }
            store.savePending(
                PendingRegistration(
                    email = normalized,
                    uid = local.uid,
                    salt = unlockedLocal.salt,
                    iterations = unlockedLocal.iterations,
                    format = unlockedLocal.format,
                    key = unlockedLocal.key,
                    viaEmail = true,
                    migrateExisting = true
                )
            )
            return null
        }

        if (SupabaseAuth.isConfigured) {
            val needsConfirmation = try {
                supabase.signUp(normalized, password)
            } catch (error: SupabaseAuthException) {
                return error.message ?: "Не удалось зарегистрироваться"
            } catch (error: Exception) {
                return "Не удалось отправить код: ${error.message ?: "сетевая ошибка"}"
            }
            val salt = CryptoBox.newSalt()
            val key = withContext(Dispatchers.Default) {
                CryptoBox.deriveKey(password, salt, CryptoBox.ITERATIONS)
            }
            val pending = PendingRegistration(
                email = normalized,
                uid = CryptoBox.uid(normalized),
                salt = salt,
                iterations = CryptoBox.ITERATIONS,
                format = CryptoBox.FORMAT,
                key = key,
                viaEmail = true
            )
            if (!needsConfirmation) {
                return completeVerifiedRegistration(pending, pending.uid)
            }
            store.savePending(pending)
            return null
        }

        // Локальный режим: почта ещё не подключена в сборке.
        val salt = CryptoBox.newSalt()
        val key = withContext(Dispatchers.Default) {
            CryptoBox.deriveKey(password, salt, CryptoBox.ITERATIONS)
        }
        store.savePending(
            PendingRegistration(
                email = normalized,
                uid = CryptoBox.uid(normalized),
                salt = salt,
                iterations = CryptoBox.ITERATIONS,
                format = CryptoBox.FORMAT,
                key = key,
                code = VerificationCodes.newCode(),
                expiresAt = Instant.now().plusSeconds(15 * 60).toString(),
                viaEmail = false
            )
        )
        return null
    }

    suspend fun resendCode(): String? {
        val pending = store.pending() ?: return "Нет ожидающей регистрации"
        if (pending.viaEmail && SupabaseAuth.isConfigured) {
            return try {
                supabase.resendSignup(pending.email)
                null
            } catch (error: SupabaseAuthException) {
                error.message ?: "Не удалось отправить код"
            } catch (error: Exception) {
                "Не удалось отправить код: ${error.message ?: "сетевая ошибка"}"
            }
        }
        store.savePending(
            pending.copy(
                code = VerificationCodes.newCode(),
                expiresAt = Instant.now().plusSeconds(15 * 60).toString()
            )
        )
        return null
    }

    fun cancelPending() {
        store.clearPending()
    }

    suspend fun verify(code: String): String? {
        val pending = store.pending() ?: return "Нет ожидающей регистрации"
        if (pending.viaEmail && SupabaseAuth.isConfigured) {
            if (code.isBlank()) return "Введите код из письма"
            try {
                supabase.verifySignup(pending.email, code)
            } catch (error: SupabaseAuthException) {
                return error.message ?: "Неверный код"
            } catch (error: Exception) {
                return "Не удалось проверить код: ${error.message ?: "сетевая ошибка"}"
            }
            val result = completeVerifiedRegistration(pending, pending.uid)
            if (result == null) {
                store.clearPending()
            }
            return result
        }

        if (pending.isExpired()) return "Код истёк. Отправьте новый"
        if (!VerificationCodes.matches(code, pending.code)) return "Неверный код"
        val result = completeVerifiedRegistration(pending, pending.uid)
        if (result == null) {
            store.clearPending()
        }
        return result
    }

    private suspend fun completeVerifiedRegistration(
        pending: PendingRegistration,
        uid: String
    ): String? {
        if (pending.migrateExisting) {
            val localEnvelope = store.readEnvelope()
                ?: return "Локальные данные не найдены"
            val text = CryptoBox.decrypt(localEnvelope, pending.key)
                ?: return "Не удалось расшифровать локальные данные"
            val bundle = UserBundle.fromJson(text) ?: return "Повреждены локальные данные"
            repository.openSession(sessionOf(pending, uid), bundle)
            store.clearPending()
            runCatching { syncManager.push() }
            return null
        }

        val displayName = pending.email.substringBefore("@")
            .replaceFirstChar { it.uppercase() }
            .ifBlank { "Пользователь" }
        val bundle = UserBundle(email = pending.email, profile = Profile(name = displayName))
        val encrypted = withContext(Dispatchers.Default) {
            CryptoBox.encrypt(
                plain = bundle.toJson().toString(),
                key = pending.key,
                saltB64 = pending.salt,
                iterations = pending.iterations,
                format = pending.format
            )
        }
        if (SupabaseAuth.isConfigured) {
            val upload = syncManager.uploadNewAccount(uid, encrypted)
            if (!upload.success) return upload.message
        } else {
            // Локальный режим: сохраняем зашифрованный бандл только на устройстве.
            store.writeEnvelope(encrypted)
        }
        repository.openSession(sessionOf(pending, uid), bundle)
        return null
    }

    private fun sessionOf(pending: PendingRegistration, uid: String) = Session(
        email = pending.email,
        uid = uid,
        key = pending.key,
        salt = pending.salt,
        iterations = pending.iterations,
        format = pending.format
    )

    private fun migrationError(error: SupabaseAuthException): String {
        val code = error.code.orEmpty()
        return when {
            code.contains("user_already_exists") || code.contains("email_exists") ->
                "Аккаунт с таким email уже зарегистрирован в новом сервисе — войдите по паролю."
            code.contains("over_email_send_rate_limit") || code.contains("over_request_rate_limit") ->
                "Слишком много попыток. Попробуйте позже."
            else -> error.message ?: "Не удалось отправить код"
        }
    }

    suspend fun login(email: String, password: String): String? {
        val normalized = CryptoBox.normalizeEmail(email)
        if (!CryptoBox.isValidEmail(normalized)) return "Введите корректный email"
        if (password.isBlank()) return "Введите пароль"

        val local = store.localAccount()
        if (local != null && local.email == normalized) {
            val localEnvelope = store.readEnvelope()
            if (localEnvelope != null) {
                val unlocked = unlock(localEnvelope, password)
                if (unlocked != null && unlocked.bundle.email == normalized) {
                    if (SupabaseAuth.isConfigured && !supabase.hasSessionFor(normalized)) {
                        try {
                            supabase.signIn(normalized, password)
                        } catch (error: SupabaseAuthException) {
                            val code = error.code.orEmpty()
                            if (code.contains("invalid_credentials") || code.contains("invalid_grant")) {
                                return "Аккаунт создан в старой версии. Откройте «Регистрация», " +
                                    "укажите тот же email и пароль и подтвердите почту — данные сохранятся."
                            }
                            if (code.contains("email_not_confirmed")) {
                                return "Email не подтверждён. Пройдите регистрацию с тем же email и паролем, " +
                                    "чтобы получить код подтверждения."
                            }
                            return error.message ?: "Не удалось войти"
                        } catch (_: Exception) {
                            // Нет сети — локальный вход по паролю разрешён.
                        }
                    }
                    repository.openSession(
                        Session(
                            email = normalized,
                            uid = local.uid,
                            key = unlocked.key,
                            salt = unlocked.salt,
                            iterations = unlocked.iterations,
                            format = unlocked.format
                        ),
                        unlocked.bundle
                    )
                    return null
                }
            }
        }

        if (!SupabaseAuth.isConfigured) {
            return "Сервис авторизации не настроен в сборке приложения. " +
                "Войдите на этом устройстве или обратитесь к разработчику."
        }
        try {
            supabase.signIn(normalized, password)
        } catch (error: SupabaseAuthException) {
            return error.message ?: "Не удалось войти"
        } catch (error: Exception) {
            return "Не удалось войти: ${error.message ?: "сетевая ошибка"}"
        }

        val remoteBytes = try {
            syncManager.fetchRemoteEnvelope(normalized)
        } catch (error: Exception) {
            return "Не удалось получить данные: ${error.message ?: "сетевая ошибка"}"
        } ?: return "Аккаунт не найден. Зарегистрируйтесь в приложении."

        val unlocked = unlock(remoteBytes, password) ?: return "Неверный пароль"
        if (unlocked.bundle.email != normalized) {
            return "Файл аккаунта повреждён или относится к другому email"
        }
        repository.openSession(
            Session(
                email = normalized,
                uid = CryptoBox.uid(normalized),
                key = unlocked.key,
                salt = unlocked.salt,
                iterations = unlocked.iterations,
                format = unlocked.format
            ),
            unlocked.bundle
        )
        return null
    }

    suspend fun updateProfile(name: String, avatarDataUrl: String?): String? {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return "Введите имя"
        val bundle = repository.bundle.value ?: return "Профиль не найден"
        repository.update {
            it.copy(
                profile = it.profile.copy(
                    name = trimmed.take(60),
                    avatarDataUrl = when {
                        avatarDataUrl == null -> it.profile.avatarDataUrl
                        avatarDataUrl.isBlank() -> null
                        else -> avatarDataUrl
                    },
                    updatedAt = Dates.nowIso()
                )
            )
        }
        return null
    }

    /** Смена пароля с перешифровкой локального бандла новым ключом. */
    suspend fun changePassword(current: String, newPassword: String, confirm: String): String? {
        if (current.isBlank()) return "Введите текущий пароль"
        if (newPassword.length < MIN_PASSWORD_LENGTH) {
            return "Новый пароль должен быть не короче $MIN_PASSWORD_LENGTH символов"
        }
        if (newPassword != confirm) return "Новые пароли не совпадают"
        if (newPassword == current) return "Новый пароль должен отличаться от текущего"
        val session = repository.session ?: return "Нужно войти в аккаунт"
        val localEnvelope = store.readEnvelope() ?: return "Локальные данные не найдены"
        val unlocked = unlock(localEnvelope, current) ?: return "Неверный текущий пароль"
        if (unlocked.bundle.email != session.email) return "Локальные данные повреждены"
        if (SupabaseAuth.isConfigured) {
            val pull = runCatching { syncManager.pullAndMerge() }.getOrNull()
            if (pull != null && !pull.success) {
                return "Не удалось получить данные перед сменой пароля: ${pull.message}"
            }
            try {
                supabase.updatePassword(newPassword)
            } catch (error: SupabaseAuthException) {
                return error.message ?: "Не удалось сменить пароль"
            } catch (error: Exception) {
                return "Не удалось сменить пароль: ${error.message ?: "сетевая ошибка"}"
            }
        }
        val newSalt = CryptoBox.newSalt()
        val newKey = withContext(Dispatchers.Default) {
            CryptoBox.deriveKey(newPassword, newSalt, CryptoBox.ITERATIONS)
        }
        val newSession = session.copy(
            key = newKey,
            salt = newSalt,
            iterations = CryptoBox.ITERATIONS,
            format = CryptoBox.FORMAT
        )
        repository.openSession(newSession, repository.bundle.value ?: unlocked.bundle)
        store.setForceOverwritePending(true)
        runCatching { syncManager.push() }
        return null
    }

    suspend fun logout() {
        runCatching { supabase.signOut() }
        repository.logout()
    }

    private suspend fun unlock(
        envelopeBytes: ByteArray,
        password: String
    ): UnlockedBundle? = withContext(Dispatchers.Default) {
        val envelope = CryptoBox.parseEnvelope(envelopeBytes) ?: return@withContext null
        val key = runCatching {
            CryptoBox.deriveKey(password, envelope.salt, envelope.iterations)
        }.getOrNull() ?: return@withContext null
        val text = CryptoBox.decrypt(envelopeBytes, key) ?: return@withContext null
        val bundle = UserBundle.fromJson(text) ?: return@withContext null
        UnlockedBundle(key, envelope.salt, envelope.iterations, envelope.format, bundle)
    }

    companion object {
        const val MIN_PASSWORD_LENGTH = 8
    }
}
