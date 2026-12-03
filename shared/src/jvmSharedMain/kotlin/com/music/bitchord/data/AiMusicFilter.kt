package com.music.bitchord.data

import com.music.bitchord.data.innertube.InnertubeParser
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.normalizedArtistName
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import java.util.Locale

/**
 * One artist the listener blocked themselves.
 *
 * The channel id is the reliable half: names are shared by different people
 * (and change), while a channel is one page. It is null when the row that
 * offered the action carried no link — most home cards don't — and then the
 * name is what there is.
 */
@Serializable
data class BlockedArtist(
    val name: String,
    val channelId: String? = null,
)

/**
 * The one place that decides whether a track or artist is kept out of a
 * recommendation surface.
 *
 * ## What it is for
 *
 * YouTube Music will happily recommend AI-generated music, because its own
 * ranking has no opinion about who made a track. This filter is the listener's
 * opinion instead, applied only where the app is choosing for them: Home,
 * Quick Picks, radio/AutoPlay, Top Picks, playlist suggestions and the queues
 * those feed. Library pages, history, downloads and search stay exactly as they
 * were — the listener asked for those explicitly, and hiding a result there
 * would be answering a question they did not ask.
 *
 * Playback is the one place the rule is unconditional. A blocked track is
 * skipped wherever it came from, including a library row or an explicit
 * playlist, because "the listener asked for this album" does not mean they
 * asked to hear an artist they blocked. The optional aggressive UI mode does
 * not hide those rows either; it badges them so the skip is not a surprise.
 *
 * ## Two layers, one switch
 *
 * [State.enabled] governs the SoundProof community database ([setDataset]).
 * The listener's own blocks ([setUserBlocked]) always apply, even while
 * SoundProof is switched off: pressing "Block this artist" is an explicit
 * instruction, not a preference that needs another switch. With SoundProof off
 * and no personal blocks, every method here returns its input unchanged, so a
 * listener who never touches the feature sees no difference at all.
 *
 * ## Matching
 *
 * Personal blocks match by channel id when they have one, and otherwise by a
 * folded name. SoundProof only publishes names, so its entries match on the
 * SoundProof id: the lowercased name with spaces replaced by dashes, after
 * removing YouTube's " - Topic" suffix. That comparison is exact, never a
 * substring: a block for `Suno` must not take `Sunofficial` with it. A credit
 * line is looked up whole first, then split, so one AI collaborator is enough
 * to hide a track. That split applies to the listener's own name-only marks
 * too: a Recents row can say "Zrock PH, imusicPH" without carrying either
 * artist's channel link.
 */
object AiMusicFilter {

