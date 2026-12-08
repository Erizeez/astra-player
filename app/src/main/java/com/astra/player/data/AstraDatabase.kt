package com.astra.player.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.astra.player.model.AspectMode
import com.astra.player.model.FavoriteDirItem
import com.astra.player.model.FrequentDirItem
import com.astra.player.model.PlaybackHistoryItem
import com.astra.player.model.SourceProtocol
import com.astra.player.model.StereoLayout
import com.astra.player.model.VideoProjection
import com.astra.player.model.VrFormatSpec

class AstraDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE vr_overrides (
                media_key TEXT PRIMARY KEY,
                projection TEXT NOT NULL,
                stereo_layout TEXT NOT NULL,
                aspect_mode TEXT NOT NULL,
                force_2d INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS dir_vr_overrides (
                dir_uri TEXT PRIMARY KEY,
                projection TEXT NOT NULL,
                stereo_layout TEXT NOT NULL,
                aspect_mode TEXT NOT NULL,
                force_2d INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE playback_history (
                media_key TEXT PRIMARY KEY,
                uri TEXT NOT NULL,
                title TEXT NOT NULL,
                protocol TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                position_ms INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL,
                last_played_ms INTEGER NOT NULL,
                server_id TEXT,
                parent_uri TEXT,
                stream_url TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE favorite_dirs (
                uri TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                protocol TEXT NOT NULL,
                server_id TEXT,
                added_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS frequent_dirs (
                dir_uri TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                protocol TEXT NOT NULL,
                server_id TEXT,
                play_count INTEGER NOT NULL DEFAULT 1,
                last_played_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS dir_vr_overrides (
                    dir_uri TEXT PRIMARY KEY,
                    projection TEXT NOT NULL,
                    stereo_layout TEXT NOT NULL,
                    aspect_mode TEXT NOT NULL,
                    force_2d INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }
        if (oldVersion < 3) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS frequent_dirs (
                    dir_uri TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    protocol TEXT NOT NULL,
                    server_id TEXT,
                    play_count INTEGER NOT NULL DEFAULT 1,
                    last_played_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }
    }

    fun saveVrOverride(mediaKey: String, spec: VrFormatSpec) {
        val values = ContentValues().apply {
            put("media_key", mediaKey)
            put("projection", spec.projection.name)
            put("stereo_layout", spec.stereoLayout.name)
            put("aspect_mode", spec.aspectMode.name)
            put("force_2d", if (spec.force2D) 1 else 0)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("vr_overrides", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getVrOverride(mediaKey: String): VrFormatSpec? {
        readableDatabase.rawQuery(
            "SELECT projection, stereo_layout, aspect_mode, force_2d FROM vr_overrides WHERE media_key = ?",
            arrayOf(mediaKey)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return parseVrSpec(cursor, 0)
        }
    }

    /**
     * Looks up a file's persisted format override by exact `uri#size` first, then falls back to
     * matching the bare `uri` (or any stored size variant of the same URI) so history/WebDAV/DLNA
     * entries without size metadata never miss a saved preference.
     */
    fun getVrOverrideForFile(uri: String, sizeBytes: Long): VrFormatSpec? {
        val exactKey = buildMediaKey(uri, sizeBytes)
        getVrOverride(exactKey)?.let { return it }
        if (exactKey != uri) {
            getVrOverride(uri)?.let { return it }
        }
        readableDatabase.rawQuery(
            "SELECT projection, stereo_layout, aspect_mode, force_2d FROM vr_overrides WHERE media_key LIKE ? ORDER BY updated_at DESC LIMIT 1",
            arrayOf("$uri#%")
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return parseVrSpec(cursor, 0)
        }
    }

    fun getAllVrOverrides(): Map<String, VrFormatSpec> {
        val map = LinkedHashMap<String, VrFormatSpec>()
        readableDatabase.rawQuery(
            "SELECT media_key, projection, stereo_layout, aspect_mode, force_2d FROM vr_overrides ORDER BY updated_at DESC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                map[cursor.getString(0)] = parseVrSpec(cursor, 1)
            }
        }
        return map
    }

    fun clearVrOverride(mediaKey: String) {
        writableDatabase.delete("vr_overrides", "media_key = ?", arrayOf(mediaKey))
    }

    fun clearVrOverrideForFile(uri: String, sizeBytes: Long) {
        writableDatabase.delete(
            "vr_overrides",
            "media_key = ? OR media_key = ? OR media_key LIKE ?",
            arrayOf(buildMediaKey(uri, sizeBytes), uri, "$uri#%")
        )
    }

    fun saveDirVrOverride(dirUri: String, spec: VrFormatSpec) {
        val normalized = normalizeDirUri(dirUri)
        val values = ContentValues().apply {
            put("dir_uri", normalized)
            put("projection", spec.projection.name)
            put("stereo_layout", spec.stereoLayout.name)
            put("aspect_mode", spec.aspectMode.name)
            put("force_2d", if (spec.force2D) 1 else 0)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("dir_vr_overrides", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getDirVrOverride(dirUri: String): VrFormatSpec? {
        val normalized = normalizeDirUri(dirUri)
        readableDatabase.rawQuery(
            "SELECT projection, stereo_layout, aspect_mode, force_2d FROM dir_vr_overrides WHERE dir_uri = ?",
            arrayOf(normalized)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return parseVrSpec(cursor, 0)
        }
    }

    fun getAllDirVrOverrides(): Map<String, VrFormatSpec> {
        val map = LinkedHashMap<String, VrFormatSpec>()
        readableDatabase.rawQuery(
            "SELECT dir_uri, projection, stereo_layout, aspect_mode, force_2d FROM dir_vr_overrides ORDER BY updated_at DESC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                map[cursor.getString(0)] = parseVrSpec(cursor, 1)
            }
        }
        return map
    }

    fun clearDirVrOverride(dirUri: String) {
        writableDatabase.delete("dir_vr_overrides", "dir_uri = ?", arrayOf(normalizeDirUri(dirUri)))
    }

    private fun parseVrSpec(cursor: android.database.Cursor, offset: Int): VrFormatSpec {
        val projection = runCatching { VideoProjection.valueOf(cursor.getString(offset)) }.getOrDefault(VideoProjection.FLAT)
        val stereo = runCatching { StereoLayout.valueOf(cursor.getString(offset + 1)) }.getOrDefault(StereoLayout.MONO)
        val aspect = runCatching { AspectMode.valueOf(cursor.getString(offset + 2)) }.getOrDefault(AspectMode.AUTO)
        val force2D = cursor.getInt(offset + 3) != 0
        return VrFormatSpec(projection, stereo, aspect, force2D)
    }

    fun upsertHistory(item: PlaybackHistoryItem) {
        val values = ContentValues().apply {
            put("media_key", item.mediaKey)
            put("uri", item.uri)
            put("title", item.title)
            put("protocol", item.protocol.name)
            put("size_bytes", item.sizeBytes)
            put("position_ms", item.positionMs)
            put("duration_ms", item.durationMs)
            put("last_played_ms", item.lastPlayedMs)
            put("server_id", item.serverId)
            put("parent_uri", item.parentUri)
            put("stream_url", item.streamUrl)
        }
        writableDatabase.insertWithOnConflict("playback_history", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getHistoryItem(mediaKey: String): PlaybackHistoryItem? {
        readableDatabase.rawQuery(
            "SELECT media_key, uri, title, protocol, size_bytes, position_ms, duration_ms, last_played_ms, server_id, parent_uri, stream_url FROM playback_history WHERE media_key = ?",
            arrayOf(mediaKey)
        ).use { c ->
            if (!c.moveToFirst()) return null
            return PlaybackHistoryItem(
                mediaKey = c.getString(0),
                uri = c.getString(1),
                title = c.getString(2),
                protocol = runCatching { SourceProtocol.valueOf(c.getString(3)) }.getOrDefault(SourceProtocol.LOCAL),
                sizeBytes = c.getLong(4),
                positionMs = c.getLong(5),
                durationMs = c.getLong(6),
                lastPlayedMs = c.getLong(7),
                serverId = c.getString(8),
                parentUri = c.getString(9),
                streamUrl = c.getString(10),
            )
        }
    }

    fun getRecentHistory(limit: Int = 50): List<PlaybackHistoryItem> {
        val list = mutableListOf<PlaybackHistoryItem>()
        readableDatabase.rawQuery(
            "SELECT media_key, uri, title, protocol, size_bytes, position_ms, duration_ms, last_played_ms, server_id, parent_uri, stream_url FROM playback_history ORDER BY last_played_ms DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list += PlaybackHistoryItem(
                    mediaKey = c.getString(0),
                    uri = c.getString(1),
                    title = c.getString(2),
                    protocol = runCatching { SourceProtocol.valueOf(c.getString(3)) }.getOrDefault(SourceProtocol.LOCAL),
                    sizeBytes = c.getLong(4),
                    positionMs = c.getLong(5),
                    durationMs = c.getLong(6),
                    lastPlayedMs = c.getLong(7),
                    serverId = c.getString(8),
                    parentUri = c.getString(9),
                    streamUrl = c.getString(10),
                )
            }
        }
        return list
    }

    fun addFavorite(item: FavoriteDirItem) {
        val values = ContentValues().apply {
            put("uri", item.uri)
            put("name", item.name)
            put("protocol", item.protocol.name)
            put("server_id", item.serverId)
            put("added_at_ms", item.addedAtMs)
        }
        writableDatabase.insertWithOnConflict("favorite_dirs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun removeFavorite(uri: String) {
        writableDatabase.delete("favorite_dirs", "uri = ?", arrayOf(uri))
    }

    fun getFavorites(): List<FavoriteDirItem> {
        val list = mutableListOf<FavoriteDirItem>()
        readableDatabase.rawQuery(
            "SELECT uri, name, protocol, server_id, added_at_ms FROM favorite_dirs ORDER BY added_at_ms DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list += FavoriteDirItem(
                    uri = c.getString(0),
                    name = c.getString(1),
                    protocol = runCatching { SourceProtocol.valueOf(c.getString(2)) }.getOrDefault(SourceProtocol.LOCAL),
                    serverId = c.getString(3),
                    addedAtMs = c.getLong(4),
                )
            }
        }
        return list
    }

    fun recordDirectoryVideoPlay(
        dirUri: String,
        name: String,
        protocol: SourceProtocol,
        serverId: String?,
        playedAtMs: Long = System.currentTimeMillis(),
    ) {
        val normalized = normalizeDirUri(dirUri)
        if (normalized.isBlank()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val prevCount = db.rawQuery(
                "SELECT play_count FROM frequent_dirs WHERE dir_uri = ?",
                arrayOf(normalized),
            ).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            val values = ContentValues().apply {
                put("dir_uri", normalized)
                put("name", name.ifBlank { normalized.substringAfterLast('/').ifBlank { normalized } })
                put("protocol", protocol.name)
                put("server_id", serverId)
                put("play_count", prevCount + 1)
                put("last_played_ms", playedAtMs)
            }
            db.insertWithOnConflict("frequent_dirs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getFrequentDirs(limit: Int = 15): List<FrequentDirItem> {
        val list = mutableListOf<FrequentDirItem>()
        readableDatabase.rawQuery(
            "SELECT dir_uri, name, protocol, server_id, play_count, last_played_ms FROM frequent_dirs ORDER BY play_count DESC, last_played_ms DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                list += FrequentDirItem(
                    uri = c.getString(0),
                    name = c.getString(1),
                    protocol = runCatching { SourceProtocol.valueOf(c.getString(2)) }.getOrDefault(SourceProtocol.LOCAL),
                    serverId = c.getString(3),
                    playCount = c.getInt(4),
                    lastPlayedMs = c.getLong(5),
                )
            }
        }
        return list
    }

    companion object {
        private const val DB_NAME = "astra_player.db"
        private const val DB_VERSION = 3

        fun buildMediaKey(uri: String, sizeBytes: Long): String {
            return if (sizeBytes > 0L) "$uri#$sizeBytes" else uri
        }

        fun normalizeDirUri(dirUri: String): String = dirUri.trimEnd('/')
    }
}
