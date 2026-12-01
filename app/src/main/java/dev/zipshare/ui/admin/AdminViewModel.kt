package dev.zipshare.ui.admin

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.zipshare.data.ProfileRepository
import dev.zipshare.data.model.Profile
import dev.zipshare.data.net.ApiStats
import dev.zipshare.data.net.CreateInviteBody
import dev.zipshare.data.net.RequerySizeBody
import dev.zipshare.data.net.ThumbnailsBody
import dev.zipshare.data.net.ZInvite
import dev.zipshare.data.net.ZeroFile
import dev.zipshare.data.net.ZiplineApi
import dev.zipshare.data.net.ZiplineClients
import dev.zipshare.data.net.unwrap
import dev.zipshare.ui.callActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/** One editable row in the generic server-settings form. */
data class SettingEntry(
    val key: String,
    val group: String,
    /** Key with the group prefix stripped and split into words: "Delete on max views". */
    val label: String,
    val kind: SettingKind,
    val original: String,
    val current: String,
    val tampered: Boolean,
) {
    val dirty: Boolean get() = original != current
}

/** Acronyms that look wrong under a plain capitalise. */
private val GROUP_NAMES = mapOf(
    "http" to "HTTP",
    "oauth" to "OAuth",
    "mfa" to "MFA",
    "ssl" to "SSL",
    "urls" to "URLs",
)

/** Null on the server until set, so the value itself does not tell that it is a number. */
private val NULLABLE_NUMBERS = setOf("ratelimitWindow")

/**
 * Unset is null on the server, and most of these refuse an empty text. Every other text must not
 * be null, so the two have to be told apart by name.
 */
private val NULLABLE_TEXTS = setOf(
    "coreDefaultDomain", "filesDisabledTypesDefault", "filesDefaultExpiration", "filesMaxExpiration",
    "websiteTitleLogo", "websiteLoginBackground", "websiteDefaultAvatar", "websiteTos",
    "oauthDiscordClientId", "oauthDiscordClientSecret", "oauthDiscordRedirectUri",
    "oauthGoogleClientId", "oauthGoogleClientSecret", "oauthGoogleRedirectUri",
    "oauthGithubClientId", "oauthGithubClientSecret", "oauthGithubRedirectUri",
    "oauthOidcClientId", "oauthOidcClientSecret", "oauthOidcAuthorizeUrl", "oauthOidcTokenUrl",
    "oauthOidcUserinfoUrl", "oauthOidcEndSessionUrl", "oauthOidcRedirectUri",
    "mfaPasskeysRpID", "mfaPasskeysOrigin", "httpWebhookOnUpload", "httpWebhookOnShorten",
    "discordWebhookUrl", "discordUsername", "discordAvatarUrl",
    "discordOnUploadWebhookUrl", "discordOnUploadUsername", "discordOnUploadAvatarUrl", "discordOnUploadContent",
    "discordOnShortenWebhookUrl", "discordOnShortenUsername", "discordOnShortenAvatarUrl", "discordOnShortenContent",
)

internal fun SettingEntry.toJson(): JsonElement = when (kind) {
    SettingKind.BOOLEAN -> JsonPrimitive(current.toBooleanStrictOrNull() ?: false)
    SettingKind.NUMBER -> JsonPrimitive(current.toDoubleOrNull())
    SettingKind.TEXT -> if (current.isBlank() && key in NULLABLE_TEXTS) JsonNull else JsonPrimitive(current)
}

fun groupTitle(group: String): String =
    GROUP_NAMES[group] ?: group.replaceFirstChar { it.uppercase() }

/**
 * "featuresDeleteOnMaxViews" in group "features" becomes "Delete on max views" - repeating the
 * group name on every row inside it just makes the list harder to scan.
 */
fun settingLabel(key: String, group: String): String {
    val remainder = key.removePrefix(group)
    if (remainder.isEmpty()) return key
    val words = Regex("(?<=[a-z0-9])(?=[A-Z])").split(remainder)
    return words.joinToString(" ") { it.lowercase() }.replaceFirstChar { it.uppercase() }
}

enum class SettingKind { BOOLEAN, NUMBER, TEXT }

data class AdminState(
    val profiles: List<Profile> = emptyList(),
    val active: Profile? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val stats: ApiStats? = null,
    val allTime: Boolean = false,
    val invites: List<ZInvite> = emptyList(),
    val zeroFiles: List<ZeroFile> = emptyList(),
    val settings: List<SettingEntry> = emptyList(),
    val tampered: List<String> = emptyList(),
    val saving: Boolean = false,
)

