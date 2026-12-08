package com.astra.player

import com.astra.player.model.SourceProtocol
import com.astra.player.model.StereoLayout
import com.astra.player.model.VirtualFile
import com.astra.player.preview.AesGcmPreviewCipher
import com.astra.player.preview.DirectoryPreviewScheduler
import com.astra.player.preview.PreviewCacheStore
import com.astra.player.preview.PreviewMetaStorage
import com.astra.player.preview.PreviewStripLayout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PreviewStripAndPrivacyCacheTest {

    private class InMemoryPrefs : PreviewMetaStorage {
        private val map = HashMap<String, Any>()
        override fun getString(key: String): String? = map[key] as? String
        override fun putString(key: String, value: String) { map[key] = value }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = (map[key] as? Boolean) ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    @Test
    fun adaptiveTileCountAndTwoPhase20FramePlanMatchWindowWidths() {
        // Default 20 frames, 192x108 -> 3840px wide (safely under 4096 GPU max texture size)
        assertEquals(20, PreviewStripLayout.DEFAULT_FRAME_COUNT)
        assertTrue(PreviewStripLayout.DEFAULT_FRAME_COUNT * PreviewStripLayout.TILE_WIDTH_PX <= 4096)

        // Narrow list row (320dp wide, 52dp tall -> 16:9 tile ≈ 92.4dp -> clamped to minTiles=4)
        assertEquals(4, PreviewStripLayout.computeAdaptiveTileCount(320f, 52f))
        // Wide window row (960dp wide, 52dp tall -> fits 10 tiles)
        assertEquals(10, PreviewStripLayout.computeAdaptiveTileCount(960f, 52f))
        // Medium scrubber width (640dp wide, 56dp tall -> 16:9 tile ≈ 99.6dp -> fits 6 tiles)
        assertEquals(6, PreviewStripLayout.computeAdaptiveTileCount(640f, 56f))

        // Uniform sampling from 20 cached frames to 5 visible slots covers endpoints cleanly
        assertEquals(listOf(0, 5, 10, 14, 19), PreviewStripLayout.sampleTileIndices(20, 5))

        // Two-phase breadth-first extraction covers all 20 slots uniquely with zero overlap
        val p1 = PreviewStripLayout.phase1SlotIndices(20)
        val p2 = PreviewStripLayout.phase2SlotIndices(20)
        assertEquals(PreviewStripLayout.PHASE1_FAST_SLOTS, p1.size)
        assertEquals(20 - PreviewStripLayout.PHASE1_FAST_SLOTS, p2.size)
        assertEquals((0..19).toSet(), (p1 + p2).toSet())
    }

    @Test
    fun concurrencySettingDefaultsTo10AndClampsTo1Through20() {
        val tempDir = Files.createTempDirectory("astra_conc_test").toFile()
        try {
            val store = PreviewCacheStore(
                cacheDir = tempDir,
                prefs = InMemoryPrefs(),
                cipher = AesGcmPreviewCipher.createInMemoryTestCipher(),
            )
            assertEquals(10, store.getPreviewConcurrency())
            assertEquals(1, store.setPreviewConcurrency(0))
            assertEquals(1, store.getPreviewConcurrency())
            assertEquals(20, store.setPreviewConcurrency(99))
            assertEquals(20, store.getPreviewConcurrency())
            assertEquals(14, store.setPreviewConcurrency(14))
            assertEquals(14, store.getPreviewConcurrency())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun directorySchedulerPrioritizesCurrentDirectoryAndSupportsPerDirectoryBatchCancel() {
        val scheduler = DirectoryPreviewScheduler()
        fun makeVideo(dir: String, name: String): Triple<VirtualFile, String, StereoLayout> {
            val uri = "$dir/$name"
            val vf = VirtualFile(uri = uri, name = name, parentUri = dir, protocol = SourceProtocol.LOCAL, isDirectory = false, sizeBytes = 1000L)
            return Triple(vf, "$uri#1000", StereoLayout.MONO)
        }

        // Visit Dir A first
        scheduler.enqueueDirectory(
            dirUri = "file:///movies/A",
            dirTitle = "目录 A",
            videos = listOf(makeVideo("file:///movies/A", "a1.mp4"), makeVideo("file:///movies/A", "a2.mp4")),
            alreadyComplete = { false },
            hasPartialMemory = { false },
            nowMs = 100L,
        )
        // Visit Dir B next -> Dir B becomes current directory (#1 scheduling priority)
        scheduler.enqueueDirectory(
            dirUri = "file:///movies/B",
            dirTitle = "目录 B",
            videos = listOf(makeVideo("file:///movies/B", "b1.mp4"), makeVideo("file:///movies/B", "b2.mp4")),
            alreadyComplete = { false },
            hasPartialMemory = { false },
            nowMs = 200L,
        )

        // First polled tasks MUST come from current directory B, while A stays queued behind it
        val t1 = scheduler.pollNext(playingVideo = false)
        assertNotNull(t1)
        assertEquals("file:///movies/B", t1!!.dirUri)
        assertEquals("b1.mp4", t1.file.name)

        // User switches back to Dir A -> Dir A immediately takes #1 priority for next poll!
        scheduler.setCurrentDirectory("file:///movies/A", nowMs = 300L)
        val t2 = scheduler.pollNext(playingVideo = false)
        assertNotNull(t2)
        assertEquals("file:///movies/A", t2!!.dirUri)
        assertEquals("a1.mp4", t2.file.name)

        // Snapshot lists current directory A first, then B
        val snap = scheduler.snapshot(activeWorkerCount = 2)
        assertEquals(2, snap.directories.size)
        assertEquals("file:///movies/A", snap.directories[0].dirUri)
        assertTrue(snap.directories[0].isCurrentDir)
        assertEquals("file:///movies/B", snap.directories[1].dirUri)
        assertFalse(snap.directories[1].isCurrentDir)

        // Batch cancel Dir B -> in-flight t1 from B is marked cancelled, B disappears from queue, A unaffected
        scheduler.cancelDirectory("file:///movies/B")
        assertTrue(scheduler.isCancelled(t1))
        assertFalse(scheduler.isCancelled(t2))
        val snapAfterCancel = scheduler.snapshot(activeWorkerCount = 1)
        assertEquals(1, snapAfterCancel.directories.size)
        assertEquals("file:///movies/A", snapAfterCancel.directories[0].dirUri)

        // Next poll returns remaining a2.mp4 from A, never b2.mp4 from cancelled B
        val t3 = scheduler.pollNext(playingVideo = false)
        assertNotNull(t3)
        assertEquals("a2.mp4", t3!!.file.name)
        assertNull(scheduler.pollNext(playingVideo = false))
    }

    @Test
    fun encryptedPrivacyCacheWritesOpaqueCiphertextEnforcesLruAndRespectsOptOut() {
        val tempDir = Files.createTempDirectory("astra_preview_test").toFile()
        try {
            val prefs = InMemoryPrefs()
            val cipher = AesGcmPreviewCipher.createInMemoryTestCipher()
            // Tight ceiling ~ 2 entries max so 3rd triggers LRU eviction
            val store = PreviewCacheStore(
                cacheDir = tempDir,
                prefs = prefs,
                cipher = cipher,
                maxCacheBytes = 2500L,
            )

            // .nomedia guard must exist immediately
            assertTrue(File(tempDir, ".nomedia").exists())

            val fakeWebp = "RIFF____WEBPVP8_PRIVATE_SECRET_VIDEO_FRAME_PAYLOAD_".repeat(20).toByteArray()
            val rec1 = store.put(
                "smb://nas/secret_movie_1.mp4#20000000000",
                fakeWebp,
                PreviewStripLayout.DEFAULT_FRAME_COUNT,
                PreviewStripLayout.TILE_WIDTH_PX,
                PreviewStripLayout.TILE_HEIGHT_PX,
                600_000L,
            )
            assertNotNull(rec1)

            // Filename must be opaque .ast hash (no original filename, no .webp/.jpg extension)
            val storedFile = File(tempDir, rec1!!.hashedFileName)
            assertTrue(storedFile.isFile)
            assertTrue(rec1.hashedFileName.endsWith(".ast"))
            assertFalse(rec1.hashedFileName.contains("secret_movie"))
            assertFalse(rec1.hashedFileName.contains(".webp"))

            // On-disk bytes MUST be encrypted ciphertext (must NOT contain plaintext magic header)
            val diskBytes = storedFile.readBytes()
            val diskAsAscii = String(diskBytes, Charsets.ISO_8859_1)
            assertFalse(diskAsAscii.contains("WEBPVP8"))
            assertFalse(diskAsAscii.contains("PRIVATE_SECRET"))

            // Decrypted read must match original bytes bit-for-bit
            val readBack = store.read("smb://nas/secret_movie_1.mp4#20000000000")
            assertNotNull(readBack)
            assertArrayEquals(fakeWebp, readBack!!.second)

            // Add 2 more entries to exceed 2500 bytes -> LRU evicts oldest
            Thread.sleep(5L)
            store.put(
                "smb://nas/movie_2.mp4#100",
                fakeWebp,
                PreviewStripLayout.DEFAULT_FRAME_COUNT,
                PreviewStripLayout.TILE_WIDTH_PX,
                PreviewStripLayout.TILE_HEIGHT_PX,
                120_000L,
            )
            Thread.sleep(5L)
            store.put(
                "smb://nas/movie_3.mp4#100",
                fakeWebp,
                PreviewStripLayout.DEFAULT_FRAME_COUNT,
                PreviewStripLayout.TILE_WIDTH_PX,
                PreviewStripLayout.TILE_HEIGHT_PX,
                120_000L,
            )
            assertTrue(store.getTotalDiskBytes() <= 2500L)
            assertFalse(store.hasCached("smb://nas/secret_movie_1.mp4#20000000000"))

            // Clear all removes every .ast file while keeping .nomedia
            store.clearAll()
            assertEquals(0L, store.getTotalDiskBytes())
            assertTrue(File(tempDir, ".nomedia").exists())
            assertEquals(0, tempDir.listFiles { f -> f.name.endsWith(".ast") }?.size ?: 0)

            // Disabling disk cache guarantees ZERO bytes written to disk
            store.setDiskCacheEnabled(false)
            assertNull(
                store.put(
                    "file:///sdcard/private.mp4#999",
                    fakeWebp,
                    PreviewStripLayout.DEFAULT_FRAME_COUNT,
                    PreviewStripLayout.TILE_WIDTH_PX,
                    PreviewStripLayout.TILE_HEIGHT_PX,
                    60_000L,
                )
            )
            assertEquals(0, tempDir.listFiles { f -> f.name.endsWith(".ast") }?.size ?: 0)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun cacheValidationPurgesOutdatedLengthIncompleteCorruptedAndOrphanEntries() {
        val tempDir = Files.createTempDirectory("astra_validate_cache_test").toFile()
        try {
            val prefs = InMemoryPrefs()
            val store = PreviewCacheStore(
                cacheDir = tempDir,
                prefs = prefs,
                cipher = AesGcmPreviewCipher.createInMemoryTestCipher(),
            )
            val payload = "RIFF____WEBPVP8_VALID_STRIP_PAYLOAD_".repeat(12).toByteArray()

            // 1. Valid current v2 20-frame 192x108 strip
            val validRec = store.put(
                mediaKey = "smb://nas/valid.mp4#1000",
                webpBytes = payload,
                frameCount = 20,
                tileWidth = 192,
                tileHeight = 108,
                durationMs = 300_000L,
                populatedCount = 20,
                schemaVersion = PreviewStripLayout.CACHE_SCHEMA_VERSION,
            )!!

            // 2. Outdated 10-frame strip from before length upgrade
            store.put(
                mediaKey = "smb://nas/old_10frame.mp4#1000",
                webpBytes = payload,
                frameCount = 10,
                tileWidth = 192,
                tileHeight = 108,
                durationMs = 300_000L,
                populatedCount = 10,
                schemaVersion = PreviewStripLayout.CACHE_SCHEMA_VERSION,
            )

            // 3. Old v1 schema entry (e.g. legacy 256x144)
            store.put(
                mediaKey = "smb://nas/legacy_v1.mp4#1000",
                webpBytes = payload,
                frameCount = 20,
                tileWidth = 256,
                tileHeight = 144,
                durationMs = 300_000L,
                populatedCount = 20,
                schemaVersion = 1,
            )

            // 4. Zero-frame broken strip (populatedCount=0 / empty mask)
            store.put(
                mediaKey = "smb://nas/empty_mask.mp4#1000",
                webpBytes = payload,
                frameCount = 20,
                tileWidth = 192,
                tileHeight = 108,
                durationMs = 300_000L,
                populatedCount = 0,
                schemaVersion = PreviewStripLayout.CACHE_SCHEMA_VERSION,
                populatedMask = 0L,
            )

            // 5. Valid v2 incremental partial checkpoint (6/20 frames) -> MUST be preserved for resume!
            val partialMask = (1L shl 0) or (1L shl 4) or (1L shl 8) or (1L shl 12) or (1L shl 16) or (1L shl 19)
            store.put(
                mediaKey = "smb://nas/partial_v2.mp4#1000",
                webpBytes = payload,
                frameCount = 20,
                tileWidth = 192,
                tileHeight = 108,
                durationMs = 300_000L,
                populatedCount = 6,
                schemaVersion = PreviewStripLayout.CACHE_SCHEMA_VERSION,
                populatedMask = partialMask,
            )

            // 6. Corrupted/truncated file on disk
            val corruptRec = store.put(
                mediaKey = "smb://nas/corrupt.mp4#1000",
                webpBytes = payload,
                frameCount = 20,
                tileWidth = 192,
                tileHeight = 108,
                durationMs = 300_000L,
                populatedCount = 20,
                schemaVersion = PreviewStripLayout.CACHE_SCHEMA_VERSION,
            )!!
            File(tempDir, corruptRec.hashedFileName).writeBytes(byteArrayOf(1, 2, 3))

            // 7. Orphan temp/ast files on disk
            val orphanAst = File(tempDir, "orphan_leftover.ast").apply { writeBytes(byteArrayOf(9, 9, 9)) }
            val orphanTmp = File(tempDir, "interrupted.ast.tmp").apply { writeBytes(byteArrayOf(8, 8)) }

            val purged = store.validateAndPruneInvalidEntries()
            assertEquals(6, purged) // 4 invalid records + 2 orphan files

            // Valid complete v2 + valid partial v2 checkpoint both survive
            assertEquals(2, store.getCachedEntryCount())
            assertTrue(store.hasCompleteCached("smb://nas/valid.mp4#1000"))
            assertNotNull(store.read("smb://nas/valid.mp4#1000"))
            assertTrue(File(tempDir, validRec.hashedFileName).isFile)

            assertFalse(store.hasCompleteCached("smb://nas/partial_v2.mp4#1000"))
            assertTrue(store.hasPartialCached("smb://nas/partial_v2.mp4#1000"))
            val partialHit = store.read("smb://nas/partial_v2.mp4#1000")
            assertNotNull(partialHit)
            assertEquals(partialMask, partialHit!!.first.populatedMask)
            assertFalse(partialHit.first.isComplete)

            // Monotonic progress guard: writing a stale 6-frame strip over a 20-frame strip MUST NOT regress it
            val regressed = store.put(
                mediaKey = "smb://nas/valid.mp4#1000",
                webpBytes = payload,
                frameCount = 20,
                tileWidth = 192,
                tileHeight = 108,
                durationMs = 300_000L,
                populatedCount = 6,
                schemaVersion = PreviewStripLayout.CACHE_SCHEMA_VERSION,
                populatedMask = partialMask,
            )!!
            assertEquals(20, regressed.populatedCount)
            assertTrue(regressed.isComplete)

            assertFalse(store.hasCached("smb://nas/old_10frame.mp4#1000"))
            assertNull(store.read("smb://nas/old_10frame.mp4#1000"))
            assertFalse(store.hasCached("smb://nas/legacy_v1.mp4#1000"))
            assertFalse(store.hasCached("smb://nas/empty_mask.mp4#1000"))
            assertFalse(store.hasCached("smb://nas/corrupt.mp4#1000"))
            assertFalse(orphanAst.exists())
            assertFalse(orphanTmp.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun highConcurrencyCacheWritesDoNotLoseEntriesOrLeaveTempFilesAndInterruptRequeues() {
        val tempDir = Files.createTempDirectory("astra_concurrency_stress").toFile()
        try {
            val prefs = InMemoryPrefs()
            val store = PreviewCacheStore(
                cacheDir = tempDir,
                prefs = prefs,
                cipher = AesGcmPreviewCipher.createInMemoryTestCipher(),
                maxCacheBytes = 50L * 1024L * 1024L,
            )
            val threads = 16
            val keysPerThread = 4
            val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
            val latch = java.util.concurrent.CountDownLatch(threads)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
            try {
                for (t in 0 until threads) {
                    pool.submit {
                        try {
                            for (i in 0 until keysPerThread) {
                                val key = "smb://nas/concurrent_${t}_$i.mp4#5000"
                                val partialBytes = "PARTIAL_${t}_$i".repeat(8).toByteArray()
                                val fullBytes = "FULL_${t}_$i".repeat(8).toByteArray()
                                store.put(key, partialBytes, 20, 192, 108, 120_000L, populatedCount = 4, populatedMask = 0b1001001001L)
                                store.put(key, fullBytes, 20, 192, 108, 120_000L, populatedCount = 20)
                                val read = store.read(key)
                                assertNotNull(read)
                                assertArrayEquals(fullBytes, read!!.second)
                                assertTrue(read.first.isComplete)
                            }
                        } catch (err: Throwable) {
                            errors.add(err)
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                assertTrue(latch.await(15, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                pool.shutdownNow()
            }
            assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
            assertEquals(threads * keysPerThread, store.getCachedEntryCount())
            assertEquals(0, tempDir.listFiles { f -> f.name.endsWith(".tmp") }?.size ?: 0)

            // Verify scheduler polite interruption requeues at head of Phase 2 without losing task
            val scheduler = DirectoryPreviewScheduler()
            val vf = VirtualFile("smb://nas/dir/v1.mp4", "v1.mp4", "smb://nas/dir", SourceProtocol.SMB, false, 2000L)
            scheduler.enqueueDirectory(
                dirUri = "smb://nas/dir",
                dirTitle = "dir",
                videos = listOf(Triple(vf, "smb://nas/dir/v1.mp4#2000", StereoLayout.MONO)),
                alreadyComplete = { false },
                hasPartialMemory = { false },
            )
            val t1 = scheduler.pollNext(playingVideo = false)!!
            scheduler.onTaskFinished(t1, completedFullStrip = false, schedulePhase2 = false, requeueInterrupted = true)
            val resumed = scheduler.pollNext(playingVideo = false)
            assertNotNull(resumed)
            assertEquals("smb://nas/dir/v1.mp4#2000", resumed!!.mediaKey)
            assertEquals(com.astra.player.preview.PreviewJobPhase.PHASE2_FILL, resumed.phase)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
