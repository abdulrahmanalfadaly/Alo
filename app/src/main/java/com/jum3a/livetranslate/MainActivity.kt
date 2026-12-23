package com.jum3a.livetranslate

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.PredictiveBackHandler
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.jum3a.livetranslate.ui.AloTheme
import com.jum3a.livetranslate.ui.HistoryScreen
import com.jum3a.livetranslate.ui.MainScreen
import com.jum3a.livetranslate.ui.SettingsScreen
import com.jum3a.livetranslate.ui.appBackground
import kotlinx.coroutines.delay
import kotlin.coroutines.cancellation.CancellationException

private enum class Screen { HOME, SETTINGS, HISTORY }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            AloTheme {
                var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
                // How far the back gesture has gone (0–1): the screen shrinks towards the edge as it does.
                var backProgress by remember { mutableFloatStateOf(0f) }
                PredictiveBackHandler(enabled = screen != Screen.HOME) { events ->
                    try {
                        events.collect { backProgress = it.progress }
                        screen = Screen.HOME
                    } catch (e: CancellationException) {
                        backProgress = 0f
                        throw e
                    }
                }
                LaunchedEffect(screen) {
                    if (screen == Screen.HOME && backProgress > 0f) {
                        delay(360)
                        backProgress = 0f
                    }
                }
                Box(Modifier.fillMaxSize().appBackground()) {
                    // Other screens slide in from the right and back out, like native screens.
                    AnimatedContent(
                        targetState = screen,
                        transitionSpec = {
                            val forward = targetState != Screen.HOME
                            (slideInHorizontally(tween(320)) { w -> if (forward) w / 4 else -w / 4 } + fadeIn(tween(260)))
                                .togetherWith(slideOutHorizontally(tween(320)) { w -> if (forward) -w / 4 else w / 4 } + fadeOut(tween(200)))
                        },
                        label = "screen",
                    ) { target ->
                        val gesture = if (target == Screen.HOME) Modifier else Modifier.graphicsLayer {
                            val p = backProgress
                            scaleX = 1f - 0.1f * p
                            scaleY = 1f - 0.1f * p
                            translationX = size.width * 0.05f * p
                            shape = RoundedCornerShape((32 * p).dp)
                            clip = p > 0f
                        }
                        Box(gesture) {
                            when (target) {
                                Screen.HOME -> MainScreen(
                                    onOpenSettings = { screen = Screen.SETTINGS },
                                    onOpenHistory = { screen = Screen.HISTORY },
                                )
                                Screen.SETTINGS -> SettingsScreen(onBack = { screen = Screen.HOME })
                                Screen.HISTORY -> HistoryScreen(onBack = { screen = Screen.HOME })
                            }
                        }
                    }
                }
            }
        }
    }

    /** Every time the app comes to the screen, look for a new version (a new one is offered at once). */
    override fun onStart() {
        super.onStart()
        if (Graph.settings.value.autoUpdateCheck) Graph.updates.check(userInitiated = false)
    }
}
