package com.astra.player

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.math.ceil
import kotlin.math.max

/**
 * Multi-instance HEVC Main10 hardware decoder stress benchmark (`c2.qti.hevc.decoder`)
 * on PICO Space Pro. Measures unthrottled peak decode FPS / Gpx/s (Phase A) and
 * 60fps lockstep + periodic 8-frame GOP hot-swap recovery (Phase B) across 6 layouts.
 */
@RunWith(AndroidJUnit4::class)
class VpuMultiInstanceBenchmarkTest {

    companion object {
        private const val TAG = "VpuBench"
        private const val WARMUP_FRAMES = 16
        private const val MEASURE_FRAMES = 180
        private const val FRAME_INTERVAL_NS = 16_666_667L
        private const val PTS_STEP_US = 16_667L
        private const val GOP_FRAMES = 8
        private const val PIPELINE_LEAD_FRAMES = 4
        private const val PHASE_TIMEOUT_MS = 40_000L
    }

    private data class SamplePacket(
        val data: ByteArray,
        val ptsUs: Long,
        val flags: Int,
    )

    private data class LoadedTrack(
        val fileName: String,
        val format: MediaFormat,
        val width: Int,
        val height: Int,
        val packets: List<SamplePacket>,
    ) {
        val pixelsPerFrame: Long get() = width.toLong() * height.toLong()
    }

    private data class BenchConfig(
        val name: String,
        val baseFile: String,
        val tileFile: String,
        val tileCount: Int,
    ) {
        val totalInstances: Int get() = 1 + tileCount
    }

    private data class PhaseAResult(
        val ok: Boolean,
        val wallFps: Double,
        val minInstanceFps: Double,
        val aggGpxPerSec: Double,
        val elapsedMs: Double,
        val error: String? = null,
    )

    private data class PhaseBResult(
        val ok: Boolean,
        val steadyMaxSpreadMs: Double,
        val p99LateMs: Double,
        val avgSwapMs: Double,
        val maxSwapMs: Double,
        val lateSteadyFrames: Int,
        val error: String? = null,
    )

    private class GlSurfacePool(slotCount: Int, widths: IntArray, heights: IntArray) {
        private val thread = HandlerThread("VpuBenchGL").apply { start() }
        val handler = Handler(thread.looper)
        private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var context: EGLContext = EGL14.EGL_NO_CONTEXT
        private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
        private val texIds = IntArray(slotCount)
        val surfaceTextures = arrayOfNulls<SurfaceTexture>(slotCount)
        val surfaces = arrayOfNulls<Surface>(slotCount)
        val consumedFrames = Array(slotCount) { AtomicInteger(0) }
        private val released = AtomicBoolean(false)

        init {
            val latch = CountDownLatch(1)
            val err = AtomicReference<Throwable?>(null)
            handler.post {
                try {
                    display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                    val ver = IntArray(2)
                    check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize failed" }
                    val cfgAttribs = intArrayOf(
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_NONE,
                    )
                    val cfgs = arrayOfNulls<EGLConfig>(1)
                    val num = IntArray(1)
                    check(EGL14.eglChooseConfig(display, cfgAttribs, 0, cfgs, 0, 1, num, 0) && num[0] > 0) {
                        "eglChooseConfig failed"
                    }
                    val cfg = cfgs[0]!!
                    context = EGL14.eglCreateContext(
                        display, cfg, EGL14.EGL_NO_CONTEXT,
                        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
                    )
                    check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
                    pbuffer = EGL14.eglCreatePbufferSurface(
                        display, cfg,
                        intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
                    )
                    check(pbuffer != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface failed" }
                    check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) { "eglMakeCurrent failed" }

                    GLES20.glGenTextures(slotCount, texIds, 0)
                    for (i in 0 until slotCount) {
                        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texIds[i])
                        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                        val st = SurfaceTexture(texIds[i])
                        st.setDefaultBufferSize(widths[i], heights[i])
                        st.setOnFrameAvailableListener(
                            { tex ->
                                if (!released.get()) {
                                    try {
                                        tex.updateTexImage()
                                    } catch (_: Throwable) {
                                    }
                                    consumedFrames[i].incrementAndGet()
                                }
                            },
                            handler,
                        )
                        surfaceTextures[i] = st
                        surfaces[i] = Surface(st)
                    }
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                } catch (t: Throwable) {
                    err.set(t)
                } finally {
                    latch.countDown()
                }
            }
            check(latch.await(10, TimeUnit.SECONDS)) { "GL init timed out" }
            err.get()?.let { throw it }
        }

