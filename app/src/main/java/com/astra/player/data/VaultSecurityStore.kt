package com.astra.player.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.astra.player.model.VaultLockPolicy
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Encrypted global application vault PIN store backed by Android Keystore + PBKDF2-HMAC-SHA256.
 *
 * Security properties:
 * - Supports 4-digit and 6-digit numeric PINs.
 * - Never stores plaintext PINs; stores a random 16-byte salt + 100,000-iteration PBKDF2 hash.
 * - Uses constant-time equality ([MessageDigest.isEqual]) on verification.
 * - Persists failed attempt counts and exponential cooldown timestamps across restarts.
 */
class VaultSecurityStore(
    private val storage: KeyValueStorage,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context) : this(
        storage = SharedPrefsKeyValueStorage(createEncryptedPrefs(context.applicationContext)),
    )

    sealed class VerifyResult {
        data object Success : VerifyResult()
        data object NotConfigured : VerifyResult()
        data object InvalidFormat : VerifyResult()
        data class LockedOut(val remainingMs: Long) : VerifyResult()
        data class WrongPin(val failedAttempts: Int, val lockoutMs: Long) : VerifyResult()
    }

    interface KeyValueStorage {
        fun getString(key: String, defaultValue: String?): String?
        fun putString(key: String, value: String)
        fun getInt(key: String, defaultValue: Int): Int
        fun putInt(key: String, value: Int)
        fun getLong(key: String, defaultValue: Long): Long
        fun putLong(key: String, value: Long)
        fun getBoolean(key: String, defaultValue: Boolean): Boolean
        fun putBoolean(key: String, value: Boolean)
        fun remove(key: String)
    }

    private class SharedPrefsKeyValueStorage(
        private val prefs: SharedPreferences,
    ) : KeyValueStorage {
        override fun getString(key: String, defaultValue: String?): String? = prefs.getString(key, defaultValue)
        override fun putString(key: String, value: String) { prefs.edit().putString(key, value).apply() }
        override fun getInt(key: String, defaultValue: Int): Int = prefs.getInt(key, defaultValue)
        override fun putInt(key: String, value: Int) { prefs.edit().putInt(key, value).apply() }
        override fun getLong(key: String, defaultValue: Long): Long = prefs.getLong(key, defaultValue)
        override fun putLong(key: String, value: Long) { prefs.edit().putLong(key, value).apply() }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = prefs.getBoolean(key, defaultValue)
        override fun putBoolean(key: String, value: Boolean) { prefs.edit().putBoolean(key, value).apply() }
        override fun remove(key: String) { prefs.edit().remove(key).apply() }
    }

    fun isVaultEnabled(): Boolean =
        storage.getBoolean(KEY_ENABLED, false) &&
            !storage.getString(KEY_HASH, null).isNullOrBlank() &&
            !storage.getString(KEY_SALT, null).isNullOrBlank()

    fun getPinLength(): Int {
        val len = storage.getInt(KEY_PIN_LENGTH, DEFAULT_PIN_LENGTH)
        return if (len == 6) 6 else 4
    }

    fun getAutoLockPolicy(): VaultLockPolicy {
        val raw = storage.getString(KEY_LOCK_POLICY, null)
        return raw?.let { runCatching { VaultLockPolicy.valueOf(it) }.getOrNull() }
            ?: VaultLockPolicy.IMMEDIATE
    }

    fun setAutoLockPolicy(policy: VaultLockPolicy) {
        storage.putString(KEY_LOCK_POLICY, policy.name)
    }

    fun getFailedAttempts(): Int = storage.getInt(KEY_FAILED_ATTEMPTS, 0).coerceAtLeast(0)

    fun getRemainingLockoutMs(): Long {
        val until = storage.getLong(KEY_LOCKOUT_UNTIL_MS, 0L)
        val remaining = until - nowMs()
        return if (remaining > 0L) remaining else 0L
    }

    fun isValidPinFormat(pin: String, requiredLength: Int? = null): Boolean {
        if (pin.length != 4 && pin.length != 6) return false
        if (requiredLength != null && pin.length != requiredLength) return false
        return pin.all { it in '0'..'9' }
    }

    fun setupPin(newPin: String): Boolean {
        if (!isValidPinFormat(newPin)) return false
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val hash = pbkdf2(newPin, salt)
        storage.putString(KEY_SALT, Base64.getEncoder().encodeToString(salt))
        storage.putString(KEY_HASH, Base64.getEncoder().encodeToString(hash))
        storage.putInt(KEY_PIN_LENGTH, newPin.length)
        storage.putBoolean(KEY_ENABLED, true)
        resetFailedAttempts()
        return true
    }

    fun verifyPin(pin: String): VerifyResult {
        if (!isVaultEnabled()) return VerifyResult.NotConfigured
        val remainingLock = getRemainingLockoutMs()
        if (remainingLock > 0L) {
            return VerifyResult.LockedOut(remainingLock)
        }
        val expectedLength = getPinLength()
        if (!isValidPinFormat(pin, expectedLength)) {
            return VerifyResult.InvalidFormat
        }

        val saltB64 = storage.getString(KEY_SALT, null) ?: return VerifyResult.NotConfigured
        val hashB64 = storage.getString(KEY_HASH, null) ?: return VerifyResult.NotConfigured
        val salt = runCatching { Base64.getDecoder().decode(saltB64) }.getOrNull()
            ?: return VerifyResult.NotConfigured
        val expectedHash = runCatching { Base64.getDecoder().decode(hashB64) }.getOrNull()
            ?: return VerifyResult.NotConfigured

        val actualHash = pbkdf2(pin, salt)
        return if (MessageDigest.isEqual(actualHash, expectedHash)) {
            resetFailedAttempts()
            VerifyResult.Success
        } else {
            val attempts = getFailedAttempts() + 1
            storage.putInt(KEY_FAILED_ATTEMPTS, attempts)
            val lockoutMs = computeLockoutDurationMs(attempts)
            if (lockoutMs > 0L) {
                storage.putLong(KEY_LOCKOUT_UNTIL_MS, nowMs() + lockoutMs)
            }
            VerifyResult.WrongPin(failedAttempts = attempts, lockoutMs = lockoutMs)
        }
    }

    fun changePin(currentPin: String, newPin: String): VerifyResult {
        if (!isValidPinFormat(newPin)) return VerifyResult.InvalidFormat
        val auth = verifyPin(currentPin)
        if (auth !is VerifyResult.Success) return auth
        return if (setupPin(newPin)) VerifyResult.Success else VerifyResult.InvalidFormat
    }

    fun disableVault(currentPin: String): VerifyResult {
        val auth = verifyPin(currentPin)
        if (auth !is VerifyResult.Success) return auth
        storage.putBoolean(KEY_ENABLED, false)
        storage.remove(KEY_SALT)
        storage.remove(KEY_HASH)
        resetFailedAttempts()
        return VerifyResult.Success
    }

    private fun resetFailedAttempts() {
        storage.putInt(KEY_FAILED_ATTEMPTS, 0)
        storage.putLong(KEY_LOCKOUT_UNTIL_MS, 0L)
    }

    private fun computeLockoutDurationMs(attempts: Int): Long {
        if (attempts < MAX_FREE_ATTEMPTS) return 0L
        val step = (attempts - MAX_FREE_ATTEMPTS).coerceAtMost(4)
        val rawSec = BASE_LOCKOUT_SECONDS shl step
        return rawSec.coerceAtMost(MAX_LOCKOUT_SECONDS) * 1000L
    }

    private fun pbkdf2(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, PBKDF2_ITERATIONS, HASH_BITS)
        return try {
            SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    companion object {
        private const val TAG = "VaultSecurityStore"
        private const val PREFS_NAME = "astra_vault_prefs"
        private const val KEY_ENABLED = "vault_enabled_v1"
        private const val KEY_PIN_LENGTH = "vault_pin_length_v1"
        private const val KEY_SALT = "vault_salt_v1"
        private const val KEY_HASH = "vault_hash_v1"
        private const val KEY_LOCK_POLICY = "vault_lock_policy_v1"
        private const val KEY_FAILED_ATTEMPTS = "vault_failed_attempts_v1"
        private const val KEY_LOCKOUT_UNTIL_MS = "vault_lockout_until_ms_v1"

        const val DEFAULT_PIN_LENGTH = 4
        private const val SALT_BYTES = 16
        private const val PBKDF2_ITERATIONS = 100_000
        private const val HASH_BITS = 256
        private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"

        const val MAX_FREE_ATTEMPTS = 5
        private const val BASE_LOCKOUT_SECONDS = 30L
        private const val MAX_LOCKOUT_SECONDS = 300L

        private fun createEncryptedPrefs(context: Context): SharedPreferences {
            return try {
                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    context,
                    PREFS_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            } catch (t: Throwable) {
                Log.w(TAG, "EncryptedSharedPreferences unavailable for vault, falling back to private prefs", t)
                context.getSharedPreferences("${PREFS_NAME}_fallback", Context.MODE_PRIVATE)
            }
        }
    }
}
