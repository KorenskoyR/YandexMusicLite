package com.korenskoy.yandexmusic.data.repository

import android.util.Log
import androidx.security.crypto.MasterKey
import java.io.File
import java.security.GeneralSecurityException
import java.security.ProviderException
import androidx.core.content.edit
import android.content.Context
import android.content.SharedPreferences
import com.korenskoy.yandexmusic.data.security.KeystoreStringPreferences
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject

class AuthRepositoryImpl @Inject constructor(
    context: Context
) : AuthRepository {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val sharedPreferences: SharedPreferences = createSecurePreferences(context)

    private fun createSecurePreferences(context: Context): SharedPreferences {
        var secure: SharedPreferences? = null
        for (attempt in 0 until KEYSTORE_INIT_ATTEMPTS) {
            secure = try {
                KeystoreStringPreferences(context, SECURE_PREFS_FILE, KEYSTORE_ALIAS)
            } catch (e: Exception) {
                Log.w("AuthRepository", "Keystore init attempt ${attempt + 1} failed", e)
                if (attempt + 1 < KEYSTORE_INIT_ATTEMPTS) runCatching { Thread.sleep(KEYSTORE_RETRY_DELAY_MS) }
                null
            }
            if (secure != null) break
        }
        // Fallback to plain SharedPreferences if Keystore is broken on this device
        if (secure == null) return context.getSharedPreferences(FALLBACK_PREFS_FILE, Context.MODE_PRIVATE)
        migrateLegacyStorage(context, secure)
        return secure
    }

    /**
     * One-time move of accounts from the deprecated androidx.security EncryptedSharedPreferences
     * (and the plain fallback file) into [KeystoreStringPreferences]. The old file is deleted only
     * after the copy has been written and read back, so a failure never signs the user out.
     */
    @Suppress("DEPRECATION")
    private fun migrateLegacyStorage(context: Context, target: SharedPreferences) {
        val fallbackFile = File(context.applicationInfo.dataDir, "shared_prefs/$FALLBACK_PREFS_FILE.xml")
        if (MIGRATED_KEYS.any { target.getString(it, null) != null }) {
            // Clean up any leftover plaintext fallback once secure storage has readable accounts.
            if (fallbackFile.exists()) {
                runCatching {
                    context.getSharedPreferences(FALLBACK_PREFS_FILE, Context.MODE_PRIVATE).edit(commit = true) { clear() }
                    context.deleteSharedPreferences(FALLBACK_PREFS_FILE)
                }
            }
            return
        }
        val legacyFile = File(context.applicationInfo.dataDir, "shared_prefs/$LEGACY_PREFS_FILE.xml")
        val legacyEncrypted = if (legacyFile.exists()) {
            try {
                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                androidx.security.crypto.EncryptedSharedPreferences.create(
                    context,
                    LEGACY_PREFS_FILE,
                    masterKey,
                    androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            } catch (e: Exception) {
                Log.e("AuthRepository", "Unexpected error", e)
                null
            }
        } else {
            null
        }
        val legacyPlain = if (fallbackFile.exists()) {
            context.getSharedPreferences(FALLBACK_PREFS_FILE, Context.MODE_PRIVATE)
        } else {
            null
        }

        for (source in listOfNotNull(legacyEncrypted, legacyPlain)) {
            val values = MIGRATED_KEYS.mapNotNull { key -> source.getString(key, null)?.let { key to it } }
            if (values.isEmpty()) continue
            val wrote = try {
                target.edit(commit = true) { values.forEach { (key, value) -> putString(key, value) } }
                true
            } catch (e: Exception) {
                Log.e("AuthRepository", "Failed writing migrated auth entries", e)
                false
            }
            val copied = wrote && values.all { (key, value) -> target.getString(key, null) == value }
            if (copied) {
                source.edit(commit = true) { clear() }
                if (source === legacyEncrypted) context.deleteSharedPreferences(LEGACY_PREFS_FILE)
                if (source === legacyPlain) context.deleteSharedPreferences(FALLBACK_PREFS_FILE)
            }
            return
        }
    }

    private val _allAccounts = MutableStateFlow<List<UserAccount>>(emptyList())
    override val allAccounts: StateFlow<List<UserAccount>> = _allAccounts.asStateFlow()

    @Volatile
    override var sessionGeneration = 0L
        private set

    private val _activeAccount = MutableStateFlow<UserAccount?>(null)
    override val activeAccount: StateFlow<UserAccount?> = _activeAccount.asStateFlow()

    private val _defaultAccountUid = MutableStateFlow<String?>(null)
    override val defaultAccountUid: StateFlow<String?> = _defaultAccountUid.asStateFlow()

    private val _isAuthorized = MutableStateFlow(false)
    override fun isAuthorized(): Flow<Boolean> = _isAuthorized.asStateFlow()

    init {
        loadAccountsFromStorage()
    }

    @Synchronized
    private fun loadAccountsFromStorage() {
        val accountsRaw = sharedPreferences.getString(KEY_ACCOUNTS_JSON, null)
        val loadedAccounts = if (!accountsRaw.isNullOrEmpty()) {
            try {
                json.decodeFromString<List<UserAccount>>(accountsRaw)
            } catch (e: Exception) {
                Log.e("AuthRepository", "Unexpected error", e)
                emptyList()
            }
        } else {
            emptyList()
        }.toMutableList()

        // Seamless migration: If legacy single token exists and no accounts recorded
        val legacyToken = sharedPreferences.getString(KEY_LEGACY_TOKEN, null)
        if (loadedAccounts.isEmpty() && !legacyToken.isNullOrEmpty()) {
            val migratedAccount = UserAccount(
                uid = "me",
                login = "",
                displayName = "Яндекс Аккаунт",
                token = legacyToken,
                lastActiveTimestamp = System.currentTimeMillis()
            )
            loadedAccounts.add(migratedAccount)
            persistAccounts(loadedAccounts)
            safeEdit { putString(KEY_ACTIVE_UID, "me") }
        }

        val defaultUid = sharedPreferences.getString(KEY_DEFAULT_ACCOUNT_UID, null)
        val activeUid = sharedPreferences.getString(KEY_ACTIVE_UID, null)

        // Prioritize explicit default UID if configured and valid, otherwise activeUid, otherwise last active
        val defaultAccount = loadedAccounts.firstOrNull { it.uid == defaultUid }
        val active = defaultAccount
            ?: (loadedAccounts.firstOrNull { it.uid == activeUid } ?: loadedAccounts.maxByOrNull { it.lastActiveTimestamp })

        _defaultAccountUid.value = defaultAccount?.uid
        _allAccounts.value = loadedAccounts.sortedByDescending { it.lastActiveTimestamp }
        _activeAccount.value = active
        _isAuthorized.value = active != null && active.token.isNotEmpty()
    }

    private fun safeEdit(commit: Boolean = false, block: SharedPreferences.Editor.() -> Unit) {
        try {
            sharedPreferences.edit(commit = commit, action = block)
        } catch (e: ProviderException) {
            Log.e("AuthRepository", "Keystore provider failed on write", e)
        } catch (e: GeneralSecurityException) {
            Log.e("AuthRepository", "Keystore security error on write", e)
        } catch (e: SecurityException) {
            Log.e("AuthRepository", "Security error on write", e)
        } catch (e: IllegalStateException) {
            Log.e("AuthRepository", "Illegal state on write", e)
        }
    }

    private fun persistAccounts(accounts: List<UserAccount>) {
        try {
            val raw = json.encodeToString(accounts)
            safeEdit { putString(KEY_ACCOUNTS_JSON, raw) }
        } catch (e: Exception) {
            Log.e("AuthRepository", "Unexpected error", e)
        }
    }

    override fun getToken(): String? {
        return _activeAccount.value?.token
    }

    @Synchronized
    override fun saveToken(token: String) {
        if (token.isBlank()) return
        safeEdit { putString(KEY_LEGACY_TOKEN, token) }

        // Check if an existing account already has this token
        val currentAccounts = _allAccounts.value.toMutableList()
        val existingIndex = currentAccounts.indexOfFirst { it.token == token }

        val active: UserAccount
        if (existingIndex >= 0) {
            val updated = currentAccounts[existingIndex].copy(lastActiveTimestamp = System.currentTimeMillis())
            currentAccounts[existingIndex] = updated
            active = updated
        } else {
            // Create a provisional account until getAccountStatus() resolves the real UID and Name
            val tempUid = "temp_${System.currentTimeMillis()}"
            val newAccount = UserAccount(
                uid = tempUid,
                login = "",
                displayName = "Яндекс Аккаунт",
                token = token,
                lastActiveTimestamp = System.currentTimeMillis()
            )
            currentAccounts.add(newAccount)
            active = newAccount
        }

        safeEdit { putString(KEY_ACTIVE_UID, active.uid) }
        persistAccounts(currentAccounts)

        _allAccounts.value = currentAccounts.sortedByDescending { it.lastActiveTimestamp }
        sessionGeneration++
        _activeAccount.value = active
        _isAuthorized.value = true
    }

    override fun getActiveAccount(): UserAccount? {
        return _activeAccount.value
    }

    override fun getAllAccounts(): List<UserAccount> {
        return _allAccounts.value
    }

    @Synchronized
    override fun saveOrUpdateAccount(account: UserAccount) {
        if (account.token.isBlank()) return
        val currentAccounts = _allAccounts.value.toMutableList()

        // Remove any provisional account that carried the same token; the choice of a default account goes with it
        val replaced = currentAccounts.filter { it.token == account.token && it.uid != account.uid && !it.hasRealUid }
        currentAccounts.removeAll(replaced)
        if (replaced.any { it.uid == _defaultAccountUid.value }) setDefaultAccountUid(account.uid)

        val existingIndex = currentAccounts.indexOfFirst { it.uid == account.uid }
        val updated = if (existingIndex >= 0) {
            val existing = currentAccounts[existingIndex]
            val acceptPlus = account.plusCheckedAt > 0L && account.plusCheckedAt >= existing.plusCheckedAt
            existing.copy(
                login = account.login.ifBlank { existing.login },
                displayName = account.displayName.ifBlank { existing.displayName },
                token = account.token.ifBlank { existing.token },
                avatarUrl = account.avatarUrl ?: existing.avatarUrl,
                lastActiveTimestamp = System.currentTimeMillis(),
                // Only accept a fresher confirmed server answer (plusCheckedAt > 0); an unverified save keeps what was known.
                activatedWithPlus = existing.activated || (acceptPlus && account.activated),
                hasPlus = if (acceptPlus) account.hasPlus else existing.hasPlus,
                plusCheckedAt = if (acceptPlus) account.plusCheckedAt else existing.plusCheckedAt,
                plusExpiresAt = if (acceptPlus) account.plusExpiresAt else existing.plusExpiresAt
            )
        } else {
            account.copy(lastActiveTimestamp = System.currentTimeMillis())
        }

        if (existingIndex >= 0) {
            currentAccounts[existingIndex] = updated
        } else {
            currentAccounts.add(updated)
        }

        safeEdit {
            putString(KEY_ACTIVE_UID, updated.uid)
            putString(KEY_LEGACY_TOKEN, updated.token)
        }
        persistAccounts(currentAccounts)

        _allAccounts.value = currentAccounts.sortedByDescending { it.lastActiveTimestamp }
        if (_activeAccount.value?.uid != updated.uid || getToken() != updated.token) sessionGeneration++
        _activeAccount.value = updated
        _isAuthorized.value = true
    }

    @Synchronized
    override fun updateAccountIfPresent(
        expectedUid: String,
        expectedToken: String,
        transform: (UserAccount) -> UserAccount
    ): UserAccount? {
        val currentAccounts = _allAccounts.value.toMutableList()
        val matchIndex = currentAccounts.indexOfFirst { it.uid == expectedUid && it.token == expectedToken }
        if (matchIndex < 0) return null
        val existing = currentAccounts[matchIndex]
        val wasActive = _activeAccount.value?.uid == expectedUid && _activeAccount.value?.token == expectedToken
        val candidate = transform(existing)
        if (candidate.token.isBlank()) return null

        val targetIndex = currentAccounts.indexOfFirst { it.uid == candidate.uid }
        val updated = if (targetIndex >= 0 && targetIndex != matchIndex) {
            val mergedBase = currentAccounts[targetIndex]
            val acceptPlus = candidate.plusCheckedAt > 0L && candidate.plusCheckedAt >= mergedBase.plusCheckedAt
            currentAccounts.removeAt(matchIndex)
            val resolvedIndex = currentAccounts.indexOfFirst { it.uid == candidate.uid }
            mergedBase.copy(
                login = candidate.login.ifBlank { mergedBase.login },
                displayName = candidate.displayName.ifBlank { mergedBase.displayName },
                token = candidate.token,
                avatarUrl = candidate.avatarUrl ?: mergedBase.avatarUrl,
                lastActiveTimestamp = maxOf(mergedBase.lastActiveTimestamp, existing.lastActiveTimestamp),
                activatedWithPlus = mergedBase.activated || (acceptPlus && candidate.activated),
                hasPlus = if (acceptPlus) candidate.hasPlus else mergedBase.hasPlus,
                plusCheckedAt = if (acceptPlus) candidate.plusCheckedAt else mergedBase.plusCheckedAt,
                plusExpiresAt = if (acceptPlus) candidate.plusExpiresAt else mergedBase.plusExpiresAt
            ).also { currentAccounts[resolvedIndex] = it }
        } else {
            val acceptPlus = candidate.plusCheckedAt > 0L && candidate.plusCheckedAt >= existing.plusCheckedAt
            candidate.copy(
                login = candidate.login.ifBlank { existing.login },
                displayName = candidate.displayName.ifBlank { existing.displayName },
                avatarUrl = candidate.avatarUrl ?: existing.avatarUrl,
                activatedWithPlus = (existing.uid == candidate.uid && existing.activated) || (acceptPlus && candidate.activated),
                hasPlus = if (acceptPlus) candidate.hasPlus else existing.hasPlus,
                plusCheckedAt = if (acceptPlus) candidate.plusCheckedAt else existing.plusCheckedAt,
                plusExpiresAt = if (acceptPlus) candidate.plusExpiresAt else existing.plusExpiresAt
            ).also { currentAccounts[matchIndex] = it }
        }

        if (_defaultAccountUid.value == expectedUid && updated.uid != expectedUid) {
            setDefaultAccountUid(updated.uid)
        }
        persistAccounts(currentAccounts)
        _allAccounts.value = currentAccounts.sortedByDescending { it.lastActiveTimestamp }
        if (wasActive) {
            safeEdit {
                putString(KEY_ACTIVE_UID, updated.uid)
                putString(KEY_LEGACY_TOKEN, updated.token)
            }
            _activeAccount.value = updated
            _isAuthorized.value = updated.token.isNotEmpty()
        }
        return updated
    }

    @Synchronized
    override fun switchAccount(uid: String): Boolean {
        val currentAccounts = _allAccounts.value.toMutableList()
        val targetIndex = currentAccounts.indexOfFirst { it.uid == uid }
        if (targetIndex < 0) return false

        val target = currentAccounts[targetIndex].copy(lastActiveTimestamp = System.currentTimeMillis())
        currentAccounts[targetIndex] = target

        safeEdit {
            putString(KEY_ACTIVE_UID, target.uid)
            putString(KEY_LEGACY_TOKEN, target.token)
        }
        persistAccounts(currentAccounts)

        _allAccounts.value = currentAccounts.sortedByDescending { it.lastActiveTimestamp }
        sessionGeneration++
        _activeAccount.value = target
        _isAuthorized.value = target.token.isNotEmpty()
        return true
    }

    @Synchronized
    override fun removeAccount(uid: String): UserAccount? {
        val currentAccounts = _allAccounts.value.toMutableList()
        val index = currentAccounts.indexOfFirst { it.uid == uid }
        if (index < 0) return null

        val removed = currentAccounts.removeAt(index)
        var newActive: UserAccount? = _activeAccount.value

        if (newActive?.uid == uid) {
            newActive = currentAccounts.maxByOrNull { it.lastActiveTimestamp }
            safeEdit {
                if (newActive != null) {
                    putString(KEY_ACTIVE_UID, newActive.uid)
                    putString(KEY_LEGACY_TOKEN, newActive.token)
                } else {
                    remove(KEY_ACTIVE_UID)
                    remove(KEY_LEGACY_TOKEN)
                }
            }
        }

        if (_defaultAccountUid.value == uid) {
            setDefaultAccountUid(null)
        }

        persistAccounts(currentAccounts)
        _allAccounts.value = currentAccounts.sortedByDescending { it.lastActiveTimestamp }
        if (_activeAccount.value?.uid == uid) sessionGeneration++
        _activeAccount.value = newActive
        _isAuthorized.value = newActive != null && newActive.token.isNotEmpty()
        return removed
    }

    @Synchronized
    override fun clearAllAccounts() {
        safeEdit {
            remove(KEY_ACCOUNTS_JSON)
            remove(KEY_ACTIVE_UID)
            remove(KEY_DEFAULT_ACCOUNT_UID)
            remove(KEY_LEGACY_TOKEN)
        }

        _defaultAccountUid.value = null
        _allAccounts.value = emptyList()
        sessionGeneration++
        _activeAccount.value = null
        _isAuthorized.value = false
    }

    override fun getDefaultAccountUid(): String? = _defaultAccountUid.value

    @Synchronized
    override fun setDefaultAccountUid(uid: String?) {
        safeEdit {
            if (uid != null) {
                putString(KEY_DEFAULT_ACCOUNT_UID, uid)
            } else {
                remove(KEY_DEFAULT_ACCOUNT_UID)
            }
        }
        _defaultAccountUid.value = uid
    }

    override fun clearToken() {
        val activeUid = _activeAccount.value?.uid
        if (activeUid != null) {
            removeAccount(activeUid)
        } else {
            clearAllAccounts()
        }
    }

    companion object {
        private const val KEY_LEGACY_TOKEN = "yandex_token"
        private const val KEY_ACCOUNTS_JSON = "accounts_list_json"
        private const val KEY_ACTIVE_UID = "active_account_uid"
        private const val KEY_DEFAULT_ACCOUNT_UID = "default_account_uid"
        private val MIGRATED_KEYS = listOf(KEY_ACCOUNTS_JSON, KEY_LEGACY_TOKEN, KEY_ACTIVE_UID, KEY_DEFAULT_ACCOUNT_UID)

        private const val SECURE_PREFS_FILE = "auth_secure"
        private const val KEYSTORE_ALIAS = "yandex_music_lite_auth"
        // Deprecated androidx.security storage used up to 1.4.1; only read once for migration
        private const val LEGACY_PREFS_FILE = "auth_prefs"
        private const val FALLBACK_PREFS_FILE = "auth_prefs_fallback"
        private const val KEYSTORE_INIT_ATTEMPTS = 2
        private const val KEYSTORE_RETRY_DELAY_MS = 100L
    }
}
