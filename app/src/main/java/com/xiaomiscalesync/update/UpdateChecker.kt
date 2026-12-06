package com.xiaomiscalesync.update

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.annotations.SerializedName
import java.io.IOException
import java.time.Clock
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** Parsed `MAJOR.MINOR.PATCH` version with optional pre-release marker (`-dev`, etc.). */
data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val isPreRelease: Boolean = false,
) : Comparable<SemVer> {

    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        // A pre-release (e.g. 0.1.0-dev) precedes the corresponding release (0.1.0).
        return when {
            isPreRelease == other.isPreRelease -> 0
            isPreRelease -> -1
            else -> 1
        }
    }

    companion object {
        private val PATTERN = Regex("""^[vV]?(\d+)\.(\d+)\.(\d+)(?:-[0-9A-Za-z.-]+)?$""")

        fun parse(raw: String): SemVer? {
            val trimmed = raw.trim()
            val match = PATTERN.matchEntire(trimmed) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            val isPre = trimmed.contains('-')
            return SemVer(major, minor, patch, isPre)
        }
    }
}

sealed class UpdateCheckResult {
    data class UpdateAvailable(val latestVersion: String, val releaseUrl: String) : UpdateCheckResult()
    data class UpToDate(val latestVersion: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

/**
 * Checks GitHub Releases (`releases/latest`) for a newer version than [currentVersion].
 * Pure JVM + OkHttp/Gson — testable with `MockWebServer` without Android runtime.
 */
class UpdateChecker(
    http: OkHttpClient,
    private val currentVersion: String,
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    private val client = http.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()

    private val currentSemVer = SemVer.parse(currentVersion)

    fun isNewer(candidateTag: String): Boolean {
        val current = currentSemVer ?: return false
        val remote = SemVer.parse(candidateTag) ?: return false
        return remote > current
    }

    suspend fun fetchLatest(): UpdateCheckResult = withContext(Dispatchers.IO) {
        val current = currentSemVer
            ?: return@withContext UpdateCheckResult.Error("Installed version could not be parsed.")

        val url = "${baseUrl.trimEnd('/')}/repos/$OWNER/$REPO/releases/latest"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "XiaomiScaleSync/$currentVersion")
            .get()
            .build()

        val response = try {
            client.newCall(request).execute()
        } catch (c: CancellationException) {
            throw c
        } catch (_: IOException) {
            return@withContext UpdateCheckResult.Error("Could not reach GitHub to check for updates.")
        }

        response.use { res ->
            when (res.code) {
                404 -> return@withContext UpdateCheckResult.Error("No published releases found.")
                403, 429 -> return@withContext UpdateCheckResult.Error("GitHub rate limit reached; try again later.")
                !in 200..299 -> return@withContext UpdateCheckResult.Error("GitHub returned HTTP ${res.code}.")
            }
            val body = res.body.string().ifBlank {
                return@withContext UpdateCheckResult.Error("Empty response from GitHub.")
            }

            val release = try {
                gson.fromJson(body, GitHubRelease::class.java)
            } catch (_: JsonParseException) {
                return@withContext UpdateCheckResult.Error("Unexpected response format from GitHub.")
            } ?: return@withContext UpdateCheckResult.Error("Unexpected response format from GitHub.")

            if (release.draft || release.prerelease) {
                return@withContext UpdateCheckResult.Error("Latest release is not a stable release.")
            }
            val tag = release.tagName?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@withContext UpdateCheckResult.Error("Release tag missing in GitHub response.")
            val remoteSemVer = SemVer.parse(tag)
                ?: return@withContext UpdateCheckResult.Error("Unrecognized release tag '$tag'.")

            val releaseUrl = release.htmlUrl?.trim().takeUnless { it.isNullOrEmpty() } ?: RELEASES_PAGE_URL
            if (!isTrustedReleaseUrl(releaseUrl)) {
                return@withContext UpdateCheckResult.Error("Untrusted release URL in GitHub response.")
            }

            if (remoteSemVer > current) {
                UpdateCheckResult.UpdateAvailable(tag, releaseUrl)
            } else {
                UpdateCheckResult.UpToDate(tag)
            }
        }
    }

    private data class GitHubRelease(
        @SerializedName("tag_name") val tagName: String? = null,
        @SerializedName("html_url") val htmlUrl: String? = null,
        @SerializedName("draft") val draft: Boolean = false,
        @SerializedName("prerelease") val prerelease: Boolean = false,
    )

    companion object {
        const val OWNER = "jizzy002"
        const val REPO = "XiaomiScale-Sync"
        const val DEFAULT_BASE_URL = "https://api.github.com"
        const val RELEASES_PAGE_URL = "https://github.com/$OWNER/$REPO/releases"
        private const val REPO_WEB_PREFIX = "https://github.com/$OWNER/$REPO/"
        private const val CALL_TIMEOUT_SECONDS = 10L

        fun isTrustedReleaseUrl(url: String): Boolean =
            url == RELEASES_PAGE_URL || url.startsWith(REPO_WEB_PREFIX)
    }
}

data class UpdateNotice(val version: String, val releaseUrl: String)

sealed class UpdateStatus {
    object Idle : UpdateStatus()
    object Checking : UpdateStatus()
    data class Available(val notice: UpdateNotice, val dismissed: Boolean) : UpdateStatus()
    data class UpToDate(val version: String) : UpdateStatus()
    data class Failed(val message: String) : UpdateStatus()
}

data class CachedUpdateState(
    val lastCheckMs: Long? = null,
    val dismissedVersion: String? = null,
    val knownVersion: String? = null,
    val knownUrl: String? = null,
)

/** Storage seam for update check throttling and banner dismissal. */
interface UpdatePrefs {
    suspend fun read(): CachedUpdateState
    suspend fun saveResult(lastCheckMs: Long, knownVersion: String?, knownUrl: String?)
    suspend fun setDismissedVersion(version: String?)
}

/**
 * Coordinates automatic 24 h update checks and explicit user checks while
 * preserving the Home banner dismissal state per release version.
 */
class AppUpdater(
    private val checker: UpdateChecker,
    private val prefs: UpdatePrefs,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val _status = MutableStateFlow<UpdateStatus>(UpdateStatus.Idle)
    val status: StateFlow<UpdateStatus> = _status.asStateFlow()

    private val mutex = Mutex()

    /**
     * Checks GitHub at most once per [CHECK_INTERVAL_MS] (24 h). Inside the
     * cooldown, restores any cached newer release without hitting the network.
     * Network/API failures stay silent on automatic launch checks.
     */
    suspend fun checkIfStale() {
        val cached = prefs.read()
        val now = clock.millis()
        val freshEnough = cached.lastCheckMs != null && now - cached.lastCheckMs < CHECK_INTERVAL_MS
        if (freshEnough) {
            restoreCachedIfAvailable(cached)
            return
        }
        runCheck(manual = false, cached = cached)
    }

    /** Forced check triggered from Profile → About. */
    suspend fun checkNow() {
        runCheck(manual = true, cached = prefs.read())
    }

    /** Hides the Home banner for [version] without hiding future versions. */
    suspend fun dismissBanner(version: String) {
        prefs.setDismissedVersion(version)
        val current = _status.value
        if (current is UpdateStatus.Available && current.notice.version == version) {
            _status.value = current.copy(dismissed = true)
        }
    }

    private fun restoreCachedIfAvailable(cached: CachedUpdateState) {
        val v = cached.knownVersion ?: return
        val u = cached.knownUrl ?: return
        if (!checker.isNewer(v) || !UpdateChecker.isTrustedReleaseUrl(u)) return
        _status.value = UpdateStatus.Available(
            notice = UpdateNotice(v, u),
            dismissed = cached.dismissedVersion == v,
        )
    }

    private suspend fun runCheck(manual: Boolean, cached: CachedUpdateState) {
        if (!mutex.tryLock()) return
        try {
            if (manual) _status.value = UpdateStatus.Checking
            val result = checker.fetchLatest()
            val now = clock.millis()
            when (result) {
                is UpdateCheckResult.UpdateAvailable -> {
                    prefs.saveResult(now, result.latestVersion, result.releaseUrl)
                    _status.value = UpdateStatus.Available(
                        notice = UpdateNotice(result.latestVersion, result.releaseUrl),
                        dismissed = cached.dismissedVersion == result.latestVersion,
                    )
                }

                is UpdateCheckResult.UpToDate -> {
                    prefs.saveResult(now, null, null)
                    _status.value = UpdateStatus.UpToDate(result.latestVersion)
                }

                is UpdateCheckResult.Error -> {
                    if (manual) {
                        _status.value = UpdateStatus.Failed(result.message)
                    } else {
                        restoreCachedIfAvailable(cached)
                    }
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    companion object {
        const val CHECK_INTERVAL_MS = 24 * 3_600_000L
    }
}
