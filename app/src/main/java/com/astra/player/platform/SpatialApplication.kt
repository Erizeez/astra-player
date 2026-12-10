package com.astra.player.platform

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.astra.player.mainApp
import com.astra.player.player.PlayerController
import com.pico.spatial.ui.foundation.dsl.launch

object AstraApp {
    lateinit var controller: PlayerController
        private set

    fun init(app: Application) {
        if (!::controller.isInitialized) {
            controller = PlayerController(app.applicationContext)
        }
    }

    fun controllerIfInitialized(): PlayerController? =
        if (::controller.isInitialized) controller else null

    fun shutdownIfInitialized() {
        if (::controller.isInitialized) {
            controller.shutdown()
        }
    }
}

class SpatialApplication : Application() {
    private var startedActivityCount = 0

    override fun onCreate() {
        super.onCreate()
        AstraApp.init(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                val prev = startedActivityCount
                startedActivityCount++
                if (prev == 0) {
                    AstraApp.controller.onProcessForegrounded()
                }
            }
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
                if (startedActivityCount == 0 && !activity.isChangingConfigurations) {
                    AstraApp.controller.onProcessBackgrounded()
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        launch(::mainApp)
    }

    override fun onTerminate() {
        super.onTerminate()
        AstraApp.shutdownIfInitialized()
    }
}
