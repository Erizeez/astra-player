package com.astra.player.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.astra.player.model.NasServerConfig
import com.astra.player.model.SourceProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

data class SessionCredentials(
    val username: String,
    val password: String,
    val domain: String = "",
)

enum class CredentialStatus(val label: String) {
    GUEST("匿名 / 访客"),
    PERSISTED_ENCRYPTED("已加密自动保存"),
    SESSION_ONLY("仅本次会话有效（未落盘）"),
    NOT_STORED("未保存（连接时询问）"),
    NOT_REQUIRED("无需凭证"),
}

/**
 * Unified NAS server & credential manager backed by Android Keystore [EncryptedSharedPreferences]
 * plus an ephemeral in-memory session vault for servers whose user opted out of auto-saving.
 *
 * Design guarantees:
 * - Default behavior: `defaultAutoSaveCredentials == true` (automatically encrypted & saved).
 * - When `config.rememberCredentials == false`, username/password/domain are NEVER written to disk;
 *   if provided, they live only in [sessionVault] for the active process lifetime.
 * - Exposes a clean [KeyValueStorage] interface so all persistence & opt-out guarantees are
 *   verified directly by fast JVM unit tests.
 */
class ServerConfigStore(
    private val storage: KeyValueStorage,
) {
    constructor(context: Context) : this(SharedPrefsKeyValueStorage(createEncryptedPrefs(context.applicationContext)))

    private val sessionVault = ConcurrentHashMap<String, SessionCredentials>()

    /** Global default for the "Auto-save connection credentials" toggle in Add Server form. */
    fun isDefaultAutoSaveEnabled(): Boolean =
        storage.getBoolean(KEY_DEFAULT_AUTO_SAVE, true)

    fun setDefaultAutoSaveEnabled(enabled: Boolean) {
        storage.putBoolean(KEY_DEFAULT_AUTO_SAVE, enabled)
    }

    /**
     * Returns all servers hydrated with active in-memory session credentials when applicable.
     */
    fun getAll(): List<NasServerConfig> {
        return readPersistedRaw().map { hydrateWithSession(it) }
    }

    fun getById(id: String): NasServerConfig? = getAll().firstOrNull { it.id == id }

    fun getCredentialStatus(serverId: String): CredentialStatus {
        val persisted = readPersistedRaw().firstOrNull { it.id == serverId } ?: return CredentialStatus.NOT_STORED
        if (persisted.protocol == SourceProtocol.DLNA || persisted.protocol == SourceProtocol.LOCAL) {
            return CredentialStatus.NOT_REQUIRED
        }
        if (persisted.isGuest) return CredentialStatus.GUEST
        if (persisted.rememberCredentials && (persisted.username.isNotBlank() || persisted.password.isNotBlank())) {
            return CredentialStatus.PERSISTED_ENCRYPTED
        }
        val inMem = sessionVault[serverId]
        if (inMem != null && (inMem.username.isNotBlank() || inMem.password.isNotBlank())) {
            return CredentialStatus.SESSION_ONLY
        }
        return CredentialStatus.NOT_STORED
    }

    fun needsCredentialPrompt(server: NasServerConfig): Boolean {
        if (server.protocol != SourceProtocol.SMB && server.protocol != SourceProtocol.WEBDAV) return false
        if (server.isGuest) return false
        return server.username.isBlank() && server.password.isBlank()
    }

    fun save(config: NasServerConfig) {
        val existingList = readPersistedRaw().filterNot { it.id == config.id }
        val sanitizedForDisk = if (config.isGuest || !config.rememberCredentials) {
            // Opted-out or guest: NEVER persist credentials on disk
            if (!config.isGuest && (config.username.isNotBlank() || config.password.isNotBlank())) {
                sessionVault[config.id] = SessionCredentials(config.username, config.password, config.domain)
            } else {
                sessionVault.remove(config.id)
            }
            config.copy(username = "", password = "", domain = "")
        } else {
            // Auto-save enabled: persist encrypted on disk & drop redundant session copy
            sessionVault.remove(config.id)
            config
        }
        persistRaw(existingList + sanitizedForDisk)
    }

    /**
     * Updates credentials for an existing server (either persisting them encrypted or storing
     * only in the active session vault depending on [rememberCredentials]).
     */
    fun updateCredentials(
        serverId: String,
        username: String,
        password: String,
        domain: String = "",
        isGuest: Boolean = false,
        rememberCredentials: Boolean,
    ): NasServerConfig? {
        val current = getById(serverId) ?: return null
        val updated = current.copy(
            username = if (isGuest) "" else username,
            password = if (isGuest) "" else password,
            domain = if (isGuest) "" else domain,
            isGuest = isGuest,
            rememberCredentials = rememberCredentials,
        )
        save(updated)
        return getById(serverId)
    }

    /**
     * Toggles whether a server remembers credentials on disk.
     * - Turning OFF immediately erases disk credentials (optionally keeping current session alive).
     * - Turning ON persists any currently held session credentials immediately.
     */
    fun setRememberCredentials(
        serverId: String,
        remember: Boolean,
        keepSessionWhenDisabled: Boolean = true,
    ): NasServerConfig? {
        val current = getById(serverId) ?: return null
        if (!remember) {
            if (keepSessionWhenDisabled && !current.isGuest &&
                (current.username.isNotBlank() || current.password.isNotBlank())
            ) {
                sessionVault[serverId] = SessionCredentials(current.username, current.password, current.domain)
            } else {
                sessionVault.remove(serverId)
            }
            val clearedForDisk = current.copy(
                rememberCredentials = false,
                username = "",
                password = "",
                domain = "",
            )
            val existingList = readPersistedRaw().filterNot { it.id == serverId }
            persistRaw(existingList + clearedForDisk)
        } else {
            val updated = current.copy(rememberCredentials = true)
            save(updated)
        }
        return getById(serverId)
    }

    /**
     * Clears both persisted encrypted credentials and in-memory session credentials for one server,
     * while keeping the server address entry so the user can reconnect later.
     */
    fun clearCredentials(serverId: String) {
        sessionVault.remove(serverId)
        val raw = readPersistedRaw()
        val updated = raw.map { srv ->
            if (srv.id == serverId) {
                srv.copy(username = "", password = "", domain = "", isGuest = false)
            } else {
                srv
            }
        }
        persistRaw(updated)
    }

    /** Clears ALL persisted and in-memory credentials across all saved servers. */
    fun clearAllCredentials() {
        sessionVault.clear()
        val updated = readPersistedRaw().map { srv ->
            srv.copy(username = "", password = "", domain = "", isGuest = false)
        }
        persistRaw(updated)
    }

    /** Clears only ephemeral session credentials (simulates fresh app start). */
    fun clearSessionCredentials() {
        sessionVault.clear()
    }

    fun delete(id: String) {
        sessionVault.remove(id)
        persistRaw(readPersistedRaw().filterNot { it.id == id })
    }

    private fun hydrateWithSession(persisted: NasServerConfig): NasServerConfig {
        if (persisted.isGuest) return persisted
        val session = sessionVault[persisted.id] ?: return persisted
        return if (persisted.username.isBlank() && persisted.password.isBlank()) {
            persisted.copy(
                username = session.username,
                password = session.password,
                domain = session.domain,
            )
        } else {
            persisted
        }
    }

    internal fun readPersistedRaw(): List<NasServerConfig> {
        val raw = storage.getString(KEY_SERVERS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        NasServerConfig(
                            id = obj.getString("id"),
                            name = obj.optString("name", obj.getString("host")),
                            protocol = SourceProtocol.valueOf(obj.getString("protocol")),
                            host = obj.getString("host"),
                            port = obj.optInt("port", 445),
                            shareName = obj.optString("shareName", ""),
                            basePath = obj.optString("basePath", "/"),
                            username = obj.optString("username", ""),
                            password = obj.optString("password", ""),
                            domain = obj.optString("domain", ""),
                            useHttps = obj.optBoolean("useHttps", false),
                            isGuest = obj.optBoolean("isGuest", false),
                            rememberCredentials = obj.optBoolean("rememberCredentials", true),
                        )
                    )
                }
            }
        }.getOrElse {
            Log.e(TAG, "Failed to parse saved servers", it)
            emptyList()
        }
    }

    private fun persistRaw(list: List<NasServerConfig>) {
        val arr = JSONArray()
        for (c in list) {
            arr.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("name", c.name)
                    put("protocol", c.protocol.name)
                    put("host", c.host)
                    put("port", c.port)
                    put("shareName", c.shareName)
                    put("basePath", c.basePath)
                    put("username", c.username)
                    put("password", c.password)
                    put("domain", c.domain)
                    put("useHttps", c.useHttps)
                    put("isGuest", c.isGuest)
                    put("rememberCredentials", c.rememberCredentials)
                }
            )
        }
        storage.putString(KEY_SERVERS, arr.toString())
    }

    interface KeyValueStorage {
        fun getString(key: String, defaultValue: String?): String?
        fun putString(key: String, value: String)
        fun getBoolean(key: String, defaultValue: Boolean): Boolean
        fun putBoolean(key: String, value: Boolean)
    }

    private class SharedPrefsKeyValueStorage(
        private val prefs: SharedPreferences,
    ) : KeyValueStorage {
        override fun getString(key: String, defaultValue: String?): String? =
            prefs.getString(key, defaultValue)

        override fun putString(key: String, value: String) {
            prefs.edit().putString(key, value).apply()
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            prefs.getBoolean(key, defaultValue)

        override fun putBoolean(key: String, value: Boolean) {
            prefs.edit().putBoolean(key, value).apply()
        }
    }

    companion object {
        private const val TAG = "ServerConfigStore"
        private const val PREFS_NAME = "astra_nas_servers"
        private const val KEY_SERVERS = "servers_json"
        private const val KEY_DEFAULT_AUTO_SAVE = "default_auto_save_credentials"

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
                Log.w(TAG, "EncryptedSharedPreferences unavailable, falling back to private prefs", t)
                context.getSharedPreferences("${PREFS_NAME}_fallback", Context.MODE_PRIVATE)
            }
        }
    }
}
