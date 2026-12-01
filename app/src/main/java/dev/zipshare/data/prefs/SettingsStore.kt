package dev.zipshare.data.prefs

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.zipshare.data.model.LinkFormat
import dev.zipshare.data.model.UploadOptions
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private val K_JSON = stringPreferencesKey("settings_json")

private val Context.settingsDataStore by preferencesDataStore(
    name = "zipshare_settings",
    // Present but unreadable, which [decodeSettings] answers with the lock on.
    corruptionHandler = ReplaceFileCorruptionHandler { preferencesOf(K_JSON to "") },
)

/** coerceInputValues: a value only a newer version knows falls back to its default. */
internal val settingsJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true }

/** Settings that cannot be read must not switch the app lock off. */
internal fun decodeSettings(text: String): AppSettings =
    runCatching { settingsJson.decodeFromString(AppSettings.serializer(), text) }
        .getOrElse { AppSettings(appLockEnabled = true) }
        .sanitised()

/**
 * [file] as it is applied over [current]. Exports never carry the default password, so one in the
 * file was planted; and a file must not switch off a lock that protects this device.
 */
internal fun mergeImported(
    current: AppSettings,
    file: AppSettings,
    servers: Set<String> = emptySet(),
): AppSettings = file.copy(
    defaultOptions = file.defaultOptions.copy(password = current.defaultOptions.password),
    appLockEnabled = current.appLockEnabled || file.appLockEnabled,
    lockTimeoutSeconds = if (current.appLockEnabled) current.lockTimeoutSeconds else file.lockTimeoutSeconds,
    // The server's id is local to the device that wrote the file.
    defaultFolderServer = file.defaultFolderServer?.takeIf { it in servers },
)

private val exportJson = Json(settingsJson) { prettyPrint = true }
private val importJson = Json(settingsJson) { isLenient = true }

/** An export can be shared anywhere, so the default password stays out of it. */
internal fun exportedSettings(settings: AppSettings): String = exportJson.encodeToString(
    AppSettings.serializer(),
    settings.copy(defaultOptions = settings.defaultOptions.copy(password = null)),
)

/** Lenient: fields of another version are skipped. Throws when it is no settings file at all. */
internal fun parseSettings(text: String): AppSettings =
    importJson.decodeFromString(AppSettings.serializer(), text)

private val THEMES = setOf("system", "light", "dark")
private val COMPRESSION_FORMATS = setOf("webp", "jpeg")

/** Serializable so the whole thing can be exported from Settings in one call. */
@Serializable
data class AppSettings(
    val appLockEnabled: Boolean = false,
    val lockTimeoutSeconds: Int = 60,
    val dynamicColor: Boolean = true,
    val themeMode: String = "system", // system | light | dark
    val partialThresholdMiB: Int = 95,
    val chunkSizeMiB: Int = 16,
    // --- on-device image compression ---
    /** Off by default: it is lossy, and silently degrading someone's photos is not a default. */
    val deviceCompression: Boolean = false,
    /** [dev.zipshare.upload.ImageCompressor.WEBP] or `JPEG`. */
    val deviceCompressionFormat: String = "webp",
    val deviceCompressionQuality: Int = 85,
    val defaultOptions: UploadOptions = UploadOptions.DEFAULT,
    /** The server the default folder belongs to; null in settings saved before 1.4.18. */
    val defaultFolderServer: String? = null,
    /** Upload straight away with the saved defaults instead of showing the options sheet. */
    val skipUploadSheet: Boolean = false,
    /** What every "Copy link" button puts on the clipboard. */
    val linkFormat: LinkFormat = LinkFormat.PLAIN,
    // --- notifications ---
    /** Detail in the ongoing upload notification. Android requires *a* notification either way. */
    val notifyProgress: Boolean = true,
    val notifyComplete: Boolean = true,
    val notifyFailed: Boolean = true,
    // --- dashboard ---
    /** How many recent uploads to pull from /api/user/recent. Server clamps to 1..100. */
    val recentCount: Int = 10,
    val showRecents: Boolean = true,
    val showStats: Boolean = true,
    val showTypes: Boolean = true,
    val showLocalHistory: Boolean = true,
) {
    val partialThresholdBytes: Long get() = partialThresholdMiB.toLong() * 1024 * 1024
    val chunkSizeBytes: Long get() = chunkSizeMiB.toLong() * 1024 * 1024

    /** The defaults for an upload to [server]: another server's folder id means nothing there. */
    fun defaultsFor(server: String): UploadOptions =
        if (defaultFolderServer == null || defaultFolderServer == server) defaultOptions
        else defaultOptions.copy(folderId = null)

    /** [server] is the one whose folders were on offer. */
    fun withDefaults(options: UploadOptions, server: String?) = copy(
        defaultOptions = options,
        defaultFolderServer = when (options.folderId) {
            null -> null
            defaultOptions.folderId -> defaultFolderServer
            else -> server
        },
    )

    /** After [server] answered that [folderId] does not exist. Any other default folder stays. */
    fun withoutFolder(server: String, folderId: String?): AppSettings =
        if (folderId == null || defaultsFor(server).folderId != folderId) this
        else withDefaults(defaultOptions.copy(folderId = null), null)

    /**
     * Every bound in one place, applied on every write and every read.
     *
     * An imported file is user-editable text, so a hand-tweaked chunk size or a negative timeout
     * must not get in just because it arrived as JSON rather than through the UI - and the UI and
     * the importer cannot be allowed to disagree about what the limits are.
     */
    fun sanitised() = copy(
        lockTimeoutSeconds = lockTimeoutSeconds.coerceIn(0, 3600),
        themeMode = if (themeMode in THEMES) themeMode else "system",
        partialThresholdMiB = partialThresholdMiB.coerceIn(1, 4096),
        chunkSizeMiB = chunkSizeMiB.coerceIn(1, 512),
        deviceCompressionFormat = if (deviceCompressionFormat in COMPRESSION_FORMATS) {
            deviceCompressionFormat
        } else {
            "webp"
        },
        // 0 would upload an unreadable smear, 100 is larger than the original for no gain.
        deviceCompressionQuality = deviceCompressionQuality.coerceIn(30, 100),
        recentCount = recentCount.coerceIn(1, 100),
        // A fixed name saved as a DEFAULT would silently override the name format on every upload
        // (x-zipline-filename beats x-zipline-format server-side). Stripping on read also heals
        // installs that already persisted one.
        // Bad numbers would make the server refuse every upload; null means "not set".
        defaultOptions = defaultOptions.copy(
            filename = null,
            maxViews = defaultOptions.maxViews?.takeIf { it > 0 },
            compressionPercent = defaultOptions.compressionPercent?.coerceIn(0, 100),
            autoPercentJpg = defaultOptions.autoPercentJpg?.coerceIn(0, 100),
            autoPercentPng = defaultOptions.autoPercentPng?.coerceIn(0, 100),
        ),
    )
}

