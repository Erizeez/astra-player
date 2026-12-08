package com.astra.player

import com.astra.player.data.CredentialStatus
import com.astra.player.data.ServerConfigStore
import com.astra.player.model.NasServerConfig
import com.astra.player.model.SourceProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialManagementTest {

    private class InMemoryStorage : ServerConfigStore.KeyValueStorage {
        val strings = mutableMapOf<String, String>()
        val booleans = mutableMapOf<String, Boolean>()

        override fun getString(key: String, defaultValue: String?): String? = strings[key] ?: defaultValue
        override fun putString(key: String, value: String) { strings[key] = value }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = booleans[key] ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { booleans[key] = value }
    }

    @Test
    fun defaultAutoSave_isEnabledByDefaultAndCanBeToggled() {
        val storage = InMemoryStorage()
        val store = ServerConfigStore(storage)

        assertTrue(store.isDefaultAutoSaveEnabled())
        store.setDefaultAutoSaveEnabled(false)
        assertFalse(store.isDefaultAutoSaveEnabled())
    }

    @Test
    fun rememberCredentialsTrue_persistsAcrossAppRestart() {
        val storage = InMemoryStorage()
        val store = ServerConfigStore(storage)

        val server = NasServerConfig(
            id = "nas-1",
            name = "Synology",
            protocol = SourceProtocol.SMB,
            host = "192.168.1.50",
            shareName = "Movies",
            username = "admin",
            password = "secret-password",
            rememberCredentials = true,
        )
        store.save(server)
        assertEquals(CredentialStatus.PERSISTED_ENCRYPTED, store.getCredentialStatus("nas-1"))

        // Simulate app process restart by creating a new ServerConfigStore over same disk storage
        val restartedStore = ServerConfigStore(storage)
        val loaded = restartedStore.getById("nas-1")
        assertNotNull(loaded)
        assertEquals("admin", loaded!!.username)
        assertEquals("secret-password", loaded.password)
        assertFalse(restartedStore.needsCredentialPrompt(loaded))
    }

    @Test
    fun rememberCredentialsFalse_neverWritesSecretToDiskAndForgetsOnRestart() {
        val storage = InMemoryStorage()
        val store = ServerConfigStore(storage)

        val server = NasServerConfig(
            id = "nas-ephemeral",
            name = "Work NAS",
            protocol = SourceProtocol.WEBDAV,
            host = "192.168.1.88",
            port = 5244,
            basePath = "/dav",
            username = "temp_user",
            password = "super_secret_ephemeral_pw",
            rememberCredentials = false,
        )
        store.save(server)

        // During current session: usable in-memory, status is SESSION_ONLY
        val active = store.getById("nas-ephemeral")!!
        assertEquals("temp_user", active.username)
        assertEquals("super_secret_ephemeral_pw", active.password)
        assertEquals(CredentialStatus.SESSION_ONLY, store.getCredentialStatus("nas-ephemeral"))

        // Underlying persisted JSON MUST NOT contain username or password!
        val rawDiskJson = storage.strings.values.joinToString("\n")
        assertFalse("Username leaked to disk!", rawDiskJson.contains("temp_user"))
        assertFalse("Password leaked to disk!", rawDiskJson.contains("super_secret_ephemeral_pw"))

        // After simulated restart: server address stays, credentials are gone & prompt is required
        val restartedStore = ServerConfigStore(storage)
        val afterRestart = restartedStore.getById("nas-ephemeral")!!
        assertEquals("", afterRestart.username)
        assertEquals("", afterRestart.password)
        assertEquals(CredentialStatus.NOT_STORED, restartedStore.getCredentialStatus("nas-ephemeral"))
        assertTrue(restartedStore.needsCredentialPrompt(afterRestart))
    }

    @Test
    fun disablingAutoSaveAndClearingCredentials_scrubsDiskAndSession() {
        val storage = InMemoryStorage()
        val store = ServerConfigStore(storage)

        store.save(
            NasServerConfig(
                id = "smb-1",
                name = "Home SMB",
                protocol = SourceProtocol.SMB,
                host = "192.168.1.10",
                shareName = "VR",
                username = "alice",
                password = "pw1",
                rememberCredentials = true,
            )
        )
        assertEquals(CredentialStatus.PERSISTED_ENCRYPTED, store.getCredentialStatus("smb-1"))

        // Turn OFF auto-save: immediately scrubs disk while keeping active session usable
        store.setRememberCredentials("smb-1", remember = false, keepSessionWhenDisabled = true)
        assertEquals(CredentialStatus.SESSION_ONLY, store.getCredentialStatus("smb-1"))
        val rawAfterToggle = storage.strings.values.joinToString("\n")
        assertFalse(rawAfterToggle.contains("pw1"))
        assertEquals("pw1", store.getById("smb-1")!!.password)

        // Explicit clear wipes BOTH disk and in-memory session, preserving server config
        store.clearCredentials("smb-1")
        assertEquals(CredentialStatus.NOT_STORED, store.getCredentialStatus("smb-1"))
        val cleared = store.getById("smb-1")!!
        assertEquals("192.168.1.10", cleared.host)
        assertEquals("", cleared.username)
        assertEquals("", cleared.password)
        assertTrue(store.needsCredentialPrompt(cleared))
    }
}