        fun drainOnGlThread() {
            if (released.get()) return
            val latch = CountDownLatch(1)
            handler.post {
                for (i in surfaceTextures.indices) {
                    try {
                        surfaceTextures[i]?.updateTexImage()
                    } catch (_: Throwable) {
                    }
                }
                latch.countDown()
            }
            latch.await(1, TimeUnit.SECONDS)
        }

        fun release() {
            if (!released.compareAndSet(false, true)) return
            val latch = CountDownLatch(1)
            handler.post {
                for (s in surfaces) {
                    try { s?.release() } catch (_: Throwable) {}
                }
                for (st in surfaceTextures) {
                    try { st?.setOnFrameAvailableListener(null); st?.release() } catch (_: Throwable) {}
                }
                try {
                    if (texIds.isNotEmpty()) GLES20.glDeleteTextures(texIds.size, texIds, 0)
                } catch (_: Throwable) {}
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
                latch.countDown()
            }
            latch.await(5, TimeUnit.SECONDS)
            thread.quitSafely()
        }
    }

    @Test
    fun verifyDeviceRgba16fBaseFboSupport() {
        val thread = HandlerThread("Rgba16fProbe").apply { start() }
        val handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        val err = AtomicReference<Throwable?>(null)
        val summary = AtomicReference<String>("")
        handler.post {
            var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
            var context: EGLContext = EGL14.EGL_NO_CONTEXT
            var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
            try {
                display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                val ver = IntArray(2)
                check(EGL14.eglInitialize(display, ver, 0, ver, 1))
                val cfgAttribs = intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE,
                )
                val cfgs = arrayOfNulls<EGLConfig>(1)
                val num = IntArray(1)
                check(EGL14.eglChooseConfig(display, cfgAttribs, 0, cfgs, 0, 1, num, 0) && num[0] > 0)
                context = EGL14.eglCreateContext(
                    display, cfgs[0]!!, EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
                )
                check(context != EGL14.EGL_NO_CONTEXT) { "ES 3.0 context creation failed" }
                pbuffer = EGL14.eglCreatePbufferSurface(
                    display, cfgs[0]!!, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
                )
                check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context))

                val renderer = GLES20.glGetString(GLES20.GL_RENDERER)
                val glVer = GLES20.glGetString(GLES20.GL_VERSION)
                val exts = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: ""
                val hasExt = exts.contains("GL_EXT_color_buffer_half_float") || exts.contains("GL_EXT_color_buffer_float")

                val tex = IntArray(1)
                val fbo = IntArray(1)
                GLES20.glGenTextures(1, tex, 0)
                GLES20.glGenFramebuffers(1, fbo, 0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, 5760, 1440, 0,
                    GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT, null,
                )
                val texErr = GLES20.glGetError()
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex[0], 0)
                val fboStatus = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glDeleteFramebuffers(1, fbo, 0)
                GLES20.glDeleteTextures(1, tex, 0)

                val msg = "RGBA16F_PROBE renderer='$renderer' gl='$glVer' hasColorFloatExt=$hasExt texErr=0x${Integer.toHexString(texErr)} fboStatus=0x${Integer.toHexString(fboStatus)} complete=${fboStatus == GLES20.GL_FRAMEBUFFER_COMPLETE}"
                summary.set(msg)
                Log.i(TAG, msg)
                assertTrue(msg, texErr == GLES20.GL_NO_ERROR && fboStatus == GLES20.GL_FRAMEBUFFER_COMPLETE)
            } catch (t: Throwable) {
                err.set(t)
            } finally {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
                latch.countDown()
            }
        }
        check(latch.await(10, TimeUnit.SECONDS))
        thread.quitSafely()
        err.get()?.let { throw it }
    }

    @Test
    fun runMultiInstanceHardwareBenchmark() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val benchDir = File(ctx.getExternalFilesDir(null), "vpu_bench")
        assertTrue("Missing vpu_bench directory: ${benchDir.absolutePath}", benchDir.isDirectory)

        val fileNames = listOf(
            "bench_base_7680x1920.mp4",
            "bench_base_5760x1440.mp4",
            "bench_tile_3072x2304.mp4",
            "bench_tile_3328x2496.mp4",
            "bench_tile_3072x1536.mp4",
            "bench_tile_2304x1536.mp4",
        )
        val loaded = LinkedHashMap<String, LoadedTrack>()
        for (name in fileNames) {
            val f = File(benchDir, name)
            assertTrue("Missing benchmark file: ${f.absolutePath}", f.isFile && f.length() > 1024)
            loaded[name] = loadTrackIntoRam(f)
            Log.i(TAG, "Preloaded ${name}: ${loaded[name]!!.width}x${loaded[name]!!.height}, packets=${loaded[name]!!.packets.size}")
        }

        val configs = listOf(
            BenchConfig("A_Baseline_5inst", "bench_base_7680x1920.mp4", "bench_tile_3072x2304.mp4", 4),
            BenchConfig("B_SmallBase_5inst", "bench_base_5760x1440.mp4", "bench_tile_3072x2304.mp4", 4),
            BenchConfig("C_50PPD_5inst", "bench_base_5760x1440.mp4", "bench_tile_3328x2496.mp4", 4),
            BenchConfig("D_EAC_6Tile_7inst", "bench_base_5760x1440.mp4", "bench_tile_3072x1536.mp4", 6),
            BenchConfig("E_EAC_8Tile_9inst", "bench_base_5760x1440.mp4", "bench_tile_3072x1536.mp4", 8),
            BenchConfig("F_Fine_9Tile_10inst", "bench_base_5760x1440.mp4", "bench_tile_2304x1536.mp4", 9),
        )

        val qtiName = findPreferredHevcDecoderName()
        Log.i(TAG, "Preferred HEVC hardware decoder: ${qtiName ?: "default"}")

        val summaryRows = ArrayList<String>()
        for (cfg in configs) {
            val baseTrack = loaded.getValue(cfg.baseFile)
            val tileTrack = loaded.getValue(cfg.tileFile)
            val tracks = Array(cfg.totalInstances) { idx -> if (idx == 0) baseTrack else tileTrack }
            val pxPerFrame = tracks.sumOf { it.pixelsPerFrame }

            val phaseA = runPhaseA(cfg, tracks, pxPerFrame, qtiName)
            System.gc()
            Thread.sleep(350)
            val phaseB = runPhaseB(cfg, tracks, qtiName)
            System.gc()
            Thread.sleep(350)

            val row = String.format(
                Locale.US,
                "| %s | %d (%s + %dx%s) | %.2f Mpx | %s | %.2f / %.2f fps (%.2f Gpx/s) | %.2f ms | %.2f ms | %.2f / %.2f ms | %d |",
                cfg.name,
                cfg.totalInstances,
                "${baseTrack.width}x${baseTrack.height}",
                cfg.tileCount,
                "${tileTrack.width}x${tileTrack.height}",
                pxPerFrame / 1e6,
                if (phaseA.ok && phaseB.ok) "PASS" else "FAIL(${phaseA.error ?: phaseB.error})",
                phaseA.wallFps,
                phaseA.minInstanceFps,
                phaseA.aggGpxPerSec,
                phaseB.steadyMaxSpreadMs,
                phaseB.p99LateMs,
                phaseB.avgSwapMs,
                phaseB.maxSwapMs,
                phaseB.lateSteadyFrames,
            )
            summaryRows.add(row)
            Log.i(TAG, "RESULT ${cfg.name}: PhaseA=$phaseA PhaseB=$phaseB")
        }

        Log.i(TAG, "================ VPU MULTI-INSTANCE BENCHMARK TABLE ================")
        Log.i(TAG, "| Config | Instances | Px/Frame | Status | Wall/MinFPS (Gpx/s) | SteadyMaxSpread | P99 Late | Avg/Max HotSwap | SteadyLateFrames |")
        for (r in summaryRows) {
            Log.i(TAG, r)
        }
        Log.i(TAG, "====================================================================")
    }

    private fun runPhaseA(
        cfg: BenchConfig,
        tracks: Array<LoadedTrack>,
        totalPxPerFrame: Long,
        preferredCodec: String?,
    ): PhaseAResult {
        val n = tracks.size
        val widths = IntArray(n) { tracks[it].width }
        val heights = IntArray(n) { tracks[it].height }
        val glPool = GlSurfacePool(n, widths, heights)
        val codecs = arrayOfNulls<MediaCodec>(n)
        try {
            for (i in 0 until n) {
                try {
                    codecs[i] = createConfiguredDecoder(preferredCodec, tracks[i].format, glPool.surfaces[i]!!)
                } catch (t: Throwable) {
                    return PhaseAResult(false, 0.0, 0.0, 0.0, 0.0, "init[$i]:${t.javaClass.simpleName}:${t.message}")
                }
            }
            val startWallNs = AtomicLong(0L)
            val barrier = CyclicBarrier(n) {
                startWallNs.set(SystemClock.elapsedRealtimeNanos())
            }
            val startTimes = LongArray(n)
            val endTimes = LongArray(n)
            val errors = Array<Throwable?>(n) { null }
            val threads = ArrayList<Thread>(n)
            val totalDecodeCount = WARMUP_FRAMES + MEASURE_FRAMES

            for (i in 0 until n) {
                val codec = codecs[i]!!
                val pkts = tracks[i].packets
                val pktCount = pkts.size
                val t = Thread({
                    try {
                        val info = MediaCodec.BufferInfo()
                        var inIdx = 0
                        var outIdx = 0
                        var eosQueued = false
                        var sawEos = false
                        var alignedAfterWarmup = false

                        while (!sawEos) {
                            if (inIdx < totalDecodeCount) {
                                val bufIdx = codec.dequeueInputBuffer(1_500)
                                if (bufIdx >= 0) {
                                    val src = pkts[inIdx % pktCount]
                                    val ib = codec.getInputBuffer(bufIdx)!!
                                    ib.clear()
                                    ib.put(src.data)
                                    val pts = inIdx.toLong() * PTS_STEP_US
                                    val isLast = (inIdx == totalDecodeCount - 1)
                                    val flags = src.flags or if (isLast) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                                    codec.queueInputBuffer(bufIdx, 0, src.data.size, pts, flags)
                                    inIdx++
                                    if (isLast) eosQueued = true
                                }
                            } else if (!eosQueued) {
                                val bufIdx = codec.dequeueInputBuffer(1_500)
                                if (bufIdx >= 0) {
                                    codec.queueInputBuffer(bufIdx, 0, 0, totalDecodeCount * PTS_STEP_US, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    eosQueued = true
                                }
                            }

                            val oIdx = codec.dequeueOutputBuffer(info, 1_500)
                            if (oIdx >= 0) {
                                val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                val render = info.size > 0
                                codec.releaseOutputBuffer(oIdx, render)
                                if (render) {
                                    outIdx++
                                    if (!alignedAfterWarmup && outIdx == WARMUP_FRAMES) {
                                        alignedAfterWarmup = true
                                        barrier.await(15, TimeUnit.SECONDS)
                                        startTimes[i] = startWallNs.get()
                                    }
                                    if (outIdx == totalDecodeCount) {
                                        endTimes[i] = SystemClock.elapsedRealtimeNanos()
                                    }
                                }
                                if (eos) sawEos = true
                            }
                        }
                        if (endTimes[i] == 0L) {
                            endTimes[i] = SystemClock.elapsedRealtimeNanos()
                        }
                    } catch (t: Throwable) {
                        errors[i] = t
                    }
                }, "PhaseA-${cfg.name}-$i")
                t.start()
                threads.add(t)
            }

            val deadlineMs = SystemClock.uptimeMillis() + PHASE_TIMEOUT_MS
            for (t in threads) {
                val rem = max(100L, deadlineMs - SystemClock.uptimeMillis())
                t.join(rem)
                if (t.isAlive) {
                    return PhaseAResult(false, 0.0, 0.0, 0.0, 0.0, "PhaseA timeout")
                }
            }
            errors.firstOrNull { it != null }?.let { err ->
                return PhaseAResult(false, 0.0, 0.0, 0.0, 0.0, "${err.javaClass.simpleName}:${err.message}")
            }

            glPool.drainOnGlThread()
            val tStart = startWallNs.get()
            val tMaxEnd = endTimes.maxOrNull() ?: tStart
            val wallMs = max(1.0, (tMaxEnd - tStart) / 1e6)
            var minInstFps = Double.MAX_VALUE
            for (i in 0 until n) {
                val ms = max(1.0, (endTimes[i] - startTimes[i]) / 1e6)
                val fps = MEASURE_FRAMES / (ms / 1000.0)
                if (fps < minInstFps) minInstFps = fps
            }
            val wallFps = MEASURE_FRAMES / (wallMs / 1000.0)
            val gpxPerSec = wallFps * totalPxPerFrame.toDouble() / 1e9
            return PhaseAResult(true, wallFps, minInstFps, gpxPerSec, wallMs)
        } catch (t: Throwable) {
            return PhaseAResult(false, 0.0, 0.0, 0.0, 0.0, "${t.javaClass.simpleName}:${t.message}")
        } finally {
            releaseCodecs(codecs)
            glPool.release()
        }
    }

    private fun runPhaseB(
        cfg: BenchConfig,
        tracks: Array<LoadedTrack>,
        preferredCodec: String?,
    ): PhaseBResult {
        val n = tracks.size
        val widths = IntArray(n) { tracks[it].width }
        val heights = IntArray(n) { tracks[it].height }
        val glPool = GlSurfacePool(n, widths, heights)
        val codecs = arrayOfNulls<MediaCodec>(n)
        try {
            for (i in 0 until n) {
                try {
                    codecs[i] = createConfiguredDecoder(preferredCodec, tracks[i].format, glPool.surfaces[i]!!)
                } catch (t: Throwable) {
                    return PhaseBResult(false, 0.0, 0.0, 0.0, 0.0, 0, "init[$i]:${t.javaClass.simpleName}:${t.message}")
                }
            }

            val swapFrames = setOf(30, 60, 90, 120, 150)
            val swapDurationsMs = ArrayList<Double>()
            val steadySpreadsMs = ArrayList<Double>(MEASURE_FRAMES)
            val steadyLatesMs = ArrayList<Double>(MEASURE_FRAMES)
            val tileCount = n - 1
            val inIdx = IntArray(n) { 0 }
            val lastOutPts = LongArray(n) { -1L }
            val info = MediaCodec.BufferInfo()
            var swapCursor = 0

            // Pre-fill initial pipeline and decode frame 0 on all slots before starting 60fps clock
            for (i in 0 until n) {
                feedUpTo(codecs[i]!!, tracks[i].packets, inIdx, i, PIPELINE_LEAD_FRAMES + 1)
            }
            val primeDeadline = SystemClock.uptimeMillis() + 5_000L
            while (lastOutPts.any { it < 0L }) {
                for (i in 0 until n) {
                    if (lastOutPts[i] < 0L) {
                        feedUpTo(codecs[i]!!, tracks[i].packets, inIdx, i, PIPELINE_LEAD_FRAMES + 1)
                        val oIdx = codecs[i]!!.dequeueOutputBuffer(info, 0)
                        if (oIdx >= 0) {
                            val render = info.size > 0
                            val pts = info.presentationTimeUs
                            codecs[i]!!.releaseOutputBuffer(oIdx, render)
                            if (render && pts >= 0L) lastOutPts[i] = pts
                        }
                    }
                }
                if (SystemClock.uptimeMillis() > primeDeadline) {
                    return PhaseBResult(false, 0.0, 0.0, 0.0, 0.0, 0, "Prime f=0 timeout")
                }
                LockSupport.parkNanos(100_000L)
            }

            val t0Ns = SystemClock.elapsedRealtimeNanos()
            for (f in 1 until MEASURE_FRAMES) {
                val targetPtsUs = f.toLong() * PTS_STEP_US
                val targetTimeNs = t0Ns + f.toLong() * FRAME_INTERVAL_NS
                val nowNs = SystemClock.elapsedRealtimeNanos()
                if (nowNs < targetTimeNs) {
                    val waitNsTotal = targetTimeNs - nowNs
                    val waitMs = waitNsTotal / 1_000_000L
                    val waitNsRem = (waitNsTotal % 1_000_000L).toInt()
                    if (waitMs > 0 || waitNsRem > 200_000) {
                        Thread.sleep(waitMs, waitNsRem)
                    }
                }

                val isSwapFrame = (f in swapFrames && tileCount > 0)
                if (isSwapFrame) {
                    val slot = 1 + (swapCursor % tileCount)
                    swapCursor++
                    val swapStartNs = SystemClock.elapsedRealtimeNanos()
                    val swapCodec = codecs[slot]!!
                    val pkts = tracks[slot].packets
                    swapCodec.flush()
                    val gopStart = (f / GOP_FRAMES) * GOP_FRAMES
                    inIdx[slot] = gopStart
                    lastOutPts[slot] = -1L
                    val catchupEnd = f + PIPELINE_LEAD_FRAMES + 1
                    val deadlineSwap = SystemClock.uptimeMillis() + 5_000L
                    while (lastOutPts[slot] < targetPtsUs - 500L) {
                        feedUpTo(swapCodec, pkts, inIdx, slot, catchupEnd)
                        val oIdx = swapCodec.dequeueOutputBuffer(info, 1_000)
                        if (oIdx >= 0) {
                            val render = info.size > 0
                            val pts = info.presentationTimeUs
                            swapCodec.releaseOutputBuffer(oIdx, render)
                            if (render && pts > lastOutPts[slot]) lastOutPts[slot] = pts
                        }
                        if (SystemClock.uptimeMillis() > deadlineSwap) {
                            return PhaseBResult(false, 0.0, 0.0, 0.0, 0.0, 0, "HotSwap timeout at f=$f slot=$slot")
                        }
                    }
                    swapDurationsMs.add((SystemClock.elapsedRealtimeNanos() - swapStartNs) / 1e6)
                }

                val frameDoneNs = LongArray(n)
                val stepStartNs = SystemClock.elapsedRealtimeNanos()
                val stepDeadlineMs = SystemClock.uptimeMillis() + 3_000L

                while (true) {
                    var allReached = true
                    for (i in 0 until n) {
                        if (lastOutPts[i] < targetPtsUs - 500L) {
                            feedUpTo(codecs[i]!!, tracks[i].packets, inIdx, i, f + PIPELINE_LEAD_FRAMES + 1)
                            val oIdx = codecs[i]!!.dequeueOutputBuffer(info, 0)
                            if (oIdx >= 0) {
                                val render = info.size > 0
                                val pts = info.presentationTimeUs
                                codecs[i]!!.releaseOutputBuffer(oIdx, render)
                                if (render && pts >= lastOutPts[i]) {
                                    lastOutPts[i] = pts
                                    if (pts >= targetPtsUs - 500L && frameDoneNs[i] == 0L) {
                                        frameDoneNs[i] = SystemClock.elapsedRealtimeNanos()
                                    }
                                }
                            }
                            if (lastOutPts[i] < targetPtsUs - 500L) {
                                allReached = false
                            }
                        } else if (frameDoneNs[i] == 0L) {
                            frameDoneNs[i] = stepStartNs
                        }
                    }
                    if (allReached) break
                    if (SystemClock.uptimeMillis() > stepDeadlineMs) {
                        return PhaseBResult(false, 0.0, 0.0, 0.0, 0.0, 0, "Lockstep timeout at f=$f")
                    }
                    LockSupport.parkNanos(100_000L)
                }

                if (!isSwapFrame && f > 2) {
                    val maxDone = frameDoneNs.maxOrNull() ?: stepStartNs
                    val minDone = frameDoneNs.minOrNull() ?: stepStartNs
                    steadySpreadsMs.add(max(0.0, (maxDone - minDone) / 1e6))
                    steadyLatesMs.add(max(0.0, (maxDone - targetTimeNs) / 1e6))
                }
            }

            glPool.drainOnGlThread()
            val sortedLate = steadyLatesMs.sorted()
            val p99Idx = ceil(0.99 * sortedLate.size).toInt().coerceIn(0, sortedLate.lastIndex)
            val steadyMaxSpread = steadySpreadsMs.maxOrNull() ?: 0.0
            val p99Late = sortedLate[p99Idx]
            val avgSwap = if (swapDurationsMs.isNotEmpty()) swapDurationsMs.average() else 0.0
            val maxSwap = swapDurationsMs.maxOrNull() ?: 0.0
            val lateCount = steadyLatesMs.count { it > 16.67 }
            return PhaseBResult(true, steadyMaxSpread, p99Late, avgSwap, maxSwap, lateCount)
        } catch (t: Throwable) {
            return PhaseBResult(false, 0.0, 0.0, 0.0, 0.0, 0, "${t.javaClass.simpleName}:${t.message}")
        } finally {
            releaseCodecs(codecs)
            glPool.release()
        }
    }

    private fun feedUpTo(
        codec: MediaCodec,
        packets: List<SamplePacket>,
        inIdx: IntArray,
        slot: Int,
        targetEndIdx: Int,
    ) {
        val pktCount = packets.size
        while (inIdx[slot] < targetEndIdx) {
            val bufIdx = codec.dequeueInputBuffer(0)
            if (bufIdx < 0) break
            val cur = inIdx[slot]
            val src = packets[cur % pktCount]
            val ib = codec.getInputBuffer(bufIdx)!!
            ib.clear()
            ib.put(src.data)
            val ptsUs = cur.toLong() * PTS_STEP_US
            codec.queueInputBuffer(bufIdx, 0, src.data.size, ptsUs, src.flags)
            inIdx[slot] = cur + 1
        }
    }

    private fun createConfiguredDecoder(
        preferredCodec: String?,
        format: MediaFormat,
        surface: Surface,
    ): MediaCodec {
        val codec = if (preferredCodec != null) {
            MediaCodec.createByCodecName(preferredCodec)
        } else {
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        }
        val fmt = MediaFormat(format)
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
        codec.configure(fmt, surface, null, 0)
        codec.start()
        return codec
    }

    private fun releaseCodecs(codecs: Array<MediaCodec?>) {
        for (i in codecs.indices) {
            val c = codecs[i] ?: continue
            try { c.stop() } catch (_: Throwable) {}
            try { c.release() } catch (_: Throwable) {}
            codecs[i] = null
        }
    }

    private fun findPreferredHevcDecoderName(): String? {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        for (info in infos) {
            if (info.isEncoder) continue
            if (info.name.equals("c2.qti.hevc.decoder", ignoreCase = true) &&
                info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
            ) {
                return info.name
            }
        }
        return null
    }

    private fun loadTrackIntoRam(file: File): LoadedTrack {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)
        try {
            var videoTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    format = fmt
                    break
                }
            }
            require(videoTrack >= 0 && format != null) { "No video track in ${file.name}" }
            extractor.selectTrack(videoTrack)
            val width = format!!.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            val maxInput = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(1024 * 1024)
            } else {
                2 * 1024 * 1024
            }
            val tmp = ByteBuffer.allocateDirect(maxInput)
            val packets = ArrayList<SamplePacket>(MEASURE_FRAMES)
            while (true) {
                tmp.clear()
                val size = extractor.readSampleData(tmp, 0)
                if (size < 0) break
                val bytes = ByteArray(size)
                tmp.position(0)
                tmp.limit(size)
                tmp.get(bytes)
                val flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                packets.add(SamplePacket(bytes, extractor.sampleTime, flags))
                extractor.advance()
            }
            return LoadedTrack(file.name, format, width, height, packets)
        } finally {
            extractor.release()
        }
    }
}
