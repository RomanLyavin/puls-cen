package com.pulscen.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Base64

data class Session(
    val email: String,
    val uid: String,
    val key: ByteArray,
    val salt: String,
    val iterations: Int,
    val format: String = CryptoBox.FORMAT
)

class AppRepository(private val store: AccountStore) {
    private val mutex = Mutex()
    private val _bundle = MutableStateFlow<UserBundle?>(null)
    val bundle: StateFlow<UserBundle?> = _bundle.asStateFlow()

    @Volatile
    private var currentSession: Session? = null
    val session: Session? get() = currentSession

    suspend fun openSession(session: Session, bundle: UserBundle) = mutex.withLock {
        currentSession = session
        _bundle.value = bundle
        withContext(Dispatchers.IO) {
            store.saveLocalAccount(
                LocalAccount(
                    email = session.email,
                    uid = session.uid,
                    salt = session.salt,
                    iterations = session.iterations,
                    format = session.format
                )
            )
            store.saveSessionKey(session.key)
        }
        persistLocked()
    }

    suspend fun restoreSession(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val account = store.localAccount() ?: return@withLock false
            val key = store.sessionKey() ?: return@withLock false
            val envelope = store.readEnvelope() ?: return@withLock false
            val text = CryptoBox.decrypt(envelope, key) ?: return@withLock false
            val bundle = UserBundle.fromJson(text) ?: return@withLock false
            if (bundle.email != account.email) return@withLock false
            currentSession = Session(
                email = account.email,
                uid = account.uid,
                key = key,
                salt = account.salt,
                iterations = account.iterations,
                format = account.format
            )
            _bundle.value = bundle
            true
        }
    }

    suspend fun update(transform: (UserBundle) -> UserBundle): UserBundle? = mutex.withLock {
        val current = _bundle.value ?: return@withLock null
        val updated = transform(current).touch()
        _bundle.value = updated
        persistLocked()
        updated
    }

    /** Заменяет локальную копию расшифрованным удалённым бандлом. */
    suspend fun replaceBundle(bundle: UserBundle, envelopeBytes: ByteArray? = null) = mutex.withLock {
        _bundle.value = bundle
        if (envelopeBytes != null) {
            withContext(Dispatchers.IO) { store.writeEnvelope(envelopeBytes) }
        } else {
            persistLocked()
        }
    }

    /** Сохраняет текущий бандл и возвращает свежий шифрованный файл. */
    suspend fun persist(): ByteArray? = mutex.withLock { persistLocked() }

    private suspend fun persistLocked(): ByteArray? {
        val session = currentSession ?: return null
        val bundle = _bundle.value ?: return null
        val bytes = withContext(Dispatchers.Default) {
            CryptoBox.encrypt(
                plain = bundle.toJson().toString(),
                key = session.key,
                saltB64 = session.salt,
                iterations = session.iterations,
                format = session.format
            )
        }
        withContext(Dispatchers.IO) { store.writeEnvelope(bytes) }
        return bytes
    }

    suspend fun encryptedBytes(): ByteArray? = mutex.withLock {
        val session = currentSession ?: return@withLock null
        val bundle = _bundle.value ?: return@withLock null
        withContext(Dispatchers.Default) {
            CryptoBox.encrypt(
                plain = bundle.toJson().toString(),
                key = session.key,
                saltB64 = session.salt,
                iterations = session.iterations,
                format = session.format
            )
        }
    }

    suspend fun decryptRemote(envelopeBytes: ByteArray): String? {
        val session = currentSession ?: return null
        return withContext(Dispatchers.Default) { CryptoBox.decrypt(envelopeBytes, session.key) }
    }

    suspend fun closeSession() = mutex.withLock {
        currentSession = null
        _bundle.value = null
        withContext(Dispatchers.IO) { store.clearSessionKey() }
    }

    suspend fun logout() = mutex.withLock {
        currentSession = null
        _bundle.value = null
        withContext(Dispatchers.IO) { store.clearAccountData() }
    }

    fun hasLocalData(): Boolean = store.readEnvelope() != null && store.localAccount() != null
}
