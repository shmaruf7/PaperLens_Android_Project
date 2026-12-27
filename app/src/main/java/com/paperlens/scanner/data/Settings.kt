package com.paperlens.scanner.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

enum class OcrLanguage(val label: String, val tessCode: String?) {
    BANGLA_ENGLISH("Bangla + English", "ben+eng"),
    ENGLISH("English (fastest)", null),
    BANGLA("Bangla only", "ben"),
}

enum class PageSize(val label: String) { FIT("Fit to image"), A4("A4"), LETTER("Letter"), LEGAL("Legal") }

enum class Compression(val label: String, val maxSide: Int, val quality: Int) {
    NONE("Best quality", 3500, 90),
    LOW("Low compression", 2400, 78),
    HIGH("High compression", 1500, 60),
}

data class AppSettings(
    val geminiKey: String = "",
    val geminiModel: String = "gemini-flash-latest",
    val ocrLanguage: OcrLanguage = OcrLanguage.BANGLA_ENGLISH,
    val autoOcr: Boolean = true,
    val aiSeesImages: Boolean = true,
    val pageSize: PageSize = PageSize.FIT,
    val compression: Compression = Compression.LOW,
    val voiceLanguage: String = "en-US",
    val galleryAlbum: String = "PaperLens",
    val darkTheme: Boolean? = null, // null = follow system
    val homeGrid: Boolean = false, // files on the home screen as pictures instead of a list
)

/** Simple settings store backed by SharedPreferences (private to this app). */
class SettingsRepo(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state.asStateFlow()
    val current: AppSettings get() = _state.value

    private fun load(): AppSettings = AppSettings(
        geminiKey = prefs.getString("geminiKey", "") ?: "",
        geminiModel = prefs.getString("geminiModel", "gemini-flash-latest") ?: "gemini-flash-latest",
        ocrLanguage = enumOr(prefs.getString("ocrLanguage", null), OcrLanguage.BANGLA_ENGLISH),
        autoOcr = prefs.getBoolean("autoOcr", true),
        aiSeesImages = prefs.getBoolean("aiSeesImages", true),
        pageSize = enumOr(prefs.getString("pageSize", null), PageSize.FIT),
        compression = enumOr(prefs.getString("compression", null), Compression.LOW),
        voiceLanguage = prefs.getString("voiceLanguage", "en-US") ?: "en-US",
        galleryAlbum = prefs.getString("galleryAlbum", "PaperLens") ?: "PaperLens",
        darkTheme = when (prefs.getString("darkTheme", "system")) { "dark" -> true; "light" -> false; else -> null },
        homeGrid = prefs.getBoolean("homeGrid", false),
    )

    /** When the person last changed a setting; 0 if never. */
    val changedAt: Long get() = prefs.getLong("changedAt", 0)

    /** All settings for the backup. */
    fun export(): JSONObject = JSONObject().apply { prefs.all.forEach { (k, v) -> if (k != "changedAt") put(k, v) } }

    /** Takes over settings from a backup. Unknown or damaged values fall back to the defaults in [load]. */
    fun import(from: JSONObject, time: Long) {
        val e = prefs.edit()
        from.keys().forEach { k -> when (val v = from.get(k)) { is String -> e.putString(k, v); is Boolean -> e.putBoolean(k, v) } }
        e.putLong("changedAt", time).apply()
        _state.value = load()
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        val s = transform(_state.value)
        if (s == _state.value) return
        prefs.edit()
            .putLong("changedAt", System.currentTimeMillis())
            .putString("geminiKey", s.geminiKey.trim())
            .putString("geminiModel", s.geminiModel.trim().ifEmpty { "gemini-flash-latest" })
            .putString("ocrLanguage", s.ocrLanguage.name)
            .putBoolean("autoOcr", s.autoOcr)
            .putBoolean("aiSeesImages", s.aiSeesImages)
            .putString("pageSize", s.pageSize.name)
            .putString("compression", s.compression.name)
            .putString("voiceLanguage", s.voiceLanguage)
            .putString("galleryAlbum", s.galleryAlbum.trim().ifEmpty { "PaperLens" })
            .putString("darkTheme", when (s.darkTheme) { true -> "dark"; false -> "light"; null -> "system" })
            .putBoolean("homeGrid", s.homeGrid)
            .apply()
        _state.value = s
    }

    private inline fun <reified T : Enum<T>> enumOr(name: String?, default: T): T =
        runCatching { enumValueOf<T>(name ?: "") }.getOrDefault(default)
}
