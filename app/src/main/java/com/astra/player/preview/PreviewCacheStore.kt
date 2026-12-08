package com.astra.player.preview

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class PreviewStripRecord(
    val mediaKey: String,
    val hashedFileName: String,
    val frameCount: Int,
    val tileWidth: Int,
    val tileHeight: Int,
    val durationMs: Long,
    val byteSize: Long,
    val lastAccessMs: Long,
    val populatedCount: Int = frameCount,
    val schemaVersion: Int = 1,
    val populatedMask: Long = PreviewStripLayout.fullMaskForCount(frameCount),
    val blackFrameMask: Long = 0L,
    val coverSlot: Int = -1,
    val isCoverOnly: Boolean = false,
    val isHdCover: Boolean = false,
    val topLeftLuma: Float = -1f,
    val bottomRightLuma: Float = -1f,
) {
    val isComplete: Boolean
        get() {
            val fullMask = PreviewStripLayout.fullMaskForCount(frameCount)
            return fullMask != 0L &&
                (populatedMask and fullMask) == fullMask &&
                populatedCount >= frameCount
        }

    val hasCoverReady: Boolean
        get() = populatedCount > 0 && populatedMask != 0L
}

interface PreviewCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(encrypted: ByteArray): ByteArray
}

/**
 * Hardware-backed Android Keystore AES-256-GCM cipher for encrypting private preview sprite strips.
 * Format: [12-byte random IV] + [ciphertext + 16-byte GCM auth tag].
 */
class AesGcmPreviewCipher(
    private val keyProvider: () -> SecretKey,
) : PreviewCipher {

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
        val iv = cipher.iv
        val body = cipher.doFinal(plain)
        val out = ByteArray(iv.size + body.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(body, 0, out, iv.size, body.size)
        return out
    }

    override fun decrypt(encrypted: ByteArray): ByteArray {
        if (encrypted.size <= GCM_IV_LEN + 16) {
            throw IllegalArgumentException("Corrupted encrypted preview payload")
        }
        val iv = encrypted.copyOfRange(0, GCM_IV_LEN)
        val body = encrypted.copyOfRange(GCM_IV_LEN, encrypted.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(body)
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LEN = 12
        private const val GCM_TAG_BITS = 128
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "astra_private_preview_aes256_v1"

        fun createAndroidKeystoreCipher(): PreviewCipher {
            val cachedKey = getOrCreateAndroidKeystoreKey()
            return AesGcmPreviewCipher { cachedKey }
        }

        fun createInMemoryTestCipher(): PreviewCipher {
            val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val key = SecretKeySpec(raw, "AES")
            return AesGcmPreviewCipher { key }
        }

        private fun getOrCreateAndroidKeystoreKey(): SecretKey {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGen.init(spec)
            return keyGen.generateKey()
        }
    }
}

interface PreviewMetaStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun remove(key: String)
}

class SharedPrefsPreviewMetaStorage(
    private val prefs: SharedPreferences,
) : PreviewMetaStorage {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) { prefs.edit().putString(key, value).apply() }
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = prefs.getBoolean(key, defaultValue)
    override fun putBoolean(key: String, value: Boolean) { prefs.edit().putBoolean(key, value).apply() }
    override fun remove(key: String) { prefs.edit().remove(key).apply() }
}

/**
 * Privacy-first disk cache for encrypted video preview sprite strips.
 *
 * Security & privacy guarantees:
 * - Stored strictly inside `context.noBackupFilesDir/astra_pcache/` (excluded from Android Auto Backup
 *   and invisible to external file managers / MediaStore; `.nomedia` marker written automatically).
 * - Filenames are salted irreversible SHA-256 digests with opaque `.ast` extension (never original filenames).
 * - Payloads are AES-256-GCM encrypted before writing to flash.
 * - Strict LRU byte ceiling ([maxCacheBytes], default 150 MB) automatically evicts oldest entries.
 * - When disk cache is disabled by user ([setDiskCacheEnabled] = false), zero bytes are written to disk.
 */
