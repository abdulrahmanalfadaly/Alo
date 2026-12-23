package com.jum3a.livetranslate.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** AUTO uses the mode that works best on this phone, and switches by itself if one gives no sound. */
enum class MicSource(val title: String, val short: String) {
    AUTO("Automatic", "Auto"),
    UNPROCESSED("Raw microphone", "Raw mic"),
    VOICE_RECOGNITION("Speech mode", "Speech mic"),
    CAMCORDER("Far-field mode", "Far-field mic"),
    MIC("Standard mode", "Standard mic"),
    /** Phone-call mode, with the phone's echo canceller: used by Conversation so the app can listen while it speaks. Not offered in Settings. */
    CALL("Call mode", "Call mic"),
}

/** What the app is for right now: following one speaker, interpreting between two people, or a meeting around a table. */
enum class AppMode(val title: String) {
    LISTEN("Listen"),
    CONVERSATION("Conversation"),
    MEETING("Meeting"),
}

/**
 * Optional mode: what kind of talk it is. General needs nothing; the others give the translator a
 * line of context (and, for Malay speech, recognition hints for Whisper).
 */
enum class TalkType(val title: String, val topic: String, val hint: String) {
    GENERAL("General", "", ""),
    UNIVERSITY(
        "Lecture",
        "It is a university lecture. Technical and academic terms may be said in English.",
        "Kuliah universiti. Baiklah pelajar sekalian, hari ini kita akan belajar tentang",
    ),
    JUMAH(
        "Jum'ah",
        "It is the Friday khutbah at a mosque; Quran verses and du'a are recited in Arabic.",
        "Khutbah Jumaat. Sidang Jumaat yang dirahmati Allah sekalian, marilah kita meningkatkan ketakwaan kepada " +
            "Allah SWT. Firman Allah SWT dalam surah, ayat, yang bermaksud. Sabda Rasulullah SAW. Kaum muslimin, " +
            "muslimat, ummah, akidah, syariah, akhlak, ibadah, solat, zakat, insya-Allah.",
    ),
}

/**
 * Trade-off between how fast the translation appears and how much context the AI gets.
 * - Fast: the translation appears almost as soon as words are spoken, then fixes itself as the sentence goes on.
 * - Balanced: good translations with a short delay.
 * - Accurate: waits for the speaker to finish a thought, then takes its time.
 * With live listening (Soniox), Speed decides how often a line is translated: Fast each phrase,
 * Balanced each sentence, Accurate each complete thought (session/LiveListening.kt, Cut).
 * With Whisper, pieces are cut at a pause once they are [minSegMs] long; the pause needed shrinks from
 * [pauseStartMs] to [pauseEndMs] as the piece grows, and at [maxSegMs] it is cut anyway.
 */
enum class Pace(
    val title: String,
    val minSegMs: Int,
    val maxSegMs: Int,
    val pauseStartMs: Int,
    val pauseEndMs: Int,
) {
    FAST("Fast", 2_000, 5_000, 450, 200),
    BALANCED("Balanced", 9_000, 16_000, 600, 210),
    ACCURATE("Accurate", 12_000, 28_000, 800, 350),
}

/** Claude models offered as the translator when the user adds a Claude key. AUTO picks one by Speed. */
enum class ClaudeModel(val id: String, val title: String) {
    AUTO("", "Auto"),
    OPUS("claude-opus-5-6", "Opus 5.6"),
    SONNET("claude-sonnet-5-6", "Sonnet 5.6"),
    HAIKU("claude-haiku-5-5", "Haiku 5.5");

