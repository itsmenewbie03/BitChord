package com.music.bitchord.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * One artist entry of the SoundProof community database.
 *
 * [SoundProof](https://github.com/NuclearBlox/SoundProof-extension) collects
 * community votes on whether a music artist is AI-generated and publishes the
 * whole database as a daily dump. This is the shape of one row of
 * `artists.json`; the dump's combined `votes` field and the rest are ignored.
 *
 * [verified] is SoundProof's "manually reviewed" mark, not a verdict by itself:
 * a verified row can be on either side of the vote (Taylor Swift is verified and
 * human), so the side its votes lean to is what it says.
 */
@Serializable
data class SoundProofArtist(
    val id: String,
    val name: String,
    @SerialName("human_votes") val humanVotes: Int = 0,
    @SerialName("ai_votes") val aiVotes: Int = 0,
    val verified: Boolean = false,
) {
    val totalVotes: Int get() = humanVotes + aiVotes
}

/**
 * The one rule deciding whether a listed artist counts as AI.
 *
 * An artist is AI when it has at least [minimumVotes] community votes and at
 * least [minimumAiPercent] percent of them say AI. A manually reviewed entry
 * whose votes lean AI is a verdict of its own and blocks even below the vote
 * floor, which keeps a moderator-confirmed artist from waiting for a quorum.
 *
 * The defaults differ from Morphe's deliberately: 60% rather than 50%, so a
 * 50/50 split is not treated as AI. One vote is allowed because SoundProof is
 * still small; the listener can require a larger sample in settings.
 */
data class SoundProofPolicy(
    val minimumVotes: Int = DEFAULT_MINIMUM_VOTES,
    val minimumAiPercent: Int = DEFAULT_MINIMUM_AI_PERCENT,
) {
    init {
        require(minimumVotes >= 1) { "minimumVotes must be at least 1" }
        require(minimumAiPercent in 1..100) { "minimumAiPercent must be 1..100" }
    }

    fun isAi(artist: SoundProofArtist): Boolean {
        if (artist.aiVotes < 0 || artist.humanVotes < 0) return false
        val total = artist.totalVotes
        if (artist.verified && artist.aiVotes > artist.humanVotes) return true
        if (total < minimumVotes) return false
        // Integer cross-multiplication avoids rounding at the boundary.
        return artist.aiVotes.toLong() * 100 >= minimumAiPercent.toLong() * total
    }

    companion object {
        const val DEFAULT_MINIMUM_VOTES = 1
        const val DEFAULT_MINIMUM_AI_PERCENT = 60
    }
}

/** What the database says about one artist credit. */
enum class SoundProofVerdict { AI, HUMAN, UNKNOWN }

/**
 * The verdict for one credit, and the database entry it came from.
 *
 * [artist] is null for [SoundProofVerdict.UNKNOWN]. It is also the entry a
 * future artist sheet should show when the listener asks why a track was
 * hidden, so the match is kept rather than reduced to a boolean.
 */
data class SoundProofAssessment(
    val verdict: SoundProofVerdict,
    val artist: SoundProofArtist? = null,
) {
    val isAi: Boolean get() = verdict == SoundProofVerdict.AI
}

/**
 * Read-only index of a parsed SoundProof dump, keyed by SoundProof artist id.
 *
 * Ids are the artist name lowercased with every space replaced by a dash.
 * Punctuation and accents are kept, because they distinguish artists: `AC/DC`
 * and `AC DC` are not the same page. Matching is exact on that id, never a
 * substring, so a block for `Suno` does not take `Sunofficial` with it.
 *
 * The dump occasionally has a row whose id was derived from a name written
 * with unusual whitespace. A second index built from [SoundProofArtist.name]
 * catches the form YouTube Music shows, without letting the row's own id win
 * over another artist that already owns it.
 */
class SoundProofDirectory(artists: Collection<SoundProofArtist>) {

    private val artistsById: Map<String, SoundProofArtist>

    /** Ids derived from display names that are not already another artist's id. */
    private val aliasesById: Map<String, SoundProofArtist>

    init {
        val usable = artists.filter {
            it.id.isNotBlank() && it.name.isNotBlank() && it.aiVotes >= 0 && it.humanVotes >= 0
        }
        val byId = usable.associateBy { it.id }
        val aliases = HashMap<String, SoundProofArtist>()
        for (artist in usable) {
            val alias = SoundProof.artistId(artist.name) ?: continue
            if (alias !in byId && alias !in aliases) aliases[alias] = artist
        }
        artistsById = byId
        aliasesById = aliases
    }

    /** Entries in the database, not counting aliases. */
    val size: Int get() = artistsById.size

    /** The entry for [name], or null when the database has none. */
    fun find(name: String?): SoundProofArtist? {
        val id = SoundProof.artistId(name ?: return null) ?: return null
        return artistsById[id] ?: aliasesById[id]
    }

    /**
     * Decides one credit line such as "A, B & C feat. D".
     *
     * The whole credit is looked up first, because some database entries are
     * themselves duos ("Honey & Buck"). Only when the whole line is not listed
     * is it split, and a single AI artist among the parts is enough to mark the
     * track as AI.
     */
    fun assess(credit: String?, policy: SoundProofPolicy): SoundProofAssessment {
        val whole = find(credit)
        if (whole != null) {
            return SoundProofAssessment(if (policy.isAi(whole)) SoundProofVerdict.AI else SoundProofVerdict.HUMAN, whole)
        }
        val listed = SoundProof.splitCredit(credit ?: return SoundProofAssessment(SoundProofVerdict.UNKNOWN))
            .mapNotNull(::find)
        listed.firstOrNull(policy::isAi)?.let {
            return SoundProofAssessment(SoundProofVerdict.AI, it)
        }
        return listed.firstOrNull()
            ?.let { SoundProofAssessment(SoundProofVerdict.HUMAN, it) }
            ?: SoundProofAssessment(SoundProofVerdict.UNKNOWN)
    }
}

/**
 * The SoundProof dump itself: parsing, and the id rules every lookup uses.
 *
 * The file is downloaded and cached by the app at runtime, never bundled, so a
 * changed community verdict arrives with the next daily refresh rather than an
 * app update.
 */
object SoundProof {

    /** The daily dump of every artist SoundProof knows about. */
    const val DUMP_URL =
        "https://raw.githubusercontent.com/NuclearBlox/SoundProof-Dumps/main/data/artists.json"

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Parses the `artists.json` dump.
     *
     * A malformed file throws here, before the caller replaces its cached copy,
     * so a bad download cannot erase a good database. Individual rows with
     * impossible vote counts are dropped by [SoundProofDirectory] instead.
     */
    fun parse(text: String): SoundProofDirectory =
        SoundProofDirectory(json.decodeFromString<List<SoundProofArtist>>(text))

    /**
     * An artist name as SoundProof writes it.
     *
     * YouTube's auto-generated channels say "Artist - Topic"; that suffix is
     * not part of the artist's name, so it is removed. Runs of whitespace are
     * folded to one space for the same reason: the server derives its id from
     * this name, and `Hype   Raker` must not become its own artist.
     */
    fun displayName(raw: String): String =
        raw.trim()
            .replace(TOPIC_SUFFIX, "")
            .trim()
            .replace(WHITESPACE_RUN, " ")

    /**
     * The SoundProof id of an artist name as YouTube Music shows it.
     *
     * The id is the lowercased [displayName] with its spaces replaced by
     * dashes.
     */
    fun artistId(raw: String): String? =
        displayName(raw).lowercase(Locale.ROOT).replace(' ', '-').takeIf { it.isNotEmpty() }

    /**
     * Splits a credit such as "A, B & C feat. D" into artist names.
     *
     * Only separators that rarely appear inside one name are used. "+", "and"
     * and "with" are left alone: they are part of too many band names
     * ("Florence + the Machine").
     */
    fun splitCredit(credit: String): List<String> =
        credit.split(CREDIT_SEPARATOR)
            .map(String::trim)
            .filter(String::isNotEmpty)

    private val TOPIC_SUFFIX = Regex("\\s*-\\s*topic$", RegexOption.IGNORE_CASE)
    private val WHITESPACE_RUN = Regex("\\s+")
    private val CREDIT_SEPARATOR = Regex(
        "\\s*[,&]\\s*|\\s+(?:x|×|feat\\.?|ft\\.?|featuring|vs\\.?)\\s+",
        RegexOption.IGNORE_CASE,
    )
}
