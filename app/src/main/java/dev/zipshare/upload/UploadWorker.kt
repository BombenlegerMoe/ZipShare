package dev.zipshare.upload

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.zipshare.data.ProfileRepository
import dev.zipshare.data.db.HistoryDao
import dev.zipshare.data.db.HistoryEntry
import dev.zipshare.data.model.Profile
import dev.zipshare.data.model.UploadOptions
import dev.zipshare.data.net.ApiErrors
import dev.zipshare.data.net.ErrorAction
import dev.zipshare.data.net.ProgressRequestBody
import dev.zipshare.data.net.UploadHeaderBuilder
import dev.zipshare.data.net.UploadResponse
import dev.zipshare.data.net.UploadedFile
import dev.zipshare.data.net.ZiplineClients
import dev.zipshare.data.net.ZiplineException
import dev.zipshare.data.net.shareUrl
import dev.zipshare.data.net.unwrap
import dev.zipshare.data.prefs.AppSettings
import dev.zipshare.data.prefs.SecureStore
import dev.zipshare.data.prefs.SettingsStore
import dev.zipshare.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import java.io.File
import java.io.IOException

@HiltWorker
class UploadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val profiles: ProfileRepository,
    private val clients: ZiplineClients,
    private val history: HistoryDao,
    private val settings: SettingsStore,
    private val notifications: UploadNotifications,
    private val secure: SecureStore,
) : CoroutineWorker(appContext, params) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * Written from OkHttp's request-writing thread via [report], not the worker's coroutine, so
     * the value needs to be visible across threads. The read-modify-write is still not atomic;
     * that is fine for a throttle, where the worst case is one extra notification.
     */
    @Volatile
    private var lastNotified = 0L

    /** Captured so the (non-suspending) streaming callback can publish progress. */
    private var scope: CoroutineScope? = null

    /** Mirrors the notifyProgress setting; the ongoing notification stays either way. */
    @Volatile
    private var detailedProgress = true

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        scope = this
        val uri = inputData.getString(KEY_URI)?.let(Uri::parse)
            ?: return@withContext fail("No file to upload.", "unknown")
        val profileId = inputData.getString(KEY_PROFILE_ID).orEmpty()
        val staged = inputData.getBoolean(KEY_STAGED, false)
        val secretId = inputData.getString(KEY_SECRET_ID)
        val options = (
            inputData.getString(KEY_OPTIONS)
                ?.let { runCatching { json.decodeFromString(UploadOptions.serializer(), it) }.getOrNull() }
                ?: UploadOptions.DEFAULT
            ).let { o ->
            // The password never rides in the Data blob; rehydrate it from the encrypted store.
            if (secretId == null) o else o.copy(password = secure.uploadSecret(secretId))
        }

        profiles.awaitReady()
        val profile = profiles.byId(profileId) ?: run {
            discardInputs(secretId, staged, uri)
            return@withContext fail("Server profile was deleted.", "unknown")
        }

        val probed = runCatching { UploadInput.meta(applicationContext, uri) }.getOrElse {
            discardInputs(secretId, staged, uri)
            return@withContext fail("Cannot read the selected file: ${it.message}", "unknown")
        }
        // Prefer what the enqueuer resolved from the original content uri; the staged copy can
        // only guess the type from its filename.
        val meta = probed.copy(
            name = inputData.getString(KEY_NAME)?.takeIf { it.isNotBlank() } ?: probed.name,
            mime = inputData.getString(KEY_MIME)?.takeIf { it.isNotBlank() } ?: probed.mime,
        )
        val notificationId = UploadNotifications.foregroundId(id.hashCode())
        val cfg = settings.current()
        detailedProgress = cfg.notifyProgress
        AppLog.log("upload", "start ${meta.name} (${meta.size} B, attempt ${runAttemptCount + 1})")

        runCatching {
            setForeground(
                notifications.foregroundInfo(notificationId, meta.name, 0, cfg.notifyProgress),
            )
        }

        var outcome: Result? = null
        var stopped = false
        try {
            outcome = if (passwordWasLost(secretId, options.password)) {
                // The stashed password was swept or lost while this upload waited. Sending the file
                // without it would publish what the user asked to protect, so refuse instead.
                val msg = "Upload password was lost - nothing was uploaded. Upload the file again."
                AppLog.log("upload", "failed ${meta.name}: password lost")
                if (cfg.notifyFailed) notifications.failure(meta.name, msg)
                fail(msg, meta.name)
            } else {
                uploadOnce(profile, profileId, uri, staged, meta, options, cfg, notificationId)
            }
            outcome
        } catch (e: CancellationException) {
            stopped = true
            throw e
        } finally {
            // A retry keeps its staged copy and password, and so does a stop by the system (network
            // lost, time limit): WorkManager runs that work again and needs both. A user's cancel
            // is final. Below API 31 the two look the same, so the startup sweeps clean up instead.
            val cancelledByUser = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP
            if (inputsAreDone(outcome, stopped, cancelledByUser)) {
                withContext(NonCancellable) { discardInputs(secretId, staged, uri) }
            }
        }
    }

    /** The password and staged copy that only this upload needed. */
    private fun discardInputs(secretId: String?, staged: Boolean, uri: Uri) {
        secretId?.let { secure.removeUploadSecret(it) }
        if (staged && uri.scheme == "file") {
            uri.path?.let { runCatching { File(it).delete() } }
        }
    }

    /** One attempt. Split out so the caller's `finally` can tell a retry from every other ending. */
    @Suppress("LongParameterList")
    private suspend fun uploadOnce(
        profile: Profile,
        profileId: String,
        uri: Uri,
        staged: Boolean,
        meta: FileMeta,
        options: UploadOptions,
        cfg: AppSettings,
        notificationId: Int,
    ): Result {
        return try {
            val uploaded = if (meta.size > cfg.partialThresholdBytes) {
                uploadPartial(profileId, uri, meta, options, cfg.chunkSizeBytes, notificationId)
            } else {
                uploadWhole(profileId, uri, meta, options, notificationId)
            }

            history.insert(
                HistoryEntry(
                    remoteId = uploaded.file.id,
                    profileId = profile.id,
                    localUri = if (staged) null else uri.toString(),
                    remoteUrl = uploaded.file.shareUrl(profile.baseUrl),
                    name = uploaded.file.name,
                    mime = uploaded.file.type,
                    size = meta.size,
                    deletesAt = uploaded.response.deletesAt,
                    ts = System.currentTimeMillis(),
                    pending = uploaded.file.pending == true,
                ),
            )

            // File id only - on a private instance the share URL is the secret.
            AppLog.log("upload", "ok ${uploaded.file.name} (id ${uploaded.file.id})")

            notifications.copyToClipboard(uploaded.file.url)
            if (cfg.notifyComplete) {
                notifications.success(uploaded.file.name, uploaded.file.url)
            }

            Result.success(
                workDataOf(KEY_OUT_URL to uploaded.file.url, KEY_OUT_NAME to uploaded.file.name),
            )
        } catch (e: ZiplineException) {
            when (e.action) {
                ErrorAction.REAUTH -> profiles.markUnauthenticated(profile)
                ErrorAction.CLEAR_FOLDER -> settings.clearDefaultUploadFolder(profile.id, options.folderId)
                else -> Unit
            }
            val retries = if (e.statusCode == ApiErrors.RATE_LIMITED) MAX_RATE_LIMIT_RETRIES else MAX_RETRIES
            if (ApiErrors.retryable(e.statusCode) && runAttemptCount < retries) {
                AppLog.log("upload", "retrying ${meta.name}: ${e.display}")
                Result.retry()
            } else {
                AppLog.log("upload", "failed ${meta.name}: ${e.display}")
                if (cfg.notifyFailed) notifications.failure(meta.name, e.display)
                fail(e.display, meta.name, e.code)
            }
        } catch (e: SecurityException) {
            // The app that shared the file took its permission back; retrying cannot help.
            val msg = "No permission to read the file any more. Share it again."
            AppLog.log("upload", "failed ${meta.name}: permission revoked")
            if (cfg.notifyFailed) notifications.failure(meta.name, msg)
            fail(msg, meta.name)
        } catch (e: IOException) {
            if (runAttemptCount < MAX_RETRIES) {
                AppLog.log("upload", "retrying ${meta.name}: ${e.message ?: "I/O error"}")
                Result.retry()
            } else {
                val msg = e.message ?: "Network error"
                AppLog.log("upload", "failed ${meta.name}: $msg")
                if (cfg.notifyFailed) notifications.failure(meta.name, msg)
                fail(msg, meta.name)
            }
        } catch (e: IllegalArgumentException) {
            // Bad upload option (e.g. a non-ASCII header value) - retrying cannot help.
            val msg = e.message ?: "Invalid upload option"
            AppLog.log("upload", "failed ${meta.name}: $msg")
            if (cfg.notifyFailed) notifications.failure(meta.name, msg)
            fail(msg, meta.name)
        }
    }

    private data class Uploaded(val response: UploadResponse, val file: UploadedFile)

    private suspend fun uploadWhole(
        profileId: String,
        uri: Uri,
        meta: FileMeta,
        options: UploadOptions,
        notificationId: Int,
    ): Uploaded {
        // Not requireNotNull: that throws IllegalArgumentException, which the caller's handler
        // labels "Invalid upload option" - a deleted profile would be reported as a bad header.
        val profile = profiles.byId(profileId) ?: throw ZiplineException(
            0, 0, "profile gone", "Server profile was deleted.", ErrorAction.NONE,
        )
        val body = ProgressRequestBody(
            mediaType = meta.mime.toMediaTypeOrNull(),
            length = meta.size,
            openStream = { openStream(uri) },
            onProgress = { written, total -> report(notificationId, meta.name, written, total) },
        )
        val part = MultipartBody.Part.createFormData("file", meta.name, body)
        val response = clients.api(profile)
            .upload(UploadHeaderBuilder.build(options, meta.mime), listOf(part))
            .unwrap()
        val file = response.files.firstOrNull() ?: throw ZiplineException(
            0, 200, "empty files[]",
            "Server accepted the upload but returned no file.", ErrorAction.NONE,
        )
        return Uploaded(response, file)
    }

    /** Chunked upload; the protocol and ordering rules live in [PartialUpload]. */
    private suspend fun uploadPartial(
        profileId: String,
        uri: Uri,
        meta: FileMeta,
        options: UploadOptions,
        chunkSize: Long,
        notificationId: Int,
    ): Uploaded {
        // Not requireNotNull: that throws IllegalArgumentException, which the caller's handler
        // labels "Invalid upload option" - a deleted profile would be reported as a bad header.
        val profile = profiles.byId(profileId) ?: throw ZiplineException(
            0, 0, "profile gone", "Server profile was deleted.", ErrorAction.NONE,
        )
        val api = clients.api(profile)
        val base = UploadHeaderBuilder.build(options, meta.mime)
        val mediaType = meta.mime.toMediaTypeOrNull()

        if (meta.size <= 0L) throw ZiplineException(
            0, 0, "empty file", "Nothing to upload - the file is empty.", ErrorAction.NONE,
        )

        val response = PartialUpload.run(profileId, meta.size, chunkSize) { chunk ->
            val body = ProgressRequestBody(
                mediaType = mediaType,
                length = chunk.end - chunk.start,
                offset = chunk.start,
                openStream = { openStream(uri) },
                onProgress = { written, _ ->
                    report(notificationId, meta.name, chunk.start + written, meta.size)
                },
            )
            val part = MultipartBody.Part.createFormData("file", meta.name, body)
            val headers = base + UploadHeaderBuilder.partial(
                filename = meta.name,
                contentType = meta.mime,
                totalLength = meta.size,
                start = chunk.start,
                end = chunk.end,
                lastChunk = chunk.last,
                protocol = chunk.protocol,
                continuation = chunk.continuation,
            )
            api.uploadPartial(headers, part).unwrap()
        }
        val file = response.files.firstOrNull() ?: throw ZiplineException(
            0, 200, "empty files[]",
            "Chunks uploaded but the server returned no file.", ErrorAction.NONE,
        )
        return Uploaded(response, file)
    }

    private fun openStream(uri: Uri) = applicationContext.contentResolver.openInputStream(uri)
        ?: throw IOException("Cannot open the selected file - the permission may have been revoked.")

    /**
     * Called from ProgressRequestBody on every 8 KiB write, so it must not suspend and must not
     * launch thousands of coroutines: publication is throttled to ~2.5/s plus the final 100%.
     */
    private fun report(notificationId: Int, name: String, written: Long, total: Long) {
        val percent = if (total <= 0) 0 else ((written * 100) / total).toInt().coerceIn(0, 100)
        val now = System.currentTimeMillis()
        if (now - lastNotified < PROGRESS_INTERVAL_MS && written < total) return
        lastNotified = now

        scope?.launch {
            // Work progress still flows either way; only the notification's detail changes.
            setProgress(workDataOf(KEY_PROGRESS to percent, KEY_OUT_NAME to name))
            if (detailedProgress) {
                runCatching {
                    setForeground(notifications.foregroundInfo(notificationId, name, percent, true))
                }
            }
        }
    }

    private fun fail(message: String, name: String, code: Int = 0): Result = Result.failure(
        workDataOf(KEY_ERROR to message, KEY_ERROR_CODE to code, KEY_OUT_NAME to name),
    )

    companion object {
        const val KEY_URI = "uri"
        const val KEY_PROFILE_ID = "profile"
        const val KEY_OPTIONS = "options"
        const val KEY_STAGED = "staged"
        const val KEY_SECRET_ID = "secret_id"
        const val KEY_NAME = "name_override"
        const val KEY_MIME = "mime_override"
        const val KEY_PROGRESS = "progress"
        const val KEY_ERROR = "error"
        const val KEY_ERROR_CODE = "error_code"
        const val KEY_OUT_URL = "url"
        const val KEY_OUT_NAME = "name"
        /**
         * Retries, not attempts. `runAttemptCount` is 0 on the first run, so this permits retries
         * at counts 0..4 and the sixth run is the first that can fail for good - which is what the
         * old name MAX_ATTEMPTS promised but did not describe.
         */
        const val MAX_RETRIES = 5

        /**
         * More, because only one window's worth of a big batch gets through per try.
         * shortcut: about 100 files at the default limit, space the uploads out if that is too few.
         */
        const val MAX_RATE_LIMIT_RETRIES = 10
        private const val PROGRESS_INTERVAL_MS = 400L

        fun inputFor(
            uri: Uri,
            profileId: String,
            optionsJson: String,
            staged: Boolean,
            secretId: String?,
            name: String?,
            mime: String?,
        ): Data = workDataOf(
            KEY_URI to uri.toString(),
            KEY_PROFILE_ID to profileId,
            KEY_OPTIONS to optionsJson,
            KEY_STAGED to staged,
            KEY_SECRET_ID to secretId,
            KEY_NAME to name,
            KEY_MIME to mime,
        )
    }
}

/**
 * Whether no later run can need the staged copy and password any more.
 *
 * Compared by value rather than `is Result.Retry`: that type is restricted to WorkManager's own
 * library group, and Retry has no state, so equality is exact.
 */
internal fun inputsAreDone(
    outcome: ListenableWorker.Result?,
    stopped: Boolean,
    cancelledByUser: Boolean,
): Boolean = if (stopped) cancelledByUser else outcome != ListenableWorker.Result.retry()

/** A password was requested for this upload ([secretId] set) but is no longer stored. */
internal fun passwordWasLost(secretId: String?, password: String?): Boolean =
    secretId != null && password == null
