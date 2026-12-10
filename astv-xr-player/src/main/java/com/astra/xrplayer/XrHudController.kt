package com.astra.xrplayer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import java.nio.ByteBuffer
import java.util.Locale

enum class HudAction {
    NONE,
    TOGGLE_PLAY_PAUSE,
    SEEK_BACK_10S,
    SEEK_FWD_10S,
    SEEK_FRACTION,
    TOGGLE_LOOP,
    CYCLE_COLOR_SPACE,
    TOGGLE_TILE_DEBUG,
    TOGGLE_PERF,
    RECENTER,
    EXIT_TO_HALL,
}

data class HudStateSnapshot(
    val title: String,
    val positionMs: Long,
    val durationMs: Long,
    val paused: Boolean,
    val looping: Boolean,
    val colorSpace: String,
    val tileDebug: Boolean,
    val showPerf: Boolean,
    val fps: Float,
    val gpuMs: Float,
    val eyeTracked: Boolean,
    val activeTiles: Int,
    val hotSwaps: Int,
    val lastSwapMs: Long,
    val audioLoops: Int,
    val hoverValid: Boolean,
    val hoverU: Float,
    val hoverV: Float,
    val volume: Float,
    val pinchHeld: Boolean = false,
)

class XrHudController {
    companion object {
        const val WIDTH = 1280
        const val HEIGHT = 344
    }

    private data class HudButton(
        val id: HudAction,
        val rect: RectF,
        val labelProvider: (HudStateSnapshot) -> String,
        val activeProvider: (HudStateSnapshot) -> Boolean = { false },
        val accentDanger: Boolean = false,
    )

    private val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val byteBuf = ByteBuffer.allocate(WIDTH * HEIGHT * 4)

    @Volatile
    var dirty: Boolean = true
        private set

    private var lastRenderMs = 0L
    private var lastSnapshot: HudStateSnapshot? = null
    private var clickFlashUntilMs = 0L
    private var wasFlashActive = false
    private var stableHoveredAction: HudAction = HudAction.NONE
    private var candidateHoveredAction: HudAction = HudAction.NONE
    private var candidateSinceMs: Long = 0L
    private var lastRenderedHoverAction: HudAction = HudAction.NONE
    private var lastRenderedSeekU: Float = -1f

    private val seekBarRect = RectF(48f, 126f, WIDTH - 48f, 166f)
    private val buttons: List<HudButton>

