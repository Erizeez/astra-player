package com.astra.player.astv

import com.astra.player.model.VideoProjection
import com.astra.player.tiled.TiledProjectionMeshFactory
import com.pico.spatial.core.math.Vector3
import kotlin.math.acos
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.PI

/**
 * Generalized spherical tile scheduler supporting:
 * - Uniform ERP grids (4x3, 6x4, 12x4)
 * - Latitude-adaptive ERP grids (polar rows with half column count)
 * - Both VR180 (-90..+90) and VR360 (-180..+180 with seamless +-180 wrap-around!)
 *
 * Uses angular-velocity lookahead, hysteresis bonus for active tiles, and sticky decoder slot reuse
 * so resident Qualcomm MediaCodec slots are never unnecessarily evicted.
 */
object AstvTileScheduler {

    private const val LOOKAHEAD_SEC = 0.04f
    private const val MAX_LOOKAHEAD_DEG = 5f
    private const val PREWARM_LOOKAHEAD_SEC = 0.14f
    private const val PREWARM_MAX_LOOKAHEAD_DEG = 18f
    private const val PREWARM_VELOCITY_THRESHOLD = 95f
    private const val HMD_PREWARM_LOOKAHEAD_SEC = 0.25f
    private const val HMD_PREWARM_MAX_LOOKAHEAD_DEG = 25f
    private const val HMD_PREWARM_VELOCITY_THRESHOLD = 22f
    private const val EYE_IN_HEAD_LEAD_THRESHOLD_DEG = 15f
    private const val VELOCITY_DEADZONE_DEG_PER_SEC = 65f
    private const val CONTAINS_BONUS_DEG = 14.0f
    private const val HYSTERESIS_BONUS_DEG = 20.0f
    private const val PRIMARY_SLOT_CAP = 4

    data class ScheduleResult(
        val slotTrackIds: List<Int?>,
        val slotTileIds: List<String?>,
        val changedSlots: List<Int>,
    )

