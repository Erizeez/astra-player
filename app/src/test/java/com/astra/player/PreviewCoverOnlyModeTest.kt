package com.astra.player

import com.astra.player.model.SourceProtocol
import com.astra.player.model.StereoLayout
import com.astra.player.model.VirtualFile
import com.astra.player.preview.AesGcmPreviewCipher
import com.astra.player.preview.DirectoryPreviewScheduler
import com.astra.player.preview.PreviewCacheStore
import com.astra.player.preview.PreviewJobPhase
import com.astra.player.preview.PreviewMetaStorage
import com.astra.player.preview.PreviewStripLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class PreviewCoverOnlyModeTest {

    private class InMemoryPrefs : PreviewMetaStorage {
        private val map = HashMap<String, Any>()
        override fun getString(key: String): String? = map[key] as? String
        override fun putString(key: String, value: String) { map[key] = value }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = (map[key] as? Boolean) ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    @Test
    fun coverProbeSlotsStartAtZeroAndAdvanceProgressively() {
        val probes = PreviewStripLayout.coverProbeSlotIndices(20)
        assertEquals(listOf(0, 1, 2, 4, 7), probes)
    }

    @Test
    fun coverOnlySchedulerUpgradesCleanlyToFullStripWhenMultiFrameEnabled() {
        val scheduler = DirectoryPreviewScheduler()
        val dir = "file:///movies/Demo"
        val vf = VirtualFile(
            uri = "$dir/clip.mp4",
            name = "clip.mp4",
            parentUri = dir,
            protocol = SourceProtocol.LOCAL,
            isDirectory = false,
            sizeBytes = 4096L,
        )
        val key = "$dir/clip.mp4#4096"

        scheduler.enqueueDirectory(
            dirUri = dir,
            dirTitle = "Demo",
            videos = listOf(Triple(vf, key, StereoLayout.MONO)),
            alreadyComplete = { false },
            hasPartialMemory = { false },
            coverOnly = true,
        )
        val coverTask = scheduler.pollNext(playingVideo = false)
        assertNotNull(coverTask)
        assertEquals(PreviewJobPhase.COVER_ONLY, coverTask!!.phase)

        scheduler.onTaskFinished(
            task = coverTask,
            completedFullStrip = true,
            schedulePhase2 = false,
        )
        assertNull(scheduler.pollNext(playingVideo = false))

        // Now user enables multi-frame filmstrips for list view: same directory upgrades incrementally
        scheduler.enqueueDirectory(
            dirUri = dir,
            dirTitle = "Demo",
            videos = listOf(Triple(vf, key, StereoLayout.MONO)),
            alreadyComplete = { false },
            hasPartialMemory = { true },
            coverOnly = false,
        )
        val fillTask = scheduler.pollNext(playingVideo = false)
        assertNotNull(fillTask)
        assertEquals(PreviewJobPhase.PHASE2_FILL, fillTask!!.phase)
    }

    @Test
    fun coverOnlyCacheRecordCountsAsCoverCachedButNotFullComplete() {
        val tempDir = Files.createTempDirectory("astra_cover_cache_test").toFile()
        try {
            val store = PreviewCacheStore(
                cacheDir = tempDir,
                prefs = InMemoryPrefs(),
                cipher = AesGcmPreviewCipher.createInMemoryTestCipher(),
            )
            val saved = store.put(
                mediaKey = "file:///movies/intro_black.mp4#1234",
                webpBytes = byteArrayOf(1, 2, 3, 4),
                frameCount = 20,
                tileWidth = PreviewStripLayout.TILE_WIDTH_PX,
                tileHeight = PreviewStripLayout.TILE_HEIGHT_PX,
                durationMs = 180_000L,
                populatedCount = 2,
                schemaVersion = PreviewStripLayout.CACHE_SCHEMA_VERSION,
                populatedMask = 0b11L,
                blackFrameMask = 0b01L,
                coverSlot = 1,
                isCoverOnly = true,
            )
            assertNotNull(saved)
            assertTrue(store.hasCoverCached("file:///movies/intro_black.mp4#1234"))
            assertFalse(store.hasCompleteCached("file:///movies/intro_black.mp4#1234"))

            val loaded = store.read("file:///movies/intro_black.mp4#1234")
            assertNotNull(loaded)
            assertEquals(0b01L, loaded!!.first.blackFrameMask)
            assertEquals(1, loaded.first.coverSlot)
            assertTrue(loaded.first.isCoverOnly)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun standaloneHdCoverStores512x288AndCornerLumasWithoutTouchingStripCache() {
        val tempDir = Files.createTempDirectory("astra_hd_cover_cache_test").toFile()
        try {
            val store = PreviewCacheStore(
                cacheDir = tempDir,
                prefs = InMemoryPrefs(),
                cipher = AesGcmPreviewCipher.createInMemoryTestCipher(),
            )
            val mediaKey = "smb://nas1/Movies/demo.mp4#8192"
            val saved = store.putHdCover(
                mediaKey = mediaKey,
                webpBytes = byteArrayOf(9, 8, 7, 6, 5),
                durationMs = 245_000L,
                coverSlot = 2,
                topLeftLuma = 18.5f,
                bottomRightLuma = 212.0f,
            )
            assertNotNull(saved)
            assertTrue(saved!!.isHdCover)
            assertEquals(512, saved.tileWidth)
            assertEquals(288, saved.tileHeight)
            assertTrue(store.hasHdCoverCached(mediaKey))
            assertFalse(store.hasCompleteCached(mediaKey))

            val hit = store.readHdCover(mediaKey)
            assertNotNull(hit)
            assertEquals(245_000L, hit!!.first.durationMs)
            assertEquals(18.5f, hit.first.topLeftLuma, 0.1f)
            assertEquals(212.0f, hit.first.bottomRightLuma, 0.1f)
            assertEquals(5, hit.second.size)

            // Prune keeps valid HD cover records alongside 20-frame strip records
            assertEquals(0, store.validateAndPruneInvalidEntries())
            assertTrue(store.hasHdCoverCached(mediaKey))

            store.remove(mediaKey)
            assertFalse(store.hasHdCoverCached(mediaKey))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
