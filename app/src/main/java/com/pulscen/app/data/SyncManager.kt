package com.pulscen.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class SyncOutcome(val success: Boolean, val message: String)

class SyncManager(
    private val repository: AppRepository,
    private val store: AccountStore,
    private val client: GitHubClient
) {
    private val mutex = Mutex()

    suspend fun uploadNewAccount(uid: String, encrypted: ByteArray): SyncOutcome =
        mutex.withLock {
            if (!SupabaseAuth.isConfigured) {
                return@withLock SyncOutcome(
                    false,
                    "Синхронизация не настроена в сборке приложения. Обратитесь к разработчику."
                )
            }
            try {
                client.putFile(
                    path = bundlePath(uid),
                    bytes = encrypted,
                    message = "Create price pulse account",
                    createOnly = true
                )
                store.setLastResult("Аккаунт опубликован на GitHub", true)
                SyncOutcome(true, "Аккаунт создан")
            } catch (exists: AccountAlreadyExistsException) {
                SyncOutcome(false, "Аккаунт с таким email уже существует — войдите")
            } catch (error: Exception) {
                val message = error.message ?: "Не удалось опубликовать аккаунт"
                store.setLastResult(message, false)
                SyncOutcome(false, message)
            }
        }

    /** Возвращает зашифрованный конверт аккаунта с GitHub (или null, если его нет). */
    suspend fun fetchRemoteEnvelope(email: String): ByteArray? = withContext(Dispatchers.IO) {
        client.getFileBytes(bundlePath(CryptoBox.uid(email)))?.bytes
    }

    suspend fun pullAndMerge(): SyncOutcome = mutex.withLock { pullLocked() }

    suspend fun push(): SyncOutcome = mutex.withLock { pushLocked() }

    suspend fun sync(): SyncOutcome = mutex.withLock {
        val pull = pullLocked()
        if (!pull.success) return@withLock pull
        pushLocked()
    }

    private suspend fun pullLocked(): SyncOutcome = withContext(Dispatchers.IO) {
        val session = repository.session
            ?: return@withContext SyncOutcome(false, "Нужно войти в аккаунт")
        if (!SupabaseAuth.isConfigured) {
            return@withContext SyncOutcome(
                false,
                "Синхронизация не настроена в сборке приложения. Обратитесь к разработчику."
            )
        }
        if (store.forceOverwritePending()) {
            return@withContext overwriteRemoteLocked(session)
        }
        try {
            val remote = client.getFileBytes(bundlePath(session.uid))
                ?: return@withContext SyncOutcome(
                    false,
                    "Аккаунт ещё не опубликован. Нажмите «Синхронизировать» позже."
                )
            val text = CryptoBox.decrypt(remote.bytes, session.key)
                ?: return@withContext SyncOutcome(
                    false,
                    "Не удалось расшифровать данные. Проверьте пароль или повторите позже."
                )
            val remoteBundle = UserBundle.fromJson(text)
                ?: return@withContext SyncOutcome(false, "Повреждён файл данных на GitHub")
            if (remoteBundle.email != session.email) {
                return@withContext SyncOutcome(false, "Файл на GitHub принадлежит другому аккаунту")
            }
            val local = repository.bundle.value
            val merged = if (local == null) remoteBundle else BundleMerge.merge(local, remoteBundle)
            repository.replaceBundle(merged, if (merged == remoteBundle) remote.bytes else null)
            store.setLastResult("Данные получены с GitHub", true)
            SyncOutcome(true, "Данные обновлены")
        } catch (error: Exception) {
            val message = error.message ?: "Не удалось получить данные с GitHub"
            store.setLastResult(message, false)
            SyncOutcome(false, message)
        }
    }

    private suspend fun pushLocked(): SyncOutcome = withContext(Dispatchers.IO) {
        val session = repository.session
            ?: return@withContext SyncOutcome(false, "Нужно войти в аккаунт")
        if (!SupabaseAuth.isConfigured) {
            return@withContext SyncOutcome(
                false,
                "Синхронизация не настроена в сборке приложения. Обратитесь к разработчику."
            )
        }
        val path = bundlePath(session.uid)
        if (store.forceOverwritePending()) {
            return@withContext overwriteRemoteLocked(session)
        }
        var lastError: String? = null
        repeat(2) {
            try {
                val remote = client.getFileBytes(path)
                if (remote != null) {
                    val text = CryptoBox.decrypt(remote.bytes, session.key)
                        ?: return@withContext SyncOutcome(
                            false,
                            "Не удалось расшифровать данные на GitHub. Повторите синхронизацию позже."
                        )
                    val remoteBundle = UserBundle.fromJson(text)
                        ?: return@withContext SyncOutcome(false, "Повреждён файл данных на GitHub")
                    if (remoteBundle.email != session.email) {
                        return@withContext SyncOutcome(false, "Файл на GitHub принадлежит другому аккаунту")
                    }
                    val local = repository.bundle.value
                    if (local != null) {
                        val merged = BundleMerge.merge(local, remoteBundle)
                        if (merged != local) {
                            repository.replaceBundle(merged, null)
                        }
                    }
                }
                val bytes = repository.encryptedBytes()
                    ?: return@withContext SyncOutcome(false, "Нет данных для отправки")
                client.putFile(
                    path = path,
                    bytes = bytes,
                    message = "Update price pulse data",
                    sha = remote?.sha
                )
                store.setLastResult("Синхронизировано", true)
                return@withContext SyncOutcome(true, "Синхронизировано")
            } catch (error: Exception) {
                lastError = error.message ?: "Не удалось отправить данные"
            }
        }
        val message = lastError ?: "Не удалось отправить данные"
        store.setLastResult(message, false)
        SyncOutcome(false, message)
    }

    /** Перезапись удалённого файла после смены пароля (он зашифрован старым ключом). */
    private suspend fun overwriteRemoteLocked(session: Session): SyncOutcome {
        val path = bundlePath(session.uid)
        var lastError: String? = null
        repeat(2) {
            try {
                val remote = client.getFileBytes(path)
                val bytes = repository.encryptedBytes()
                    ?: return SyncOutcome(false, "Нет данных для отправки")
                client.putFile(
                    path = path,
                    bytes = bytes,
                    message = "Update price pulse data",
                    sha = remote?.sha
                )
                store.setForceOverwritePending(false)
                store.setLastResult("Синхронизировано", true)
                return SyncOutcome(true, "Синхронизировано")
            } catch (error: Exception) {
                lastError = error.message ?: "Не удалось отправить данные"
            }
        }
        val message = lastError ?: "Не удалось отправить данные"
        store.setLastResult(message, false)
        return SyncOutcome(false, message)
    }
}