    /**
     * What the settings screen and Home's reloader watch.
     *
     * [revision] changes whenever the effective filter changes — the switch,
     * the SoundProof database, the thresholds or the personal blocklist — so a
     * collector can reload the surfaces that were built under the old rules
     * without having to compare the sets themselves.
     */
    data class State(
        val enabled: Boolean = false,
        val userBlocked: List<BlockedArtist> = emptyList(),
        val datasetSize: Int = 0,
        val datasetUpdated: String? = null,
        val minimumVotes: Int = SoundProofPolicy.DEFAULT_MINIMUM_VOTES,
        val minimumAiPercent: Int = SoundProofPolicy.DEFAULT_MINIMUM_AI_PERCENT,
        val revision: Long = 0,
    ) {
        /** Whether any rule at all can hide something right now. */
        val active: Boolean
            get() = userBlocked.isNotEmpty() || (enabled && datasetSize > 0)
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** The parsed SoundProof database, or null before a dump is installed. */
    @Volatile private var directory: SoundProofDirectory? = null

    /** The thresholds the community layer is currently using. */
    @Volatile private var policy = SoundProofPolicy()

    /** Folded names the listener blocked themselves. */
    @Volatile private var userNameKeys: Set<String> = emptySet()

    /** Channel ids the listener blocked themselves. */
    @Volatile private var userChannelIds: Set<String> = emptySet()

    /** Switches the SoundProof database on or off. Personal blocks are unaffected. */
    fun setEnabled(enabled: Boolean) {
        if (_state.value.enabled == enabled) return
        _state.update { it.copy(enabled = enabled, revision = it.revision + 1) }
    }

    /**
     * Installs a parsed SoundProof database.
     *
     * [size] is what the settings screen reports and defaults to the number of
     * usable entries in [directory].
     */
    fun setDataset(
        directory: SoundProofDirectory?,
        updated: String? = null,
        size: Int = directory?.size ?: 0,
    ) {
        this.directory = directory
        _state.update {
            it.copy(
                datasetSize = size,
                datasetUpdated = updated,
                revision = it.revision + 1,
            )
        }
    }

    /** Changes the vote floor and AI share used for SoundProof entries. */
    fun setPolicy(newPolicy: SoundProofPolicy) {
        if (policy == newPolicy) return
        policy = newPolicy
        _state.update {
            it.copy(
                minimumVotes = newPolicy.minimumVotes,
                minimumAiPercent = newPolicy.minimumAiPercent,
                revision = it.revision + 1,
            )
        }
    }

    /** Replaces the listener's own blocklist, as read back from disk. */
    fun setUserBlocked(blocked: List<BlockedArtist>) {
        val clean = blocked
            .filter { it.name.isNotBlank() || !it.channelId.isNullOrBlank() }
            .distinctBy(::identity)
            .sortedBy { it.name.lowercase(Locale.ROOT) }
        // A block with a channel id is decided by that id alone; only a block
        // with no channel behind it has to fall back to the name.
        val names = clean
            .filter { it.channelId.isNullOrBlank() }
            .mapNotNullTo(HashSet()) { normalizedKey(it.name) }
        val channels = clean.mapNotNullTo(HashSet()) { it.channelId?.trim()?.takeIf(String::isNotEmpty) }
        synchronized(this) {
            userNameKeys = names
            userChannelIds = channels
        }
        _state.update { it.copy(userBlocked = clean, revision = it.revision + 1) }
    }

    /**
     * Adds one artist to the listener's blocklist.
     *
     * Returns the entry that was added, or null when there was nothing to add
     * or the artist was already blocked. The caller persists the new
     * [State.userBlocked] list.
     */
    fun blockArtist(name: String, channelId: String? = null): BlockedArtist? {
        val cleanName = name.trim()
        val cleanId = channelId?.trim()?.takeIf(String::isNotEmpty)
        if (cleanName.isEmpty() && cleanId == null) return null
        val entry = BlockedArtist(cleanName.ifEmpty { cleanId!! }, cleanId)
        val current = _state.value.userBlocked
        if (current.any { identity(it) == identity(entry) }) return null
        setUserBlocked(current + entry)
        return entry
    }

    /** Removes one artist from the listener's blocklist. */
    fun unblockArtist(artist: BlockedArtist) {
        val current = _state.value.userBlocked
        val remaining = current.filterNot { identity(it) == identity(artist) }
        if (remaining.size != current.size) setUserBlocked(remaining)
    }

    /**
     * Removes the listener's own AI mark for [name].
     *
     * A name-only entry is an AI mark: "Block this artist" stores a channel id
     * whenever the row has one, while "Mark as AI" never does. An entry that
     * carries a channel id is an explicit block of that exact page and stays.
     * Returns true when an entry was removed, so the caller knows whether there
     * is anything to persist.
     */
    fun clearArtistAiMark(name: String): Boolean {
        val key = normalizedKey(name) ?: return false
        val current = _state.value.userBlocked
        val remaining = current.filterNot {
            it.channelId.isNullOrBlank() && normalizedKey(it.name) == key
        }
        if (remaining.size == current.size) return false
        setUserBlocked(remaining)
        return true
    }

    /**
     * Whether [name] (and, when known, [channelId]) is blocked.
     *
     * A personal block with a channel id is decided by the id alone. Otherwise
     * the name is folded and compared exactly. The SoundProof layer looks the
     * name up as an artist, or as a whole credit that may contain one.
     */
    fun isBlockedArtist(name: String?, channelId: String? = null): Boolean {
        val id = channelId?.trim()?.takeIf(String::isNotEmpty)
        if (id != null && id in userChannelIds) return true
        val key = name?.let(::normalizedKey)
        if (key != null && key in userNameKeys) return true
        if (!_state.value.enabled) return false
        val database = directory ?: return false
        return database.assess(name, policy).isAi
    }

    /** Whether this track is hidden. Local files are never touched. */
    fun blocks(song: Song): Boolean {
        if (!_state.value.active || song.localUri != null) return false
        if (isBlockedArtist(null, song.artistId)) return true
        if (song.artists.any { isBlockedArtist(it.name, it.browseId) }) return true
        return isBlockedCredit(song.artist)
    }

    /** [songs] without the blocked ones; the same list when nothing is hidden. */
    fun filterSongs(songs: List<Song>): List<Song> {
        if (!_state.value.active || songs.isEmpty()) return songs
        val kept = songs.filterNot(::blocks)
        return if (kept.size == songs.size) songs else kept
    }

    /**
     * Home's shelves without blocked artists and without any shelf left empty.
     *
     * History-like shelves are returned untouched: Recents, YouTube's "Listen
     * again" and anything with history in its name are the listener's own past,
     * not a recommendation, and the dedicated history surfaces are unfiltered
     * for the same reason.
     */
    fun filterShelves(shelves: List<HomeShelf>): List<HomeShelf> {
        if (!_state.value.active || shelves.isEmpty()) return shelves
        var changed = false
        val kept = shelves.mapNotNull { shelf ->
            if (shelf.isHistoryLike()) return@mapNotNull shelf
            val items = filterShelfItems(shelf.items)
            if (items === shelf.items) return@mapNotNull shelf
            changed = true
            if (items.isEmpty()) null else shelf.copy(items = items)
        }
        return if (changed) kept else shelves
    }

    /** [items] without the blocked cards; the same list when nothing is hidden. */
    fun filterShelfItems(items: List<ShelfItem>): List<ShelfItem> {
        if (!_state.value.active || items.isEmpty()) return items
        val kept = items.filterNot(::blocks)
        return if (kept.size == items.size) items else kept
    }

    /**
     * Whether one home card belongs to a blocked artist.
     *
     * An artist card is its title. Everything else — a track, album or playlist
     * card — names its artist in the subtitle, in the same "Artist • Release"
     * shape [InnertubeParser.artistFromSubtitle] already reads.
     */
    fun blocks(item: ShelfItem): Boolean {
        if (!_state.value.active) return false
        val channel = item.browseId?.takeIf { it.startsWith("UC") }
        // An artist card's id is exact: the title is one page, not a credit.
        if (channel != null) return isBlockedArtist(item.title, channel)
        val artist = InnertubeParser.artistFromSubtitle(item.subtitle)
        return isBlockedCredit(artist)
    }

    /**
     * Whether any artist named in one credit line is blocked.
     *
     * A row that links its artists is checked one ref at a time; a Recents row
     * usually carries no links at all, so the credit string is all there is.
     * The whole line is tried first — a listener may have blocked the duo
     * itself — then each part, because an AI mark is stored against the one
     * artist whose menu was used.
     */
    private fun isBlockedCredit(credit: String?): Boolean {
        if (credit.isNullOrBlank()) return false
        if (isBlockedArtist(credit)) return true
        return SoundProof.splitCredit(credit).any { isBlockedArtist(it) }
    }

    /**
     * The key both sides of a personal name comparison are folded to.
     *
     * A leading `@` is handle syntax, not part of a name; a `- Topic` suffix is
     * YouTube's own marker on an auto-generated artist channel; and the
     * separators allowed in handles are written as spaces so `@suno_ai` and
     * "Suno AI" meet in the middle.
     */
    private fun normalizedKey(raw: String): String? {
        val text = raw.trim()
            .removePrefix("@")
            .replace(TOPIC_SUFFIX, "")
            .replace(HANDLE_SEPARATORS, " ")
        return normalizedArtistName(text).takeIf { it.isNotEmpty() }
    }

    private fun identity(artist: BlockedArtist): String =
        artist.channelId?.trim()?.takeIf(String::isNotEmpty)?.let { "id:$it" }
            ?: "name:${normalizedKey(artist.name).orEmpty()}"

    private fun HomeShelf.isHistoryLike(): Boolean {
        val lower = title.lowercase(Locale.ROOT)
        return "recent" in lower || "history" in lower || "listen again" in lower
    }

    /** Handle separators, which carry no more meaning than a space. */
    private val HANDLE_SEPARATORS = Regex("[._\\-]+")

    /** YouTube's suffix on an auto-generated artist channel, e.g. "Suno - Topic". */
    private val TOPIC_SUFFIX = Regex("\\s*-\\s*topic$", RegexOption.IGNORE_CASE)
}
