package com.music.bitchord.data

import com.music.bitchord.data.DebugLog as Log
import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.time.Instant
import java.time.ZoneId

/**
 * Owns the SoundProof community database and the listener's own blocks.
 *
 * ## The community database
 *
 * [SoundProof](https://github.com/NuclearBlox/SoundProof-extension) is a
 * community-maintained database of music artists, each with votes saying
 * whether it makes AI-generated music. The daily dump is published under the
 * ODbL. It is *not* bundled with BitChord: a database this size is better fresh
 * than frozen into an APK, and its licence lets the project redistribute it but
 * not impose further restrictions on it. The file is downloaded once, cached in
 * the app's files directory, and refreshed daily while the filter is on.
 *
 * ## What is stored where
 *
 * The downloaded JSON lives in [FILE_NAME]; the time it was fetched and the
 * listener's own blocks live in [PREFS]. [AiMusicFilter] holds the parsed
 * directory and the thresholds, because that is what every recommendation call
 * reads. [PREFS] keeps its old name so the personal blocklist written by the
 * AiSList-era build survives this migration.
 *
 * ## Startup
 *
 * [init] is called once from `BitChordApplication`, after `AppSettings.init`.
 * The personal blocklist, the switch and the thresholds are installed
 * synchronously — all are tiny — while the cached dump is read and parsed on a
 * background thread. If the listener has the filter on, that background pass
 * also refreshes the dump when it is missing or more than [REFRESH_AFTER_MS]
 * old. Home's own reloader watches [AiMusicFilter.state] and rebuilds when the
 * parsed database lands, so the first page is never permanently unfiltered.
 */
object SoundProofBlocklist {

    private const val TAG = "BitChord"

    private const val PREFS = "ai_music_blocklist"
    private const val KEY_USER_BLOCKED = "user_blocked"
    private const val KEY_CACHED_AT = "soundproof_cached_at"
    private const val FILE_NAME = "soundproof_artists.json"

    /** A day: SoundProof publishes a fresh dump every day. */
    private const val REFRESH_AFTER_MS = 24L * 60 * 60 * 1000

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences

    @Volatile private var refreshing = false

    private val _refreshing = MutableStateFlow(false)

