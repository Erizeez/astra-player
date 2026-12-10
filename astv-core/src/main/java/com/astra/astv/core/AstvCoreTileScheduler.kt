package com.astra.astv.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

data class AstvVec3(
    val x: Float,
    val y: Float,
    val z: Float,
)

data class AstvEacBasis(
    val u: AstvVec3,
    val v: AstvVec3,
    val n: AstvVec3,
)

/**
 * Predictive Head/Eye decoupled tile scheduler (V2) for EAC 360 & ERP tiled domes.
 *
 * Key V2 improvements over V1:
 * 1. Decouples smooth `headVel` (`>= 18 deg/s`) from high-frequency eye saccades (`60ms` look-ahead, cap `15°`).
 * 2. Directional hysteresis: drops the retention bonus on trailing tiles moving behind the head turn.
 * 3. Dynamic `(slotCount - prefetchSlots)` core + up to 2 forward look-ahead prefetch slots along `headPredDir` (`280ms`, cap `45°`).
 * 4. Free-slot optimal matching: assigns the closest entering center tiles to unblocked, most-trailing evicted slots first.
 */
object AstvCoreTileScheduler {
    const val HYSTERESIS_BONUS_DEG = 14.0f
    const val VELOCITY_DEADZONE_DEG_PER_SEC = 55.0f
    const val EYE_PREDICT_AHEAD_SEC = 0.06f
    const val MAX_EYE_PREDICT_DEG = 15.0f
    const val HEAD_VEL_DEADZONE_DEG_PER_SEC = 18.0f
    const val HEAD_PREFETCH_TWO_THRESHOLD_DEG_PER_SEC = 22.0f
    const val HEAD_PREDICT_AHEAD_SEC = 0.28f
    const val MAX_HEAD_PREDICT_DEG = 45.0f

    private val EAC_BASES = arrayOf(
        // 0: FRONT (-Z)
        AstvEacBasis(u = AstvVec3(1f, 0f, 0f), v = AstvVec3(0f, 1f, 0f), n = AstvVec3(0f, 0f, -1f)),
        // 1: RIGHT (+X)
        AstvEacBasis(u = AstvVec3(0f, 0f, 1f), v = AstvVec3(0f, 1f, 0f), n = AstvVec3(1f, 0f, 0f)),
        // 2: BACK (+Z)
        AstvEacBasis(u = AstvVec3(-1f, 0f, 0f), v = AstvVec3(0f, 1f, 0f), n = AstvVec3(0f, 0f, 1f)),
        // 3: LEFT (-X)
        AstvEacBasis(u = AstvVec3(0f, 0f, -1f), v = AstvVec3(0f, 1f, 0f), n = AstvVec3(-1f, 0f, 0f)),
        // 4: TOP (+Y)
        AstvEacBasis(u = AstvVec3(1f, 0f, 0f), v = AstvVec3(0f, 0f, 1f), n = AstvVec3(0f, 1f, 0f)),
        // 5: BOTTOM (-Y)
        AstvEacBasis(u = AstvVec3(1f, 0f, 0f), v = AstvVec3(0f, 0f, -1f), n = AstvVec3(0f, -1f, 0f)),
    )

    data class ScheduleResult(
        val slotTrackIds: List<Int?>,
        val slotTileIds: List<String?>,
        val changedSlots: List<Int>,
    )

    fun eacFaceBasis(faceId: Int): AstvEacBasis =
        EAC_BASES[faceId.coerceIn(0, EAC_BASES.lastIndex)]

    fun gazeDirection(yawDeg: Float, pitchDeg: Float): AstvVec3 {
        val theta = yawDeg * PI / 180.0
        val phi = pitchDeg * PI / 180.0
        val cosPhi = cos(phi)
        return AstvVec3(
            (cosPhi * sin(theta)).toFloat(),
            sin(phi).toFloat(),
            (-cosPhi * cos(theta)).toFloat(),
        )
    }

