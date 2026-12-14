package com.jum3a.livetranslate.settings

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class MicSource(val title: String, val short: String, val detail: String) {
    AUTO(
        "Automatic (recommended)", "Auto",
        "Uses the mode that works best on this phone, and switches by itself if one gives no sound.",
    ),
    UNPROCESSED("Raw microphone", "Raw mic", "Full microphone range with no phone filtering."),
    VOICE_RECOGNITION("Speech mode", "Speech mic", "Lightly cleaned signal tuned for speech-to-text."),
    CAMCORDER("Far-field mode", "Far-field mic", "Tuned for distant sound; often uses the back microphone."),
    MIC("Standard mode", "Standard mic", "The phone's default microphone processing."),
}

/**
 * Optional mode: what kind of talk it is. General needs nothing; the others give the translator a
 * line of context (and, for Malay speech, recognition hints for Whisper).
 */
enum class TalkType(val title: String, val detail: String, val topic: String, val hint: String) {
    GENERAL("General", "Any speech, talk or conversation", "", ""),
    KHUTBAH(
        "Khutbah", "Friday sermon at the mosque",
        "It is the Friday khutbah (sermon) at a mosque. It opens and closes with praise of Allah, salawat " +
            "and du'a in Arabic, and quotes Quran verses and hadith, usually recited in Arabic and then " +
            "explained in the speaker's language. Keep the dignified, formal register of a sermon.",
        "Khutbah Jumaat. Sidang Jumaat yang dirahmati Allah sekalian, marilah kita meningkatkan ketakwaan kepada " +
            "Allah SWT dengan melaksanakan segala suruhan-Nya dan meninggalkan segala larangan-Nya. Mimbar pada " +
            "hari ini akan membicarakan khutbah yang bertajuk. Firman Allah SWT dalam surah, ayat, yang " +
            "bermaksud. Sabda Rasulullah SAW. Kaum muslimin, muslimat, ummah, akidah, syariah, akhlak, ibadah, " +
            "solat, zakat, sedekah, amanah, ukhuwah, insya-Allah, Yang di-Pertuan Agong, Duli Yang Maha Mulia Sultan.",
    ),
    KULIAH(
        "Lesson", "Islamic lesson, kuliah or dars",
        "It is an Islamic religious lesson or talk (kuliah, dars, ceramah). The speaker may quote the Quran " +
            "and hadith in Arabic and tell stories.",
        "Kuliah agama. Tuan-tuan dan puan-puan yang dirahmati Allah. Firman Allah SWT, sabda Nabi SAW, insya-Allah.",
    ),
    UNIVERSITY(
        "Lecture", "Class or academic lecture",
        "It is a university lecture. Technical and academic terms may be said in English.",
        "Kuliah universiti. Baiklah pelajar sekalian, hari ini kita akan belajar tentang",
    ),
}

/**
 * Trade-off between how fast the translation appears and how much context the AI gets.
 * Pieces are cut at a pause once they are [minSegMs] long; the pause needed shrinks from
 * [pauseStartMs] to [pauseEndMs] as the piece grows, and at [maxSegMs] it is cut anyway.
 */
enum class Pace(
    val title: String,
    val detail: String,
    val minSegMs: Int,
    val maxSegMs: Int,
    val pauseStartMs: Int,
    val pauseEndMs: Int,
) {
    FAST(
        "Fast",
        "The translation appears almost as soon as words are spoken, then fixes itself as each sentence goes on " +
            "(fixing needs a Claude key). Uses more of the free quota.",
        2_000, 5_000, 450, 200,
    ),
    BALANCED("Balanced", "Good translations with a short delay.", 9_000, 16_000, 600, 210),
    ACCURATE(
        "Accurate",
        "Waits until the speaker finishes a thought or stops talking, then takes its time for the best translation. " +
            "Arrives later than the others.",
        12_000, 28_000, 800, 350,
    ),
}

/** Claude models offered as the translator when the user adds a Claude key. */
enum class ClaudeModel(val id: String, val title: String) {
    OPUS("claude-opus-5-5", "Opus 5.5"),
    SONNET("claude-sonnet-5-5", "Sonnet 5.5"),
    HAIKU("claude-haiku-5-5", "Haiku 5.5"),
}

object Defaults {
    /** Tried in order; each has its own free quota on Groq, so the second extends the daily limit. */
    val ASR_MODELS = listOf("whisper-large-v3", "whisper-large-v3-turbo")

    /** Translation: strongest first. Each has its own free daily token quota, so the chain also extends it. */
    const val TRANSLATION_MODELS = "openai/gpt-oss-120b, openai/gpt-oss-20b, qwen/qwen3.8-27b, llama-3.3-70b-versatile"

    /** The previous default, replaced automatically if the user never changed it. */
    const val OLD_TRANSLATION_MODELS = "openai/gpt-oss-120b, openai/gpt-oss-20b, llama-3.3-70b-versatile"

    /** Small, fast models for keeping the running summary of the talk. */
    val SUMMARY_MODELS = listOf("llama-3.1-8b-instant", "openai/gpt-oss-20b")
}

