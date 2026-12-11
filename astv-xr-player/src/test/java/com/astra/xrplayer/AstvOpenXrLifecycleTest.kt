package com.astra.xrplayer

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import com.astra.astv.core.AstvContract
import com.astra.astv.core.AstvLaunchParams
import com.astra.astv.core.AstvSourceMode
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AstvOpenXrLifecycleTest {

    private fun buildValidLaunchIntent(): Intent = AstvContract.toLaunchIntent(
        AstvLaunchParams(
            sourceMode = AstvSourceMode.DIRECT_PATH,
            sourceUri = "/sdcard/Movies/test.astv",
            originalMediaUri = "/sdcard/Movies/test.astv",
            mediaKey = "test",
            title = "Test",
            callerPackage = "",
            callerActivity = "",
        )
    )

    @Test
    fun coldStartWithoutPermissionsDoesNotCrashBeforeWindowAttach() {
        val controller = Robolectric.buildActivity(
            AstvOpenXrPlayerActivity::class.java,
            buildValidLaunchIntent(),
        ).create()

        // Drain delayed main-looper tasks while window is still unattached (permission dialog scenario)
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)

        controller.start().resume().visible()
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)

        controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun composeXrHudHostHandlesDetachedCallsAndCapturesOnceAttached() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        val activity = controller.get()
        val root = FrameLayout(activity)
        val host = ComposeXrHudHost(activity, root) { _, _ -> }

        // Dispatch visibility, state, and pointer events BEFORE window attach
        host.setHudVisible(true)
        host.updateState(
            HudStateSnapshot(
                title = "Demo",
                positionMs = 15_000L,
                durationMs = 120_000L,
            ),
            100L,
        )
        host.dispatchPointerFrame(
            hudVisible = true,
            hoverValid = true,
            u = 0.5f,
            v = 0.5f,
            pointerDown = true,
            pointerHeld = true,
            pointerUp = false,
            pointerCancel = false,
        )
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)

        // Attach window and verify pending first-frame capture flushes automatically
        activity.setContentView(root)
        controller.start().resume().visible()
        shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)

        val rgba = ByteArray(ComposeXrHudHost.WIDTH * ComposeXrHudHost.HEIGHT * 4)
        assertTrue("Expected pending first frame to be captured once attached", host.copyRgbaIfDirty(rgba))

        host.destroy()
        shadowOf(Looper.getMainLooper()).idle()
        controller.pause().stop().destroy()
    }

    @Test
    fun missingLaunchParamsFinishesGracefully() {
        val controller = Robolectric.buildActivity(
            AstvOpenXrPlayerActivity::class.java,
            Intent(),
        ).create()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controller.get().isFinishing)
        controller.destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun deniedPermissionCallbackDoesNotCrash() {
        val controller = Robolectric.buildActivity(
            AstvOpenXrPlayerActivity::class.java,
            buildValidLaunchIntent(),
        ).create().start().resume().visible()

        controller.get().onRequestPermissionsResult(
            5101,
            arrayOf("com.picovr.permission.EYE_TRACKING"),
            intArrayOf(PackageManager.PERMISSION_DENIED),
        )
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)

        controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }
}
