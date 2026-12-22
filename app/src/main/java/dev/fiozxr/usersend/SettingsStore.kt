package dev.fiozxr.usersend

import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemeMode { SYSTEM, LIGHT, DARK }

enum class ColorMode { SYSTEM, OLED, USERSEND }

/** All user-facing preferences, persisted in SharedPreferences. */
data class AppSettings(
    val alias: String = defaultAlias(),
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val colorMode: ColorMode = ColorMode.SYSTEM,
    /** "system" or "en". */
    val language: String = "system",
    val animations: Boolean = true,
    /** Automatically accept uploads from any paired browser. */
    val quickSave: Boolean = true,
    /** Automatically accept uploads from devices marked as favourites. */
    val quickSaveFavourites: Boolean = false,
    /** Require the highlighted pairing number before a browser gets access. */
    val requirePin: Boolean = true,
    val saveMediaToGallery: Boolean = true,
    /** Finish browser uploads silently (no "Upload received" notification). */
    val autoFinish: Boolean = false,
    val saveToHistory: Boolean = true,
    val advanced: Boolean = false,
    val port: Int = DEFAULT_PORT,
    /** Normalised http URLs of favourite nearby devices (Send tab). */
    val favourites: Set<String> = emptySet(),
    /** "single" or "multiple" recipient mode in the Send tab. */
    val sendMode: String = "single",
) {
    companion object {
        fun defaultAlias(): String = Build.MODEL?.trim().orEmpty().ifEmpty { "Android" }
    }
}

/** Random friendly device names, e.g. "Brave Mango". */
object AliasGenerator {
    fun random(): String = ADJECTIVES.random() + " " + FRUITS.random()

    private val ADJECTIVES = listOf(
        "Brave", "Calm", "Clever", "Cosmic", "Daring", "Eager", "Fancy", "Gentle",
        "Happy", "Jolly", "Kind", "Lively", "Lucky", "Mellow", "Noble", "Quick",
        "Quiet", "Rapid", "Silent", "Swift", "Witty", "Zesty",
    )
    private val FRUITS = listOf(
        "Apple", "Banana", "Berry", "Cherry", "Coconut", "Fig", "Grape", "Guava",
        "Kiwi", "Lemon", "Lime", "Lychee", "Mango", "Melon", "Orange", "Papaya",
        "Peach", "Pear", "Plum", "Pomelo",
    )
}

/**
 * SharedPreferences-backed settings store. A single instance lives in
 * [UsersendApplication] and is observed by the UI and [dev.fiozxr.usersend.service.ShareService].
 */
class SettingsStore(context: Context) {

    private val prefs = context.getSharedPreferences("usersend_settings", Context.MODE_PRIVATE)

    /** Stable random device fingerprint shared over NSD and app-to-app transfers. */
    val deviceId: String = prefs.getString(KEY_DEVICE_ID, null)?.takeIf { it.length >= 8 }
        ?: newDeviceId().also { prefs.edit().putString(KEY_DEVICE_ID, it).apply() }

    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state.asStateFlow()

    val current: AppSettings get() = _state.value

    fun update(transform: (AppSettings) -> AppSettings) {
        val updated = transform(_state.value)
        _state.value = updated
        persist(updated)
    }

    fun setAlias(alias: String) = update { it.copy(alias = alias.trim().ifEmpty { it.alias }) }

    fun setThemeMode(mode: ThemeMode) = update { it.copy(themeMode = mode) }

    fun setColorMode(mode: ColorMode) = update { it.copy(colorMode = mode) }

    fun setLanguage(language: String) = update { it.copy(language = language) }

    fun setAnimations(enabled: Boolean) = update { it.copy(animations = enabled) }

    fun setQuickSave(enabled: Boolean) = update {
        if (enabled) it.copy(quickSave = true, quickSaveFavourites = false) else it.copy(quickSave = false)
    }

    fun setQuickSaveFavourites(enabled: Boolean) = update {
        if (enabled) it.copy(quickSaveFavourites = true, quickSave = false)
        else it.copy(quickSaveFavourites = false)
    }

    fun setRequirePin(enabled: Boolean) = update { it.copy(requirePin = enabled) }

    fun setSaveMediaToGallery(enabled: Boolean) = update { it.copy(saveMediaToGallery = enabled) }

    fun setAutoFinish(enabled: Boolean) = update { it.copy(autoFinish = enabled) }

    fun setSaveToHistory(enabled: Boolean) = update { it.copy(saveToHistory = enabled) }