    fun eacDirection(faceId: Int, alphaDeg: Float, betaDeg: Float): AstvVec3 {
        val b = eacFaceBasis(faceId)
        val ta = tan(alphaDeg * PI / 180.0)
        val tb = tan(betaDeg * PI / 180.0)
        val dx = ta * b.u.x + tb * b.v.x + b.n.x
        val dy = ta * b.u.y + tb * b.v.y + b.n.y
        val dz = ta * b.u.z + tb * b.v.z + b.n.z
        val invLen = 1.0 / sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-12)
        return AstvVec3((dx * invLen).toFloat(), (dy * invLen).toFloat(), (dz * invLen).toFloat())
    }

    fun tileCenterDirection(tile: AstvCoreTileSpec): AstvVec3 {
        return if (tile.cubeFace in 0..5) {
            eacDirection(tile.cubeFace, tile.centerLonDeg, tile.centerLatDeg)
        } else {
            gazeDirection(tile.centerLonDeg, tile.centerLatDeg)
        }
    }

    /** Returns the core tile ID strictly containing [gazeYawDeg], [gazePitchDeg] (or closest fallback). */
    fun findCoreTileId(
        header: AstvCoreHeader,
        gazeYawDeg: Float,
        gazePitchDeg: Float,
    ): String? {
        if (header.tiles.isEmpty()) return null
        val is360 = header.projection == AstvProjection.EQUIRECT_360
        for (info in header.tiles) {
            if (containsPoint(info.spec, gazeYawDeg, gazePitchDeg, is360)) {
                return info.spec.id
            }
        }
        val gDir = gazeDirection(gazeYawDeg, gazePitchDeg)
        return if (header.isEac) {
            header.tiles.minByOrNull { angularDistanceDeg(tileCenterDirection(it.spec), gDir) }?.spec?.id
        } else {
            header.tiles.minByOrNull { sphericalDistanceDeg(it.spec.centerLonDeg, it.spec.centerLatDeg, gazeYawDeg, gazePitchDeg, is360) }?.spec?.id
        }
    }

    fun selectActiveTiles(
        header: AstvCoreHeader,
        gazeYawDeg: Float,
        gazePitchDeg: Float,
        yawVelDegPerSec: Float,
        pitchVelDegPerSec: Float,
        previousSlotTileIds: List<String?>,
        slotCount: Int = header.maxActiveSlots,
        headYawDeg: Float = gazeYawDeg,
        headPitchDeg: Float = gazePitchDeg,
        headYawVelDegPerSec: Float = 0f,
        headPitchVelDegPerSec: Float = 0f,
        slotCooldownBlocked: BooleanArray? = null,
    ): ScheduleResult {
        if (header.tiles.isEmpty() || slotCount <= 0) {
            return ScheduleResult(
                slotTrackIds = List(slotCount.coerceAtLeast(0)) { null },
                slotTileIds = List(slotCount.coerceAtLeast(0)) { null },
                changedSlots = emptyList(),
            )
        }

        val is360 = header.projection == AstvProjection.EQUIRECT_360
        val isEac = header.isEac
        val prevSet = previousSlotTileIds.filterNotNull().toSet()

        // 1. Short-horizon eye gaze prediction (stabilized by deadzone so tiny tremors stay still)
        val effEyeYawVel = if (abs(yawVelDegPerSec) < VELOCITY_DEADZONE_DEG_PER_SEC) 0f else yawVelDegPerSec
        val effEyePitchVel = if (abs(pitchVelDegPerSec) < VELOCITY_DEADZONE_DEG_PER_SEC) 0f else pitchVelDegPerSec
        val eyePredYawOff = (effEyeYawVel * EYE_PREDICT_AHEAD_SEC).coerceIn(-MAX_EYE_PREDICT_DEG, MAX_EYE_PREDICT_DEG)
        val eyePredPitchOff = (effEyePitchVel * EYE_PREDICT_AHEAD_SEC).coerceIn(-10f, 10f)
        val eyePredYaw = if (is360) wrapLon180(gazeYawDeg + eyePredYawOff) else (gazeYawDeg + eyePredYawOff).coerceIn(-90f, 90f)
        val eyePredPitch = (gazePitchDeg + eyePredPitchOff).coerceIn(-89f, 89f)

        val gazeDir = gazeDirection(gazeYawDeg, gazePitchDeg)
        val eyePredGazeDir = gazeDirection(eyePredYaw, eyePredPitch)
        val headDir = gazeDirection(headYawDeg, headPitchDeg)

        // 2. Smooth inertial head look-ahead & directional turn tangent
        val headSpeed = hypot(headYawVelDegPerSec.toDouble(), headPitchVelDegPerSec.toDouble()).toFloat()
        val isTurningHead = headSpeed >= HEAD_VEL_DEADZONE_DEG_PER_SEC
        val headPredYawOff = if (isTurningHead) {
            (headYawVelDegPerSec * HEAD_PREDICT_AHEAD_SEC).coerceIn(-MAX_HEAD_PREDICT_DEG, MAX_HEAD_PREDICT_DEG)
        } else {
            0f
        }
        val headPredPitchOff = if (isTurningHead) {
            (headPitchVelDegPerSec * HEAD_PREDICT_AHEAD_SEC).coerceIn(-25f, 25f)
        } else {
            0f
        }
        val headPredYaw = if (is360) wrapLon180(headYawDeg + headPredYawOff) else (headYawDeg + headPredYawOff).coerceIn(-90f, 90f)
        val headPredPitch = (headPitchDeg + headPredPitchOff).coerceIn(-89f, 89f)
        val headPredDir = gazeDirection(headPredYaw, headPredPitch)

        val turnTangent = if (isTurningHead) {
            val dx = headPredDir.x - headDir.x
            val dy = headPredDir.y - headDir.y
            val dz = headPredDir.z - headDir.z
            val len = sqrt((dx * dx + dy * dy + dz * dz).toDouble()).toFloat()
            if (len > 1e-4f) AstvVec3(dx / len, dy / len, dz / len) else null
        } else {
            null
        }

        // Dynamic split: up to 2 slots look ahead along head velocity while core slots guard gaze
        val prefetchSlots = when {
            slotCount < 4 -> 0
            headSpeed >= HEAD_PREFETCH_TWO_THRESHOLD_DEG_PER_SEC -> 2
            headSpeed >= HEAD_VEL_DEADZONE_DEG_PER_SEC -> 1
            else -> 0
        }.coerceAtMost((header.tiles.size - (slotCount - 1)).coerceAtLeast(0))
        val coreQuota = (slotCount - prefetchSlots).coerceAtLeast(1)

        // 3. Always retain/prioritize primary core tile under live gaze
        val selected = ArrayList<AstvCoreTileInfo>(slotCount)
        val selectedIds = HashSet<String>(slotCount * 2)
        for (info in header.tiles) {
            if (containsPoint(info.spec, gazeYawDeg, gazePitchDeg, is360)) {
                selected += info
                selectedIds += info.spec.id
            }
        }
        if (selected.isEmpty()) {
            val nearest = if (isEac) {
                header.tiles.minByOrNull { angularDistanceDeg(tileCenterDirection(it.spec), gazeDir) }
            } else {
                header.tiles.minByOrNull { sphericalDistanceDeg(it.spec.centerLonDeg, it.spec.centerLatDeg, gazeYawDeg, gazePitchDeg, is360) }
            }
            if (nearest != null) {
                selected += nearest
                selectedIds += nearest.spec.id
            }
        }

        // 4. Fill remaining core slots around gaze using directional hysteresis
        if (selected.size < coreQuota) {
            val extraCore = header.tiles.asSequence()
                .filter { it.spec.id !in selectedIds }
                .map { info ->
                    val tDir = tileCenterDirection(info.spec)
                    val d = if (isEac) {
                        angularDistanceDeg(tDir, eyePredGazeDir)
                    } else {
                        sphericalDistanceDeg(info.spec.centerLonDeg, info.spec.centerLatDeg, eyePredYaw, eyePredPitch, is360)
                    }
                    val bonus = computeDirectionalBonus(info.spec.id in prevSet, tDir, headDir, turnTangent)
                    info to (d - bonus)
                }
                .sortedBy { it.second }
                .take(coreQuota - selected.size)
                .map { it.first }
                .toList()
            for (info in extraCore) {
                selected += info
                selectedIds += info.spec.id
            }
        }

        // 5. Fill look-ahead prefetch slots toward headPredDir (future viewport ~280ms ahead)
        if (selected.size < slotCount) {
            val needPrefetch = slotCount - selected.size
            val targetDir = if (isTurningHead) headPredDir else eyePredGazeDir
            val targetYaw = if (isTurningHead) headPredYaw else eyePredYaw
            val targetPitch = if (isTurningHead) headPredPitch else eyePredPitch
            val extraPrefetch = header.tiles.asSequence()
                .filter { it.spec.id !in selectedIds }
                .map { info ->
                    val tDir = tileCenterDirection(info.spec)
                    val d = if (isEac) {
                        angularDistanceDeg(tDir, targetDir)
                    } else {
                        sphericalDistanceDeg(info.spec.centerLonDeg, info.spec.centerLatDeg, targetYaw, targetPitch, is360)
                    }
                    // Retain previous forward tiles on ties, but never protect trailing tiles
                    val bonus = computeDirectionalBonus(info.spec.id in prevSet, tDir, headDir, turnTangent) * 0.65f
                    info to (d - bonus)
                }
                .sortedBy { it.second }
                .take(needPrefetch)
                .map { it.first }
                .toList()
            for (info in extraPrefetch) {
                selected += info
                selectedIds += info.spec.id
            }
        }

        // 6. Keep surviving tiles pinned in their exact slots
        val targetById = selected.associateBy { it.spec.id }
        val resultTileIds = MutableList<String?>(slotCount) { null }
        val surviving = HashSet<String>(slotCount * 2)

        for (i in 0 until slotCount) {
            val prevId = previousSlotTileIds.getOrNull(i)
            if (prevId != null && prevId in targetById && prevId !in surviving) {
                resultTileIds[i] = prevId
                surviving += prevId
            }
        }

        // 7. Free-slot optimal matching: sort entering tiles by gaze urgency ASC,
        // and sort evicted/free slots by (unblocked first, trailing-most first).
        val enteringSorted = selected
            .filter { it.spec.id !in surviving }
            .sortedBy { info ->
                if (isEac) {
                    angularDistanceDeg(tileCenterDirection(info.spec), gazeDir)
                } else {
                    sphericalDistanceDeg(info.spec.centerLonDeg, info.spec.centerLatDeg, gazeYawDeg, gazePitchDeg, is360)
                }
            }

        val freeSlotsSorted = (0 until slotCount)
            .filter { resultTileIds[it] == null }
            .sortedWith(
                compareBy<Int>(
                    { idx -> if (slotCooldownBlocked != null && idx < slotCooldownBlocked.size && slotCooldownBlocked[idx]) 1 else 0 },
                    { idx ->
                        val prevId = previousSlotTileIds.getOrNull(idx)
                        val prevSpec = prevId?.let { header.tileById[it]?.spec }
                        if (prevSpec == null) {
                            -2.0f // Empty slot has highest eviction priority among unblocked slots
                        } else if (turnTangent != null) {
                            val td = tileCenterDirection(prevSpec)
                            dotVec3(td, turnTangent)
                        } else {
                            0f
                        }
                    },
                    { it },
                ),
            )

        val pairCount = minOf(freeSlotsSorted.size, enteringSorted.size)
        for (k in 0 until pairCount) {
            resultTileIds[freeSlotsSorted[k]] = enteringSorted[k].spec.id
        }

        val changed = ArrayList<Int>(slotCount)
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

    private fun computeDirectionalBonus(
        wasActive: Boolean,
        tileDir: AstvVec3,
        headDir: AstvVec3,
        turnTangent: AstvVec3?,
    ): Float {
        if (!wasActive) return 0f
        if (turnTangent == null) return HYSTERESIS_BONUS_DEG
        val dx = tileDir.x - headDir.x
        val dy = tileDir.y - headDir.y
        val dz = tileDir.z - headDir.z
        val forwardDot = dx * turnTangent.x + dy * turnTangent.y + dz * turnTangent.z
        // Tiles strictly trailing behind the turn lose hysteresis immediately so they evict early
        return if (forwardDot < -0.05f) 0f else HYSTERESIS_BONUS_DEG
    }

    private fun dotVec3(a: AstvVec3, b: AstvVec3): Float = a.x * b.x + a.y * b.y + a.z * b.z

    fun angularDistanceDeg(a: AstvVec3, b: AstvVec3): Float {
        val dot = (a.x * b.x + a.y * b.y + a.z * b.z).toDouble().coerceIn(-1.0, 1.0)
        return (acos(dot) * 180.0 / PI).toFloat()
    }

    private fun containsPoint(
        spec: AstvCoreTileSpec,
        lonDeg: Float,
        latDeg: Float,
        wrap360: Boolean,
    ): Boolean {
        if (spec.cubeFace in 0..5) {
            val dir = gazeDirection(lonDeg, latDeg)
            val basis = eacFaceBasis(spec.cubeFace)
            val dn = dir.x * basis.n.x + dir.y * basis.n.y + dir.z * basis.n.z
            if (dn <= 0.05f) return false
            val du = dir.x * basis.u.x + dir.y * basis.u.y + dir.z * basis.u.z
            val dv = dir.x * basis.v.x + dir.y * basis.v.y + dir.z * basis.v.z
            val alphaDeg = (atan2(du.toDouble(), dn.toDouble()) * 180.0 / PI).toFloat()
            val betaDeg = (atan2(dv.toDouble(), dn.toDouble()) * 180.0 / PI).toFloat()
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
