package com.music.bitchord.data

import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AiMusicFilterTest {

    @BeforeTest
    fun reset() {
        AiMusicFilter.setEnabled(false)
        AiMusicFilter.setDataset(null)
        AiMusicFilter.setPolicy(SoundProofPolicy())
        AiMusicFilter.setUserBlocked(emptyList())
    }

    @AfterTest
    fun clear() = reset()

    private fun artist(name: String, ai: Int = 0, human: Int = 0, verified: Boolean = false) =
        SoundProofArtist(
            id = SoundProof.artistId(name)!!,
            name = name,
            aiVotes = ai,
            humanVotes = human,
            verified = verified,
        )

    private fun install(vararg artists: SoundProofArtist) {
        AiMusicFilter.setDataset(SoundProofDirectory(artists.toList()))
    }

    private fun song(
        artist: String,
        artistId: String? = null,
        artists: List<ArtistRef> = emptyList(),
        localUri: String? = null,
    ) = Song(
        videoId = "video-${artist.hashCode()}",
        title = "A song",
        artist = artist,
        thumbnailUrl = null,
        artistId = artistId,
        artists = artists,
        localUri = localUri,
    )

    private fun item(
        title: String,
        subtitle: String = "Artist",
        videoId: String? = null,
        browseId: String? = null,
    ) = ShelfItem(
        title = title,
        subtitle = subtitle,
        thumbnailUrl = null,
        videoId = videoId,
        browseId = browseId,
    )

    @Test
    fun `disabled with no personal blocks returns the same list`() {
        val songs = listOf(song("Suno"))
        assertSame(songs, AiMusicFilter.filterSongs(songs))
    }

    @Test
    fun `a disabled SoundProof database does not filter even when installed`() {
        install(artist("Suno AI", ai = 5))
        AiMusicFilter.setEnabled(false)
        val songs = listOf(song("Suno AI"))
        assertSame(songs, AiMusicFilter.filterSongs(songs))
    }

    @Test
    fun `a Topic channel matches the database name`() {
        install(artist("HypeRaker", ai = 1))
        AiMusicFilter.setEnabled(true)

        assertTrue(AiMusicFilter.blocks(song("HypeRaker - Topic")))
    }

    @Test
    fun `community names match exactly, never as a substring`() {
        install(
            artist("Suno", ai = 5),
            artist("Tyler, The Creator", ai = 5),
        )
        AiMusicFilter.setEnabled(true)

        assertTrue(AiMusicFilter.blocks(song("Suno")))
        assertTrue(AiMusicFilter.blocks(song("SUNO")))
        assertTrue(AiMusicFilter.blocks(song("Suno - Topic")))
        // Exact ids only: a listed Suno must not take Sunofficial.
        assertFalse(AiMusicFilter.blocks(song("Sunofficial")))
        assertTrue(AiMusicFilter.blocks(song("Tyler, The Creator")))
    }

    @Test
    fun `a human-majority SoundProof entry is not blocked`() {
        install(artist("A Real Band", ai = 1, human = 3))
        AiMusicFilter.setEnabled(true)

        assertFalse(AiMusicFilter.blocks(song("A Real Band")))
    }

    @Test
    fun `a 50-50 split is not AI until the share is lowered`() {
        install(artist("Split Verdict", ai = 1, human = 1))
        AiMusicFilter.setEnabled(true)

        assertFalse(AiMusicFilter.blocks(song("Split Verdict")))
        AiMusicFilter.setPolicy(SoundProofPolicy(minimumAiPercent = 50))
        assertTrue(AiMusicFilter.blocks(song("Split Verdict")))
    }

    @Test
    fun `the vote floor is respected`() {
        install(artist("One Vote", ai = 1), artist("Verified AI", ai = 1, verified = true))
        AiMusicFilter.setEnabled(true)

        assertTrue(AiMusicFilter.blocks(song("One Vote")))
        AiMusicFilter.setPolicy(SoundProofPolicy(minimumVotes = 3))
        assertFalse(AiMusicFilter.blocks(song("One Vote")))
        assertTrue(AiMusicFilter.blocks(song("Verified AI")))
    }

    @Test
    fun `a duo entry is matched as a whole before its parts`() {
        install(
            artist("Honey & Buck", ai = 5),
            artist("Honey", human = 5),
            artist("Buck", human = 5),
        )
        AiMusicFilter.setEnabled(true)

        assertTrue(AiMusicFilter.blocks(song("Honey & Buck")))
    }

    @Test
    fun `a second credited artist is enough to hide the track`() {
        install(artist("Ghostwriter", ai = 5), artist("Real Artist", human = 5))
        AiMusicFilter.setEnabled(true)
        val track = song(
            artist = "Real Artist, Ghostwriter",
            artists = listOf(
                ArtistRef("Real Artist", "UC_REAL"),
                ArtistRef("Ghostwriter", "UC_GHOST"),
            ),
        )
        assertTrue(AiMusicFilter.blocks(track))
    }

    @Test
    fun `a name-only mark hides a two-artist credit with no artist links`() {
        AiMusicFilter.setUserBlocked(listOf(BlockedArtist("Zrock PH")))
        val track = song("Zrock PH, imusicPH")

        assertTrue(AiMusicFilter.blocks(track))
    }

    @Test
    fun `a name-only mark badges a two-artist Recents row`() {
        AiMusicFilter.setUserBlocked(listOf(BlockedArtist("Zrock PH")))
        val track = item(
            title = "Walang Yamang Sa Mundong Mas Hihigit",
            subtitle = "Zrock PH, imusicPH • Song",
        )

        assertTrue(AiMusicFilter.blocks(track))
    }

    @Test
    fun `clearing an AI mark leaves a channel block in place`() {
        AiMusicFilter.setUserBlocked(
            listOf(
                BlockedArtist("Suno", "UC_SUNO"),
                BlockedArtist("Ghostwriter"),
            ),
        )

        assertTrue(AiMusicFilter.clearArtistAiMark("  ghostwriter "))

        assertFalse(AiMusicFilter.blocks(song("Ghostwriter")))
        assertTrue(AiMusicFilter.blocks(song("Something Else", artistId = "UC_SUNO")))
        assertTrue(AiMusicFilter.state.value.userBlocked.none { it.channelId == null })
    }

    @Test
    fun `clearing an absent AI mark reports no change`() {
        AiMusicFilter.setUserBlocked(listOf(BlockedArtist("Suno", "UC_SUNO")))

        assertFalse(AiMusicFilter.clearArtistAiMark("Suno"))
        assertTrue(AiMusicFilter.blocks(song("Anything", artistId = "UC_SUNO")))
    }

    @Test
    fun `personal blocks apply while SoundProof is off`() {
        AiMusicFilter.setUserBlocked(listOf(BlockedArtist("Suno")))
        AiMusicFilter.setEnabled(false)

        assertTrue(AiMusicFilter.blocks(song("SUNO")))
        assertFalse(AiMusicFilter.blocks(song("Suno AI")))
    }

    @Test
    fun `a personal block with a channel id is decided by the id`() {
        AiMusicFilter.setUserBlocked(listOf(BlockedArtist("Suno", "UC_SUNO")))

        assertTrue(AiMusicFilter.blocks(song("Someone Else", artistId = "UC_SUNO")))
        assertFalse(AiMusicFilter.blocks(song("Suno", artistId = "UC_OTHER")))
    }

    @Test
    fun `a personal block hides a collab through its credited artists`() {
        AiMusicFilter.setUserBlocked(listOf(BlockedArtist("Ghostwriter")))
        val track = song(
            artist = "Real Artist, Ghostwriter",
            artists = listOf(
                ArtistRef("Real Artist", "UC_REAL"),
                ArtistRef("Ghostwriter", "UC_GHOST"),
            ),
        )
        assertTrue(AiMusicFilter.blocks(track))
    }

    @Test
    fun `local files are never hidden`() {
        AiMusicFilter.setUserBlocked(listOf(BlockedArtist("Suno")))
        assertFalse(AiMusicFilter.blocks(song("Suno", localUri = "file:///music/suno.flac")))
    }

    @Test
    fun `home shelves lose blocked cards but history-like shelves are untouched`() {
        AiMusicFilter.setUserBlocked(listOf(BlockedArtist("Suno")))
        val blockedArtist = item("Suno", browseId = "UC_SUNO")
        val blockedTrack = item("Generated", "Suno • Track", videoId = "vid")
        val keptArtist = item("Real", browseId = "UC_REAL")
        val history = HomeShelf("Listen again", listOf(blockedArtist, blockedTrack))

        val mixed = HomeShelf("Made for you", listOf(blockedArtist, keptArtist))
        val onlyBlocked = HomeShelf("New releases", listOf(blockedTrack))
        val shelves = AiMusicFilter.filterShelves(listOf(mixed, onlyBlocked, history))

        assertEquals(listOf("Made for you", "Listen again"), shelves.map { it.title })
        assertEquals(listOf("Real"), shelves[0].items.map { it.title })
        assertEquals(listOf("Suno", "Generated"), shelves[1].items.map { it.title })
    }

    @Test
    fun `a history row stays but still reports blocked so it can be badged`() {
        AiMusicFilter.setUserBlocked(listOf(BlockedArtist("Suno")))
        val track = item("Generated", "Suno • Track")
        val recents = HomeShelf("Recents", listOf(track))

        assertEquals(1, AiMusicFilter.filterShelves(listOf(recents)).single().items.size)
        assertTrue(AiMusicFilter.blocks(track))
    }

    @Test
    fun `the state reports the thresholds and bumps its revision`() {
        AiMusicFilter.setPolicy(SoundProofPolicy(minimumVotes = 3, minimumAiPercent = 70))
        val state = AiMusicFilter.state.value
        assertEquals(3, state.minimumVotes)
        assertEquals(70, state.minimumAiPercent)

        val before = state.revision
        AiMusicFilter.setPolicy(SoundProofPolicy(minimumVotes = 5, minimumAiPercent = 80))
        assertTrue(AiMusicFilter.state.value.revision > before)
    }
}