    fun setAdvanced(enabled: Boolean) = update { it.copy(advanced = enabled) }

    fun setPort(port: Int) = update { it.copy(port = port.coerceIn(1024, 65535)) }

    fun addFavourite(url: String) = update { it.copy(favourites = it.favourites + url) }

    fun removeFavourite(url: String) = update { it.copy(favourites = it.favourites - url) }

    fun setSendMode(mode: String) = update {
        it.copy(sendMode = if (mode == "multiple") "multiple" else "single")
    }

    private fun load(): AppSettings {
        val defaults = AppSettings()
        return AppSettings(
            alias = prefs.getString(KEY_ALIAS, null)?.takeIf { it.isNotBlank() } ?: defaults.alias,
            themeMode = enumOr(prefs.getString(KEY_THEME, null), ThemeMode.SYSTEM),
            colorMode = enumOr(prefs.getString(KEY_COLOR, null), ColorMode.SYSTEM),
            language = prefs.getString(KEY_LANGUAGE, null) ?: defaults.language,
            animations = prefs.getBoolean(KEY_ANIMATIONS, defaults.animations),
            quickSave = prefs.getBoolean(KEY_QUICK_SAVE, defaults.quickSave),
            quickSaveFavourites = prefs.getBoolean(KEY_QUICK_SAVE_FAV, defaults.quickSaveFavourites),
            requirePin = prefs.getBoolean(KEY_REQUIRE_PIN, defaults.requirePin),
            saveMediaToGallery = prefs.getBoolean(KEY_SAVE_GALLERY, defaults.saveMediaToGallery),
            autoFinish = prefs.getBoolean(KEY_AUTO_FINISH, defaults.autoFinish),
            saveToHistory = prefs.getBoolean(KEY_SAVE_HISTORY, defaults.saveToHistory),
            advanced = prefs.getBoolean(KEY_ADVANCED, defaults.advanced),
            port = prefs.getInt(KEY_PORT, defaults.port).let { if (it in 1024..65535) it else defaults.port },
            favourites = prefs.getStringSet(KEY_FAVOURITES, null)?.toSet() ?: defaults.favourites,
            sendMode = prefs.getString(KEY_SEND_MODE, null) ?: defaults.sendMode,
        )
    }

    private fun persist(s: AppSettings) {
        prefs.edit()
            .putString(KEY_ALIAS, s.alias)
            .putString(KEY_THEME, s.themeMode.name)
            .putString(KEY_COLOR, s.colorMode.name)
            .putString(KEY_LANGUAGE, s.language)
            .putBoolean(KEY_ANIMATIONS, s.animations)
            .putBoolean(KEY_QUICK_SAVE, s.quickSave)
            .putBoolean(KEY_QUICK_SAVE_FAV, s.quickSaveFavourites)
            .putBoolean(KEY_REQUIRE_PIN, s.requirePin)
            .putBoolean(KEY_SAVE_GALLERY, s.saveMediaToGallery)
            .putBoolean(KEY_AUTO_FINISH, s.autoFinish)
            .putBoolean(KEY_SAVE_HISTORY, s.saveToHistory)
            .putBoolean(KEY_ADVANCED, s.advanced)
            .putInt(KEY_PORT, s.port)
            .putStringSet(KEY_FAVOURITES, s.favourites)
            .putString(KEY_SEND_MODE, s.sendMode)
            .apply()
    }

    private inline fun <reified T : Enum<T>> enumOr(name: String?, fallback: T): T =
        runCatching { enumValueOf<T>(name ?: "") }.getOrDefault(fallback)

    private fun newDeviceId(): String {
        val bytes = ByteArray(8)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_ALIAS = "alias"
        const val KEY_THEME = "theme_mode"
        const val KEY_COLOR = "color_mode"
        const val KEY_LANGUAGE = "language"
        const val KEY_ANIMATIONS = "animations"
        const val KEY_QUICK_SAVE = "quick_save"
        const val KEY_QUICK_SAVE_FAV = "quick_save_favourites"
        const val KEY_REQUIRE_PIN = "require_pin"
        const val KEY_SAVE_GALLERY = "save_media_to_gallery"
        const val KEY_AUTO_FINISH = "auto_finish"
        const val KEY_SAVE_HISTORY = "save_to_history"
        const val KEY_ADVANCED = "advanced"
        const val KEY_PORT = "port"
        const val KEY_FAVOURITES = "favourites"
        const val KEY_SEND_MODE = "send_mode"
    }
}