data class AppSettings(
    val apiKey: String = "",
    /** Optional Claude API key (Claude Console). When set, Claude translates and Groq is the backup. */
    val claudeKey: String = "",
    val claudeModel: ClaudeModel = ClaudeModel.OPUS,
    val talkType: TalkType = TalkType.GENERAL,
    /** Spoken language code, or [Languages.AUTO] to detect it. */
    val from: String = Languages.AUTO,
    /** Translation language code, or [Languages.AUTO] for the phone's language. */
    val to: String = Languages.AUTO,
    /** Optional second translation language code ("" = none). */
    val to2: String = "",
    /** Optional names or words to expect (speaker, place, subject). Helps recognition and translation. */
    val notes: String = "",
    val pace: Pace = Pace.BALANCED,
    val micSource: MicSource = MicSource.AUTO,
    /** Winner of "Find the best microphone"; used first by [MicSource.AUTO]. */
    val testedSource: MicSource? = null,
    /** 0 = automatic: an external USB mic if one is plugged in, otherwise the phone's mic. */
    val inputDeviceId: Int = 0,
    val autoSensitivity: Boolean = true,
    /** Manual sensitivity, 0..1, used only when [autoSensitivity] is off. */
    val sensitivity: Float = 0.65f,
    /** The phone's own gain control and noise reduction. Off: the app does its own, cleaner processing. */
    val phoneProcessing: Boolean = false,
    val translationModels: String = Defaults.TRANSLATION_MODELS,
    val fontScale: Float = 1.15f,
    val showMalay: Boolean = true,
    val keepScreenOn: Boolean = true,
    val autoUpdateCheck: Boolean = true,
) {
    fun modelList(): List<String> =
        translationModels.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    /** The spoken language, or null to detect it. */
    val fromLanguage: Language? get() = Languages.find(from)

    val toLanguage: Language get() = Languages.find(to) ?: Languages.phone()

    /** The translation language(s): one, or two when a second one is set. */
    val targets: List<Language>
        get() = listOfNotNull(toLanguage, Languages.find(to2)?.takeIf { it != toLanguage })

    /** Context for the translator: the mode's line plus anything the listener noted. */
    val topic: String
        get() = listOf(talkType.topic, notes.trim().takeIf { it.isNotEmpty() }?.let { "Notes from the listener: $it" }.orEmpty())
            .filter { it.isNotBlank() }.joinToString(" ")

    /** Vocabulary hint for Whisper. The mode hints are Malay, so they are only used for Malay speech. */
    val asrHint: String
        get() = ((if (from == "ms") talkType.hint else "") + " " + notes.trim()).trim()
}

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state.asStateFlow()
    val value: AppSettings get() = _state.value

    fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_state.value)
        _state.value = next
        save(next)
    }

    /** Back to defaults, keeping the API keys. */
    fun reset() = update { AppSettings(apiKey = it.apiKey, claudeKey = it.claudeKey, claudeModel = it.claudeModel) }

    private inline fun <reified E : Enum<E>> enumPref(key: String, default: E): E =
        prefs.getString(key, null)?.let { name -> runCatching { enumValueOf<E>(name) }.getOrNull() } ?: default

    private fun load(): AppSettings {
        val d = AppSettings()
        return AppSettings(
            apiKey = prefs.getString("apiKey", d.apiKey) ?: d.apiKey,
            claudeKey = prefs.getString("claudeKey", d.claudeKey) ?: d.claudeKey,
            claudeModel = enumPref("claudeModel", d.claudeModel),
            talkType = enumPref("talkType", d.talkType),
            // Before languages could be chosen, the app was Malay → English/Arabic: keep that for existing users.
            from = prefs.getString("from", null) ?: if (prefs.contains("talkType")) "ms" else d.from,
            to = prefs.getString("to", null) ?: when (prefs.getString("target", null)) {
                "ARABIC" -> "ar"
                "ENGLISH", "BOTH" -> "en"
                else -> d.to
            },
            to2 = prefs.getString("to2", null) ?: if (prefs.getString("target", null) == "BOTH") "ar" else d.to2,
            notes = prefs.getString("notes", d.notes) ?: d.notes,
            pace = enumPref("pace", d.pace),
            micSource = enumPref("micSource", d.micSource),
            testedSource = prefs.getString("testedSource", null)
                ?.let { runCatching { MicSource.valueOf(it) }.getOrNull() },
            inputDeviceId = prefs.getInt("inputDeviceId", d.inputDeviceId),
            autoSensitivity = prefs.getBoolean("autoSensitivity", d.autoSensitivity),
            sensitivity = prefs.getFloat("sensitivity", d.sensitivity),
            phoneProcessing = prefs.getBoolean("phoneProcessing", d.phoneProcessing),
            translationModels = (prefs.getString("translationModels", d.translationModels) ?: d.translationModels)
                .let { if (it == Defaults.OLD_TRANSLATION_MODELS) Defaults.TRANSLATION_MODELS else it },
            fontScale = prefs.getFloat("fontScale", d.fontScale),
            showMalay = prefs.getBoolean("showMalay", d.showMalay),
            keepScreenOn = prefs.getBoolean("keepScreenOn", d.keepScreenOn),
            autoUpdateCheck = prefs.getBoolean("autoUpdateCheck", d.autoUpdateCheck),
        )
    }

    private fun save(s: AppSettings) = prefs.edit {
        putString("apiKey", s.apiKey)
        putString("claudeKey", s.claudeKey)
        putString("claudeModel", s.claudeModel.name)
        putString("talkType", s.talkType.name)
        putString("notes", s.notes)
        remove("language")
        remove("target")
        putString("from", s.from)
        putString("to", s.to)
        putString("to2", s.to2)
        putString("pace", s.pace.name)
        putString("micSource", s.micSource.name)
        if (s.testedSource != null) putString("testedSource", s.testedSource.name) else remove("testedSource")
        putInt("inputDeviceId", s.inputDeviceId)
        putBoolean("autoSensitivity", s.autoSensitivity)
        putFloat("sensitivity", s.sensitivity)
        putBoolean("phoneProcessing", s.phoneProcessing)
        putString("translationModels", s.translationModels)
        putFloat("fontScale", s.fontScale)
        putBoolean("showMalay", s.showMalay)
        putBoolean("keepScreenOn", s.keepScreenOn)
        putBoolean("autoUpdateCheck", s.autoUpdateCheck)
    }
}