class PreviewCacheStore(
    private val cacheDir: File,
    private val prefs: PreviewMetaStorage,
    private val cipher: PreviewCipher,
    private val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
) {
    constructor(context: Context, maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES) : this(
        cacheDir = File(context.applicationContext.noBackupFilesDir, CACHE_SUBDIR),
        prefs = SharedPrefsPreviewMetaStorage(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        ),
        cipher = createDefaultCipher(),
        maxCacheBytes = maxCacheBytes,
    )

    private val lock = Any()
    private var indexCache: LinkedHashMap<String, PreviewStripRecord>? = null
    private val localSalt: String by lazy {
        synchronized(lock) {
            val existing = prefs.getString(KEY_SALT)
            if (!existing.isNullOrBlank()) return@lazy existing
            val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val hex = bytes.joinToString("") { "%02x".format(it) }
            prefs.putString(KEY_SALT, hex)
            hex
        }
    }

    init {
        ensureCacheDirReady()
    }

    fun isDiskCacheEnabled(): Boolean = prefs.getBoolean(KEY_DISK_CACHE_ENABLED, true)

    fun setDiskCacheEnabled(enabled: Boolean) {
        prefs.putBoolean(KEY_DISK_CACHE_ENABLED, enabled)
    }

    fun getPreviewConcurrency(): Int {
        val raw = prefs.getString(KEY_CONCURRENCY)?.toIntOrNull() ?: DEFAULT_PREVIEW_CONCURRENCY
        return raw.coerceIn(MIN_PREVIEW_CONCURRENCY, MAX_PREVIEW_CONCURRENCY)
    }

    fun setPreviewConcurrency(value: Int): Int {
        val clamped = value.coerceIn(MIN_PREVIEW_CONCURRENCY, MAX_PREVIEW_CONCURRENCY)
        prefs.putString(KEY_CONCURRENCY, clamped.toString())
        return clamped
    }

    fun getTotalDiskBytes(): Long = synchronized(lock) {
        loadIndexLocked().values.sumOf { it.byteSize }
    }

    fun getCachedEntryCount(): Int = synchronized(lock) {
        loadIndexLocked().size
    }

    /**
     * Reads, validates, and decrypts a cached preview sprite strip (complete or incremental partial).
     * Automatically purges stale/outdated-length/corrupted entries and returns `null` so the caller
     * immediately regenerates a clean strip.
     *
     * Note: Avoids rewriting SharedPreferences on every read hit to eliminate multi-worker I/O
     * contention; LRU timestamps stay updated in the authoritative in-memory index and persist on
     * the next write/eviction.
     */
    fun read(mediaKey: String, requireComplete: Boolean = false): Pair<PreviewStripRecord, ByteArray>? {
        val (rec, file) = synchronized(lock) {
            if (!isDiskCacheEnabled()) return null
            val index = loadIndexLocked()
            val entry = index[mediaKey] ?: return null
            val target = File(cacheDir, entry.hashedFileName)
            val valid = if (requireComplete) {
                isRecordAndFileCompleteLocked(entry, target)
            } else {
                isRecordAndFileUsableLocked(entry, target)
            }
            if (!valid) {
                runCatching { target.delete() }
                index.remove(mediaKey)
                saveIndexLocked(index)
                return null
            }
            val touched = entry.copy(lastAccessMs = System.currentTimeMillis())
            index[mediaKey] = touched
            touched to target
        }

        // Read & decrypt outside global index lock so 10-20 workers never serialize on crypto/flash I/O
        val plain = runCatching { cipher.decrypt(file.readBytes()) }.getOrNull()
        if (plain == null || plain.isEmpty()) {
            synchronized(lock) {
                val index = loadIndexLocked()
                if (index[mediaKey]?.hashedFileName == rec.hashedFileName) {
                    runCatching { file.delete() }
                    index.remove(mediaKey)
                    saveIndexLocked(index)
                }
            }
            return null
        }
        return rec to plain
    }

    fun hasCached(mediaKey: String): Boolean = hasCompleteCached(mediaKey)

    fun hasCompleteCached(mediaKey: String): Boolean = synchronized(lock) {
        if (!isDiskCacheEnabled()) return false
        val rec = loadIndexLocked()[mediaKey] ?: return false
        isRecordAndFileCompleteLocked(rec, File(cacheDir, rec.hashedFileName))
    }

    fun hasPartialCached(mediaKey: String): Boolean = synchronized(lock) {
        if (!isDiskCacheEnabled()) return false
        val rec = loadIndexLocked()[mediaKey] ?: return false
        !rec.isComplete && isRecordAndFileUsableLocked(rec, File(cacheDir, rec.hashedFileName))
    }

    fun hasCoverCached(mediaKey: String): Boolean = synchronized(lock) {
        if (!isDiskCacheEnabled()) return false
        val rec = loadIndexLocked()[mediaKey] ?: return false
        rec.hasCoverReady && isRecordAndFileUsableLocked(rec, File(cacheDir, rec.hashedFileName))
    }

    fun hasHdCoverCached(mediaKey: String): Boolean =
        hasCompleteCached(PreviewStripLayout.hdCoverCacheKey(mediaKey))

    fun readHdCover(mediaKey: String): Pair<PreviewStripRecord, ByteArray>? =
        read(PreviewStripLayout.hdCoverCacheKey(mediaKey), requireComplete = true)

    fun putHdCover(
        mediaKey: String,
        webpBytes: ByteArray,
        durationMs: Long,
        coverSlot: Int,
        topLeftLuma: Float,
        bottomRightLuma: Float,
    ): PreviewStripRecord? = put(
        mediaKey = PreviewStripLayout.hdCoverCacheKey(mediaKey),
        webpBytes = webpBytes,
        frameCount = 1,
        tileWidth = PreviewStripLayout.HD_COVER_WIDTH_PX,
        tileHeight = PreviewStripLayout.HD_COVER_HEIGHT_PX,
        durationMs = durationMs,
        populatedCount = 1,
        schemaVersion = PreviewStripLayout.HD_COVER_CACHE_SCHEMA_VERSION,
        populatedMask = 1L,
        blackFrameMask = 0L,
        coverSlot = coverSlot,
        isCoverOnly = true,
        isHdCover = true,
        topLeftLuma = topLeftLuma,
        bottomRightLuma = bottomRightLuma,
    )

    /**
     * Deletes cached strip (and companion HD cover) from disk and index.
     */
    fun remove(mediaKey: String) = synchronized(lock) {
        val index = loadIndexLocked()
        var changed = false
        listOf(mediaKey, PreviewStripLayout.hdCoverCacheKey(mediaKey)).forEach { key ->
            val rec = index.remove(key)
            if (rec != null) {
                runCatching { File(cacheDir, rec.hashedFileName).delete() }
                changed = true
            }
        }
        if (changed) saveIndexLocked(index)
    }

    /**
     * Audits the entire disk cache on startup:
     * - Purges records with outdated schema version, mismatched frame count (e.g. old 8/10-frame
     *   strips after upgrading to 20 frames), wrong tile dimensions, zero populated frames, missing
     *   or truncated files.
     * - Preserves valid incremental partial checkpoints (current schema v2 + matching 20-frame size
     *   + non-zero bitmask) so interrupted extractions resume cleanly without recomputing frames.
     * - Removes orphaned `.ast` and `.tmp` files left behind by interrupted writes.
     *
     * @return Number of invalid records + orphaned files cleaned up.
     */
    fun validateAndPruneInvalidEntries(allowPartialCheckpoints: Boolean = true): Int = synchronized(lock) {
        ensureCacheDirReady()
        val index = loadIndexLocked()
        var removedCount = 0
        val iter = index.entries.iterator()
        while (iter.hasNext()) {
            val (_, rec) = iter.next()
            val file = File(cacheDir, rec.hashedFileName)
            val valid = if (allowPartialCheckpoints) {
                isRecordAndFileUsableLocked(rec, file)
            } else {
                isRecordAndFileCompleteLocked(rec, file)
            }
            if (!valid) {
                runCatching { file.delete() }
                iter.remove()
                removedCount++
            }
        }
        val validFiles = index.values.mapTo(HashSet()) { it.hashedFileName }
        cacheDir.listFiles()?.forEach { file ->
            if (file.name != ".nomedia" && file.name !in validFiles) {
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    removedCount++
                }
            }
        }
        if (removedCount > 0) {
            saveIndexLocked(index)
        }
        removedCount
    }

    private fun isRecordAndFileCompleteLocked(rec: PreviewStripRecord, file: File): Boolean {
        if (!isRecordAndFileUsableLocked(rec, file)) return false
        if (rec.isHdCover || PreviewStripLayout.isHdCoverCacheKey(rec.mediaKey)) {
            return PreviewStripLayout.isValidHdCoverRecord(
                schemaVersion = rec.schemaVersion,
                frameCount = rec.frameCount,
                width = rec.tileWidth,
                height = rec.tileHeight,
                durationMs = rec.durationMs,
            )
        }
        return PreviewStripLayout.isValidCacheRecord(
            schemaVersion = rec.schemaVersion,
            frameCount = rec.frameCount,
            tileWidth = rec.tileWidth,
            tileHeight = rec.tileHeight,
            durationMs = rec.durationMs,
            populatedCount = rec.populatedCount,
        ) && rec.isComplete
    }

    private fun isRecordAndFileUsableLocked(rec: PreviewStripRecord, file: File): Boolean {
        if (!file.isFile) return false
        val actualLen = file.length()
        if (actualLen <= 0L) return false
        if (rec.byteSize > 0L && actualLen != rec.byteSize) return false
        if (rec.isHdCover || PreviewStripLayout.isHdCoverCacheKey(rec.mediaKey)) {
            return PreviewStripLayout.isValidHdCoverRecord(
                schemaVersion = rec.schemaVersion,
                frameCount = rec.frameCount,
                width = rec.tileWidth,
                height = rec.tileHeight,
                durationMs = rec.durationMs,
            )
        }
        return PreviewStripLayout.isValidIncrementalCacheRecord(
            schemaVersion = rec.schemaVersion,
            frameCount = rec.frameCount,
            tileWidth = rec.tileWidth,
            tileHeight = rec.tileHeight,
            durationMs = rec.durationMs,
            populatedMask = rec.populatedMask,
        ) && rec.populatedCount > 0
    }

    /**
     * Encrypts and persists a WebP sprite strip (complete or incremental checkpoint) to private
     * storage using a unique temp file + atomic rename, enforcing:
     * - Monotonic progress guard: never overwrites a valid cached strip of the same spec that
     *   already has MORE populated frames.
     * - Lock-free encryption & temp write so concurrent workers never stall each other.
     * - Strict LRU byte ceiling.
     */
    fun put(
        mediaKey: String,
        webpBytes: ByteArray,
        frameCount: Int,
        tileWidth: Int,
        tileHeight: Int,
        durationMs: Long,
        populatedCount: Int = frameCount,
        schemaVersion: Int = PreviewStripLayout.CACHE_SCHEMA_VERSION,
        populatedMask: Long = if (populatedCount >= frameCount) {
            PreviewStripLayout.fullMaskForCount(frameCount)
        } else {
            if (populatedCount <= 0) 0L else PreviewStripLayout.fullMaskForCount(populatedCount)
        },
        blackFrameMask: Long = 0L,
        coverSlot: Int = -1,
        isCoverOnly: Boolean = false,
        isHdCover: Boolean = false,
        topLeftLuma: Float = -1f,
        bottomRightLuma: Float = -1f,
    ): PreviewStripRecord? {
        if (!isDiskCacheEnabled()) return null
        val hashedName = "${sha256Hex("$localSalt:$mediaKey")}.ast"

        // Encrypt & write unique temp file outside the global lock so parallel workers never collide
        val encrypted = cipher.encrypt(webpBytes)
        ensureCacheDirReady()
        val tmpFile = File(cacheDir, "$hashedName.${Thread.currentThread().id}.${System.nanoTime()}.tmp")
        try {
            tmpFile.writeBytes(encrypted)
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        }

        return synchronized(lock) {
            if (!isDiskCacheEnabled()) {
                runCatching { tmpFile.delete() }
                return@synchronized null
            }
            val index = loadIndexLocked()
            val existing = index[mediaKey]
            val targetFile = File(cacheDir, hashedName)
            val normalizedMask = populatedMask and PreviewStripLayout.fullMaskForCount(frameCount)
            val effectiveCount = minOf(populatedCount, java.lang.Long.bitCount(normalizedMask))

            // Monotonic progress guard: never regress a valid entry that already has strictly more frames
            if (existing != null &&
                isRecordAndFileUsableLocked(existing, targetFile) &&
                existing.schemaVersion == schemaVersion &&
                existing.frameCount == frameCount &&
                existing.tileWidth == tileWidth &&
                existing.tileHeight == tileHeight &&
                existing.populatedCount > effectiveCount
            ) {
                runCatching { tmpFile.delete() }
                return@synchronized existing
            }

            if (!tmpFile.renameTo(targetFile)) {
                runCatching { targetFile.delete() }
                if (!tmpFile.renameTo(targetFile)) {
                    targetFile.writeBytes(encrypted)
                    runCatching { tmpFile.delete() }
                }
            }

            val record = PreviewStripRecord(
                mediaKey = mediaKey,
                hashedFileName = hashedName,
                frameCount = frameCount,
                tileWidth = tileWidth,
                tileHeight = tileHeight,
                durationMs = durationMs,
                byteSize = encrypted.size.toLong(),
                lastAccessMs = System.currentTimeMillis(),
                populatedCount = effectiveCount,
                schemaVersion = schemaVersion,
                populatedMask = normalizedMask,
                blackFrameMask = blackFrameMask and normalizedMask,
                coverSlot = coverSlot,
                isCoverOnly = isCoverOnly,
                isHdCover = isHdCover,
                topLeftLuma = topLeftLuma,
                bottomRightLuma = bottomRightLuma,
            )
            index[mediaKey] = record
            evictIfNeededLocked(index)
            saveIndexLocked(index)
            record
        }
    }

    fun clearAll() = synchronized(lock) {
        cacheDir.listFiles()?.forEach { file ->
            if (file.name != ".nomedia") {
                runCatching { file.delete() }
            }
        }
        indexCache = LinkedHashMap()
        prefs.remove(KEY_INDEX_JSON)
    }

    private fun evictIfNeededLocked(index: MutableMap<String, PreviewStripRecord>) {
        var total = index.values.sumOf { it.byteSize }
        if (total <= maxCacheBytes) return
        val ordered = index.values.sortedBy { it.lastAccessMs }
        for (item in ordered) {
            if (total <= maxCacheBytes) break
            runCatching { File(cacheDir, item.hashedFileName).delete() }
            index.remove(item.mediaKey)
            total -= item.byteSize
        }
    }

    private fun ensureCacheDirReady() {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
        val nomedia = File(cacheDir, ".nomedia")
        if (!nomedia.exists()) {
            runCatching { nomedia.createNewFile() }
        }
    }

    private fun loadIndexLocked(): LinkedHashMap<String, PreviewStripRecord> {
        indexCache?.let { return it }
        val raw = prefs.getString(KEY_INDEX_JSON).orEmpty()
        val map = LinkedHashMap<String, PreviewStripRecord>()
        if (raw.isNotBlank()) {
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val key = o.getString("k")
                    val frameCount = o.getInt("n")
                    val populatedCount = o.optInt("p", frameCount)
                    val defaultMask = if (populatedCount >= frameCount) {
                        PreviewStripLayout.fullMaskForCount(frameCount)
                    } else {
                        PreviewStripLayout.fullMaskForCount(populatedCount)
                    }
                    map[key] = PreviewStripRecord(
                        mediaKey = key,
                        hashedFileName = o.getString("f"),
                        frameCount = frameCount,
                        tileWidth = o.getInt("w"),
                        tileHeight = o.getInt("h"),
                        durationMs = o.optLong("d", 0L),
                        byteSize = o.optLong("b", 0L),
                        lastAccessMs = o.optLong("t", 0L),
                        populatedCount = populatedCount,
                        schemaVersion = o.optInt("v", 1),
                        populatedMask = o.optLong("m", defaultMask),
                        blackFrameMask = o.optLong("bm", 0L),
                        coverSlot = o.optInt("cs", -1),
                        isCoverOnly = o.optBoolean("co", false),
                        isHdCover = o.optBoolean("hc", false),
                        topLeftLuma = o.optDouble("tl", -1.0).toFloat(),
                        bottomRightLuma = o.optDouble("br", -1.0).toFloat(),
                    )
                }
            }
        }
        indexCache = map
        return map
    }

    private fun saveIndexLocked(index: Map<String, PreviewStripRecord>) {
        val arr = JSONArray()
        index.values.forEach { rec ->
            arr.put(
                JSONObject().apply {
                    put("k", rec.mediaKey)
                    put("f", rec.hashedFileName)
                    put("n", rec.frameCount)
                    put("w", rec.tileWidth)
                    put("h", rec.tileHeight)
                    put("d", rec.durationMs)
                    put("b", rec.byteSize)
                    put("t", rec.lastAccessMs)
                    put("p", rec.populatedCount)
                    put("v", rec.schemaVersion)
                    put("m", rec.populatedMask)
                    if (rec.blackFrameMask != 0L) put("bm", rec.blackFrameMask)
                    if (rec.coverSlot >= 0) put("cs", rec.coverSlot)
                    if (rec.isCoverOnly) put("co", true)
                    if (rec.isHdCover) put("hc", true)
                    if (rec.topLeftLuma >= 0f) put("tl", rec.topLeftLuma.toDouble())
                    if (rec.bottomRightLuma >= 0f) put("br", rec.bottomRightLuma.toDouble())
                }
            )
        }
        prefs.putString(KEY_INDEX_JSON, arr.toString())
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "PreviewCacheStore"
        private const val CACHE_SUBDIR = "astra_pcache"
        private const val PREFS_NAME = "astra_preview_cache_meta"
        private const val KEY_SALT = "local_salt_v1"
        private const val KEY_DISK_CACHE_ENABLED = "disk_cache_enabled"
        private const val KEY_CONCURRENCY = "preview_concurrency_v1"
        private const val KEY_INDEX_JSON = "preview_index_v1"
        const val DEFAULT_MAX_CACHE_BYTES = 150L * 1024L * 1024L // 150 MB hard LRU ceiling
        const val DEFAULT_PREVIEW_CONCURRENCY = 10
        const val MIN_PREVIEW_CONCURRENCY = 1
        const val MAX_PREVIEW_CONCURRENCY = 20

        private fun createDefaultCipher(): PreviewCipher =
            runCatching { AesGcmPreviewCipher.createAndroidKeystoreCipher() }
                .getOrElse {
                    Log.w(TAG, "Keystore unavailable, falling back to session cipher: ${it.message}")
                    AesGcmPreviewCipher.createInMemoryTestCipher()
                }
    }
}
