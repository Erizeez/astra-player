package com.astra.player.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.astra.player.R
import com.astra.player.model.formatDurationMs
import com.astra.player.player.ScrubPreviewState
import com.astra.player.preview.CoverBadgeContrast
import com.astra.player.preview.CoverCornerLuma
import com.astra.player.preview.LoadedHdCover
import com.astra.player.preview.LoadedPreviewStrip
import com.astra.player.preview.PreviewStripLayout
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.platform.Material
import com.pico.spatial.ui.platform.MaterialHighlight
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Filmstrip preview rendered from a single cached 20-frame sprite-strip bitmap.
 *
 * - When [forceAllFrames] is `false` (library list rows), automatically computes how many 16:9
 *   tiles fit the current row width and evenly resamples from the cached strip.
 * - When [forceAllFrames] is `true` (scrubber preview bar), renders ALL 20 cached frames side-by-side
 *   in 1:1 horizontal alignment with the seek bar (center-cropped per tile so images never stretch).
 */
@Composable
fun AdaptivePreviewFilmstrip(
    strip: LoadedPreviewStrip?,
    modifier: Modifier = Modifier,
    height: Dp = 52.dp,
    highlightFraction: Float? = null,
    useNearestFallback: Boolean = false,
    forceAllFrames: Boolean = false,
) {
    val density = LocalDensity.current
    val accentColor = PicoTheme.colorScheme.interaction
    val placeholderA = PicoTheme.colorScheme.fillTertiary
    val placeholderB = PicoTheme.colorScheme.fillSecondary
    val dividerColor = PicoTheme.colorScheme.fillPrimary
    val markerColor = PicoTheme.colorScheme.labelPrimary
    val imageBitmap = remember(strip?.spriteBitmap, strip?.revision) {
        strip?.spriteBitmap?.asImageBitmap()
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(8.dp))
            .background(PicoTheme.colorScheme.fillTertiary),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val canvasW = size.width
            val canvasH = size.height
            if (canvasW <= 1f || canvasH <= 1f) return@Canvas

            val availWidthDp = canvasW / density.density
            val heightDp = canvasH / density.density
            val maxTiles = strip?.frameCount?.coerceAtLeast(1) ?: PreviewStripLayout.DEFAULT_FRAME_COUNT
            val visibleCount = if (forceAllFrames) {
                maxTiles
            } else {
                PreviewStripLayout.computeAdaptiveTileCount(
                    availableWidthDp = availWidthDp,
                    stripHeightDp = heightDp,
                    minTiles = 4.coerceAtMost(maxTiles),
                    maxTiles = maxTiles,
                )
            }
            val tileW = canvasW / visibleCount.toFloat()
            val sampledIndices = if (strip != null && strip.frameCount > 0) {
                if (forceAllFrames) (0 until strip.frameCount).toList()
                else PreviewStripLayout.sampleTileIndices(strip.frameCount, visibleCount)
            } else {
                emptyList()
            }

            for (i in 0 until visibleCount) {
                val dstLeft = (i * tileW).roundToInt()
                val dstRight = ((i + 1) * tileW).roundToInt()
                val dstW = (dstRight - dstLeft).coerceAtLeast(1)
                val dstH = canvasH.roundToInt().coerceAtLeast(1)

                val requestedSlot = sampledIndices.getOrNull(i)
                val resolvedSlot = when {
                    strip == null || requestedSlot == null -> null
                    strip.isSlotPopulated(requestedSlot) -> requestedSlot
                    useNearestFallback -> strip.nearestPopulatedSlot(requestedSlot)
                    else -> null
                }

                if (strip != null && imageBitmap != null && resolvedSlot != null) {
                    // Center-crop each tile's source rect to match destination aspect ratio without distortion
                    val dstAspect = dstW.toFloat() / dstH.toFloat()
                    val srcAspect = strip.tileWidth.toFloat() / strip.tileHeight.toFloat()
                    val (srcOffset, srcSize) = if (srcAspect > dstAspect) {
                        val cropW = (strip.tileHeight * dstAspect).roundToInt().coerceIn(1, strip.tileWidth)
                        val dx = (strip.tileWidth - cropW) / 2
                        IntOffset(resolvedSlot * strip.tileWidth + dx, 0) to IntSize(cropW, strip.tileHeight)
                    } else {
                        val cropH = (strip.tileWidth / dstAspect).roundToInt().coerceIn(1, strip.tileHeight)
                        val dy = (strip.tileHeight - cropH) / 2
                        IntOffset(resolvedSlot * strip.tileWidth, dy) to IntSize(strip.tileWidth, cropH)
                    }

                    drawImage(
                        image = imageBitmap,
                        srcOffset = srcOffset,
                        srcSize = srcSize,
                        dstOffset = IntOffset(dstLeft, 0),
                        dstSize = IntSize(dstW, dstH),
                    )
                } else {
                    drawRect(
                        color = if (i % 2 == 0) placeholderA else placeholderB,
                        topLeft = Offset(dstLeft.toFloat(), 0f),
                        size = Size(dstW.toFloat(), canvasH),
                    )
                }

                if (i > 0) {
                    drawLine(
                        color = dividerColor,
                        start = Offset(dstLeft.toFloat(), 0f),
                        end = Offset(dstLeft.toFloat(), canvasH),
                        strokeWidth = 1f,
                    )
                }
            }

            if (highlightFraction != null) {
                val f = highlightFraction.coerceIn(0f, 1f)
                val activeTileIdx = (f * visibleCount).toInt().coerceIn(0, visibleCount - 1)
                val tileLeft = activeTileIdx * tileW
                drawRect(
                    color = accentColor,
                    topLeft = Offset(tileLeft + 1.5f, 1.5f),
                    size = Size((tileW - 3f).coerceAtLeast(1f), (canvasH - 3f).coerceAtLeast(1f)),
                    style = Stroke(width = 3f),
                )
                val markerX = (f * canvasW).coerceIn(1.5f, canvasW - 1.5f)
                drawLine(
                    color = markerColor,
                    start = Offset(markerX, 0f),
                    end = Offset(markerX, canvasH),
                    strokeWidth = 3f,
                )
            }
        }
    }
}