    /** The model to use at this Speed: Fast → Haiku, Balanced → Sonnet, Accurate → Opus. */
    fun resolve(pace: Pace): ClaudeModel = if (this != AUTO) this else when (pace) {
        Pace.FAST -> HAIKU
        Pace.BALANCED -> SONNET
        Pace.ACCURATE -> OPUS
    }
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
    val claudeModel: ClaudeModel = ClaudeModel.AUTO,
    /** Optional Soniox API key (console.soniox.com), for live listening. */
    val sonioxKey: String = "",
    /**
     * Live listening: Soniox hears the words while they are spoken, instead of Whisper hearing each
     * piece after a pause. Whisper takes over by itself if Soniox can't be reached.
     */
    val liveListening: Boolean = false,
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
    /** Show under each line how long it took and which model translated it. */
    val showTiming: Boolean = true,
    /** GitHub token for uploading reports to the reports repository (BuildConfig.DIAG_REPO, "" = off). */
    val githubToken: String = "",
    /** Upload reports by themselves (after each session, and crash reports). */
    val autoSendReports: Boolean = true,
    /** Listen (one speaker) or Conversation (two people, the phone between them). */
    val mode: AppMode = AppMode.LISTEN,
    /** Conversation: the phone owner's language (code), or [Languages.AUTO] for the phone's language. */
    val convMine: String = Languages.AUTO,
    /** Conversation: the other person's language (code); "" until it is chosen. */
    val convTheirs: String = "",
    /** Conversation: translations are spoken aloud. */
    val speakAloud: Boolean = true,
    /** Conversation: someone who starts talking while the phone speaks pauses the voice. */
    val autoCutIn: Boolean = true,
    /** Conversation: the other person's half is at the bottom (the phone was put down the other way round). */
    val swapHalves: Boolean = false,
    /** The one-time echo check has run (at the first Conversation). */
    val echoChecked: Boolean = false,
    /** The echo check found that the phone cancels its own voice, so the mic can stay on while it speaks. */
    val echoCancels: Boolean = false,
    /** Meeting: other people's lines are read to the user, translated (best with earphones). Off: silent. */
    val meetingReadAloud: Boolean = false,
    /** Meeting: the user's own words are said aloud to the room, in the room's language. */
    val meetingSpeakMine: Boolean = false,
    /** Meeting: names and jargon, one per line ("term" or "term = how to say it"). */
    val glossary: String = "",
) {
    fun modelList(): List<String> =
        translationModels.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    /** Live listening is on and has a key. */
    val useSoniox: Boolean get() = liveListening && sonioxKey.isNotBlank()

    /** The spoken language, or null to detect it. */
    val fromLanguage: Language? get() = Languages.find(from)

    val toLanguage: Language get() = Languages.find(to) ?: Languages.phone()

    /** The translation language(s): one, or two when a second one is set. */
    val targets: List<Language>
        get() = listOfNotNull(toLanguage, Languages.find(to2)?.takeIf { it != toLanguage })

    /** Conversation: the phone owner's language. */
    val mine: Language get() = Languages.find(convMine) ?: Languages.phone()

    /** Conversation: the other person's language, once chosen. */
    val theirs: Language? get() = Languages.find(convTheirs)?.takeIf { it != mine }

    val conversation: Boolean get() = mode == AppMode.CONVERSATION

    val meeting: Boolean get() = mode == AppMode.MEETING

    /** Several people who may speak different languages: no language lock, speakers told apart. */
    val manyVoices: Boolean get() = conversation || meeting

    /** Names and terms for recognition and translation: the notes, plus the glossary in a meeting. */
    val terms: String get() = listOf(notes.trim(), if (meeting) glossary.trim() else "").filter { it.isNotEmpty() }.joinToString("\n")

    /** Context for the translator: the mode's line plus anything the listener noted. */
    val topic: String
        get() = listOf(talkType.topic, notes.trim().takeIf { it.isNotEmpty() }?.let { "Notes from the listener: $it" }.orEmpty())
            .filter { it.isNotBlank() }.joinToString(" ")

    /** Vocabulary hint for Whisper. The mode hints are Malay, so they are only used for Malay speech. */
    val asrHint: String
        get() = ((if (from == "ms") talkType.hint else "") + " " + notes.trim()).trim()
}

