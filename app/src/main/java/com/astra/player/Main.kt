package com.astra.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.astra.player.player.PlayerController
import com.astra.player.ui.AstraAppRoot
import com.astra.player.ui.ImmersiveStageScreen
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.Stage

fun mainApp(scope: SpatialAppScope) =
    with(scope) {
        DefaultWindowContainer {
            PicoTheme {
                Box(
                    modifier = Modifier
                        .windowConstraints(
                            minWidth = 960.dp,
                            minHeight = 600.dp,
                            maxWidth = 1920.dp,
                            maxHeight = 1200.dp,
                        )
                        .fillMaxSize()
                ) {
                    AstraAppRoot()
                }
            }
        }

        Stage(id = PlayerController.IMMERSIVE_STAGE_ID) {
            PicoTheme {
                ImmersiveStageScreen()
            }
        }
    }
