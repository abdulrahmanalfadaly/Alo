package com.jum3a.livetranslate

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.jum3a.livetranslate.ui.AloTheme
import com.jum3a.livetranslate.ui.MainScreen
import com.jum3a.livetranslate.ui.SettingsScreen
import com.jum3a.livetranslate.ui.appBackground

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            AloTheme {
                var showSettings by rememberSaveable { mutableStateOf(false) }
                BackHandler(enabled = showSettings) { showSettings = false }
                Box(Modifier.fillMaxSize().appBackground()) {
                    // Settings slides in from the right and back out, like a native screen.
                    AnimatedContent(
                        targetState = showSettings,
                        transitionSpec = {
                            val forward = targetState
                            (slideInHorizontally(tween(320)) { w -> if (forward) w / 4 else -w / 4 } + fadeIn(tween(260)))
                                .togetherWith(slideOutHorizontally(tween(320)) { w -> if (forward) -w / 4 else w / 4 } + fadeOut(tween(200)))
                        },
                        label = "screen",
                    ) { settings ->
                        if (settings) SettingsScreen(onBack = { showSettings = false })
                        else MainScreen(onOpenSettings = { showSettings = true })
                    }
                }
            }
        }
        if (savedInstanceState == null && Graph.settings.value.autoUpdateCheck) {
            Graph.updates.check(userInitiated = false)
        }
    }
}
