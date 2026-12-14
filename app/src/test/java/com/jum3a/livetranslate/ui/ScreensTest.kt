package com.jum3a.livetranslate.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.jum3a.livetranslate.session.EngineState
import com.jum3a.livetranslate.session.Entry
import com.jum3a.livetranslate.session.EntryStatus
import com.jum3a.livetranslate.session.Meter
import com.jum3a.livetranslate.settings.AppSettings
import com.jum3a.livetranslate.update.Release
import com.jum3a.livetranslate.update.UpdateState
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Renders the real screens to PNG files on the PC, to check the design without a phone.
 * Runs only when SCREENSHOTS is set to the folder for the pictures.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w400dp-h860dp-xhdpi")
class ScreensTest {
    @get:Rule val compose = createComposeRule()
    private val out = System.getenv("SCREENSHOTS")

    @Before fun onlyWhenAsked() = assumeTrue(out != null)

    private fun shot(name: String, content: @Composable () -> Unit) {
        compose.setContent { AloTheme { content() } }
        compose.mainClock.advanceTimeBy(1_500)
        compose.onRoot().captureRoboImage("$out/$name.png")
    }

    private val keyed = AppSettings(apiKey = "gsk_test")
    private val now = System.currentTimeMillis()
    private val live = EngineState(
        running = true,
        micInfo = "Speech mic",
        lastBoostDb = 6f,
        entries = listOf(
            Entry(1, now - 90_000, 6_000, source = "Selamat pagi semua, terima kasih kerana hadir hari ini.",
                text = "Good morning everyone, and thank you for being here today.", lang = "Malay", status = EntryStatus.DONE),
            Entry(2, now - 70_000, 9_000, source = "Hari ini kita akan bincang tentang projek baharu dan rancangan untuk tahun depan.",
                text = "Today we will talk about the new project and our plans for next year.", lang = "Malay", edits = 1, status = EntryStatus.DONE),
            Entry(3, now - 40_000, 8_000, source = "Mari kita mulakan dengan melihat keputusan bulan lepas.",
                text = "[Applause] Let's begin by looking at last month's results.", lang = "Malay", status = EntryStatus.DONE),
            Entry(4, now - 5_000, 4_000, status = EntryStatus.TRANSCRIBING),
        ),
    )
    private val hearing = Meter(db = -28f, thresholdDb = -48f, speaking = true, capturingMs = 4_000, noiseDb = -62f, voiceDb = -30f)

    @Test fun home() = shot("1_home") {
        HomeContent(EngineState(), Meter(), keyed, UpdateState.Idle, HomeActions())
    }

    @Test fun homeFirstRun() = shot("2_home_first_run") {
        HomeContent(EngineState(), Meter(), AppSettings(), UpdateState.Available(Release(20, "Version 3.1", "", "", 0)), HomeActions())
    }

    @Test fun homeLive() = shot("3_home_live") {
        HomeContent(live, hearing, keyed, UpdateState.Idle, HomeActions())
    }

    @Test fun homeStopped() = shot("4_home_stopped") {
        HomeContent(live.copy(running = false, entries = live.entries.dropLast(1)), Meter(), keyed, UpdateState.Idle, HomeActions())
    }

    @Config(qualifiers = "w400dp-h2300dp-xhdpi")
    @Test fun settings() = shot("5_settings") { SettingsScreen(onBack = {}) }

    @OptIn(ExperimentalRoborazziApi::class)
    @Test fun languageSheet() {
        compose.setContent {
            AloTheme {
                Box {
                    HomeContent(EngineState(), Meter(), keyed, UpdateState.Idle, HomeActions())
                    LanguageSheet("Translate to", "en", listOf("auto" to "Phone language (English)"), {}, {})
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        captureScreenRoboImage("$out/6_language_sheet.png")
    }
}
