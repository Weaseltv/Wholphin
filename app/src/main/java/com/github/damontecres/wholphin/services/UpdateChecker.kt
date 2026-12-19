package com.github.damontecres.wholphin.services

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.services.UpdateChecker.Companion.ASSET_NAME
import com.github.damontecres.wholphin.services.hilt.StandardOkHttpClient
import com.github.damontecres.wholphin.ui.isNotNullOrBlank
import com.github.damontecres.wholphin.util.Version
import com.github.damontecres.wholphin.util.WholphinDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Checks if an app update is available
 */
@Singleton
class UpdateChecker
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        @param:StandardOkHttpClient private val okHttpClient: OkHttpClient,
    ) {
        companion object {
            /**
             * Base name of the release asset to download, and of the file written to
             * Downloads. Flavor-configurable so a fork does not show upstream's product
             * name to its users - it is visible both in the release notes and as the
             * filename Android displays while installing.
             *
             * 🛑 Changing this BREAKS auto-update for already-installed builds: they look
             * for the OLD name and will not find the new asset. Releases must carry BOTH
             * names until the old builds are gone.
             */
            val ASSET_NAME = BuildConfig.UPDATE_ASSET_NAME
            val APK_NAME = "$ASSET_NAME.apk"

            private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

            private val NOTE_REGEX = Regex("<!-- app-note:(.+) -->")

            val ACTIVE = BuildConfig.UPDATING_ENABLED

            private const val PENDING_INSTALL_KEY = "preference.update.pendingInstallAt"

            /** How long after being sent to "Install unknown apps" the update still carries on. */
            private val PENDING_INSTALL_TIME = 30.minutes

            /** How long a fetched release stays reusable (e.g. between the update popup and opening UpdateFragment). */
            internal val RELEASE_CACHE_TTL_MS = 10.minutes.inWholeMilliseconds

            private const val CHECK_CONNECT_TIMEOUT_SECONDS = 20L
            private const val CHECK_READ_TIMEOUT_SECONDS = 20L
            private const val DOWNLOAD_CONNECT_TIMEOUT_SECONDS = 30L
            private const val DOWNLOAD_READ_TIMEOUT_SECONDS = 60L
            private const val DOWNLOAD_WRITE_TIMEOUT_SECONDS = 30L
            private const val DOWNLOAD_RETRY_DELAY_MS = 1_000L
        }

        private data class CachedRelease(
            val updateUrl: String,
            val release: Release,
            val fetchedAtMs: Long,
        )

        @Volatile
        private var lastFetchedRelease: CachedRelease? = null

        /** Derived client with generous timeouts for GitHub release metadata checks (shares connection pool). */
        private val checkClient: OkHttpClient by lazy {
            okHttpClient
                .newBuilder()
                .connectTimeout(CHECK_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(CHECK_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        /** Derived client with longer read timeout and no total call timeout for downloading large APKs. */
        private val downloadClient: OkHttpClient by lazy {
            okHttpClient
                .newBuilder()
                .connectTimeout(DOWNLOAD_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(DOWNLOAD_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(DOWNLOAD_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        /**
         * Returns a recently fetched release for [updateUrl] (e.g. from [maybePromptForUpdate]),
         * avoiding a redundant GitHub API round-trip when the user accepts the update popup.
         */
        fun cachedLatestRelease(
            updateUrl: String,
            nowMillis: Long = System.currentTimeMillis(),
        ): Release? =
            lastFetchedRelease
                ?.takeIf {
                    it.updateUrl == updateUrl &&
                        nowMillis - it.fetchedAtMs in 0 until RELEASE_CACHE_TTL_MS
                }?.release

        internal fun clearCachedRelease() {
            lastFetchedRelease = null
        }

        private val _prompt = MutableStateFlow<Release?>(null)

        /**
         * WeaselFin: the release offered in the "update available" popup, or null when there
         * is nothing to show. Set by [maybePromptForUpdate], cleared by [dismissPrompt].
         */
        val prompt: StateFlow<Release?> = _prompt

        /**
         * WeaselFin: replaces upstream's toast. Checks for an update and, if there is one,
         * offers it in a popup (see UpdatePrompt).
         *
         * Safe to call every time the app comes to the foreground. A release newer than the
         * last one offered shows straight away; the same release shows again only after 12
         * hours, so "Not now" means not now, and backing out of the system installer doesn't
         * bounce straight back into the popup. Settings always shows "Install update".
         */
        suspend fun maybePromptForUpdate(updateUrl: String) {
            val pref = PreferenceManager.getDefaultSharedPreferences(context)
            val threshold =
                pref
                    .getLong(context.getString(R.string.pref_key_update_last_check_threshold), 12)
                    .hours
            // Its own keys: v1.2.6 shared pref_key_update_last_check with upstream's toast,
            // which v1.2.5 rewrote on every launch while an update was waiting, so the popup
            // for v1.2.7 stayed hidden for 12 hours after updating from v1.2.5.
            val promptedAtKey = context.getString(R.string.pref_key_update_prompted_at)
            val promptedVersionKey = context.getString(R.string.pref_key_update_prompted_version)
            val lastPrompt = pref.getLong(promptedAtKey, 0)
            val lastPromptVersion = pref.getString(promptedVersionKey, null)?.let { Version.fromStringLenient(it) }
            val installedVersion = getInstalledVersion()
            val latestRelease = getLatestRelease(updateUrl)
            if (latestRelease?.downloadUrl == null ||
                !latestRelease.version.isGreaterThan(installedVersion)
            ) {
                Timber.v("No update to offer for $installedVersion")
                return
            }
            val now = System.currentTimeMillis()
            if (!shouldPromptForUpdate(latestRelease.version, lastPromptVersion, lastPrompt, now, threshold)) {
                Timber.i("Update ${latestRelease.version} available; already offered within $threshold")
                return
            }
            Timber.i("Offering update $installedVersion => ${latestRelease.version}")
            pref.edit {
                putLong(promptedAtKey, now)
                putString(promptedVersionKey, latestRelease.version.toString())
            }
            _prompt.value = latestRelease
        }

        /** WeaselFin: closes the popup, whichever button was pressed. */
        fun dismissPrompt() {
            _prompt.value = null
        }

        private val _resumeInstall = MutableStateFlow(false)

        /**
         * WeaselFin: true when an update was waiting on "Install unknown apps" and that is now
         * allowed, so the update page should open and carry on (see [checkPendingInstall]).
         */
        val resumeInstall: StateFlow<Boolean> = _resumeInstall

        /**
         * WeaselFin: remember that an update is waiting for "Install unknown apps". Saved to
         * disk because allowing it can make Android restart the app, which loses anything held
         * in memory, so the update would otherwise need a second press.
         */
        fun markPendingInstall() {
            PreferenceManager.getDefaultSharedPreferences(context).edit {
                putLong(PENDING_INSTALL_KEY, System.currentTimeMillis())
            }
        }

        fun clearPendingInstall() {
            PreferenceManager.getDefaultSharedPreferences(context).edit { remove(PENDING_INSTALL_KEY) }
        }

        /** Whether an update was sent to "Install unknown apps" in the last [PENDING_INSTALL_TIME]. */
        fun hasPendingInstall(): Boolean {
            val markedAt = PreferenceManager.getDefaultSharedPreferences(context).getLong(PENDING_INSTALL_KEY, 0)
            val age = System.currentTimeMillis() - markedAt
            return markedAt > 0 && age in 0..PENDING_INSTALL_TIME.inWholeMilliseconds
        }

        /**
         * WeaselFin: on returning to the app, carry on with an update that was waiting for
         * "Install unknown apps" once it's allowed, including after Android restarted the app.
         */
        fun checkPendingInstall() {
            if (hasPendingInstall() && canInstallPackages()) {
                Timber.i("Install permission granted; resuming the pending update")
                _resumeInstall.value = true
            }
        }

        fun consumeResumeInstall() {
            _resumeInstall.value = false
        }

        /**
         * Get the currently installed version
         */
        fun getInstalledVersion(): Version {
            val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            // Lenient: an unparseable versionName must not take down the caller. The
            // update check is the first thing the Settings page runs, so throwing here
            // crashed the whole page instantly and repeatably.
            return Version.fromStringLenient(pkgInfo.versionName)
                ?: Version(0, 0, 0)
        }

        suspend fun getRelease(version: Version): Release? {
            val url =
                "https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/tags/v${version.major}.${version.minor}.${version.patch}"
            return withContext(WholphinDispatchers.IO) {
                val request =
                    Request
                        .Builder()
                        .url(url)
                        .get()
                        .build()
                getRelease(request)
            }
        }

        /**
         * Get the latest released version
         */
        suspend fun getLatestRelease(
            updateUrl: String,
            allowFallbackInDebug: Boolean = false,
        ): Release? =
            withContext(WholphinDispatchers.IO) {
                val request =
                    Request
                        .Builder()
                        .url(updateUrl)
                        .get()
                        .build()
                var apiError: IOException? = null
                val fromApi =
                    try {
                        getRelease(request)
                    } catch (ex: IOException) {
                        Timber.w(ex, "Update API check failed for %s; trying release page fallback", updateUrl)
                        apiError = ex
                        null
                    }
                val release = fromApi ?: getLatestReleaseWithoutApi(allowInDebug = allowFallbackInDebug)
                if (release != null) {
                    lastFetchedRelease = CachedRelease(updateUrl, release, System.currentTimeMillis())
                    return@withContext release
                }
                if (apiError != null) throw apiError
                null
            }

        /**
         * WeaselFin: GitHub's unauthenticated API allows 60 calls an hour per public IP, shared by
         * every device on a home connection. On 2026-10-04 three 403s in a row left Settings saying
         * "No update available" while v1.2.11 was the Latest release. The release pages are not
         * rate limited: `releases/latest` redirects to `releases/tag/vX.Y.Z`, and
         * `releases/download/vX.Y.Z/<asset>` serves the APK. This offers the update from those,
         * without release notes, whenever the API call fails or times out.
         */
        internal fun getLatestReleaseWithoutApi(allowInDebug: Boolean = false): Release? {
            if (BuildConfig.DEBUG && !allowInDebug) return null
            val repo = BuildConfig.UPDATE_REPO
            val client =
                checkClient
                    .newBuilder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
            val request =
                Request
                    .Builder()
                    .url("https://github.com/$repo/releases/latest")
                    .head()
                    .build()
            return try {
                client.newCall(request).execute().use { response ->
                    val location = response.header("Location")
                    val tag = parseLatestTag(location)
                    val version = Version.tryFromString(tag)
                    if (tag == null || version == null) {
                        Timber.w("Fallback update check failed ${response.code}: location=$location")
                        null
                    } else {
                        val asset = fallbackAssetName(Build.SUPPORTED_ABIS.toList())
                        val downloadUrl = "https://github.com/$repo/releases/download/$tag/$asset"
                        Timber.i("Fallback update check found $version at $downloadUrl")
                        Release(version, downloadUrl, null, null, emptyList())
                    }
                }
            } catch (ex: Exception) {
                Timber.w(ex, "Fallback update check failed")
                null
            }
        }

        private fun getRelease(request: Request): Release? {
            return checkClient.newCall(request).execute().use {
                if (it.isSuccessful) {
                    val result = Json.parseToJsonElement(it.body.string())
                    val name = result.jsonObject["name"]?.jsonPrimitive?.contentOrNull
                    val version = Version.tryFromString(name)
                    val publishedAt =
                        result.jsonObject["published_at"]?.jsonPrimitive?.contentOrNull
                    val body = result.jsonObject["body"]?.jsonPrimitive?.contentOrNull
                    val downloadUrl =
                        result.jsonObject["assets"]
                            ?.jsonArray
                            ?.let { assets -> getDownloadUrl(assets, BuildConfig.DEBUG) }
                    Timber.v("version=$version, downloadUrl=$downloadUrl")
                    if (version != null) {
                        val notes =
                            if (body.isNotNullOrBlank()) {
                                NOTE_REGEX
                                    .findAll(body)
                                    .map { m ->
                                        m.groupValues[1]
                                    }.toList()
                            } else {
                                emptyList()
                            }
                        return@use Release(version, downloadUrl, publishedAt, body, notes)
                    } else {
                        Timber.w("Update version parsing failed. name=$name")
                    }
                } else {
                    Timber.w("Update check failed ${it.code}: ${it.message}")
                }
                return@use null
            }
        }

        /**
         * Can we hand an APK to the package installer yet?
         *
         * 🛑 This MUST be checked before downloading. Granting
         * REQUEST_INSTALL_PACKAGES causes Android to kill the app's process, so if the
         * grant happens after the download has started the app dies mid-flow and the
         * user is left staring at a progress spinner belonging to a dead process. Asking
         * first means the kill lands at a harmless moment - nothing downloaded, nothing
         * on screen - which is exactly why Downloader never appears to hang.
         */
        fun canInstallPackages(): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                context.packageManager.canRequestPackageInstalls()

        /** Sends the user to the per-app "install unknown apps" screen. */
        fun requestInstallPermission() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val intent =
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + context.packageName),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(intent) }
                    .onFailure { Timber.w(it, "Could not open install-permission settings") }
            }
        }

        /**
         * Download and install an update (retrying once on transient network/timeout errors).
         */
        @SuppressLint("RequestInstallPackagesPolicy")
        suspend fun installRelease(
            release: Release,
            callback: DownloadCallback,
        ) {
            val downloadUrl = release.downloadUrl ?: throw IOException("No download URL available for ${release.version}")
            withContext(WholphinDispatchers.IO) {
                var lastError: IOException? = null
                for (attempt in 1..2) {
                    try {
                        downloadAndLaunchInstaller(downloadUrl, callback)
                        return@withContext
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: IOException) {
                        lastError = ex
                        if (attempt == 1) {
                            Timber.w(ex, "Update download attempt 1 failed for %s; retrying once", downloadUrl)
                            callback.bytesDownloaded(0L)
                            delay(DOWNLOAD_RETRY_DELAY_MS)
                        }
                    }
                }
                throw lastError ?: IOException("Update download failed")
            }
        }

        @SuppressLint("RequestInstallPackagesPolicy")
        private suspend fun downloadAndLaunchInstaller(
            downloadUrl: String,
            callback: DownloadCallback,
        ) {
            cleanup()
            val request =
                Request
                    .Builder()
                    .url(downloadUrl)
                    .get()
                    .build()
            downloadClient.newCall(request).execute().use {
                if (it.isSuccessful) {
                    Timber.v("Request successful for %s", downloadUrl)
                    callback.contentLength(it.body.contentLength())
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val contentValues =
                            ContentValues().apply {
                                put(MediaStore.MediaColumns.DISPLAY_NAME, APK_NAME)
                                put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
                                put(
                                    MediaStore.MediaColumns.RELATIVE_PATH,
                                    Environment.DIRECTORY_DOWNLOADS,
                                )
                            }
                        val resolver = context.contentResolver
                        val uri =
                            resolver.insert(
                                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                contentValues,
                            )
                        if (uri != null) {
                            try {
                                it.body.byteStream().use { input ->
                                    resolver.openOutputStream(uri).use { output ->
                                        copyTo(input, output!!, callback = callback)
                                    }
                                }
                            } catch (ex: Throwable) {
                                runCatching { resolver.delete(uri, null, null) }
                                throw ex
                            }

                            val intent = Intent(Intent.ACTION_INSTALL_PACKAGE)
                            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            intent.data = uri
                            context.startActivity(intent)
                        } else {
                            Timber.e("Resolver URI is null, trying fallback")
                            val targetFile = fallbackDownload(it, callback)
                            val intent = Intent(Intent.ACTION_INSTALL_PACKAGE)
                            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            intent.data =
                                FileProvider.getUriForFile(
                                    context,
                                    context.packageName + ".provider",
                                    targetFile,
                                )
                            context.startActivity(intent)
                        }
                    } else {
                        val targetFile = fallbackDownload(it, callback)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            val intent = Intent(Intent.ACTION_INSTALL_PACKAGE)
                            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            intent.data =
                                FileProvider.getUriForFile(
                                    context,
                                    context.packageName + ".provider",
                                    targetFile,
                                )
                            context.startActivity(intent)
                        } else {
                            val intent = Intent(Intent.ACTION_VIEW)
                            intent.setDataAndType(Uri.fromFile(targetFile), APK_MIME_TYPE)
                            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(intent)
                        }
                    }
                } else {
                    Timber.w("Request failed for %s: HTTP %d", downloadUrl, it.code)
                    throw IOException("The update couldn't download (HTTP ${it.code})")
                }
            }
        }

        private suspend fun fallbackDownload(
            response: Response,
            callback: DownloadCallback,
        ): File {
            val downloadDir =
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            downloadDir.mkdirs()
            val targetFile = File(downloadDir, APK_NAME)
            targetFile.outputStream().use { output ->
                response.body.byteStream().use { input ->
                    copyTo(input, output, callback = callback)
                }
            }
            return targetFile
        }

        /**
         * Check if the app has permission to write the download
         */
        fun hasPermissions(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
                (
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    ) == PackageManager.PERMISSION_GRANTED &&
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.READ_EXTERNAL_STORAGE,
                        ) == PackageManager.PERMISSION_GRANTED
                )

        /**
         * Delete previously downloaded APKs
         */
        fun cleanup() {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver
                        .query(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            arrayOf(
                                MediaStore.MediaColumns._ID,
                                MediaStore.Files.FileColumns.DISPLAY_NAME,
                            ),
                            "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.MIME_TYPE} = ?",
                            arrayOf(context.getString(R.string.app_name) + "%", APK_MIME_TYPE),
                            null,
                        )?.use { cursor ->
                            while (cursor.moveToNext()) {
                                val id = cursor.getString(0)
                                val displayName = cursor.getString(1)
                                Timber.v("id=$id, displayName=$displayName")
                            }
                        }
                    val deletedRows =
                        context.contentResolver.delete(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.MIME_TYPE} = ?",
                            arrayOf("$ASSET_NAME%", APK_MIME_TYPE),
                        )
                    Timber.i("Deleted $deletedRows rows")
                } else {
                    val downloadDir =
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    val targetFile = File(downloadDir, APK_NAME)
                    if (targetFile.exists()) {
                        targetFile.delete()
                    }
                }
            } catch (ex: Exception) {
                Timber.e(ex, "Exception during cleanup")
            }
        }
    }

