package com.astra.player.tiled

import android.os.SystemClock
import android.util.Log
import com.astra.player.vr.StageViewOrientation
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.eye.EyeTrackingData
import com.pico.spatial.tracking.eye.EyeTrackingProvider
import com.pico.spatial.tracking.hmd.HMDTrackingData
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class TrackingSource(val label: String) {
    NONE("默认正前"),
    HMD("头动 HMD"),
    EYE("眼动 EYE"),
}

data class GazeViewportSample(
    val source: TrackingSource = TrackingSource.NONE,
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val yawVelDegPerSec: Float = 0f,
    val pitchVelDegPerSec: Float = 0f,
    val eyeSupportState: String = "UNKNOWN",
    val eyeStartResult: String = "UNSTARTED",
    val timestampMs: Long = 0L,
    val hasHmd: Boolean = false,
    val hmdYawDeg: Float = 0f,
    val hmdPitchDeg: Float = 0f,
    val hmdYawVelDegPerSec: Float = 0f,
    val hmdPitchVelDegPerSec: Float = 0f,
)

/**
 * Tracks real-time viewer gaze/head orientation in dome-local spherical coordinates `(yawDeg, pitchDeg)`
 * using PICO Spatial SDK [EyeTrackingProvider] (preferred) with automatic fallback to
 * [HMDTrackingProvider] whenever eye tracking is unsupported, unauthorized, or temporarily stale.
 */
