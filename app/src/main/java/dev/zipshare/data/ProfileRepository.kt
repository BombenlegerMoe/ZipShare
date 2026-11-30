package dev.zipshare.data

import dev.zipshare.data.model.Profile
import dev.zipshare.data.net.ZiplineClients
import dev.zipshare.data.prefs.SecureStore
import dev.zipshare.data.prefs.isPermanentLoss
import dev.zipshare.log.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Profiles (including tokens) live only in [SecureStore]. Nothing here is logged.
 *
 * Nothing touches disk in the constructor. Opening the secure store pulls in the Keystore (and,
 * once, the migration off the old encrypted prefs), which costs hundreds of milliseconds on first
 * use - and Hilt builds this singleton on the main thread during first composition, so doing it
 * here used to block the first frame (StrictMode DiskReadViolation, ~1s on an emulator). The
 * initial read now happens on an IO coroutine and callers that need certainty use [awaitReady].
 */
@Singleton
class ProfileRepository @Inject constructor(
    private val secure: SecureStore,
    private val clients: ZiplineClients,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // One write at a time, in the order they were made. On the plain IO pool two quick changes
    // (an import adds servers one by one) could land out of order, and the older list would win.
    private val writes = Dispatchers.IO.limitedParallelism(1)

    private val _profiles = MutableStateFlow<List<Profile>>(emptyList())
    val profiles: StateFlow<List<Profile>> = _profiles

    private val _activeId = MutableStateFlow<String?>(null)
    val activeId: StateFlow<String?> = _activeId

    private val _ready = MutableStateFlow(false)

    /** True once the first read off disk has completed. */
    val ready: StateFlow<Boolean> = _ready

    val active: Flow<Profile?> = combine(_profiles, _activeId) { list, id ->
        list.firstOrNull { it.id == id } ?: list.firstOrNull()
    }

    init {
        scope.launch {
            val stored = load()
            val storedActive = runCatching { secure.getString(KEY_ACTIVE) }.getOrNull()
            _profiles.update { session -> mergeLoaded(stored, session) }
            _activeId.compareAndSet(null, storedActive)
            _ready.value = true
            // Changes made while the read was still failing were held back; save them now.
            if (_profiles.value != stored) persist()
        }
    }

    /**
     * Suspends until profiles have been read from disk. Call this from any background entry point
     * (worker, share target) before using the synchronous accessors, or it may see an empty list.
     */
    suspend fun awaitReady() {
        if (_ready.value) return
        _ready.first { it }
    }

    fun activeNow(): Profile? =
        _profiles.value.firstOrNull { it.id == _activeId.value } ?: _profiles.value.firstOrNull()

    fun byId(id: String): Profile? = _profiles.value.firstOrNull { it.id == id }

    fun upsert(profile: Profile) {
        var existed = false
        // Atomic: the worker and the UI can both change the list at the same moment.
        _profiles.update { list ->
            existed = list.any { it.id == profile.id }
            if (existed) list.map { if (it.id == profile.id) profile else it } else list + profile
        }
        // Label only - the profile carries the token, which must never reach the log.
        AppLog.log("profile", "${if (existed) "updated" else "added"} '${profile.label}'")
        clients.invalidate(profile.id)
        if (_activeId.value == null) setActive(profile.id)
        persist()
    }

    fun delete(id: String) {
        AppLog.log("profile", "deleted '${_profiles.value.firstOrNull { it.id == id }?.label}'")
        val next = _profiles.updateAndGet { list -> list.filterNot { it.id == id } }
        clients.invalidate(id)
        if (_activeId.value == id) setActive(next.firstOrNull()?.id)
        persist()
    }

    fun setActive(id: String?) {
        AppLog.log("profile", "active -> '${_profiles.value.firstOrNull { it.id == id }?.label}'")
        _activeId.value = id
        // Encrypting the write is cheap once warm, but keep it off the caller's thread regardless.
        scope.launch(writes) {
            secure.putString(KEY_ACTIVE, id)
        }
    }

    /** E2001: the token is dead - flag the profile so the UI can prompt for a new one. */
    fun markUnauthenticated(id: String) {
        byId(id)?.let { upsert(it.copy(authenticated = false)) }
    }

    /**
     * Retries until the Keystore answers: an empty list here would look like "no servers" and the
     * next save would replace them. Only data that is gone for good counts as empty.
     */
    private suspend fun load(): List<Profile> {
        var wait = 500L
        while (true) {
            val e = try {
                return secure.getString(KEY_PROFILES)
                    ?.let { json.decodeFromString(ListSerializer(Profile.serializer()), it) }
                    .orEmpty()
            } catch (e: Exception) {
                e
            }
            // Class only - a decode error quotes its input, which holds the tokens.
            AppLog.log("profile", "could not read saved servers: ${e.javaClass.simpleName}")
            if (isPermanentLoss(e)) {
                secure.flagReset()
                return emptyList()
            }
            delay(wait)
            wait = (wait * 2).coerceAtMost(30_000L)
        }
    }

    /** Held back until the stored list is known, so a write can never replace an unread one. */
    private fun persist() {
        if (!_ready.value) return
        scope.launch(writes) {
            val list = _profiles.value
            secure.putString(KEY_PROFILES, json.encodeToString(ListSerializer(Profile.serializer()), list))
        }
    }

    private companion object {
        const val KEY_PROFILES = "profiles_v1"
        const val KEY_ACTIVE = "active_profile"
    }
}

/** What was saved, plus what was added before the save could be read; the newer copy wins. */
internal fun mergeLoaded(stored: List<Profile>, session: List<Profile>): List<Profile> =
    stored.filterNot { old -> session.any { it.id == old.id } } + session