    fun selectActiveTiles(
        header: AstvFileHeader,
        gazeYawDeg: Float,
        gazePitchDeg: Float,
        yawVelDegPerSec: Float = 0f,
        pitchVelDegPerSec: Float = 0f,
        previousSlotTileIds: List<String?> = emptyList(),
        slotCountOverride: Int = header.maxActiveSlots,
        hasHmd: Boolean = false,
        hmdYawDeg: Float = gazeYawDeg,
        hmdPitchDeg: Float = gazePitchDeg,
        hmdYawVelDegPerSec: Float = 0f,
        hmdPitchVelDegPerSec: Float = 0f,
    ): ScheduleResult {
        val slotCount = slotCountOverride.coerceIn(1, header.tiles.size.coerceAtLeast(1))
        val primaryCount = slotCount.coerceAtMost(PRIMARY_SLOT_CAP)
        val is360 = header.projection == VideoProjection.EQUIRECT_360
        val isEac = header.isEac

        val effYawVel = if (abs(yawVelDegPerSec) < VELOCITY_DEADZONE_DEG_PER_SEC) 0f else yawVelDegPerSec
        val effPitchVel = if (abs(pitchVelDegPerSec) < VELOCITY_DEADZONE_DEG_PER_SEC) 0f else pitchVelDegPerSec
        val leadYaw = (effYawVel * LOOKAHEAD_SEC).coerceIn(-MAX_LOOKAHEAD_DEG, MAX_LOOKAHEAD_DEG)
        val leadPitch = (effPitchVel * LOOKAHEAD_SEC).coerceIn(-MAX_LOOKAHEAD_DEG, MAX_LOOKAHEAD_DEG)

        val targetYaw = if (is360) {
            wrapLon180(gazeYawDeg + leadYaw)
        } else {
            (gazeYawDeg + leadYaw).coerceIn(-89f, 89f)
        }
        val targetPitch = (gazePitchDeg + leadPitch).coerceIn(-89.9f, 89.9f)
        val targetGazeDir = TiledProjectionMeshFactory.gazeDirection(targetYaw, targetPitch)
        val prevSet = previousSlotTileIds.filterNotNull().toSet()

        // Stage 1: Primary 2x2 cluster tightly locked around current gaze with hysteresis
        val primaryRanked = header.tiles
            .map { info ->
                val rawDist = if (isEac) {
                    angularDistanceDeg(TiledProjectionMeshFactory.tileCenterDirection(info.spec), targetGazeDir)
                } else {
                    sphericalDistanceDeg(
                        lon1 = info.spec.centerLonDeg,
                        lat1 = info.spec.centerLatDeg,
                        lon2 = targetYaw,
                        lat2 = targetPitch,
                        wrap360 = is360,
                    )
                }
                val containsBonus = if (containsPoint(info.spec, targetYaw, targetPitch, is360)) CONTAINS_BONUS_DEG else 0f
                val stickyBonus = if (info.spec.id in prevSet) HYSTERESIS_BONUS_DEG else 0f
                info to (rawDist - containsBonus - stickyBonus)
            }
            .sortedBy { it.second }
            .take(primaryCount)
            .map { it.first }

        // Stage 2: Directional pre-warm slots (e.g. slots 4..5 in 6-slot mode) predict ahead
        // along eye/head angular velocity so upcoming tiles are ALREADY decoded (0 ms hit!)
        val selected = ArrayList<AstvTileInfo>(slotCount).apply { addAll(primaryRanked) }
        val prewarmCount = slotCount - selected.size
        if (prewarmCount > 0) {
            val primaryIds = selected.map { it.spec.id }.toHashSet()
            val predYaw: Float
            val predPitch: Float
            if (hasHmd) {
                val hasHmdMotion = hypot(hmdYawVelDegPerSec, hmdPitchVelDegPerSec) >= HMD_PREWARM_VELOCITY_THRESHOLD
                if (hasHmdMotion) {
                    val dy = (hmdYawVelDegPerSec * HMD_PREWARM_LOOKAHEAD_SEC).coerceIn(-HMD_PREWARM_MAX_LOOKAHEAD_DEG, HMD_PREWARM_MAX_LOOKAHEAD_DEG)
                    val dp = (hmdPitchVelDegPerSec * HMD_PREWARM_LOOKAHEAD_SEC).coerceIn(-HMD_PREWARM_MAX_LOOKAHEAD_DEG, HMD_PREWARM_MAX_LOOKAHEAD_DEG)
                    val anchorYaw = gazeYawDeg + dy
                    predYaw = if (is360) wrapLon180(anchorYaw) else anchorYaw.coerceIn(-89f, 89f)
                    predPitch = (gazePitchDeg + dp).coerceIn(-89.9f, 89.9f)
                } else {
                    val eyeInHead = hypot(
                        if (is360) wrapLon180(gazeYawDeg - hmdYawDeg) else (gazeYawDeg - hmdYawDeg),
                        gazePitchDeg - hmdPitchDeg,
                    )
                    if (eyeInHead >= EYE_IN_HEAD_LEAD_THRESHOLD_DEG) {
                        val extYaw = targetYaw + (if (is360) wrapLon180(targetYaw - hmdYawDeg) else (targetYaw - hmdYawDeg)) * 0.35f
                        predYaw = if (is360) wrapLon180(extYaw) else extYaw.coerceIn(-89f, 89f)
                        predPitch = (targetPitch + (targetPitch - hmdPitchDeg) * 0.35f).coerceIn(-89.9f, 89.9f)
                    } else {
                        predYaw = targetYaw
                        predPitch = targetPitch
                    }
                }
            } else {
                val hasMotion = hypot(yawVelDegPerSec, pitchVelDegPerSec) >= PREWARM_VELOCITY_THRESHOLD
                predYaw = if (hasMotion) {
                    val dy = (yawVelDegPerSec * PREWARM_LOOKAHEAD_SEC).coerceIn(-PREWARM_MAX_LOOKAHEAD_DEG, PREWARM_MAX_LOOKAHEAD_DEG)
                    if (is360) wrapLon180(gazeYawDeg + dy) else (gazeYawDeg + dy).coerceIn(-89f, 89f)
                } else {
                    targetYaw
                }
                predPitch = if (hasMotion) {
                    val dp = (pitchVelDegPerSec * PREWARM_LOOKAHEAD_SEC).coerceIn(-PREWARM_MAX_LOOKAHEAD_DEG, PREWARM_MAX_LOOKAHEAD_DEG)
                    (gazePitchDeg + dp).coerceIn(-89.9f, 89.9f)
                } else {
                    targetPitch
                }
            }
            val predGazeDir = TiledProjectionMeshFactory.gazeDirection(predYaw, predPitch)
            val prewarmRanked = header.tiles
                .asSequence()
                .filter { it.spec.id !in primaryIds }
                .map { info ->
                    val dist = if (isEac) {
                        angularDistanceDeg(TiledProjectionMeshFactory.tileCenterDirection(info.spec), predGazeDir)
                    } else {
                        sphericalDistanceDeg(
                            lon1 = info.spec.centerLonDeg,
                            lat1 = info.spec.centerLatDeg,
                            lon2 = predYaw,
                            lat2 = predPitch,
                            wrap360 = is360,
                        )
                    }
                    // Keep existing pre-warm tiles sticky to avoid background decoder churn
                    val stickyBonus = if (info.spec.id in prevSet) HYSTERESIS_BONUS_DEG else 0f
                    info to (dist - stickyBonus)
                }
                .sortedBy { it.second }
                .take(prewarmCount)
                .map { it.first }
                .toList()
            selected.addAll(prewarmRanked)
        }

        val ranked = selected
        val targetById = ranked.associateBy { it.spec.id }
        val resultTileIds = MutableList<String?>(slotCount) { null }
        val surviving = HashSet<String>()

        // Pass 1: keep surviving tiles in their exact previous decoder slots (zero flush!)
        for (i in 0 until slotCount) {
            val prevId = previousSlotTileIds.getOrNull(i)
            if (prevId != null && prevId in targetById && prevId !in surviving) {
                resultTileIds[i] = prevId
                surviving += prevId
            }
        }

        // Pass 2: place newly entering tiles into freed slots
        val entering = ranked.filter { it.spec.id !in surviving }
        var enterIdx = 0
        for (i in 0 until slotCount) {
            if (resultTileIds[i] == null && enterIdx < entering.size) {
                resultTileIds[i] = entering[enterIdx++].spec.id
            }
        }

        val changed = ArrayList<Int>()
        val resultTrackIds = List(slotCount) { i ->
            val nextId = resultTileIds[i]
            if (nextId != previousSlotTileIds.getOrNull(i)) {
                changed += i
            }
            nextId?.let { header.tileById[it]?.trackId }
        }

        return ScheduleResult(
            slotTrackIds = resultTrackIds,
            slotTileIds = resultTileIds,
            changedSlots = changed,
        )
    }

