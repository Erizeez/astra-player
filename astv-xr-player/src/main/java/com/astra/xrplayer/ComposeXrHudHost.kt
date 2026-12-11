package com.astra.xrplayer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.PorterDuff
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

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
    val title: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val paused: Boolean = false,
    val looping: Boolean = false,
    val colorSpace: String = "P3",
    val tileDebug: Boolean = false,
    val showPerf: Boolean = false,
    val fps: Float = 0f,
    val gpuMs: Float = -1f,
    val eyeTracked: Boolean = false,
    val activeTiles: Int = 0,
    val hotSwaps: Int = 0,
    val lastSwapMs: Long = 0L,
    val audioLoops: Int = 0,
    val hoverValid: Boolean = false,
    val hoverU: Float = 0.5f,
    val hoverV: Float = 0.5f,
    val volume: Float = 1f,
    val pinchHeld: Boolean = false,
)

// Neutral PICO OS 6 SpatialUI frosted-glass palette (matches `:app` UnifiedPlayerControlCard & AstraButtonStyles)
private val PicoInteraction = Color(0xFF2F7CF6)
private val PicoInteractionHover = Color(0xFF4B91FF)
private val PicoInteractionPressed = Color(0xFF1F64D4)
private val PicoLabelPrimary = Color(0xFFF5F7FA)
private val PicoLabelSecondary = Color(0xFFA6AEBA)
private val PicoFillSecondary = Color(0x36FFFFFF)
private val PicoFillTertiary = Color(0x26FFFFFF)
private val PicoHoverHalo = Color(0x2BFFFFFF)
private val PicoPressedHalo = Color(0x47FFFFFF)
private val PicoGlassCardBrush = Brush.verticalGradient(
    colors = listOf(Color(0xD831343A), Color(0xCE212328)),
)
private val PicoGlassBorderBrush = Brush.verticalGradient(
    colors = listOf(Color(0x4DFFFFFF), Color(0x1AFFFFFF)),
)

/**
 * Offscreen Jetpack Compose HUD restyled to match `:app`'s PICO OS 6 `UnifiedPlayerControlCard`,
 * driven by standard Android [MotionEvent] hover/touch/drag events synthesized from OpenXR
 * eye-gaze / hand-pinch / controller-ray pointer coordinates.
 */