@Serializable
data class Release(
    val version: Version,
    val downloadUrl: String?,
    val publishedAt: String?,
    val body: String?,
    val notes: List<String>,
) {
    val content =
        "# ${version}\n" +
            (
                (notes.joinToString("\n").takeIf { it.isNotNullOrBlank() } ?: "") +
                    (body ?: "")
            ).replace(
                Regex("https://github.com/\\w*/\\w+/pull/(\\d+)"),
                "#$1",
            )
                // Remove the last line for full changelog since it's just a link
                .replace(Regex("\\*\\*Full Changelog\\*\\*.*"), "")
}

/**
 * WeaselFin: whether to show the update popup for [version]. A release newer than the last
 * one offered always shows; the same release shows again once [threshold] has passed. A
 * clock that moved backwards counts as enough time, so the popup can't be silenced for good.
 */
internal fun shouldPromptForUpdate(
    version: Version,
    lastPromptedVersion: Version?,
    lastPromptMillis: Long,
    nowMillis: Long,
    threshold: Duration,
): Boolean =
    lastPromptedVersion == null ||
        version.isGreaterThan(lastPromptedVersion) ||
        nowMillis < lastPromptMillis ||
        (nowMillis - lastPromptMillis).milliseconds >= threshold

interface DownloadCallback {
    fun contentLength(contentLength: Long)