    internal fun angularDistanceDeg(a: Vector3, b: Vector3): Float {
        val dot = (a.x * b.x + a.y * b.y + a.z * b.z).toDouble().coerceIn(-1.0, 1.0)
        return (acos(dot) * 180.0 / PI).toFloat()
    }

    private fun containsPoint(
        spec: com.astra.player.tiled.TiledTileSpec,
        lonDeg: Float,
        latDeg: Float,
        wrap360: Boolean,
    ): Boolean {
        if (spec.cubeFace in 0..5) {
            val dir = TiledProjectionMeshFactory.gazeDirection(lonDeg, latDeg)
            val basis = TiledProjectionMeshFactory.eacFaceBasis(spec.cubeFace)
            val dn = dir.x * basis.n.x + dir.y * basis.n.y + dir.z * basis.n.z
            if (dn <= 0.05f) return false
            val du = dir.x * basis.u.x + dir.y * basis.u.y + dir.z * basis.u.z
            val dv = dir.x * basis.v.x + dir.y * basis.v.y + dir.z * basis.v.z
            val alphaDeg = (kotlin.math.atan2(du.toDouble(), dn.toDouble()) * 180.0 / PI).toFloat()
            val betaDeg = (kotlin.math.atan2(dv.toDouble(), dn.toDouble()) * 180.0 / PI).toFloat()
            return alphaDeg in spec.coreLonMinDeg..spec.coreLonMaxDeg &&
                betaDeg in spec.coreLatMinDeg..spec.coreLatMaxDeg
        }
        if (latDeg < spec.coreLatMinDeg || latDeg > spec.coreLatMaxDeg) return false
        return if (!wrap360) {
            lonDeg in spec.coreLonMinDeg..spec.coreLonMaxDeg
        } else {
            val center = (spec.coreLonMinDeg + spec.coreLonMaxDeg) * 0.5f
            val halfSpan = abs(spec.coreLonMaxDeg - spec.coreLonMinDeg) * 0.5f
            abs(wrapLon180(lonDeg - center)) <= halfSpan
        }
    }

    fun sphericalDistanceDeg(
        lon1: Float,
        lat1: Float,
        lon2: Float,
        lat2: Float,
        wrap360: Boolean,
    ): Float {
        val dLonRaw = if (wrap360) wrapLon180(lon1 - lon2) else (lon1 - lon2)
        val avgLatRad = ((lat1 + lat2) * 0.5) * PI / 180.0
        val dLonScaled = (dLonRaw * cos(avgLatRad).coerceAtLeast(0.25)).toFloat()
        val dLat = lat1 - lat2
        return hypot(dLonScaled, dLat)
    }

    fun wrapLon180(deg: Float): Float {
        var d = deg % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }
}