class ComposeXrHudHost(
    activity: ComponentActivity,
    rootContainer: ViewGroup,
    private val onAction: (HudAction, Float) -> Unit,
) {
    companion object {
        private const val TAG = "ComposeXrHud"
        const val WIDTH = 1280
        const val HEIGHT = 344
        private const val MIN_CAPTURE_INTERVAL_MS = 32L
        private const val ANIM_WINDOW_MS = 320L

        internal fun formatTimeMs(ms: Long): String {
            val totalSec = (ms.coerceAtLeast(0L)) / 1000L
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            return if (h > 0L) {
                String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            } else {
                String.format(Locale.US, "%02d:%02d", m, s)
            }
        }

        internal fun clampUvToPixels(u: Float, v: Float): Pair<Float, Float> {
            val px = u.coerceIn(0f, 1f) * WIDTH.toFloat()
            val py = v.coerceIn(0f, 1f) * HEIGHT.toFloat()
            return px to py
        }

        internal fun canRenderComposeView(destroyed: Boolean, attachedToWindow: Boolean): Boolean =
            !destroyed && attachedToWindow
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hudState = mutableStateOf(HudStateSnapshot())

    private val composeView = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setBackgroundColor(AndroidColor.TRANSPARENT)
        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        setContent {
            AstvXrHudTheme {
                // 1280x344 @ 1.3333x = 960dp x 258dp, matching :app's UnifiedPlayerControlCard proportions
                CompositionLocalProvider(LocalDensity provides Density(density = 1.3333334f, fontScale = 1.0f)) {
                    AstvXrHudContent(
                        state = hudState.value,
                        onAction = onAction,
                    )
                }
            }
        }
    }

    private val captureBitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    private val captureCanvas = Canvas(captureBitmap)
    private val captureBuf = ByteBuffer.allocate(WIDTH * HEIGHT * 4)
    private val rgbaLock = Any()
    private val readyRgba = ByteArray(WIDTH * HEIGHT * 4)
    @Volatile
    private var rgbaDirty = false
    @Volatile
    private var destroyed = false
    @Volatile
    private var firstCaptureLogged = false

    private var hudVisibleLocal = false
    private var isHovering = false
    private var isTouchDown = false
    private var touchDownTimeMs = 0L
    private var lastHoverPx = WIDTH * 0.5f
    private var lastHoverPy = HEIGHT * 0.5f
    private var animateUntilMs = 0L
    private var lastCaptureMs = 0L
    private var captureScheduled = false
    private var pendingCaptureOnAttach = true
    private var statePostPending = false
    @Volatile
    private var pendingStateSnapshot: HudStateSnapshot? = null
    private var lastAppliedState: HudStateSnapshot? = null
    private var lastPerfStatePostMs = 0L

    private val captureRunnable = Runnable {
        captureScheduled = false
        if (destroyed) return@Runnable
        captureFrameNow()
    }

    private val applyStateRunnable = Runnable {
        statePostPending = false
        if (destroyed) return@Runnable
        val snap = pendingStateSnapshot ?: return@Runnable
        hudState.value = snap
        lastAppliedState = snap
        animateUntilMs = maxOf(animateUntilMs, SystemClock.uptimeMillis() + ANIM_WINDOW_MS)
        scheduleCapture(immediate = true)
    }

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (destroyed || !pendingCaptureOnAttach) return
            pendingCaptureOnAttach = false
            v.post {
                if (canRenderComposeView(destroyed, composeView.isAttachedToWindow)) {
                    measureAndLayoutIfNeeded()
                    captureFrameNow()
                }
            }
        }

        override fun onViewDetachedFromWindow(v: View) {
            mainHandler.removeCallbacks(captureRunnable)
            captureScheduled = false
            if (!destroyed) {
                pendingCaptureOnAttach = true
            }
        }
    }

    init {
        composeView.addOnAttachStateChangeListener(attachListener)
        rootContainer.addView(
            composeView,
            0,
            FrameLayout.LayoutParams(WIDTH, HEIGHT),
        )
        if (composeView.isAttachedToWindow) {
            composeView.post {
                if (canRenderComposeView(destroyed, composeView.isAttachedToWindow)) {
                    pendingCaptureOnAttach = false
                    measureAndLayoutIfNeeded()
                    captureFrameNow()
                }
            }
        }
    }

    fun setHudVisible(visible: Boolean) {
        mainHandler.post {
            if (destroyed) return@post
            hudVisibleLocal = visible
            if (!visible) {
                val now = SystemClock.uptimeMillis()
                if (isTouchDown) {
                    sendTouchEvent(MotionEvent.ACTION_CANCEL, lastHoverPx, lastHoverPy, now)
                    isTouchDown = false
                }
                if (isHovering) {
                    sendHoverEvent(MotionEvent.ACTION_HOVER_EXIT, lastHoverPx, lastHoverPy, now)
                    isHovering = false
                }
            } else {
                animateUntilMs = maxOf(animateUntilMs, SystemClock.uptimeMillis() + ANIM_WINDOW_MS)
                scheduleCapture(immediate = true)
            }
        }
    }

    fun updateState(snapshot: HudStateSnapshot, elapsedNowMs: Long) {
        if (destroyed) return
        val prev = lastAppliedState
        val discreteChanged = prev == null ||
            prev.title != snapshot.title ||
            prev.paused != snapshot.paused ||
            prev.looping != snapshot.looping ||
            prev.colorSpace != snapshot.colorSpace ||
            prev.tileDebug != snapshot.tileDebug ||
            prev.showPerf != snapshot.showPerf ||
            prev.eyeTracked != snapshot.eyeTracked ||
            (prev.positionMs / 1000L) != (snapshot.positionMs / 1000L) ||
            (prev.durationMs / 1000L) != (snapshot.durationMs / 1000L)
        val perfDue = snapshot.showPerf && (elapsedNowMs - lastPerfStatePostMs) >= 250L
        if (!discreteChanged && !perfDue) return

        if (perfDue || discreteChanged) {
            lastPerfStatePostMs = elapsedNowMs
        }
        pendingStateSnapshot = snapshot
        if (!statePostPending) {
            statePostPending = true
            mainHandler.post(applyStateRunnable)
        }
    }

    fun dispatchPointerFrame(
        hudVisible: Boolean,
        hoverValid: Boolean,
        u: Float,
        v: Float,
        pointerDown: Boolean,
        pointerHeld: Boolean,
        pointerUp: Boolean,
        pointerCancel: Boolean,
    ) {
        if (destroyed) return
        if (!hudVisible && !hudVisibleLocal && !pointerDown && !pointerUp && !pointerCancel) {
            return
        }
        mainHandler.post {
            if (destroyed) return@post
            handlePointerOnMain(
                hudVisible = hudVisible,
                hoverValid = hoverValid,
                u = u,
                v = v,
                pointerDown = pointerDown,
                pointerHeld = pointerHeld,
                pointerUp = pointerUp,
                pointerCancel = pointerCancel,
            )
        }
    }

    fun copyRgbaIfDirty(dstBytes: ByteArray): Boolean {
        if (!rgbaDirty || dstBytes.size < WIDTH * HEIGHT * 4) return false
        synchronized(rgbaLock) {
            if (!rgbaDirty) return false
            System.arraycopy(readyRgba, 0, dstBytes, 0, WIDTH * HEIGHT * 4)
            rgbaDirty = false
            return true
        }
    }

    fun destroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            runCatching { composeView.removeOnAttachStateChangeListener(attachListener) }
            runCatching { (composeView.parent as? ViewGroup)?.removeView(composeView) }
            runCatching { captureBitmap.recycle() }
        }
    }

    private fun handlePointerOnMain(
        hudVisible: Boolean,
        hoverValid: Boolean,
        u: Float,
        v: Float,
        pointerDown: Boolean,
        pointerHeld: Boolean,
        pointerUp: Boolean,
        pointerCancel: Boolean,
    ) {
        if (!canRenderComposeView(destroyed, composeView.isAttachedToWindow)) {
            isTouchDown = false
            isHovering = false
            return
        }
        val now = SystemClock.uptimeMillis()
        val (px, py) = clampUvToPixels(u, v)
        hudVisibleLocal = hudVisible

        if (!hudVisible || pointerCancel) {
            var changed = false
            if (isTouchDown) {
                sendTouchEvent(MotionEvent.ACTION_CANCEL, lastHoverPx, lastHoverPy, now)
                isTouchDown = false
                changed = true
            }
            if (isHovering) {
                sendHoverEvent(MotionEvent.ACTION_HOVER_EXIT, lastHoverPx, lastHoverPy, now)
                isHovering = false
                changed = true
            }
            if (changed) {
                animateUntilMs = maxOf(animateUntilMs, now + ANIM_WINDOW_MS)
                scheduleCapture(immediate = true)
            }
            return
        }

        var importantEdge = false
        var moved = false

        if (pointerDown && hoverValid) {
            lastHoverPx = px
            lastHoverPy = py
            if (!isHovering) {
                sendHoverEvent(MotionEvent.ACTION_HOVER_ENTER, px, py, now)
                isHovering = true
            } else {
                sendHoverEvent(MotionEvent.ACTION_HOVER_MOVE, px, py, now)
            }
            if (isTouchDown) {
                sendTouchEvent(MotionEvent.ACTION_CANCEL, px, py, now)
            }
            touchDownTimeMs = now
            isTouchDown = true
            sendTouchEvent(MotionEvent.ACTION_DOWN, px, py, now)
            importantEdge = true
        } else if (isTouchDown) {
            val targetPx = if (hoverValid) px else lastHoverPx
            val targetPy = if (hoverValid) py else lastHoverPy
            val delta = kotlin.math.hypot((targetPx - lastHoverPx).toDouble(), (targetPy - lastHoverPy).toDouble())
            lastHoverPx = targetPx
            lastHoverPy = targetPy
            if (pointerUp) {
                sendTouchEvent(MotionEvent.ACTION_UP, targetPx, targetPy, now)
                isTouchDown = false
                importantEdge = true
            } else if (!pointerHeld) {
                sendTouchEvent(MotionEvent.ACTION_CANCEL, targetPx, targetPy, now)
                isTouchDown = false
                importantEdge = true
            } else if (delta >= 1.5) {
                sendTouchEvent(MotionEvent.ACTION_MOVE, targetPx, targetPy, now)
                moved = true
            }
        } else {
            if (hoverValid) {
                val delta = kotlin.math.hypot((px - lastHoverPx).toDouble(), (py - lastHoverPy).toDouble())
                lastHoverPx = px
                lastHoverPy = py
                if (!isHovering) {
                    sendHoverEvent(MotionEvent.ACTION_HOVER_ENTER, px, py, now)
                    isHovering = true
                    importantEdge = true
                } else if (delta >= 2.0) {
                    sendHoverEvent(MotionEvent.ACTION_HOVER_MOVE, px, py, now)
                    moved = true
                }
            } else if (isHovering) {
                sendHoverEvent(MotionEvent.ACTION_HOVER_EXIT, lastHoverPx, lastHoverPy, now)
                isHovering = false
                importantEdge = true
            }
        }

        if (importantEdge) {
            animateUntilMs = maxOf(animateUntilMs, now + ANIM_WINDOW_MS)
            scheduleCapture(immediate = true)
        } else if (moved) {
            animateUntilMs = maxOf(animateUntilMs, now + 180L)
            scheduleCapture(immediate = false)
        }
    }

    private fun sendHoverEvent(action: Int, x: Float, y: Float, now: Long) {
        val props = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = 0f
                size = 1f
            }
        )
        val ev = MotionEvent.obtain(
            now,
            now,
            action,
            1,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_MOUSE,
            0,
        )
        try {
            composeView.dispatchGenericMotionEvent(ev)
        } finally {
            ev.recycle()
        }
    }

    private fun sendTouchEvent(action: Int, x: Float, y: Float, now: Long) {
        val props = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
                size = 1f
            }
        )
        val ev = MotionEvent.obtain(
            touchDownTimeMs,
            now,
            action,
            1,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )
        try {
            composeView.dispatchTouchEvent(ev)
        } finally {
            ev.recycle()
        }
    }

    private fun scheduleCapture(immediate: Boolean) {
        if (destroyed || captureScheduled) return
        if (!composeView.isAttachedToWindow) {
            pendingCaptureOnAttach = true
            return
        }
        val now = SystemClock.uptimeMillis()
        val delay = if (immediate) {
            4L
        } else {
            val since = now - lastCaptureMs
            if (since >= MIN_CAPTURE_INTERVAL_MS) 4L else (MIN_CAPTURE_INTERVAL_MS - since)
        }
        captureScheduled = true
        mainHandler.postDelayed(captureRunnable, delay)
    }

    private fun measureAndLayoutIfNeeded(): Boolean {
        if (!canRenderComposeView(destroyed, composeView.isAttachedToWindow)) {
            return false
        }
        if (composeView.width != WIDTH || composeView.height != HEIGHT) {
            val wSpec = View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY)
            composeView.measure(wSpec, hSpec)
            composeView.layout(0, 0, WIDTH, HEIGHT)
        }
        return true
    }

    private fun captureFrameNow() {
        if (!canRenderComposeView(destroyed, composeView.isAttachedToWindow)) {
            if (!destroyed) pendingCaptureOnAttach = true
            return
        }
        Snapshot.sendApplyNotifications()
        if (!measureAndLayoutIfNeeded()) return

        captureCanvas.drawColor(AndroidColor.TRANSPARENT, PorterDuff.Mode.CLEAR)
        composeView.draw(captureCanvas)

        captureBuf.rewind()
        captureBitmap.copyPixelsToBuffer(captureBuf)
        val arr = captureBuf.array()
        synchronized(rgbaLock) {
            System.arraycopy(arr, 0, readyRgba, 0, WIDTH * HEIGHT * 4)
            rgbaDirty = true
        }
        lastCaptureMs = SystemClock.uptimeMillis()

        if (!firstCaptureLogged) {
            firstCaptureLogged = true
            var nonZeroAlpha = 0
            var idx = 3
            val totalLen = WIDTH * HEIGHT * 4
            while (idx < totalLen) {
                if (arr[idx].toInt() != 0) nonZeroAlpha++
                idx += 4
            }
            Log.i(TAG, "ComposeXrHud first frame captured: nonZeroAlphaPx=$nonZeroAlpha / ${WIDTH * HEIGHT}")
        }

        if (lastCaptureMs < animateUntilMs) {
            scheduleCapture(immediate = false)
        }
    }
}

