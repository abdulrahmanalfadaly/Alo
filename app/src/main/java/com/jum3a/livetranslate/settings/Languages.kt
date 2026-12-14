package com.jum3a.livetranslate.settings

import java.util.Locale

/** A spoken or written language. [code] is the ISO 639-1 code Whisper uses. */
data class Language(val code: String, val name: String, val native: String) {
    val rtl: Boolean get() = code in RTL
    val label: String get() = if (native == name) name else "$name · $native"

    private companion object {
        val RTL = setOf("ar", "he", "fa", "ur", "ps", "yi", "sd", "ug")
    }
}

object Languages {
    /** Stored instead of a code: detect the spoken language / use the phone's language. */
    const val AUTO = "auto"

    /** Every language Whisper can recognise that Claude also translates well, most used first. */
    val all: List<Language> = listOf(
        Language("en", "English", "English"),
        Language("ar", "Arabic", "العربية"),
        Language("ms", "Malay", "Bahasa Melayu"),
        Language("id", "Indonesian", "Bahasa Indonesia"),
        Language("zh", "Chinese", "中文"),
        Language("es", "Spanish", "Español"),
        Language("fr", "French", "Français"),
        Language("hi", "Hindi", "हिन्दी"),
        Language("ur", "Urdu", "اردو"),
        Language("bn", "Bengali", "বাংলা"),
        Language("pt", "Portuguese", "Português"),
        Language("ru", "Russian", "Русский"),
        Language("tr", "Turkish", "Türkçe"),
        Language("fa", "Persian", "فارسی"),
        Language("de", "German", "Deutsch"),
        Language("ja", "Japanese", "日本語"),
        Language("ko", "Korean", "한국어"),
        Language("it", "Italian", "Italiano"),
        Language("nl", "Dutch", "Nederlands"),
        Language("ta", "Tamil", "தமிழ்"),
        Language("th", "Thai", "ไทย"),
        Language("vi", "Vietnamese", "Tiếng Việt"),
        Language("tl", "Tagalog", "Tagalog"),
        Language("sw", "Swahili", "Kiswahili"),
        Language("so", "Somali", "Soomaali"),
        Language("ha", "Hausa", "Hausa"),
        Language("yo", "Yoruba", "Yorùbá"),
        Language("am", "Amharic", "አማርኛ"),
        Language("ps", "Pashto", "پښتو"),
        Language("uz", "Uzbek", "Oʻzbek"),
        Language("kk", "Kazakh", "Қазақ"),
        Language("az", "Azerbaijani", "Azərbaycan"),
        Language("tg", "Tajik", "Тоҷикӣ"),
        Language("tk", "Turkmen", "Türkmen"),
        Language("ku", "Kurdish", "Kurdî"),
        Language("sd", "Sindhi", "سنڌي"),
        Language("pa", "Punjabi", "ਪੰਜਾਬੀ"),
        Language("gu", "Gujarati", "ગુજરાતી"),
        Language("mr", "Marathi", "मराठी"),
        Language("te", "Telugu", "తెలుగు"),
        Language("kn", "Kannada", "ಕನ್ನಡ"),
        Language("ml", "Malayalam", "മലയാളം"),
        Language("si", "Sinhala", "සිංහල"),
        Language("ne", "Nepali", "नेपाली"),
        Language("my", "Burmese", "မြန်မာ"),
        Language("km", "Khmer", "ខ្មែរ"),
        Language("lo", "Lao", "ລາວ"),
        Language("jw", "Javanese", "Basa Jawa"),
        Language("su", "Sundanese", "Basa Sunda"),
        Language("he", "Hebrew", "עברית"),
        Language("el", "Greek", "Ελληνικά"),
        Language("pl", "Polish", "Polski"),
        Language("uk", "Ukrainian", "Українська"),
        Language("ro", "Romanian", "Română"),
        Language("cs", "Czech", "Čeština"),
        Language("sk", "Slovak", "Slovenčina"),
        Language("hu", "Hungarian", "Magyar"),
        Language("bg", "Bulgarian", "Български"),
        Language("sr", "Serbian", "Српски"),
        Language("hr", "Croatian", "Hrvatski"),
        Language("bs", "Bosnian", "Bosanski"),
        Language("sl", "Slovenian", "Slovenščina"),
        Language("mk", "Macedonian", "Македонски"),
        Language("sq", "Albanian", "Shqip"),
        Language("sv", "Swedish", "Svenska"),
        Language("no", "Norwegian", "Norsk"),
        Language("da", "Danish", "Dansk"),
        Language("fi", "Finnish", "Suomi"),
        Language("is", "Icelandic", "Íslenska"),
        Language("et", "Estonian", "Eesti"),
        Language("lv", "Latvian", "Latviešu"),
        Language("lt", "Lithuanian", "Lietuvių"),
        Language("ca", "Catalan", "Català"),
        Language("gl", "Galician", "Galego"),
        Language("eu", "Basque", "Euskara"),
        Language("cy", "Welsh", "Cymraeg"),
        Language("af", "Afrikaans", "Afrikaans"),
        Language("hy", "Armenian", "Հայերեն"),
        Language("ka", "Georgian", "ქართული"),
        Language("be", "Belarusian", "Беларуская"),
        Language("mn", "Mongolian", "Монгол"),
        Language("mg", "Malagasy", "Malagasy"),
        Language("mt", "Maltese", "Malti"),
        Language("ln", "Lingala", "Lingála"),
        Language("sn", "Shona", "chiShona"),
        Language("haw", "Hawaiian", "ʻŌlelo Hawaiʻi"),
        Language("mi", "Maori", "Māori"),
        Language("la", "Latin", "Latina"),
        Language("yi", "Yiddish", "ייִדיש"),
    )

    fun find(code: String?): Language? = all.firstOrNull { it.code == code }

    /** Whisper reports the detected language by name ("malay", "English"). */
    fun byName(name: String?): Language? =
        name?.trim()?.takeIf { it.isNotEmpty() }?.let { n -> all.firstOrNull { it.name.equals(n, true) || it.code.equals(n, true) } }

    /** The phone's own language, or English. */
    fun phone(): Language {
        val code = when (val c = Locale.getDefault().language) {
            "iw" -> "he"
            "in" -> "id"
            "ji" -> "yi"
            "fil" -> "tl"
            "nb", "nn" -> "no"
            else -> c
        }
        return find(code) ?: find("en")!!
    }
}