    fun bytesDownloaded(bytes: Long)
}

suspend fun copyTo(
    input: InputStream,
    out: OutputStream,
    bufferSize: Int = 64 * 1024,
    callback: DownloadCallback,
): Long =
    withContext(WholphinDispatchers.IO) {
        var bytesCopied: Long = 0
        val buffer = ByteArray(bufferSize)
        var bytes = input.read(buffer)
        while (bytes >= 0) {
            currentCoroutineContext().ensureActive()
            out.write(buffer, 0, bytes)
            bytesCopied += bytes
            callback.bytesDownloaded(bytesCopied)
            bytes = input.read(buffer)
        }
        return@withContext bytesCopied
    }

/**
 * The tag a `releases/latest` redirect points at, eg `v1.2.11` from
 * `https://github.com/Weaseltv/Wholphin/releases/tag/v1.2.11`
 */
internal fun parseLatestTag(location: String?): String? =
    location
        ?.substringAfter("/releases/tag/", "")
        ?.substringBefore('?')
        ?.substringBefore('#')
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

/**
 * The release asset to download when the API is unavailable: the ABI split when one is published, else the
 * universal APK
 */
internal fun fallbackAssetName(supportedABIs: List<String>): String {
    val abi = supportedABIs.firstOrNull()
    return if (abi in PUBLISHED_ABI_SPLITS) {
        "${UpdateChecker.ASSET_NAME}-release-$abi.apk"
    } else {
        "${UpdateChecker.ASSET_NAME}-release.apk"
    }
}

private val PUBLISHED_ABI_SPLITS = setOf("arm64-v8a", "armeabi-v7a", "x86_64")

fun getDownloadUrl(
    assets: JsonArray,
    debug: Boolean,
    supportedABIs: List<String> = Build.SUPPORTED_ABIS.toList(),
): String? {
    val abiSuffix = supportedABIs.firstOrNull().let { if (it != null) "-$it" else "" }
    val releaseSuffix = if (debug) "-debug" else "-release"
    val preferredNames =
        buildList {
            add("$ASSET_NAME${releaseSuffix}$abiSuffix.apk")
            add("$ASSET_NAME$releaseSuffix.apk")
            if (!debug) add("$ASSET_NAME.apk")
        }
    var preferredAsset: JsonObject? = null
    outer@ for (name in preferredNames) {
        for (asset in assets) {
            val assetName =
                asset.jsonObject["name"]?.jsonPrimitive?.contentOrNull
            if (name == assetName) {
                preferredAsset = asset.jsonObject
                break@outer
            }
        }
    }
    return preferredAsset
        ?.get("browser_download_url")
        ?.jsonPrimitive
        ?.contentOrNull
}
