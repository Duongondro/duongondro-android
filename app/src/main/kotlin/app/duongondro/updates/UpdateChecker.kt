package app.duongondro.updates

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import app.duongondro.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL
import java.time.Duration
import java.time.Instant

/**
 * Opt-in, once-a-day update check for sideloaded Android APK builds (design#39).
 * Off by default so the app makes no network request until the user explicitly opts in
 * on first launch or in Settings. Completely disabled when [BuildConfig.SIDELOAD_APK]
 * is false (Google Play builds).
 */
class UpdateChecker(
    context: Context,
    private val currentVersion: String = BuildConfig.VERSION_NAME,
    private val enabled: Boolean = BuildConfig.SIDELOAD_APK,
    private val clock: () -> Instant = Instant::now,
    private val fetchLatestTag: () -> String? = ::fetchGitHubLatestTag,
) {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _optedIn = MutableStateFlow(false)
    /** Whether the user enabled automatic update checks in Settings or on first launch. */
    val optedIn: StateFlow<Boolean> = _optedIn.asStateFlow()

    private val _shouldAsk = MutableStateFlow(false)
    /** True on sideloaded APK builds until the user answers the first-open privacy prompt. */
    val shouldAsk: StateFlow<Boolean> = _shouldAsk.asStateFlow()

    private val _available = MutableStateFlow<String?>(null)
    /** Newer version name to show in the Today banner (e.g. "0.7"), or null. */
    val available: StateFlow<String?> = _available.asStateFlow()

    init {
        refreshState()
    }

    /** Records the user's privacy choice (from the first-open prompt or Settings toggle). */
    fun setOptedIn(on: Boolean) {
        if (!enabled) return
        prefs.edit {
            putBoolean(KEY_OPTED_IN, on)
            putBoolean(KEY_ASKED, true)
        }
        refreshState()
    }

    /** Checks for a newer release at most once every 24 hours when opted in; never throws. */
    suspend fun checkIfDue() {
        if (!enabled || !prefs.getBoolean(KEY_OPTED_IN, false)) {
            refreshState()
            return
        }
        refreshState()
        val now = clock()
        val lastChecked = prefs.getLong(KEY_LAST_CHECKED, 0L)
        if (lastChecked > 0L && Duration.between(Instant.ofEpochMilli(lastChecked), now) < CHECK_INTERVAL) {
            return
        }
        val tag = withContext(Dispatchers.IO) { runCatching { fetchLatestTag() }.getOrNull() } ?: return
        val version = normalizeTag(tag) ?: return
        prefs.edit {
            putLong(KEY_LAST_CHECKED, now.toEpochMilli())
            putString(KEY_LATEST_VERSION, version)
        }
        refreshState()
    }

    /** Remembers that the user dismissed the banner for [version], until a newer release ships. */
    fun dismiss(version: String) {
        prefs.edit { putString(KEY_DISMISSED_VERSION, version) }
        refreshState()
    }

    private fun refreshState() {
        if (!enabled) {
            _optedIn.value = false
            _shouldAsk.value = false
            _available.value = null
            return
        }
        val opted = prefs.getBoolean(KEY_OPTED_IN, false)
        val asked = prefs.getBoolean(KEY_ASKED, false)
        _optedIn.value = opted
        _shouldAsk.value = !asked
        if (!opted) {
            _available.value = null
            return
        }
        val latest = prefs.getString(KEY_LATEST_VERSION, null)
        val dismissed = prefs.getString(KEY_DISMISSED_VERSION, null)
        _available.value = visibleUpdate(currentVersion, latest, dismissed)
    }

    @Serializable
    private data class GitHubRelease(val tag_name: String = "")

    companion object {
        const val DOWNLOAD_URL = "https://duongondro.app/download/android"
        private const val LATEST_RELEASE_API = "https://api.github.com/repos/Duongondro/duongondro-android/releases/latest"
        private const val PREFS_NAME = "update_check"
        private const val KEY_OPTED_IN = "opted_in"
        private const val KEY_ASKED = "asked"
        private const val KEY_LAST_CHECKED = "last_checked_at"
        private const val KEY_LATEST_VERSION = "latest_version"
        private const val KEY_DISMISSED_VERSION = "dismissed_version"
        private val CHECK_INTERVAL: Duration = Duration.ofHours(24)
        private val json = Json { ignoreUnknownKeys = true }

        /** Strips a leading 'v' and validates dot-separated numeric parts (e.g. "v0.7" -> "0.7"). */
        internal fun normalizeTag(tag: String): String? {
            val clean = tag.trim().removePrefix("v").removePrefix("V")
            if (clean.isEmpty()) return null
            val parts = clean.split('.')
            if (parts.any { it.isEmpty() || it.any { ch -> !ch.isDigit() } }) return null
            return clean
        }

        /** Returns true when [candidate] is strictly newer than [current] (numeric dot-separated comparison). */
        internal fun isNewer(candidate: String, current: String): Boolean {
            val a = parseParts(candidate) ?: return false
            val b = parseParts(current) ?: return false
            val len = maxOf(a.size, b.size)
            for (i in 0 until len) {
                val av = a.getOrElse(i) { 0 }
                val bv = b.getOrElse(i) { 0 }
                if (av != bv) return av > bv
            }
            return false
        }

        /** Returns [latest] if it is newer than [current] and not already [dismissed] (or superseded). */
        internal fun visibleUpdate(current: String, latest: String?, dismissed: String?): String? {
            val l = latest?.let(::normalizeTag) ?: return null
            if (!isNewer(l, current)) return null
            val d = dismissed?.let(::normalizeTag)
            if (d != null && !isNewer(l, d)) return null
            return l
        }

        private fun parseParts(v: String): List<Int>? {
            val clean = normalizeTag(v) ?: return null
            return clean.split('.').mapNotNull { it.toIntOrNull() }.takeIf { it.isNotEmpty() }
        }

        private fun fetchGitHubLatestTag(): String? {
            val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 5_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Duongondro-Android")
            }
            return try {
                if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                json.decodeFromString(GitHubRelease.serializer(), body).tag_name.takeIf { it.isNotBlank() }
            } finally {
                conn.disconnect()
            }
        }
    }
}