private val HudPicoColors = darkColorScheme(
    primary = PicoInteraction,
    onPrimary = Color.White,
    surface = Color(0xCE282A30),
    onSurface = PicoLabelPrimary,
    surfaceVariant = PicoFillSecondary,
    onSurfaceVariant = PicoLabelSecondary,
)

@Composable
private fun AstvXrHudTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = HudPicoColors,
        content = content,
    )
}

@Composable
private fun AstvXrHudContent(
    state: HudStateSnapshot,
    onAction: (HudAction, Float) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            modifier = Modifier.width(928.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Slim floating pill above the control card (matches :app's slim hint/status strip above card)
            SlimTopInfoPill(state = state)

            // Main 2-row Spatial Glass Control Card matching :app's UnifiedPlayerControlCard
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(28.dp))
                    .background(PicoGlassCardBrush)
                    .border(BorderStroke(1.2.dp, PicoGlassBorderBrush), RoundedCornerShape(28.dp))
                    .padding(horizontal = 20.dp, vertical = 14.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Row 1: Fixed 54dp PlaybackScrubberRow matching :app's PlayerControls.kt
                    XrPlaybackScrubberRow(
                        positionMs = state.positionMs,
                        durationMs = state.durationMs,
                        onSeekFraction = { frac -> onAction(HudAction.SEEK_FRACTION, frac) },
                    )

                    // Row 2: Two balanced groups matching :app's UnifiedPlayerControlCard Row 2
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Left transport group: Back | -15s | Play/Pause (accent) | +15s
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SpatialCircleIconButton(
                                iconRes = R.drawable.ic_astra_back,
                                contentDescription = "返回",
                                primary = false,
                                checked = false,
                                onClick = { onAction(HudAction.EXIT_TO_HALL, 0f) },
                            )
                            SpatialCircleIconButton(
                                iconRes = R.drawable.ic_astra_rewind,
                                contentDescription = "后退15秒",
                                primary = false,
                                checked = false,
                                onClick = { onAction(HudAction.SEEK_BACK_10S, 0f) },
                            )
                            SpatialCircleIconButton(
                                iconRes = if (state.paused) R.drawable.ic_astra_play else R.drawable.ic_astra_pause,
                                contentDescription = if (state.paused) "播放" else "暂停",
                                primary = true,
                                checked = false,
                                onClick = { onAction(HudAction.TOGGLE_PLAY_PAUSE, 0f) },
                            )
                            SpatialCircleIconButton(
                                iconRes = R.drawable.ic_astra_forward,
                                contentDescription = "前进15秒",
                                primary = false,
                                checked = false,
                                onClick = { onAction(HudAction.SEEK_FWD_10S, 0f) },
                            )
                        }

                        // Right utility/settings group: ColorSpace pill | Loop | Perf (sparkle) | TileGrid | Recenter
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val csLabel = when (state.colorSpace) {
                                "REC2020" -> "BT.2020"
                                "REC709" -> "sRGB"
                                else -> "P3"
                            }
                            SpatialToggleTextPill(
                                label = csLabel,
                                checked = (state.colorSpace == "REC2020"),
                                onClick = { onAction(HudAction.CYCLE_COLOR_SPACE, 0f) },
                            )
                            SpatialCircleIconButton(
                                iconRes = R.drawable.ic_astra_refresh,
                                contentDescription = if (state.looping) "关闭循环" else "开启循环",
                                primary = false,
                                checked = state.looping,
                                onClick = { onAction(HudAction.TOGGLE_LOOP, 0f) },
                            )
                            SpatialCircleIconButton(
                                iconRes = R.drawable.ic_astra_sparkle,
                                contentDescription = if (state.showPerf) "隐藏性能监测" else "显示性能监测",
                                primary = false,
                                checked = state.showPerf,
                                onClick = { onAction(HudAction.TOGGLE_PERF, 0f) },
                            )
                            SpatialCircleIconButton(
                                iconRes = R.drawable.ic_astra_grid,
                                contentDescription = if (state.tileDebug) "隐藏瓦片网格" else "显示瓦片网格",
                                primary = false,
                                checked = state.tileDebug,
                                onClick = { onAction(HudAction.TOGGLE_TILE_DEBUG, 0f) },
                            )
                            SpatialCircleIconButton(
                                iconRes = R.drawable.ic_astra_vr,
                                contentDescription = "视角居中",
                                primary = false,
                                checked = false,
                                onClick = { onAction(HudAction.RECENTER, 0f) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SlimTopInfoPill(state: HudStateSnapshot) {
    val pillShape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .clip(pillShape)
            .background(Color(0xC425272C))
            .border(BorderStroke(1.dp, Color(0x2EFFFFFF)), pillShape)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = state.title.ifBlank { "Astra OpenXR" },
            color = PicoLabelPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (state.eyeTracked) Color(0xFF34D399) else Color(0xFFFBBF24)),
        )
        Text(
            text = if (state.eyeTracked) "EYE" else "HEAD",
            color = PicoLabelSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
        )
        if (state.showPerf) {
            val gpuStr = if (state.gpuMs >= 0f) String.format(Locale.US, "%.1fms", state.gpuMs) else "--"
            Text(
                text = String.format(
                    Locale.US,
                    "· %.0ffps · %s · %d tiles · %d swaps",
                    state.fps,
                    gpuStr,
                    state.activeTiles,
                    state.hotSwaps,
                ),
                color = PicoLabelSecondary,
                fontSize = 11.sp,
                maxLines = 1,
            )
        }
    }
}

/**
 * Exact visual & interaction replica of `:app`'s `PlaybackScrubberRow` (`PlayerControls.kt`):
 * 54dp fixed-height gaze-hoverable container, buffered/active track, and haloed thumb.
 */
@Composable
private fun XrPlaybackScrubberRow(
    positionMs: Long,
    durationMs: Long,
    onSeekFraction: (Float) -> Unit,
) {
    val density = LocalDensity.current
    val safeDuration = durationMs.coerceAtLeast(1L)
    val latestOnSeek by rememberUpdatedState(onSeekFraction)

    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var postSeekHoldFrac by remember { mutableFloatStateOf(0f) }
    var postSeekHoldUntil by remember { mutableLongStateOf(0L) }
    var trackWidthPx by remember { mutableStateOf(1) }
    var lastDispatchMs by remember { mutableLongStateOf(0L) }

    val hoverInteraction = remember { MutableInteractionSource() }
    val hovered by hoverInteraction.collectIsHoveredAsState()

    val now = SystemClock.elapsedRealtime()
    val streamFraction = (positionMs.coerceIn(0L, safeDuration).toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
    val displayFraction = when {
        dragging -> dragFraction
        now < postSeekHoldUntil -> postSeekHoldFrac
        else -> streamFraction
    }.coerceIn(0f, 1f)
    val displayPosMs = (displayFraction * safeDuration.toFloat()).roundToLong().coerceIn(0L, safeDuration)

    val thumbDiameter by animateDpAsState(
        targetValue = if (dragging) 30.dp else if (hovered) 26.dp else 22.dp,
        animationSpec = tween(100),
        label = "thumbSize",
    )
    val trackHeight by animateDpAsState(
        targetValue = if (dragging || hovered) 10.dp else 7.dp,
        animationSpec = tween(100),
        label = "trackH",
    )
    val hoverBg by animateColorAsState(
        targetValue = if (dragging || hovered) Color(0x16FFFFFF) else Color.Transparent,
        animationSpec = tween(100),
        label = "scrubHover",
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = ComposeXrHudHost.formatTimeMs(displayPosMs),
            color = PicoLabelPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(14.dp))
                .hoverable(interactionSource = hoverInteraction)
                .background(hoverBg)
                .padding(horizontal = 6.dp)
                .onSizeChanged { sz -> if (sz.width > 0) trackWidthPx = sz.width }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val calcFrac: (Float) -> Float = { x ->
                            val w = trackWidthPx.coerceAtLeast(1).toFloat()
                            (x / w).coerceIn(0f, 1f)
                        }
                        var currentFrac = calcFrac(down.position.x)
                        dragFraction = currentFrac
                        dragging = true
                        val t0 = SystemClock.uptimeMillis()
                        lastDispatchMs = t0
                        latestOnSeek(currentFrac)

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.type == PointerEventType.Enter || event.type == PointerEventType.Exit) {
                                    continue
                                }
                                val change = event.changes.firstOrNull { it.id == down.id } ?: continue
                                if (!change.pressed || event.type == PointerEventType.Release) {
                                    change.consume()
                                    break
                                }
                                change.consume()
                                val nextFrac = calcFrac(change.position.x)
                                dragFraction = nextFrac
                                currentFrac = nextFrac
                                val nowEv = SystemClock.uptimeMillis()
                                if ((nowEv - lastDispatchMs) >= 160L) {
                                    lastDispatchMs = nowEv
                                    latestOnSeek(nextFrac)
                                }
                            }
                        } finally {
                            dragging = false
                            postSeekHoldFrac = currentFrac
                            postSeekHoldUntil = SystemClock.elapsedRealtime() + 450L
                            latestOnSeek(currentFrac)
                        }
                    }
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(trackHeight)
                    .clip(RoundedCornerShape(6.dp))
                    .background(PicoFillTertiary),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth(displayFraction)
                    .height(trackHeight)
                    .clip(RoundedCornerShape(6.dp))
                    .background(PicoInteraction),
            )
            val thumbPx = with(density) { thumbDiameter.toPx() }
            val thumbOffsetX = ((trackWidthPx * displayFraction) - thumbPx / 2f)
                .coerceIn(0f, (trackWidthPx - thumbPx).coerceAtLeast(0f))
                .roundToInt()
            Box(
                modifier = Modifier
                    .offset { IntOffset(thumbOffsetX, 0) }
                    .size(thumbDiameter)
                    .clip(CircleShape)
                    .background(PicoInteraction.copy(alpha = if (dragging) 0.34f else 0.20f)),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(thumbDiameter - 4.dp)
                        .clip(CircleShape)
                        .background(PicoLabelPrimary),
                )
            }
        }

        Text(
            text = ComposeXrHudHost.formatTimeMs(safeDuration),
            color = PicoLabelSecondary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

/**
 * Circular SpatialUI icon button matching `AstraButtonStyles` (`toolbarIconColors` /
 * `primaryIconColors` / `toggleIconColors`) with crisp gaze hover halo.
 */
@Composable
private fun SpatialCircleIconButton(
    iconRes: Int,
    contentDescription: String,
    primary: Boolean,
    checked: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()

    val targetBg = when {
        primary -> when {
            pressed -> PicoInteractionPressed
            hovered -> PicoInteractionHover
            else -> PicoInteraction
        }
        pressed -> PicoPressedHalo
        hovered -> PicoHoverHalo
        checked -> PicoFillSecondary
        else -> Color.Transparent
    }
    val bgColor by animateColorAsState(targetValue = targetBg, animationSpec = tween(90), label = "iconBg")

    Box(
        modifier = Modifier
            .size(50.dp)
            .clip(CircleShape)
            .hoverable(interactionSource = interactionSource)
            .background(bgColor)
            .then(
                if (hovered && !primary) {
                    Modifier.border(1.dp, Color(0x45FFFFFF), CircleShape)
                } else {
                    Modifier
                }
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            modifier = Modifier.size(22.dp),
            tint = PicoLabelPrimary,
        )
    }
}

/**
 * SpatialUI pill toggle button matching `AstraButtonStyles.toggleButtonColors()`.
 */
@Composable
private fun SpatialToggleTextPill(
    label: String,
    checked: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()

    val targetBg = when {
        pressed -> PicoPressedHalo
        hovered -> PicoHoverHalo
        checked -> PicoFillSecondary
        else -> Color.Transparent
    }
    val bgColor by animateColorAsState(targetValue = targetBg, animationSpec = tween(90), label = "pillBg")
    val shape = RoundedCornerShape(999.dp)

    Box(
        modifier = Modifier
            .height(44.dp)
            .clip(shape)
            .hoverable(interactionSource = interactionSource)
            .background(bgColor)
            .then(
                if (hovered || checked) {
                    Modifier.border(1.dp, Color(0x3DFFFFFF), shape)
                } else {
                    Modifier
                }
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = PicoLabelPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}