    init {
        val top = 196f
        val bot = 278f
        val hMargin = 48f
        val gap = 14f
        val count = 9
        val btnW = (WIDTH - 2f * hMargin - gap * (count - 1)) / count.toFloat()
        fun box(idx: Int): RectF {
            val l = hMargin + idx * (btnW + gap)
            return RectF(l, top, l + btnW, bot)
        }
        buttons = listOf(
            HudButton(HudAction.SEEK_BACK_10S, box(0), { "-10s" }),
            HudButton(HudAction.TOGGLE_PLAY_PAUSE, box(1), { if (it.paused) "Play" else "Pause" }, { !it.paused }),
            HudButton(HudAction.SEEK_FWD_10S, box(2), { "+10s" }),
            HudButton(HudAction.TOGGLE_LOOP, box(3), { if (it.looping) "Loop ON" else "Loop OFF" }, { it.looping }),
            HudButton(HudAction.CYCLE_COLOR_SPACE, box(4), { "CS: ${it.colorSpace}" }, { it.colorSpace == "REC2020" }),
            HudButton(HudAction.TOGGLE_TILE_DEBUG, box(5), { if (it.tileDebug) "Tiles DBG" else "Tiles" }, { it.tileDebug }),
            HudButton(HudAction.TOGGLE_PERF, box(6), { if (it.showPerf) "Perf ON" else "Perf" }, { it.showPerf }),
            HudButton(HudAction.RECENTER, box(7), { "Recenter" }),
            HudButton(HudAction.EXIT_TO_HALL, box(8), { "Exit Hall" }, accentDanger = true),
        )
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun notifyClick(u: Float, v: Float, nowMs: Long) {
        clickFlashUntilMs = nowMs + 180L
        val cur = lastSnapshot?.copy(hoverValid = true, hoverU = u, hoverV = v) ?: return
        val clickedAction = hitTestAction(true, u, v)
        stableHoveredAction = clickedAction
        candidateHoveredAction = clickedAction
        candidateSinceMs = nowMs
        lastRenderedHoverAction = clickedAction
        lastRenderedSeekU = if (clickedAction == HudAction.SEEK_FRACTION) u else -1f
        lastRenderMs = nowMs
        lastSnapshot = cur
        wasFlashActive = true
        renderBitmap(cur, hoveredAction = clickedAction, flashActive = true)
        dirty = true
    }

    fun updateState(snap: HudStateSnapshot, nowMs: Long) {
        val prev = lastSnapshot
        val flashActive = nowMs < clickFlashUntilMs
        val elapsedSinceRender = nowMs - lastRenderMs
        val rawAction = hitTestAction(snap.hoverValid, snap.hoverU, snap.hoverV)
        if (!snap.pinchHeld) {
            if (rawAction == stableHoveredAction) {
                candidateHoveredAction = rawAction
                candidateSinceMs = nowMs
            } else {
                if (rawAction != candidateHoveredAction) {
                    candidateHoveredAction = rawAction
                    candidateSinceMs = nowMs
                }
                val dwellMs = if (stableHoveredAction == HudAction.NONE) 16L else 36L
                if ((nowMs - candidateSinceMs) >= dwellMs) {
                    stableHoveredAction = rawAction
                }
            }
        }
        val hoverActionChanged = prev == null || (stableHoveredAction != lastRenderedHoverAction)
        val seekScrubMoved = (stableHoveredAction == HudAction.SEEK_FRACTION) &&
            (elapsedSinceRender >= 34L) &&
            (kotlin.math.abs(snap.hoverU - lastRenderedSeekU) > 0.006f)
        val timeTick = elapsedSinceRender >= 180L
        val stateChanged = prev == null ||
            prev.paused != snap.paused ||
            prev.looping != snap.looping ||
            prev.colorSpace != snap.colorSpace ||
            prev.tileDebug != snap.tileDebug ||
            prev.showPerf != snap.showPerf ||
            prev.eyeTracked != snap.eyeTracked ||
            prev.pinchHeld != snap.pinchHeld ||
            (wasFlashActive != flashActive)
        if (hoverActionChanged || seekScrubMoved || timeTick || stateChanged) {
            lastRenderMs = nowMs
            lastSnapshot = snap
            wasFlashActive = flashActive
            lastRenderedHoverAction = stableHoveredAction
            lastRenderedSeekU = if (stableHoveredAction == HudAction.SEEK_FRACTION) snap.hoverU else -1f
            renderBitmap(snap, hoveredAction = stableHoveredAction, flashActive = flashActive)
            dirty = true
        }
    }

    private fun hitTestAction(hoverValid: Boolean, u: Float, v: Float): HudAction {
        if (!hoverValid) return HudAction.NONE
        val x = u * WIDTH
        val y = v * HEIGHT
        if (x in seekBarRect.left..seekBarRect.right && y in (seekBarRect.top - 26f)..(seekBarRect.bottom + 26f)) {
            return HudAction.SEEK_FRACTION
        }
        for (btn in buttons) {
            if (x in (btn.rect.left - 8f)..(btn.rect.right + 8f) &&
                y in (btn.rect.top - 8f)..(btn.rect.bottom + 8f)
            ) {
                return btn.id
            }
        }
        return HudAction.NONE
    }

    fun consumeHit(u: Float, v: Float): Pair<HudAction, Float> {
        val action = hitTestAction(true, u, v)
        if (action == HudAction.SEEK_FRACTION) {
            val x = u * WIDTH
            val frac = ((x - seekBarRect.left) / seekBarRect.width()).coerceIn(0f, 1f)
            return HudAction.SEEK_FRACTION to frac
        }
        return action to 0f
    }

    fun copyRgbaIfDirty(dst: ByteArray): Boolean {
        if (!dirty) return false
        byteBuf.clear()
        bitmap.copyPixelsToBuffer(byteBuf)
        byteBuf.flip()
        val len = minOf(dst.size, byteBuf.remaining())
        byteBuf.get(dst, 0, len)
        dirty = false
        return true
    }

    private fun renderBitmap(s: HudStateSnapshot, hoveredAction: HudAction, flashActive: Boolean = false) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        // Outer glass pill
        val panelRect = RectF(8f, 8f, WIDTH - 8f, HEIGHT - 8f)
        bgPaint.color = Color.argb(228, 16, 20, 30)
        canvas.drawRoundRect(panelRect, 36f, 36f, bgPaint)
        strokePaint.color = Color.argb(115, 130, 175, 255)
        canvas.drawRoundRect(panelRect, 36f, 36f, strokePaint)

        // Title + Status pill
        textPaint.color = Color.WHITE
        textPaint.textSize = 34f
        textPaint.textAlign = Paint.Align.LEFT
        val titleTrim = if (s.title.length > 42) s.title.take(39) + "..." else s.title
        canvas.drawText(titleTrim, 48f, 66f, textPaint)

        textPaint.textSize = 24f
        textPaint.textAlign = Paint.Align.RIGHT
        val eyeTag = if (s.eyeTracked) "EYE LOCKED" else "HEAD FALLBACK"
        val statusText = String.format(
            Locale.US,
            "OpenXR 90Hz • 10-bit • %s • Vol %d%%",
            eyeTag,
            (s.volume * 100f).toInt(),
        )
        textPaint.color = if (s.eyeTracked) Color.rgb(110, 245, 215) else Color.rgb(255, 205, 110)
        canvas.drawText(statusText, WIDTH - 48f, 64f, textPaint)

        // Time stamps
        textPaint.textSize = 24f
        textPaint.color = Color.rgb(205, 215, 235)
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("${formatMs(s.positionMs)} / ${formatMs(s.durationMs)}", 48f, 108f, textPaint)

        // Optional live telemetry line on top-right below status
        if (s.showPerf) {
            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.color = Color.rgb(160, 225, 255)
            val perfStr = String.format(
                Locale.US,
                "%.1f FPS | GPU %.2fms | Tiles %d | Swaps %d (%dms) | Loops %d",
                s.fps,
                s.gpuMs,
                s.activeTiles,
                s.hotSwaps,
                s.lastSwapMs,
                s.audioLoops,
            )
            canvas.drawText(perfStr, WIDTH - 48f, 108f, textPaint)
        }

        // Hover coordinate (no floating reticle — driven strictly through native control states)
        val hx = if (s.hoverValid) (s.hoverU * WIDTH).coerceIn(seekBarRect.left, seekBarRect.right) else -100f
        val seekHovered = (hoveredAction == HudAction.SEEK_FRACTION)
        val seekPressed = seekHovered && (s.pinchHeld || flashActive)

        // Seek Bar
        val trackMidY = seekBarRect.centerY()
        val trackHalfH = if (seekHovered || seekPressed) 8f else 5f
        val trackRect = RectF(seekBarRect.left, trackMidY - trackHalfH, seekBarRect.right, trackMidY + trackHalfH)
        bgPaint.color = when {
            seekPressed -> Color.argb(235, 145, 205, 255)
            seekHovered -> Color.argb(210, 118, 172, 235)
            else -> Color.argb(140, 90, 105, 130)
        }
        canvas.drawRoundRect(trackRect, trackHalfH, trackHalfH, bgPaint)

        val frac = if (s.durationMs > 0L) (s.positionMs.toFloat() / s.durationMs.toFloat()).coerceIn(0f, 1f) else 0f
        val fillRight = seekBarRect.left + frac * seekBarRect.width()
        val fillRect = RectF(seekBarRect.left, trackMidY - trackHalfH, fillRight.coerceAtLeast(seekBarRect.left + 8f), trackMidY + trackHalfH)
        bgPaint.color = when {
            seekPressed -> Color.rgb(155, 235, 255)
            seekHovered -> Color.rgb(112, 218, 255)
            else -> Color.rgb(72, 185, 255)
        }
        canvas.drawRoundRect(fillRect, trackHalfH, trackHalfH, bgPaint)
        val knobR = when {
            seekPressed -> 19f
            seekHovered -> 17f
            else -> 12f
        }
        canvas.drawCircle(fillRight, trackMidY, knobR, bgPaint)
        if (seekHovered || seekPressed) {
            strokePaint.color = Color.WHITE
            strokePaint.strokeWidth = 2.5f
            canvas.drawCircle(fillRight, trackMidY, knobR, strokePaint)
        }

        if (seekHovered && s.durationMs > 0L) {
            val hoverFrac = ((hx - seekBarRect.left) / seekBarRect.width()).coerceIn(0f, 1f)
            strokePaint.color = Color.WHITE
            strokePaint.strokeWidth = 3.5f
            canvas.drawLine(hx, seekBarRect.top - 6f, hx, seekBarRect.bottom + 6f, strokePaint)
            strokePaint.strokeWidth = 2.5f

            val tipText = formatMs((hoverFrac * s.durationMs.toFloat()).toLong())
            textPaint.textSize = 21f
            textPaint.textAlign = Paint.Align.CENTER
            val tx = hx.coerceIn(seekBarRect.left + 44f, seekBarRect.right - 44f)
            val pillRect = RectF(tx - 40f, seekBarRect.top - 34f, tx + 40f, seekBarRect.top - 6f)
            bgPaint.color = if (seekPressed) Color.rgb(72, 175, 255) else Color.argb(230, 24, 34, 52)
            canvas.drawRoundRect(pillRect, 10f, 10f, bgPaint)
            strokePaint.color = if (seekPressed) Color.WHITE else Color.rgb(125, 225, 255)
            strokePaint.strokeWidth = 2f
            canvas.drawRoundRect(pillRect, 10f, 10f, strokePaint)
            strokePaint.strokeWidth = 2.5f
            textPaint.color = Color.WHITE
            val tipY = pillRect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(tipText, tx, tipY, textPaint)
        }

        // Action Buttons (Native VisionOS/PICO OS 6 hover glow + glass sheen + tactile press inset)
        for (btn in buttons) {
            val hovered = (hoveredAction == btn.id)
            val pressed = hovered && (s.pinchHeld || flashActive)
            val active = btn.activeProvider(s)

            if (hovered && !pressed) {
                val glowRect = RectF(btn.rect).apply { inset(-6f, -6f) }
                bgPaint.color = if (btn.accentDanger) Color.argb(115, 255, 110, 110) else Color.argb(95, 102, 216, 255)
                canvas.drawRoundRect(glowRect, 24f, 24f, bgPaint)
            }

            val drawRect = RectF(btn.rect).apply {
                when {
                    pressed -> inset(2.5f, 2.5f)
                    hovered -> inset(-2.5f, -2.5f)
                }
            }
            bgPaint.color = when {
                btn.accentDanger && pressed -> Color.rgb(255, 108, 116)
                btn.accentDanger && hovered -> Color.rgb(235, 76, 86)
                btn.accentDanger -> Color.argb(190, 155, 42, 48)
                pressed -> Color.rgb(115, 212, 255)
                hovered -> Color.rgb(74, 162, 255)
                active -> Color.argb(210, 44, 118, 195)
                else -> Color.argb(175, 42, 50, 68)
            }
            canvas.drawRoundRect(drawRect, 18f, 18f, bgPaint)

            if (hovered && !pressed) {
                val sheenRect = RectF(drawRect.left + 3f, drawRect.top + 3f, drawRect.right - 3f, drawRect.centerY())
                bgPaint.color = Color.argb(36, 255, 255, 255)
                canvas.drawRoundRect(sheenRect, 14f, 14f, bgPaint)
            }

            strokePaint.color = when {
                pressed || hovered -> Color.WHITE
                active -> Color.rgb(110, 215, 255)
                else -> Color.argb(65, 160, 188, 230)
            }
            strokePaint.strokeWidth = when {
                pressed -> 4.0f
                hovered -> 3.5f
                active -> 2.5f
                else -> 1.5f
            }
            canvas.drawRoundRect(drawRect, 18f, 18f, strokePaint)
            strokePaint.strokeWidth = 2.5f

            textPaint.color = Color.WHITE
            textPaint.textSize = if (hovered && !pressed) 24f else 23f
            textPaint.textAlign = Paint.Align.CENTER
            val cy = drawRect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(btn.labelProvider(s), drawRect.centerX(), cy, textPaint)
        }
    }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d", m, s)
    }
}
