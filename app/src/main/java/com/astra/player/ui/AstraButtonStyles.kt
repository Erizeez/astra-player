package com.astra.player.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.pico.spatial.ui.design.ButtonColors
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.ToggleButtonColors
import com.pico.spatial.ui.design.ToggleButtonDefaults
import com.pico.spatial.ui.design.ToggleIconButtonDefaults

/**
 * Unified PICO SpatialUI button palettes following official PICO OS 6 light-glass conventions
 * (`TitleBar/Examples.kt` & `Toolbar/Examples.kt`):
 *
 * - Default `ButtonDefaults.buttonColors()` / `IconButtonDefaults.iconButtonColors()` use dark
 *   `fillPrimary` (`#282828`), which looks heavy when repeated across toolbars and cards and hides
 *   the luminous eye-gaze hover halo.
 * - Toolbar / playback icon actions use transparent or soft `fillTertiary` glass with `labelPrimary`
 *   so eye gaze triggers a crisp native highlight halo on hover.
 * - Only primary CTAs (Play/Pause, Save, Connect, Retry) use accent `interaction` fill.
 */
object AstraButtonStyles {

    /** Borderless transparent icon button for TitleBar, Toolbar, and Playback card actions. */
    @Composable
    fun toolbarIconColors(): ButtonColors = IconButtonDefaults.iconButtonColors(
        containerColor = Color.Transparent,
        contentColor = PicoTheme.colorScheme.labelPrimary,
    )

    /** Soft frosted-glass icon button for Sheet close / secondary circular controls. */
    @Composable
    fun softIconColors(): ButtonColors = IconButtonDefaults.iconButtonColors(
        containerColor = PicoTheme.colorScheme.fillTertiary,
        contentColor = PicoTheme.colorScheme.labelPrimary,
    )

    /** Light frosted-glass secondary text button (`1.0x`, `窗口`, `取消`, `关闭`, `-`, `+`, `编辑`). */
    @Composable
    fun secondaryButtonColors(): ButtonColors = ButtonDefaults.buttonColors(
        containerColor = PicoTheme.colorScheme.fillTertiary,
        contentColor = PicoTheme.colorScheme.labelPrimary,
    )

    /** Subtle transparent text button for compact playback bar commands (clear gaze highlight). */
    @Composable
    fun ghostButtonColors(): ButtonColors = ButtonDefaults.buttonColors(
        containerColor = Color.Transparent,
        contentColor = PicoTheme.colorScheme.labelPrimary,
    )

    /** Primary CTA text button (single prominent action per view). */
    @Composable
    fun primaryButtonColors(): ButtonColors = ButtonDefaults.buttonColors(
        containerColor = PicoTheme.colorScheme.interaction,
        contentColor = PicoTheme.colorScheme.labelPrimaryLight,
    )

    /** Primary CTA circular icon button (Play/Pause). */
    @Composable
    fun primaryIconColors(): ButtonColors = IconButtonDefaults.iconButtonColors(
        containerColor = PicoTheme.colorScheme.interaction,
        contentColor = PicoTheme.colorScheme.labelPrimaryLight,
    )

    /** Soft translucent red button for destructive actions (`删除`, `清空`, `全部取消`). */
    @Composable
    fun destructiveButtonColors(): ButtonColors = ButtonDefaults.buttonColors(
        containerColor = PicoTheme.colorScheme.error.copy(alpha = 0.14f),
        contentColor = PicoTheme.colorScheme.error,
    )

    /** Light-glass toggle text button: transparent/subtle when off, luminous `fillSecondary` when on. */
    @Composable
    fun toggleButtonColors(): ToggleButtonColors = ToggleButtonDefaults.toggleButtonColors(
        checkedContainerColor = PicoTheme.colorScheme.fillSecondary,
        checkedContentColor = PicoTheme.colorScheme.labelPrimary,
        uncheckedContainerColor = Color.Transparent,
        uncheckedContentColor = PicoTheme.colorScheme.labelPrimary,
    )

    /** Light-glass toggle icon button: transparent when off, luminous `fillSecondary` when on. */
    @Composable
    fun toggleIconColors(): ToggleButtonColors = ToggleIconButtonDefaults.toggleIconButtonColors(
        checkedContainerColor = PicoTheme.colorScheme.fillSecondary,
        checkedContentColor = PicoTheme.colorScheme.labelPrimary,
        uncheckedContainerColor = Color.Transparent,
        uncheckedContentColor = PicoTheme.colorScheme.labelPrimary,
    )
}