class SettingsStore(context: Context, private val cipher: KeyCipher = KeystoreCipher()) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load().also { loaded ->
        // Keys saved before 3.4 were plain text: save them again, encrypted.
        if (SECRET_KEYS.any { prefs.getString(it, "").orEmpty().let { v -> v.isNotEmpty() && !KeyCipher.isEncrypted(v) } }) save(loaded)
    })
    val state: StateFlow<AppSettings> = _state.asStateFlow()
    val value: AppSettings get() = _state.value

    fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_state.value)
        _state.value = next
        save(next)
    }

    /** Back to defaults, keeping the API keys. */
    fun reset() = update {
        AppSettings(
            apiKey = it.apiKey, claudeKey = it.claudeKey, claudeModel = it.claudeModel, githubToken = it.githubToken,
            sonioxKey = it.sonioxKey, liveListening = it.liveListening,
            echoChecked = it.echoChecked, echoCancels = it.echoCancels,
        )
    }

    private inline fun <reified E : Enum<E>> enumPref(key: String, default: E): E =
        prefs.getString(key, null)?.let { name -> runCatching { enumValueOf<E>(name) }.getOrNull() } ?: default

    /** A saved key: decrypted if it was encrypted; "" if it can't be decrypted any more (it must be entered again). */
    private fun secret(key: String): String {
        val stored = prefs.getString(key, null).orEmpty()
        if (!KeyCipher.isEncrypted(stored)) return stored
        return cipher.decrypt(stored).orEmpty()
    }

    /** Saves a key encrypted, but only if it decrypts back to the same text; otherwise as plain text. */
    private fun SharedPreferences.Editor.putSecret(key: String, value: String) {
        val enc = value.takeIf { it.isNotEmpty() }?.let(cipher::encrypt)?.takeIf { cipher.decrypt(it) == value }
        putString(key, enc ?: value)
    }

    private fun load(): AppSettings {
        val d = AppSettings()
        return AppSettings(
            apiKey = secret("apiKey"),
            claudeKey = secret("claudeKey"),
            // 3.3 made "Auto" the default (model chosen by Speed); earlier versions saved Opus for everyone.
            claudeModel = if (prefs.getBoolean("claudeModelAuto", false)) enumPref("claudeModel", d.claudeModel) else ClaudeModel.AUTO,
            sonioxKey = secret("sonioxKey"),
            liveListening = prefs.getBoolean("liveListening", d.liveListening),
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
            showTiming = prefs.getBoolean("showTiming", d.showTiming),
            githubToken = secret("githubToken"),
            autoSendReports = prefs.getBoolean("autoSendReports", d.autoSendReports),
            mode = enumPref("mode", d.mode),
            convMine = prefs.getString("convMine", d.convMine) ?: d.convMine,
            convTheirs = prefs.getString("convTheirs", d.convTheirs) ?: d.convTheirs,
            speakAloud = prefs.getBoolean("speakAloud", d.speakAloud),
            autoCutIn = prefs.getBoolean("autoCutIn", d.autoCutIn),
            swapHalves = prefs.getBoolean("swapHalves", d.swapHalves),
            echoChecked = prefs.getBoolean("echoChecked", d.echoChecked),
            echoCancels = prefs.getBoolean("echoCancels", d.echoCancels),
            meetingReadAloud = prefs.getBoolean("meetingReadAloud", d.meetingReadAloud),
            meetingSpeakMine = prefs.getBoolean("meetingSpeakMine", d.meetingSpeakMine),
            glossary = prefs.getString("glossary", d.glossary) ?: d.glossary,
        )
    }

    private companion object {
        val SECRET_KEYS = listOf("apiKey", "claudeKey", "githubToken", "sonioxKey")
    }

    private fun save(s: AppSettings) = prefs.edit {
        putSecret("apiKey", s.apiKey)
        putSecret("claudeKey", s.claudeKey)
        putString("claudeModel", s.claudeModel.name)
        putBoolean("claudeModelAuto", true)
        putSecret("sonioxKey", s.sonioxKey)
        putBoolean("liveListening", s.liveListening)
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
        putBoolean("showTiming", s.showTiming)
        putSecret("githubToken", s.githubToken)
        putBoolean("autoSendReports", s.autoSendReports)
        putString("mode", s.mode.name)
        putString("convMine", s.convMine)
        putString("convTheirs", s.convTheirs)
        putBoolean("speakAloud", s.speakAloud)
        putBoolean("autoCutIn", s.autoCutIn)
        putBoolean("swapHalves", s.swapHalves)
        putBoolean("echoChecked", s.echoChecked)
        putBoolean("echoCancels", s.echoCancels)
        putBoolean("meetingReadAloud", s.meetingReadAloud)
        putBoolean("meetingSpeakMine", s.meetingSpeakMine)
        putString("glossary", s.glossary)
    }
}