/**
 * Independent floating scrub preview displayed above the control card while dragging:
 * - Top: sliding 16:9 enlarged thumbnail of the exact frame under the scrub cursor + time & delta.
 * - Bottom: full 20-frame filmstrip (`forceAllFrames = true`) mapped 1:1 across the entire bar.
 */
@Composable
fun FloatingScrubPreviewOverlay(
    scrubState: ScrubPreviewState,
    strip: LoadedPreviewStrip?,
    applyViewGlassMaterial: Boolean,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val duration = scrubState.durationMs.coerceAtLeast(1L)
    val fraction = (scrubState.targetPositionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    val deltaMs = scrubState.targetPositionMs - scrubState.startPositionMs
    val deltaSign = if (deltaMs >= 0L) "+" else "-"
    val deltaText = "$deltaSign${formatDurationMs(abs(deltaMs))}"

    var barWidthPx by remember { mutableIntStateOf(1) }
    val thumbW = 144.dp
    val thumbH = 81.dp
    val thumbWidthPx = with(density) { thumbW.toPx() }
    val thumbOffsetX = ((barWidthPx * fraction) - thumbWidthPx / 2f)
        .coerceIn(0f, (barWidthPx - thumbWidthPx).coerceAtLeast(0f))
        .roundToInt()

    val imageBitmap = remember(strip?.spriteBitmap, strip?.revision) {
        strip?.spriteBitmap?.asImageBitmap()
    }
    val activeSlot = if (strip != null && strip.frameCount > 0) {
        val rawSlot = (fraction * strip.frameCount).toInt().coerceIn(0, strip.frameCount - 1)
        if (strip.isSlotPopulated(rawSlot)) rawSlot else strip.nearestPopulatedSlot(rawSlot)
    } else null

    val containerMod = if (applyViewGlassMaterial) {
        modifier
            .width(960.dp)
            .clip(RoundedCornerShape(22.dp))
            .backgroundMaterial(
                enable = true,
                style = Material.Regular,
                highlight = MaterialHighlight.Automatic,
            )
            .padding(horizontal = 14.dp, vertical = 10.dp)
    } else {
        modifier
            .width(960.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    }

    Column(
        modifier = containerMod.onSizeChanged { if (it.width > 0) barWidthPx = it.width },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Enlarged 16:9 current-frame callout tracking the scrub cursor
        Box(
            modifier = Modifier.fillMaxWidth().height(thumbH),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .offset { IntOffset(thumbOffsetX, 0) }
                    .width(thumbW)
                    .height(thumbH)
                    .clip(RoundedCornerShape(10.dp))
                    .background(PicoTheme.colorScheme.fillSecondary),
            ) {
                if (strip != null && imageBitmap != null && activeSlot != null) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawImage(
                            image = imageBitmap,
                            srcOffset = IntOffset(activeSlot * strip.tileWidth, 0),
                            srcSize = IntSize(strip.tileWidth, strip.tileHeight),
                            dstOffset = IntOffset.Zero,
                            dstSize = IntSize(size.width.roundToInt().coerceAtLeast(1), size.height.roundToInt().coerceAtLeast(1)),
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(PicoTheme.colorScheme.fillPrimary.copy(alpha = 0.72f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = formatDurationMs(scrubState.targetPositionMs),
                        style = PicoTheme.typography.labelSmall,
                        color = PicoTheme.colorScheme.labelPrimary,
                        maxLines = 1,
                    )
                    Text(
                        text = deltaText,
                        style = PicoTheme.typography.labelSmall,
                        color = PicoTheme.colorScheme.labelSecondary,
                        maxLines = 1,
                    )
                }
            }
        }

        // Full 20-frame filmstrip mapped 1:1 across the entire bar width
        AdaptivePreviewFilmstrip(
            strip = strip,
            height = 40.dp,
            highlightFraction = fraction,
            useNearestFallback = true,
            forceAllFrames = true,
        )
    }
}

/**
 * Single representative cover thumbnail for Grid view and single-thumbnail List view.
 * Automatically picks the earliest non-black populated frame when [skipBlackFrames] is enabled.
 */
@Composable
fun SingleCoverThumbnail(
    strip: LoadedPreviewStrip?,
    skipBlackFrames: Boolean,
    modifier: Modifier = Modifier,
    hdCover: LoadedHdCover? = null,
    cornerRadius: Dp = 10.dp,
    badgeText: String? = null,
    durationLabel: String? = null,
    progressFraction: Float? = null,
    overlayContent: (@Composable BoxScope.() -> Unit)? = null,
) {
    val coverSlot = remember(strip?.populatedMask, strip?.blackFrameMask, strip?.preferredCoverSlot, skipBlackFrames) {
        strip?.resolveCoverSlot(skipBlackFrames)
    }
    val hdImageBitmap = remember(hdCover?.bitmap, hdCover?.revision) {
        hdCover?.bitmap?.takeUnless { it.isRecycled }?.asImageBitmap()
    }
    val stripImageBitmap = remember(strip?.spriteBitmap, strip?.revision) {
        strip?.spriteBitmap?.takeUnless { it.isRecycled }?.asImageBitmap()
    }
    val fallbackCorners = remember(strip?.spriteBitmap, strip?.revision, coverSlot, hdImageBitmap) {
        if (hdImageBitmap != null || strip == null || coverSlot == null || strip.spriteBitmap.isRecycled) {
            CoverCornerLuma()
        } else {
            val bmp = strip.spriteBitmap
            val sx = (coverSlot * strip.tileWidth).coerceIn(0, (bmp.width - 1).coerceAtLeast(0))
            val tw = strip.tileWidth.coerceAtMost(bmp.width - sx)
            val th = strip.tileHeight.coerceAtMost(bmp.height)
            if (tw > 0 && th > 0) {
                val px = IntArray(tw * th)
                runCatching { bmp.getPixels(px, 0, tw, sx, 0, tw, th) }
                    .map { CoverBadgeContrast.sampleCornerLumas(px, tw, th) }
                    .getOrDefault(CoverCornerLuma())
            } else {
                CoverCornerLuma()
            }
        }
    }
    val topLeftPalette = remember(hdCover?.topLeftLuma, fallbackCorners.topLeftLuma, hdImageBitmap) {
        val luma = if (hdImageBitmap != null) hdCover?.topLeftLuma ?: -1f else fallbackCorners.topLeftLuma
        CoverBadgeContrast.resolveBadgePalette(luma)
    }
    val bottomRightPalette = remember(hdCover?.bottomRightLuma, fallbackCorners.bottomRightLuma, hdImageBitmap) {
        val luma = if (hdImageBitmap != null) hdCover?.bottomRightLuma ?: -1f else fallbackCorners.bottomRightLuma
        CoverBadgeContrast.resolveBadgePalette(luma)
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius))
            .background(PicoTheme.colorScheme.fillTertiary),
    ) {
        if (hdImageBitmap != null) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val dstW = size.width.roundToInt().coerceAtLeast(1)
                val dstH = size.height.roundToInt().coerceAtLeast(1)
                val imgW = hdImageBitmap.width
                val imgH = hdImageBitmap.height
                val dstAspect = size.width / size.height.coerceAtLeast(1f)
                val srcAspect = imgW.toFloat() / imgH.toFloat().coerceAtLeast(1f)
                val (srcOffset, srcSize) = if (srcAspect > dstAspect) {
                    val cropW = (imgH * dstAspect).roundToInt().coerceIn(1, imgW)
                    val dx = (imgW - cropW) / 2
                    IntOffset(dx, 0) to IntSize(cropW, imgH)
                } else {
                    val cropH = (imgW / dstAspect).roundToInt().coerceIn(1, imgH)
                    val dy = (imgH - cropH) / 2
                    IntOffset(0, dy) to IntSize(imgW, cropH)
                }
                drawImage(
                    image = hdImageBitmap,
                    srcOffset = srcOffset,
                    srcSize = srcSize,
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(dstW, dstH),
                    filterQuality = FilterQuality.Medium,
                )
            }
        } else if (strip != null && stripImageBitmap != null && coverSlot != null) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val dstW = size.width.roundToInt().coerceAtLeast(1)
                val dstH = size.height.roundToInt().coerceAtLeast(1)
                val dstAspect = size.width / size.height.coerceAtLeast(1f)
                val srcAspect = strip.tileWidth.toFloat() / strip.tileHeight.toFloat().coerceAtLeast(1f)
                val (srcOffset, srcSize) = if (srcAspect > dstAspect) {
                    val cropW = (strip.tileHeight * dstAspect).roundToInt().coerceIn(1, strip.tileWidth)
                    val dx = (strip.tileWidth - cropW) / 2
                    IntOffset(coverSlot * strip.tileWidth + dx, 0) to IntSize(cropW, strip.tileHeight)
                } else {
                    val cropH = (strip.tileWidth / dstAspect).roundToInt().coerceIn(1, strip.tileHeight)
                    val dy = (strip.tileHeight - cropH) / 2
                    IntOffset(coverSlot * strip.tileWidth, dy) to IntSize(strip.tileWidth, cropH)
                }
                drawImage(
                    image = stripImageBitmap,
                    srcOffset = srcOffset,
                    srcSize = srcSize,
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(dstW, dstH),
                    filterQuality = FilterQuality.Medium,
                )
            }
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_astra_video),
                contentDescription = null,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(28.dp),
                tint = PicoTheme.colorScheme.labelSecondary.copy(alpha = 0.65f),
            )
        }

        if (!badgeText.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(topLeftPalette.containerArgb))
                    .border(0.75.dp, Color(topLeftPalette.borderArgb), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = badgeText,
                    style = PicoTheme.typography.labelSmall,
                    color = Color(topLeftPalette.contentArgb),
                    maxLines = 1,
                )
            }
        }

        val resolvedDuration = durationLabel
            ?: hdCover?.durationMs?.takeIf { it > 0L }?.let { formatDurationMs(it) }
            ?: strip?.durationMs?.takeIf { it > 0L }?.let { formatDurationMs(it) }
        if (!resolvedDuration.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(bottomRightPalette.containerArgb))
                    .border(0.75.dp, Color(bottomRightPalette.borderArgb), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = resolvedDuration,
                    style = PicoTheme.typography.labelSmall,
                    color = Color(bottomRightPalette.contentArgb),
                    maxLines = 1,
                )
            }
        }

        if (progressFraction != null && progressFraction > 0.01f) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(PicoTheme.colorScheme.fillSecondary.copy(alpha = 0.65f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progressFraction.coerceIn(0f, 1f))
                        .height(3.dp)
                        .background(PicoTheme.colorScheme.interaction),
                )
            }
        }

        if (overlayContent != null) {
            overlayContent()
        }
    }
}
