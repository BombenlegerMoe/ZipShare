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

internal val profileJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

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
        save("active server") { secure.putString(KEY_ACTIVE, _activeId.value) }
    }

    /**
     * [write] must read the state itself: a retried write then stores the newest, never an old one.
     * A failing Keystore throws, and nothing above this would catch it.
     * shortcut: gives up after about two minutes, the change then lives until the app is closed.
     */
    private fun save(what: String, write: () -> Unit) {
        scope.launch(writes) {
            var wait = 500L
            repeat(SAVE_TRIES) {
                val e = try {
                    write()
                    return@launch
                } catch (e: Exception) {
                    e
                }
                AppLog.log("profile", "could not save $what: ${e.javaClass.simpleName}")
                delay(wait)
                wait = (wait * 2).coerceAtMost(30_000L)
            }
        }
    }

    /**
     * E2001: the token is dead - flag the profile so the UI can prompt for a new one. Not when it
     * was replaced while the request with the old one, in [used], was still running.
     */
    fun markUnauthenticated(used: Profile) {
        byId(used.id)?.takeIf { it.token == used.token }?.let { upsert(it.copy(authenticated = false)) }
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
                    ?.let { profileJson.decodeFromString(ListSerializer(Profile.serializer()), it) }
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
        save("servers") {
            secure.putString(KEY_PROFILES, profileJson.encodeToString(ListSerializer(Profile.serializer()), _profiles.value))
        }
    }

    private companion object {
        const val KEY_PROFILES = "profiles_v1"
        const val KEY_ACTIVE = "active_profile"
        const val SAVE_TRIES = 10
    }
}

/** What was saved, plus what was added before the save could be read; the newer copy wins. */
internal fun mergeLoaded(stored: List<Profile>, session: List<Profile>): List<Profile> =
    stored.filterNot { old -> session.any { it.id == old.id } } + session