class GazeViewportTracker(
    private val scope: CoroutineScope,
    private val domeOrientationProvider: () -> StageViewOrientation,
) {
    private val _sampleFlow = MutableStateFlow(GazeViewportSample())
    val sampleFlow: StateFlow<GazeViewportSample> = _sampleFlow.asStateFlow()

    private var eyeProvider: EyeTrackingProvider? = null
    private var hmdProvider: HMDTrackingProvider? = null
    private var pollJob: Job? = null

    @Volatile
    private var latestEyeData: EyeTrackingData? = null
    @Volatile
    private var latestEyeReceivedAtMs: Long = 0L
    @Volatile
    private var latestHmdData: HMDTrackingData? = null
    @Volatile
    private var latestHmdReceivedAtMs: Long = 0L

    private var eyeSupportLabel: String = "UNKNOWN"
    private var eyeStartLabel: String = "UNSTARTED"

    private var prevYawDeg: Float = 0f
    private var prevPitchDeg: Float = 0f
    private var prevSampleAtMs: Long = 0L
    private var smoothedYawVel: Float = 0f
    private var smoothedPitchVel: Float = 0f
    private var prevHmdYawDeg: Float = 0f
    private var prevHmdPitchDeg: Float = 0f
    private var prevHmdSampleAtMs: Long = 0L
    private var smoothedHmdYawVel: Float = 0f
    private var smoothedHmdPitchVel: Float = 0f
    private val sampleLock = Any()

    private val eyeListener = DataProvider.DataListener<EyeTrackingData> { data ->
        val nowMs = SystemClock.elapsedRealtime()
        latestEyeData = data
        latestEyeReceivedAtMs = nowMs
        // Zero-poll event-driven push (capped at 120 Hz / 8ms) to shave ~8ms off eye-to-sharpness!
        if (nowMs - prevSampleAtMs >= MIN_EVENT_PUSH_INTERVAL_MS) {
            sampleOnce()
        }
    }

    private val hmdListener = DataProvider.DataListener<HMDTrackingData> { data ->
        latestHmdData = data
        latestHmdReceivedAtMs = SystemClock.elapsedRealtime()
    }

    fun getLatestEyeRotation(): Quat? = latestEyeData?.eyePose?.rotation

    fun getLatestHmdRotation(): Quat? = latestHmdData?.hmdPose?.rotation

    fun start() {
        if (pollJob?.isActive == true) return
        startProvidersSafely()
        pollJob = scope.launch {
            while (isActive) {
                sampleOnce()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        runCatching {
            eyeProvider?.removeListener(eyeListener)
            eyeProvider?.stop()
        }
        runCatching {
            hmdProvider?.removeListener(hmdListener)
            hmdProvider?.stop()
        }
        eyeProvider = null
        hmdProvider = null
        latestEyeData = null
        latestHmdData = null
        prevSampleAtMs = 0L
        smoothedYawVel = 0f
        smoothedPitchVel = 0f
        prevHmdSampleAtMs = 0L
        smoothedHmdYawVel = 0f
        smoothedHmdPitchVel = 0f
    }

    private fun startProvidersSafely() {
        runCatching {
            val ep = EyeTrackingProvider()
            eyeSupportLabel = runCatching { ep.supportState.toString() }.getOrDefault("ERR")
            ep.addListener(eyeListener)
            val startRes = ep.start()
            eyeStartLabel = startRes.toString()
            eyeProvider = ep
            Log.i(TAG, "EyeTrackingProvider support=$eyeSupportLabel start=$eyeStartLabel")
        }.onFailure { t ->
            eyeStartLabel = "EXC:${t.javaClass.simpleName}"
            Log.w(TAG, "EyeTrackingProvider unavailable: ${t.message}")
        }

        runCatching {
            val hp = HMDTrackingProvider()
            hp.addListener(hmdListener)
            val startRes = hp.start()
            hmdProvider = hp
            Log.i(TAG, "HMDTrackingProvider start=$startRes")
        }.onFailure { t ->
            Log.w(TAG, "HMDTrackingProvider unavailable: ${t.message}")
        }
    }

    private fun sampleOnce() = synchronized(sampleLock) {
        val nowMs = SystemClock.elapsedRealtime()

        // Pull latest directly as well in case listener callback is quiet on some ROM builds
        val polledEye = runCatching { eyeProvider?.latestData }.getOrNull()
        if (polledEye != null && polledEye !== latestEyeData) {
            latestEyeData = polledEye
            latestEyeReceivedAtMs = nowMs
        }
        val polledHmd = runCatching { hmdProvider?.latestData }.getOrNull()
        if (polledHmd != null && polledHmd !== latestHmdData) {
            latestHmdData = polledHmd
            latestHmdReceivedAtMs = nowMs
        }

        val eyeRot = latestEyeData?.eyePose?.rotation?.takeIf {
            (nowMs - latestEyeReceivedAtMs) <= EYE_FRESHNESS_MS && isValidQuat(it)
        }
        val hmdRot = latestHmdData?.hmdPose?.rotation?.takeIf {
            (nowMs - latestHmdReceivedAtMs) <= HMD_FRESHNESS_MS && isValidQuat(it)
        }

        val (source, worldRot) = when {
            eyeRot != null -> TrackingSource.EYE to eyeRot
            hmdRot != null -> TrackingSource.HMD to hmdRot
            else -> TrackingSource.NONE to null
        }

        val domeOrient = domeOrientationProvider()
        val (yawDeg, pitchDeg) = if (worldRot != null) {
            worldQuatToDomeYawPitch(worldRot, domeOrient)
        } else {
            (-domeOrient.yawDeg).coerceIn(-90f, 90f) to (-domeOrient.pitchDeg).coerceIn(-90f, 90f)
        }

        if (prevSampleAtMs > 0L) {
            val dtSec = ((nowMs - prevSampleAtMs).coerceAtLeast(1L)) / 1000f
            var dYaw = yawDeg - prevYawDeg
            if (dYaw > 180f) dYaw -= 360f
            if (dYaw < -180f) dYaw += 360f
            val instYawVel = (dYaw / dtSec).coerceIn(-360f, 360f)
            val instPitchVel = ((pitchDeg - prevPitchDeg) / dtSec).coerceIn(-360f, 360f)
            smoothedYawVel = smoothedYawVel * 0.65f + instYawVel * 0.35f
            smoothedPitchVel = smoothedPitchVel * 0.65f + instPitchVel * 0.35f
        }
        prevYawDeg = yawDeg
        prevPitchDeg = pitchDeg
        prevSampleAtMs = nowMs

        val hasHmd = hmdRot != null
        val (hmdYawDeg, hmdPitchDeg) = if (hmdRot != null) {
            worldQuatToDomeYawPitch(hmdRot, domeOrient)
        } else {
            yawDeg to pitchDeg
        }
        if (hasHmd) {
            if (prevHmdSampleAtMs > 0L) {
                val dtSec = ((nowMs - prevHmdSampleAtMs).coerceAtLeast(1L)) / 1000f
                var dHmdYaw = hmdYawDeg - prevHmdYawDeg
                if (dHmdYaw > 180f) dHmdYaw -= 360f
                if (dHmdYaw < -180f) dHmdYaw += 360f
                val instHmdYawVel = (dHmdYaw / dtSec).coerceIn(-360f, 360f)
                val instHmdPitchVel = ((hmdPitchDeg - prevHmdPitchDeg) / dtSec).coerceIn(-360f, 360f)
                smoothedHmdYawVel = smoothedHmdYawVel * 0.70f + instHmdYawVel * 0.30f
                smoothedHmdPitchVel = smoothedHmdPitchVel * 0.70f + instHmdPitchVel * 0.30f
            }
            prevHmdYawDeg = hmdYawDeg
            prevHmdPitchDeg = hmdPitchDeg
            prevHmdSampleAtMs = nowMs
        } else {
            smoothedHmdYawVel = 0f
            smoothedHmdPitchVel = 0f
        }

        _sampleFlow.value = GazeViewportSample(
            source = source,
            yawDeg = yawDeg,
            pitchDeg = pitchDeg,
            yawVelDegPerSec = smoothedYawVel,
            pitchVelDegPerSec = smoothedPitchVel,
            eyeSupportState = eyeSupportLabel,
            eyeStartResult = eyeStartLabel,
            timestampMs = nowMs,
            hasHmd = hasHmd,
            hmdYawDeg = hmdYawDeg,
            hmdPitchDeg = hmdPitchDeg,
            hmdYawVelDegPerSec = smoothedHmdYawVel,
            hmdPitchVelDegPerSec = smoothedHmdPitchVel,
        )
    }

    companion object {
        private const val TAG = "GazeViewportTracker"
        private const val POLL_INTERVAL_MS = 16L // ~60 Hz fallback heartbeat (eyeListener pushes at up to 120 Hz)
        private const val MIN_EVENT_PUSH_INTERVAL_MS = 8L
        private const val EYE_FRESHNESS_MS = 500L
        private const val HMD_FRESHNESS_MS = 1_000L

        private fun isValidQuat(q: Quat): Boolean {
            if (!q.isFinite()) return false
            val normSq = q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w
            return normSq > 1e-4f
        }

        /**
         * Converts a world-space gaze/head quaternion (where forward is `-Z`) into dome-local
         * `(yawDeg, pitchDeg)` aligned with `ProjectionMeshFactory.createEquirectDome`
         * (`+yaw = right`, `+pitch = up`, `0,0 = forward -Z`), undoing any user drag orientation.
         */
        fun worldQuatToDomeYawPitch(
            worldRotation: Quat,
            domeOrientation: StageViewOrientation,
        ): Pair<Float, Float> {
            val forward = worldRotation.normalize().rotateVector(Vector3(0f, 0f, -1f))
            return worldDirectionToDomeYawPitch(forward.x, forward.y, forward.z, domeOrientation)
        }

        fun worldDirectionToDomeYawPitch(
            dx: Float,
            dy: Float,
            dz: Float,
            domeOrientation: StageViewOrientation,
        ): Pair<Float, Float> {
            val len = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-6f)
            val wx = dx / len
            val wy = dy / len
            val wz = dz / len

            // Inverse of dome transform (Ry(yaw) * Rx(pitch)) is Rx(-pitch) * Ry(-yaw)
            val yawRad = domeOrientation.yawDeg * PI / 180.0
            val cosY = cos(yawRad)
            val sinY = sin(yawRad)
            val x1 = (wx * cosY - wz * sinY).toFloat()
            val z1 = (wx * sinY + wz * cosY).toFloat()

            val pitchRad = domeOrientation.pitchDeg * PI / 180.0
            val cosP = cos(pitchRad)
            val sinP = sin(pitchRad)
            val y2 = (wy * cosP + z1 * sinP).toFloat()
            val z2 = (-wy * sinP + z1 * cosP).toFloat()

            val yawDeg = (atan2(x1.toDouble(), (-z2).toDouble()) * 180.0 / PI).toFloat()
            val pitchDeg = (asin(y2.coerceIn(-1f, 1f).toDouble()) * 180.0 / PI).toFloat()
            return yawDeg to pitchDeg
        }
    }
}