@Singleton
class SettingsStore @Inject constructor(@ApplicationContext private val context: Context) {

    val settings: Flow<AppSettings> = context.settingsDataStore.data.map { it.read() }

    suspend fun current(): AppSettings = settings.first()

    /**
     * The only write path. Read-modify-write inside a single [edit] so two rapid toggles cannot
     * lose one, and [AppSettings.sanitised] is the one place any bound is enforced.
     */
    suspend fun update(block: (AppSettings) -> AppSettings) {
        context.settingsDataStore.edit { prefs ->
            prefs[K_JSON] = settingsJson.encodeToString(
                AppSettings.serializer(),
                block(prefs.read()).sanitised(),
            )
        }
    }

    /**
     * E4001 (folder not found): drop the folder from the saved defaults, otherwise every later
     * upload keeps aiming at a folder the server deleted.
     */
    suspend fun clearDefaultUploadFolder(server: String, folderId: String?) =
        update { it.withoutFolder(server, folderId) }

    private fun Preferences.read(): AppSettings =
        this[K_JSON]?.let(::decodeSettings) ?: legacy()

    /**
     * Reads the 1.0 layout, which stored one preference key per setting. Installs upgrading from
     * 1.0 would otherwise silently reset - including app lock, which must never quietly turn
     * itself off. Keys are matched by name rather than by typed [Preferences.Key] so this stays a
     * single block that can be deleted once no 1.0 installs remain.
     */
    private fun Preferences.legacy(): AppSettings {
        val old = asMap().mapKeys { it.key.name }
        if (old.isEmpty()) return AppSettings()
        fun flag(name: String, fallback: Boolean) = old[name] as? Boolean ?: fallback
        fun int(name: String, fallback: Int) = old[name] as? Int ?: fallback
        return AppSettings(
            appLockEnabled = flag("app_lock", false),
            lockTimeoutSeconds = int("lock_timeout", 60),
            dynamicColor = flag("dynamic_color", true),
            themeMode = old["theme_mode"] as? String ?: "system",
            partialThresholdMiB = int("partial_threshold_mib", 95),
            chunkSizeMiB = int("chunk_size_mib", 16),
            defaultOptions = (old["default_upload_options"] as? String)
                ?.let { runCatching { settingsJson.decodeFromString(UploadOptions.serializer(), it) }.getOrNull() }
                ?: UploadOptions.DEFAULT,
            skipUploadSheet = flag("skip_upload_sheet", false),
            linkFormat = (old["link_format"] as? String)
                ?.let { name -> LinkFormat.entries.firstOrNull { it.name == name } }
                ?: LinkFormat.PLAIN,
            notifyProgress = flag("notify_progress", true),
            notifyComplete = flag("notify_complete", true),
            notifyFailed = flag("notify_failed", true),
            recentCount = int("recent_count", 10),
            showRecents = flag("home_show_recents", true),
            showStats = flag("home_show_stats", true),
            showTypes = flag("home_show_types", true),
            showLocalHistory = flag("home_show_local", true),
        ).sanitised()
    }}