    /** Whether a download is in flight, for the settings row. */
    val refreshingFlow: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)

    /** The last download failure, or null after a success. */
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun init(context: Context) {
        if (this::appContext.isInitialized) return
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY_USER_BLOCKED, null)?.let { stored ->
            runCatching { json.decodeFromString<List<BlockedArtist>>(stored) }
                .onSuccess(AiMusicFilter::setUserBlocked)
                .onFailure { Log.w(TAG, "AI blocklist unreadable: ${it.message}") }
        }
        AiMusicFilter.setEnabled(AppSettings.aiMusicFilterEnabled.value)
        AiMusicFilter.setPolicy(currentPolicy())
        scope.launch {
            loadCached()
            // Follows the switch rather than only reading it once, so a
            // settings import or a change made elsewhere is picked up too.
            AppSettings.aiMusicFilterEnabled.collect { enabled ->
                AiMusicFilter.setEnabled(enabled)
                if (enabled) ensureDataset()
            }
        }
        scope.launch {
            combine(
                AppSettings.soundProofMinimumVotes,
                AppSettings.soundProofMinimumAiPercent,
            ) { votes, percent -> SoundProofPolicy(votes, percent) }
                .collect { AiMusicFilter.setPolicy(it) }
        }
    }

    /** Switches the community database on or off. Personal blocks are unaffected. */
    fun setEnabled(enabled: Boolean) {
        AppSettings.setAiMusicFilterEnabled(enabled)
        AiMusicFilter.setEnabled(enabled)
        if (enabled) ensureDataset()
    }

    /**
     * Downloads the SoundProof dump and installs it.
     *
     * Safe to call from the settings row: a second call while one is running is
     * ignored, and a failure leaves the previously cached database in place.
     */
    fun refresh() {
        if (refreshing || !this::appContext.isInitialized) return
        refreshing = true
        _refreshing.value = true
        _lastError.value = null
        scope.launch {
            try {
                val request = Request.Builder()
                    .url(SoundProof.DUMP_URL)
                    .header("User-Agent", "BitChord")
                    .build()
                val text = Http.client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    response.body?.string() ?: error("empty response")
                }
                val directory = SoundProof.parse(text)
                if (directory.size == 0) error("the SoundProof database came back empty")

                val target = File(appContext.filesDir, FILE_NAME)
                val temp = File(appContext.filesDir, "$FILE_NAME.tmp")
                temp.writeText(text)
                if (!temp.renameTo(target)) {
                    target.delete()
                    check(temp.renameTo(target)) { "could not replace the cached SoundProof database" }
                }

                val fetchedAt = System.currentTimeMillis()
                prefs.edit().putLong(KEY_CACHED_AT, fetchedAt).apply()
                AiMusicFilter.setDataset(directory, dateOf(fetchedAt))
                Log.i(TAG, "SoundProof installed: ${directory.size} artists")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _lastError.value = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "SoundProof refresh failed: ${e.message}")
            } finally {
                refreshing = false
                _refreshing.value = false
            }
        }
    }

    /**
     * Blocks one artist for this listener, from a song's menu.
     *
     * The block applies immediately, whether or not SoundProof is on; that is
     * what makes the row honest. Returns null when the artist was already
     * blocked.
     */
    fun blockArtist(name: String, channelId: String? = null): BlockedArtist? {
        val entry = AiMusicFilter.blockArtist(name, channelId) ?: return null
        persistUserBlocked()
        return entry
    }

    /**
     * Marks one artist as AI for this listener, from a song's menu.
     *
     * Stored by name, not channel: SoundProof's own vote is keyed on the artist
     * name, and a Recents card usually carries no channel link, so a block made
     * with an id alone would leave that row unbadged. The mark applies before
     * this returns; the matching community vote is sent by the caller.
     */
    fun markArtistAsAi(name: String): BlockedArtist? = blockArtist(name, channelId = null)

    /**
     * Clears this listener's name-only AI mark for one artist.
     *
     * The matching community vote is sent by the caller. A block made with
     * "Block this artist" carries a channel id and stays: that row is an
     * explicit instruction about one page, not a SoundProof verdict.
     */
    fun clearArtistAiMark(name: String): Boolean {
        val changed = AiMusicFilter.clearArtistAiMark(name)
        if (changed) persistUserBlocked()
        return changed
    }

    /** Removes one artist from the listener's own blocklist. */
    fun unblockArtist(artist: BlockedArtist) {
        AiMusicFilter.unblockArtist(artist)
        persistUserBlocked()
    }

    private fun currentPolicy() = SoundProofPolicy(
        minimumVotes = AppSettings.soundProofMinimumVotes.value,
        minimumAiPercent = AppSettings.soundProofMinimumAiPercent.value,
    )

    private fun ensureDataset() {
        if (!this::prefs.isInitialized) return
        val fetchedAt = prefs.getLong(KEY_CACHED_AT, 0L)
        val fresh = fetchedAt > 0 && System.currentTimeMillis() - fetchedAt < REFRESH_AFTER_MS
        val cached = File(appContext.filesDir, FILE_NAME).isFile
        if (!fresh || !cached) refresh()
    }

    private fun loadCached() {
        val file = File(appContext.filesDir, FILE_NAME)
        if (!file.isFile) return
        val directory = runCatching { SoundProof.parse(file.readText()) }
            .onFailure { Log.w(TAG, "cached SoundProof database unreadable: ${it.message}") }
            .getOrNull()
            ?: return
        if (directory.size == 0) return
        val fetchedAt = prefs.getLong(KEY_CACHED_AT, file.lastModified())
        AiMusicFilter.setDataset(directory, dateOf(fetchedAt))
    }

    private fun persistUserBlocked() {
        if (!this::prefs.isInitialized) return
        runCatching { json.encodeToString(AiMusicFilter.state.value.userBlocked) }
            .onSuccess { prefs.edit().putString(KEY_USER_BLOCKED, it).apply() }
            .onFailure { Log.w(TAG, "AI blocklist not saved: ${it.message}") }
    }

    private fun dateOf(epochMillis: Long): String =
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).toLocalDate().toString()
}
