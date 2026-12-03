package com.music.bitchord.data

import com.music.bitchord.data.DebugLog as Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * What SoundProof currently says about one artist, read live rather than from
 * the daily dump.
 *
 * [myCurrentVote] is `"ai"`, `"human"` or null. SoundProof has no accounts: it
 * tells voters apart by IP address, which is also why [myCurrentVote] is the
 * only way to know whether asking for the same side again would remove a vote
 * instead of adding one.
 */
@Serializable
data class SoundProofLiveStatus(
    @SerialName("out_human") val humanVotes: Int = 0,
    @SerialName("out_ai") val aiVotes: Int = 0,
    @SerialName("out_verified") val verified: Boolean = false,
    @SerialName("my_current_vote") val myCurrentVote: String? = null,
)

/** What happened when the listener marked one artist as AI or human in SoundProof. */
enum class SoundProofVoteResult {
    /** The vote was recorded. */
    ACCEPTED,

    /** This IP already voted that side, and voting again would have removed it. */
    ALREADY_VOTED,

    /** SoundProof reviewed the artist; its vote counts are locked. */
    VERIFIED,

    /** The request could not be sent or was refused. */
    FAILED,
}

/**
 * The write side of SoundProof: read one artist's live status, then vote.
 *
 * The daily dump stays the only source for skipping, so ordinary playback
 * never sends anything. This client runs only when the listener explicitly
 * marks an artist as AI or human.
 *
 * A vote is a toggle on the server: asking for the same side twice removes the
 * vote. [markAi] and [markHuman] therefore read the status first and leave an
 * existing vote on that side alone. They also refuse to vote on a verified
 * artist, matching the SoundProof extension and Morphe. A failed status read
 * does not stop the attempt: the artist may simply not be in the database yet.
 *
 * [baseUrl] and [client] are injectable so the request shape and the lock rules
 * can be tested without touching the live community database.
 */
class SoundProofVoteClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val client: OkHttpClient = defaultClient,
) {

    private val json = Json { ignoreUnknownKeys = true }

    /** Casts an AI vote for [artistName], or reports why it did not. */
    fun markAi(artistName: String): SoundProofVoteResult = vote(artistName, AI)

    /**
     * Casts a human vote for [artistName], or reports why it did not.
     *
     * This is also how a mistaken AI vote is withdrawn: the server replaces a
     * vote from the other side rather than adding a second one.
     */
    fun markHuman(artistName: String): SoundProofVoteResult = vote(artistName, HUMAN)

    /**
     * Serialised because the server's vote is a toggle: two quick taps must not
     * both read "no vote" and then remove each other's vote. The second waits
     * for the first and sees it on the status read.
     */
    @Synchronized
    private fun vote(artistName: String, side: String): SoundProofVoteResult {
        val name = SoundProof.displayName(artistName)
        if (name.isEmpty()) return SoundProofVoteResult.FAILED

        val status = runCatching { fetchStatus(name) }
            .onFailure { Log.w(TAG, "SoundProof status unavailable: ${it.message}") }
            .getOrNull()
        if (status?.verified == true) return SoundProofVoteResult.VERIFIED
        if (status?.myCurrentVote == side) return SoundProofVoteResult.ALREADY_VOTED

        return try {
            val body = buildJsonObject {
                put("artist_id_input", name)
                put("vote_type_input", side)
                put("platform_input", PLATFORM)
            }.toString()
            if (isAccepted(post(VOTE_FUNCTION, body))) {
                SoundProofVoteResult.ACCEPTED
            } else {
                SoundProofVoteResult.FAILED
            }
        } catch (e: Exception) {
            Log.w(TAG, "SoundProof vote failed: ${e.message}")
            SoundProofVoteResult.FAILED
        }
    }

    /**
     * The artist's live status, or null when SoundProof has no row for it.
     *
     * The extension sends the name lowercased and trims it, so this does too.
     * Getting the case wrong would look like "no row", which would skip both
     * the verified lock and the existing-vote check.
     */
    fun fetchStatus(artistName: String): SoundProofLiveStatus? {
        val name = SoundProof.displayName(artistName).lowercase(Locale.ROOT)
        if (name.isEmpty()) return null
        val body = buildJsonObject {
            put("target_id", name)
            put("platform_input", PLATFORM)
        }.toString()
        val element = json.parseToJsonElement(post(STATUS_FUNCTION, body))
        // Supabase returns a one-row array, but the extension also handles a
        // bare object; accepting both keeps the lock working either way.
        val row = when (element) {
            is JsonArray -> element.firstOrNull()
            is JsonObject -> element
            else -> null
        } ?: return null
        return json.decodeFromJsonElement(SoundProofLiveStatus.serializer(), row)
    }

    private fun isAccepted(response: String): Boolean {
        val trimmed = response.trim()
        return trimmed == "\"SUCCESS\"" || trimmed == "SUCCESS"
    }

    private fun post(function: String, body: String): String {
        val request = Request.Builder()
            .url(baseUrl + function)
            .header("apikey", PUBLISHABLE_KEY)
            .header("Authorization", "Bearer $PUBLISHABLE_KEY")
            .header("Accept", "application/json")
            .post(body.toRequestBody(JSON_TYPE))
            .build()
        return client.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) {
                error("SoundProof $function failed: HTTP ${response.code} ${text.take(200)}")
            }
            text
        }
    }

    companion object {
        /** SoundProof's public Supabase REST endpoint. */
        const val DEFAULT_BASE_URL = "https://solsneywdlhvwbtghopw.supabase.co/rest/v1/rpc/"

        /** Public client key of the SoundProof extension, meant to ship in clients. */
        private const val PUBLISHABLE_KEY = "sb_publishable_dlFufI-1QXA4VJdGoMWxMw_ouWHyl3k"

        /** SoundProof's platform for music services, as opposed to `video`. */
        private const val PLATFORM = "music"
        private const val AI = "ai"
        private const val HUMAN = "human"
        private const val STATUS_FUNCTION = "get_artist_status"
        private const val VOTE_FUNCTION = "handle_vote"
        private const val TAG = "BitChord"

        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

        private val defaultClient: OkHttpClient by lazy {
            Http.transportClient.newBuilder()
                .callTimeout(15, TimeUnit.SECONDS)
                .build()
        }
    }
}

/** The app-facing entry point: the blocking request, moved off the main thread. */
object SoundProofVote {
    private val client = SoundProofVoteClient()

    suspend fun markAi(artistName: String): SoundProofVoteResult =
        withContext(Dispatchers.IO) { client.markAi(artistName) }

    suspend fun markHuman(artistName: String): SoundProofVoteResult =
        withContext(Dispatchers.IO) { client.markHuman(artistName) }
}
