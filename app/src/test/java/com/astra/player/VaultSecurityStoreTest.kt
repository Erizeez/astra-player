package com.astra.player

import com.astra.player.data.VaultSecurityStore
import com.astra.player.model.VaultLockPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultSecurityStoreTest {

    private class InMemoryVaultStorage : VaultSecurityStore.KeyValueStorage {
        val entries = HashMap<String, Any>()
        override fun getString(key: String, defaultValue: String?): String? = (entries[key] as? String) ?: defaultValue
        override fun putString(key: String, value: String) { entries[key] = value }
        override fun getInt(key: String, defaultValue: Int): Int = (entries[key] as? Int) ?: defaultValue
        override fun putInt(key: String, value: Int) { entries[key] = value }
        override fun getLong(key: String, defaultValue: Long): Long = (entries[key] as? Long) ?: defaultValue
        override fun putLong(key: String, value: Long) { entries[key] = value }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = (entries[key] as? Boolean) ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { entries[key] = value }
        override fun remove(key: String) { entries.remove(key) }
    }

    @Test
    fun setupVerifyChangeAndDisable4And6DigitPinsWithoutStoringPlaintext() {
        val storage = InMemoryVaultStorage()
        var clockMs = 1_000_000L
        val store = VaultSecurityStore(storage) { clockMs }

        assertFalse(store.isVaultEnabled())
        assertFalse(store.setupPin("123")) // invalid length
        assertFalse(store.setupPin("12ab")) // non-digits
        assertTrue(store.setupPin("2580"))
        assertTrue(store.isVaultEnabled())
        assertEquals(4, store.getPinLength())

        // Plaintext PIN must never appear anywhere in persisted values
        assertTrue(storage.entries.values.none { it.toString().contains("2580") })

        assertTrue(store.verifyPin("2580") is VaultSecurityStore.VerifyResult.Success)
        assertTrue(store.verifyPin("0000") is VaultSecurityStore.VerifyResult.WrongPin)
        assertEquals(1, store.getFailedAttempts())

        // Change from 4-digit to 6-digit PIN resets attempt counter upon verification
        assertTrue(store.changePin("9999", "135790") is VaultSecurityStore.VerifyResult.WrongPin)
        assertTrue(store.changePin("2580", "135790") is VaultSecurityStore.VerifyResult.Success)
        assertEquals(6, store.getPinLength())
        assertEquals(0, store.getFailedAttempts())
        assertTrue(store.verifyPin("135790") is VaultSecurityStore.VerifyResult.Success)

        // Lock policy persistence
        store.setAutoLockPolicy(VaultLockPolicy.AFTER_5_MIN)
        assertEquals(VaultLockPolicy.AFTER_5_MIN, store.getAutoLockPolicy())

        // Disable requires current PIN
        assertTrue(store.disableVault("111111") is VaultSecurityStore.VerifyResult.WrongPin)
        assertTrue(store.disableVault("135790") is VaultSecurityStore.VerifyResult.Success)
        assertFalse(store.isVaultEnabled())
    }

    @Test
    fun repeatedWrongAttemptsTriggerPersistentCooldownLockout() {
        val storage = InMemoryVaultStorage()
        var clockMs = 5_000_000L
        val store = VaultSecurityStore(storage) { clockMs }

        assertTrue(store.setupPin("4826"))

        repeat(4) { idx ->
            val res = store.verifyPin("0000") as VaultSecurityStore.VerifyResult.WrongPin
            assertEquals(idx + 1, res.failedAttempts)
            assertEquals(0L, res.lockoutMs)
        }

        // 5th wrong attempt triggers 30s lockout
        val fifth = store.verifyPin("0000") as VaultSecurityStore.VerifyResult.WrongPin
        assertEquals(5, fifth.failedAttempts)
        assertEquals(30_000L, fifth.lockoutMs)

        // Even the correct PIN is rejected while locked out
        val duringLock = store.verifyPin("4826")
        assertTrue(duringLock is VaultSecurityStore.VerifyResult.LockedOut)

        // Advance clock past lockout -> correct PIN succeeds and resets attempts
        clockMs += 30_001L
        assertEquals(0L, store.getRemainingLockoutMs())
        assertTrue(store.verifyPin("4826") is VaultSecurityStore.VerifyResult.Success)
        assertEquals(0, store.getFailedAttempts())
    }
}
