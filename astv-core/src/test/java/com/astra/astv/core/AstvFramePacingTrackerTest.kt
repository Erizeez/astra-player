package com.astra.astv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AstvFramePacingTrackerTest {

    @Test
    fun perfect90HzOneToOneCadenceReportsZeroRepeatsAndZeroSkips() {
        val tracker = AstvFramePacingTracker(periodicIntervalNs = 1_000_000_000L)
        val stepNs = 11_111_111L // ~90 Hz
        var t = 1_000_000_000L
        for (i in 0 until 180) {
            val pts = i * 11_111L
            tracker.onRenderedFrame(
                nowNs = t,
                baseDrained = 1,
                coreSlotIdx = 0,
                coreReady = true,
                coreDrained = 1,
                baseLastPtsUs = pts,
                coreLastPtsUs = pts,
            )
            t += stepNs
        }
        val snap = tracker.getSnapshot()
        assertEquals(180L, snap.totalFrames)
        assertEquals(0L, snap.baseRepeat)
        assertEquals(0L, snap.coreRepeat)
        assertEquals(0L, snap.baseOverwriteSkip)
        assertEquals(0L, snap.coreOverwriteSkip)
        assertEquals(11.11f, snap.renderP50Ms, 0.2f)
        assertEquals(11.11f, snap.coreDtP50Ms, 0.2f)
        assertEquals(11.11f, snap.coreDtP99Ms, 0.2f)

        val summary = tracker.formatFinalSummaryLines()
        assertTrue(summary[0].contains("xrFps=90."))
        assertTrue(summary[0].contains("coreFps=90."))
        assertTrue(summary[0].contains("coreRepPct=0.00"))
    }

    @Test
    fun beatFrequencyJudderPatternDetectsRepeatsOverwriteSkipsAnd22msInterval() {
        val tracker = AstvFramePacingTracker(periodicIntervalNs = 1_000_000_000L)
        val stepNs = 11_111_111L
        var t = 1_000_000_000L
        var basePts = 0L
        var corePts = 0L
        // Initial frame latches slot 2 before starting steady-state cadence
        tracker.onRenderedFrame(
            nowNs = t,
            baseDrained = 1,
            coreSlotIdx = 2,
            coreReady = true,
            coreDrained = 1,
            baseLastPtsUs = 0L,
            coreLastPtsUs = 0L,
        )
        t += stepNs
        // 0, 2, 1 pattern: 1 repeat followed by 1 overwrite-skip + 1 normal frame every 3 frames
        for (i in 0 until 90) {
            val drained = when (i % 3) {
                0 -> 0
                1 -> 2
                else -> 1
            }
            if (drained > 0) {
                basePts += drained * 11_111L
                corePts += drained * 11_111L
            }
            tracker.onRenderedFrame(
                nowNs = t,
                baseDrained = drained,
                coreSlotIdx = 2,
                coreReady = true,
                coreDrained = drained,
                baseLastPtsUs = basePts,
                coreLastPtsUs = corePts,
                baseCodecDropsDelta = if (i == 10) 1L else 0L,
                tileCodecDropsDelta = if (i == 20 || i == 25) 1L else 0L,
            )
            t += stepNs
        }
        val snap = tracker.getSnapshot()
        assertEquals(30L, snap.baseRepeat)
        assertEquals(30L, snap.coreRepeat)
        assertEquals(30L, snap.baseOverwriteSkip)
        assertEquals(30L, snap.coreOverwriteSkip)
        assertEquals(1L, snap.baseCodecDrops)
        assertEquals(2L, snap.tileCodecDrops)
        assertEquals(1, snap.maxCoreRepeatStreak)
        assertTrue("Expected coreDtP95 ~22.2ms, got ${snap.coreDtP95Ms}", snap.coreDtP95Ms in 21.5f..23.0f)

        val tick = tracker.maybeFormatPeriodicTick(t)
        assertTrue(tick != null && tick.contains("coreSkip=30") && tick.contains("tileDrop=2"))
    }

    @Test
    fun switchingCoreTileSlotResetsCadenceWithoutFalseSpike() {
        val tracker = AstvFramePacingTracker()
        val stepNs = 11_111_111L
        var t = 1_000_000_000L
        for (i in 0 until 10) {
            tracker.onRenderedFrame(t, 1, coreSlotIdx = 0, coreReady = true, coreDrained = 1, baseLastPtsUs = i * 11_111L, coreLastPtsUs = i * 11_111L)
            t += stepNs
        }
        // Gaze jumps to slot 3 (was warm on slot 3 since 100ms ago, drains 0 for 2 frames then 1)
        for (i in 10 until 20) {
            tracker.onRenderedFrame(t, 1, coreSlotIdx = 3, coreReady = true, coreDrained = 1, baseLastPtsUs = i * 11_111L, coreLastPtsUs = i * 11_111L)
            t += stepNs
        }
        val snap = tracker.getSnapshot()
        assertEquals(0L, snap.coreRepeat)
        assertEquals(11.11f, snap.coreDtP99Ms, 0.2f)
    }

    @Test
    fun renderCycleReleaseGatePreventsSameCycleDoubleReleaseWithCatchUpEscape() {
        val frameDurUs = 11_111L
        val masterPts = 1_000_000L

        // Same renderSeq on steady 1.0x playback blocks 2nd release
        assertTrue(
            AstvDecoderEngine.shouldGateRenderCycleRelease(
                playingNow = true,
                curRenderSeq = 42L,
                lastReleasedRenderSeq = 42L,
                awaitingFirstRelease = false,
                ptsUs = masterPts,
                masterPtsUs = masterPts,
                frameDurUs = frameDurUs,
                desiredSpeed = 1.0f,
            )
        )

        // Advancing renderSeq unlocks next release
        assertFalse(
            AstvDecoderEngine.shouldGateRenderCycleRelease(
                playingNow = true,
                curRenderSeq = 43L,
                lastReleasedRenderSeq = 42L,
                awaitingFirstRelease = false,
                ptsUs = masterPts,
                masterPtsUs = masterPts,
                frameDurUs = frameDurUs,
                desiredSpeed = 1.0f,
            )
        )

        // Awaiting first frame after tile hot-swap or seek is never blocked
        assertFalse(
            AstvDecoderEngine.shouldGateRenderCycleRelease(
                playingNow = true,
                curRenderSeq = 42L,
                lastReleasedRenderSeq = 42L,
                awaitingFirstRelease = true,
                ptsUs = masterPts,
                masterPtsUs = masterPts,
                frameDurUs = frameDurUs,
                desiredSpeed = 1.0f,
            )
        )

        // Lagging frame behind > 1 frameDur unlocks catch-up release even in same cycle
        assertFalse(
            AstvDecoderEngine.shouldGateRenderCycleRelease(
                playingNow = true,
                curRenderSeq = 42L,
                lastReleasedRenderSeq = 42L,
                awaitingFirstRelease = false,
                ptsUs = masterPts - frameDurUs - 500L,
                masterPtsUs = masterPts,
                frameDurUs = frameDurUs,
                desiredSpeed = 1.0f,
            )
        )

        // High speed (>1.05x) or inactive consumer (curRenderSeq==0) bypasses gate
        assertFalse(
            AstvDecoderEngine.shouldGateRenderCycleRelease(
                playingNow = true,
                curRenderSeq = 42L,
                lastReleasedRenderSeq = 42L,
                awaitingFirstRelease = false,
                ptsUs = masterPts,
                masterPtsUs = masterPts,
                frameDurUs = frameDurUs,
                desiredSpeed = 1.5f,
            )
        )
        assertFalse(
            AstvDecoderEngine.shouldGateRenderCycleRelease(
                playingNow = true,
                curRenderSeq = 0L,
                lastReleasedRenderSeq = 0L,
                awaitingFirstRelease = false,
                ptsUs = masterPts,
                masterPtsUs = masterPts,
                frameDurUs = frameDurUs,
                desiredSpeed = 1.0f,
            )
        )
    }

    @Test
    fun audioClockPllStaysMonotonicThroughHalJitterAndSnapsOnLargeJump() {
        val master = 1_000_000L
        val dt = 1_500L
        // Audio HAL reports 15ms behind predicted due to DMA chunk quantization
        val nextLag = AstvDecoderEngine.stepAudioClockPll(master, dt, audioPtsUs = master + dt - 15_000L)
        // Must remain monotonic (>= master) and slew gently within 800us
        assertTrue("Expected monotonic >= $master, got $nextLag", nextLag >= master)
        assertTrue("Expected gentle pull-back within [700..1500]us delta, got ${nextLag - master}", (nextLag - master) in 700L..1500L)

        // Audio HAL leads by 16ms -> gentle +800us cap
        val nextLead = AstvDecoderEngine.stepAudioClockPll(master, dt, audioPtsUs = master + dt + 16_000L)
        assertEquals(master + dt + 800L, nextLead)

        // Large discontinuity (>80ms) snaps directly
        val snapped = AstvDecoderEngine.stepAudioClockPll(master, dt, audioPtsUs = master + 250_000L)
        assertEquals(master + 250_000L, snapped)
    }

    @Test
    fun pacingTrackerReportsReleasedFpsInTickAndSummary() {
        val tracker = AstvFramePacingTracker(periodicIntervalNs = 1_000_000_000L)
        val stepNs = 11_111_111L
        var t = 1_000_000_000L
        for (i in 0 until 92) {
            tracker.onRenderedFrame(
                nowNs = t,
                baseDrained = 1,
                coreSlotIdx = 0,
                coreReady = true,
                coreDrained = 1,
                baseLastPtsUs = i * 11_111L,
                coreLastPtsUs = i * 11_111L,
                baseReleasedDelta = if (i == 0) 0L else 1L,
            )
            t += stepNs
        }
        val tick = tracker.maybeFormatPeriodicTick(t)
        assertTrue("Expected relFps in tick: $tick", tick != null && tick.contains("relFps=90."))
        val summary = tracker.formatFinalSummaryLines()
        assertTrue("Expected relFps in summary: ${summary[0]}", summary[0].contains("relFps=9"))
    }
}
