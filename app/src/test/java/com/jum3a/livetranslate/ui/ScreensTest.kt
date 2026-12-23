package com.jum3a.livetranslate.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import com.jum3a.livetranslate.session.EngineState
import com.jum3a.livetranslate.session.Entry
import com.jum3a.livetranslate.session.EntryStatus
import com.jum3a.livetranslate.session.Meter
import com.jum3a.livetranslate.session.SIDE_MINE
import com.jum3a.livetranslate.session.SIDE_THEIRS
import com.jum3a.livetranslate.settings.AppMode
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

    @Test fun settings() = shot("5_settings") { SettingsScreen(onBack = {}) }

    private fun settingsPage(name: String, page: String) {
        compose.setContent { AloTheme { SettingsScreen(onBack = {}) } }
        compose.onNodeWithText(page).performClick()
        compose.mainClock.advanceTimeBy(1_500)
        compose.onRoot().captureRoboImage("$out/$name.png")
    }

    @Test fun settingsTranslation() = settingsPage("5a_settings_translation", "Translation")
    @Test fun settingsModes() = settingsPage("5b_settings_modes", "Conversation and meetings")
    @Test fun settingsMicrophone() = settingsPage("5c_settings_microphone", "Microphone")
    @Test fun settingsDisplay() = settingsPage("5d_settings_display", "Display")
    @Test fun settingsServices() = settingsPage("5e_settings_services", "Services and usage")
    @Test fun settingsUpdates() = settingsPage("5f_settings_updates", "Updates and reports")
    @Test fun settingsAdvanced() = settingsPage("5g_settings_advanced", "Advanced")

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

    private val talking = EngineState(
        running = true,
        liveSide = SIDE_THEIRS,
        entries = listOf(
            Entry(1, now - 60_000, 2_000, source = "Hi! I'm translating this conversation. Just speak normally.",
                text = "Hai! Saya menterjemah perbualan ini. Cakap seperti biasa.", status = EntryStatus.DONE, speaker = SIDE_MINE),
            Entry(2, now - 40_000, 3_000, asr = "Berapa harga untuk tukar tayar depan?", source = "Berapa harga untuk tukar tayar depan?",
                text = "How much to change the front tyres?", status = EntryStatus.DONE, speaker = SIDE_THEIRS),
            Entry(3, now - 20_000, 3_000, asr = "About 180 ringgit for both, ready by 5 pm.", source = "About 180 ringgit for both, ready by 5 pm.",
                text = "Lebih kurang 180 ringgit untuk kedua-dua, siap pukul 5 petang.", keys = "RM 180 · 5 pm", status = EntryStatus.DONE, speaker = SIDE_MINE),
            Entry(4, now - 2_000, 1_000, source = "Okay, boleh", status = EntryStatus.TRANSCRIBING, speaker = SIDE_THEIRS),
        ),
    )

    @Test fun conversation() = shot("7_conversation") {
        HomeContent(talking, hearing, keyed.copy(mode = AppMode.CONVERSATION, convMine = "en", convTheirs = "ms"), UpdateState.Idle, HomeActions())
    }

    private val meeting = EngineState(
        running = true,
        speakerNames = mapOf("1" to "Aisyah"),
        entries = listOf(
            Entry(1, now - 90_000, 4_000, asr = "Kita perlu siapkan laporan ini sebelum Jumaat.", source = "Kita perlu siapkan laporan ini sebelum Jumaat.",
                text = "We need to finish this report before Friday.", lang = "Malay", status = EntryStatus.DONE, voiceTag = "1", bookmark = true),
            Entry(2, now - 60_000, 4_000, asr = "I can take the budget part.", source = "I can take the budget part.",
                text = "I can take the budget part.", lang = "English", status = EntryStatus.DONE, voiceTag = "2"),
            Entry(3, now - 30_000, 4_000, asr = "Saya akan hantar data jualan petang ini.", source = "Saya akan hantar data jualan petang ini.",
                text = "I'll send the sales data this afternoon.", lang = "Malay", status = EntryStatus.DONE, voiceTag = "3"),
            Entry(4, now - 2_000, 1_000, source = "Bagus, jadi", status = EntryStatus.TRANSCRIBING, voiceTag = "1"),
        ),
    )

    @Test fun meeting() = shot("8_meeting") {
        HomeContent(meeting, hearing, keyed.copy(mode = AppMode.MEETING, to = "en", glossary = "Kenanga\nPO = purchase order"), UpdateState.Idle, HomeActions())
    }

    @Test fun meetingNotes() = shot("9_meeting_notes") {
        HomeContent(
            meeting.copy(running = false, entries = meeting.entries.dropLast(1), summary = "Summary\n• The report is due Friday.\n\nDecisions\n• Finish before Friday.\n\nAction items\n• Speaker 2: the budget part\n• Speaker 3: sales data this afternoon"),
            Meter(), keyed.copy(mode = AppMode.MEETING, to = "en"), UpdateState.Idle, HomeActions(),
        )
    }
}