@HiltViewModel
class AdminViewModel @Inject constructor(
    private val profiles: ProfileRepository,
    private val clients: ZiplineClients,
) : ViewModel() {

    private val _state = MutableStateFlow(AdminState())
    val state: StateFlow<AdminState> = _state

    init {
        viewModelScope.launch {
            profiles.profiles.collect { _state.value = _state.value.copy(profiles = it) }
        }
        viewModelScope.launch {
            profiles.active.collect {
                if (it?.serverKey == _state.value.active?.serverKey) {
                    _state.value = _state.value.copy(active = it)
                    return@collect
                }
                // Keeping the old server's settings would let Save send them to the new one.
                _state.value = AdminState(
                    profiles = _state.value.profiles,
                    active = it,
                    allTime = _state.value.allTime,
                )
            }
        }
    }

    fun selectProfile(id: String) = profiles.setActive(id)

    fun clearError() {
        _state.value = _state.value.copy(error = null)
    }

    fun clearNotice() {
        _state.value = _state.value.copy(notice = null)
    }

    // ---------- metrics ----------

    /** A newer choice cancels the older, or its slower answer would win. */
    private var statsJob: Job? = null

    fun loadStats(allTime: Boolean = _state.value.allTime) {
        statsJob?.cancel()
        statsJob = call { api ->
            val stats = api.instanceStats(allTime).unwrap()
            _state.value = _state.value.copy(stats = stats, allTime = allTime)
        }
    }

    // ---------- invites ----------

    fun loadInvites() = call { api ->
        val invites = api.invites().unwrap()
        _state.value = _state.value.copy(invites = invites)
    }

    fun createInvite(expiresAt: String?, maxUses: Int?) = call { api ->
        api.createInvite(CreateInviteBody(expiresAt = expiresAt, maxUses = maxUses)).unwrap()
        _state.value = _state.value.copy(
            invites = api.invites().unwrap(),
            notice = "Invite created.",
        )
    }

    fun deleteInvite(invite: ZInvite) = call { api ->
        api.deleteInvite(invite.id).unwrap()
        _state.value = _state.value.copy(
            invites = _state.value.invites.filterNot { it.id == invite.id },
            notice = "Invite deleted.",
        )
    }

    // ---------- server actions ----------

    fun loadZeroFiles() = call { api ->
        val zeros = api.zeroFiles().unwrap().files
        _state.value = _state.value.copy(zeroFiles = zeros)
    }

    fun clearTemp() = call { api ->
        val status = api.clearTemp().unwrap().status
        _state.value = _state.value.copy(notice = status ?: "Temporary files cleared.")
    }

    fun clearZeros() = call { api ->
        val status = api.clearZeros().unwrap().status
        _state.value = _state.value.copy(
            notice = status ?: "Zero-byte files cleared.",
            zeroFiles = emptyList(),
        )
    }

    fun requerySize(forceDelete: Boolean, forceUpdate: Boolean) = call { api ->
        val status = api.requerySize(RequerySizeBody(forceDelete, forceUpdate)).unwrap().status
        _state.value = _state.value.copy(notice = status ?: "Size re-query started.")
    }

    fun generateThumbnails(rerun: Boolean) = call { api ->
        val status = api.generateThumbnails(ThumbnailsBody(rerun)).unwrap().status
        _state.value = _state.value.copy(notice = status ?: "Thumbnail generation started.")
    }

    // ---------- server settings ----------

    fun loadServerSettings() = call { api ->
        val response = api.serverSettings().unwrap()
        _state.value = _state.value.copy(
            settings = response.settings.toEntries(response.tampered),
            tampered = response.tampered,
        )
    }

    fun editSetting(key: String, value: String) {
        _state.value = _state.value.copy(
            settings = _state.value.settings.map {
                if (it.key == key) it.copy(current = value) else it
            },
        )
    }

    fun resetSettings() {
        _state.value = _state.value.copy(
            settings = _state.value.settings.map { it.copy(current = it.original) },
        )
    }

    /** PATCHes only the fields the user actually changed. */
    fun saveServerSettings() {
        val dirty = _state.value.settings.filter { it.dirty }
        if (dirty.isEmpty()) {
            _state.value = _state.value.copy(notice = "Nothing to save.")
            return
        }
        _state.value = _state.value.copy(saving = true)
        call { api ->
            val body = JsonObject(dirty.associate { it.key to it.toJson() })
            val response = api.patchServerSettings(body).unwrap()
            _state.value = _state.value.copy(
                settings = response.settings.toEntries(response.tampered),
                tampered = response.tampered,
                saving = false,
                notice = "Saved ${dirty.size} setting(s).",
            )
        }
    }

    private fun JsonObject.toEntries(tampered: List<String>): List<SettingEntry> =
        entries.mapNotNull { (key, element) ->
            val primitive = runCatching { element.jsonPrimitive }.getOrNull() ?: return@mapNotNull null
            val kind = when {
                key in NULLABLE_NUMBERS -> SettingKind.NUMBER
                primitive.booleanOrNull != null -> SettingKind.BOOLEAN
                !primitive.isString && primitive.doubleOrNull != null -> SettingKind.NUMBER
                else -> SettingKind.TEXT
            }
            val text = if (primitive is JsonNull) "" else primitive.content
            val group = key.takeWhile { it.isLowerCase() }.ifEmpty { "other" }
            SettingEntry(
                key = key,
                group = group,
                label = settingLabel(key, group),
                kind = kind,
                original = text,
                current = text,
                tampered = key in tampered,
            )
        }.sortedWith(compareBy({ it.group }, { it.key }))

    /** Calls overlap; the first to finish must not end the loading state of the rest. */
    private var running = 0

    private fun call(block: suspend (ZiplineApi) -> Unit): Job {
        running++
        return _state.callActive(
            viewModelScope,
            profiles,
            clients,
            { l, e -> copy(loading = l || running > 1, error = e, saving = saving && (l || running > 1)) },
        ) { api, _ -> block(api) }.apply { invokeOnCompletion { running-- } }
    }
}
