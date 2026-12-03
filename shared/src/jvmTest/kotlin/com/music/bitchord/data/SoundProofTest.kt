package com.music.bitchord.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SoundProofTest {

    private fun artist(
        name: String,
        ai: Int = 0,
        human: Int = 0,
        verified: Boolean = false,
        id: String = SoundProof.artistId(name)!!,
    ) = SoundProofArtist(id = id, name = name, aiVotes = ai, humanVotes = human, verified = verified)

    @Test
    fun `the id is the lowercased name with spaces replaced by dashes`() {
        assertEquals("hyperaker", SoundProof.artistId("HypeRaker - Topic"))
        assertEquals("hype-raker", SoundProof.artistId("  Hype   Raker  "))
        assertEquals("tyler,-the-creator", SoundProof.artistId("Tyler, The Creator"))
        assertEquals("ac/dc", SoundProof.artistId("AC/DC"))
        assertEquals("@suno_ai", SoundProof.artistId("@suno_ai"))
        assertNull(SoundProof.artistId("   "))
        assertNull(SoundProof.artistId("- Topic"))
    }

    @Test
    fun `the display name drops the topic suffix and extra whitespace`() {
        assertEquals("HypeRaker", SoundProof.displayName("  HypeRaker - Topic  "))
        assertEquals("Hype Raker", SoundProof.displayName("Hype   Raker"))
        assertEquals("", SoundProof.displayName(" - Topic "))
    }

    @Test
    fun `a single vote at sixty percent blocks and a tie does not`() {
        val policy = SoundProofPolicy()
        assertTrue(policy.isAi(artist("Solo", ai = 1)))
        assertFalse(policy.isAi(artist("Tie", ai = 1, human = 1)))
        assertTrue(policy.isAi(artist("Clear majority", ai = 3, human = 2)))
        assertFalse(policy.isAi(artist("Just under", ai = 3, human = 3)))
    }

    @Test
    fun `the vote floor and share are both required`() {
        val strict = SoundProofPolicy(minimumVotes = 3, minimumAiPercent = 60)
        assertFalse(strict.isAi(artist("One vote", ai = 1)))
        assertTrue(strict.isAi(artist("Three votes", ai = 3)))
        assertFalse(strict.isAi(artist("Mostly human", ai = 1, human = 2)))
        assertTrue(strict.isAi(artist("Sixty percent", ai = 3, human = 2)))
        assertFalse(SoundProofPolicy(minimumVotes = 3, minimumAiPercent = 61).isAi(artist("Sixty", ai = 3, human = 2)))
    }

    @Test
    fun `a manually reviewed AI entry blocks below the vote floor`() {
        val strict = SoundProofPolicy(minimumVotes = 10, minimumAiPercent = 90)
        assertTrue(strict.isAi(artist("Reviewed AI", ai = 1, verified = true)))
        assertTrue(strict.isAi(artist("Reviewed split", ai = 2, human = 1, verified = true)))
        assertFalse(strict.isAi(artist("Reviewed human", human = 2, verified = true)))
    }

    @Test
    fun `impossible vote counts are never AI and are dropped from the directory`() {
        val bad = artist("Broken", ai = -4, human = 0)
        assertFalse(SoundProofPolicy().isAi(bad))
        assertEquals(0, SoundProofDirectory(listOf(bad)).size)
    }

    @Test
    fun `the whole credit wins over splitting it`() {
        val directory = SoundProofDirectory(
            listOf(
                artist("Honey & Buck", ai = 5),
                artist("Honey", human = 4),
                artist("Buck", human = 4),
            ),
        )
        val verdict = directory.assess("Honey & Buck", SoundProofPolicy())
        assertEquals(SoundProofVerdict.AI, verdict.verdict)
        assertEquals("Honey & Buck", verdict.artist?.name)
    }

    @Test
    fun `one AI collaborator hides the credit`() {
        val directory = SoundProofDirectory(
            listOf(
                artist("Real Artist", human = 3),
                artist("Ghostwriter", ai = 3),
            ),
        )
        assertEquals(SoundProofVerdict.AI, directory.assess("Real Artist, Ghostwriter", SoundProofPolicy()).verdict)
        assertEquals(SoundProofVerdict.AI, directory.assess("Real Artist feat. Ghostwriter", SoundProofPolicy()).verdict)
        assertEquals(SoundProofVerdict.HUMAN, directory.assess("Real Artist", SoundProofPolicy()).verdict)
        assertEquals(SoundProofVerdict.UNKNOWN, directory.assess("Nobody Listed", SoundProofPolicy()).verdict)
    }

    @Test
    fun `matching is exact and ignores the topic suffix`() {
        val directory = SoundProofDirectory(listOf(artist("Suno", ai = 5)))
        assertTrue(directory.assess("Suno - Topic", SoundProofPolicy()).isAi)
        assertTrue(directory.assess("SUNO", SoundProofPolicy()).isAi)
        assertFalse(directory.assess("Sunofficial", SoundProofPolicy()).isAi)
        assertFalse(directory.assess("Sun", SoundProofPolicy()).isAi)
    }

    @Test
    fun `a display-name alias catches rows with unusual whitespace`() {
        val directory = SoundProofDirectory(
            listOf(
                SoundProofArtist(
                    id = "tony------diffraction-beatz",
                    name = "tony      diffraction beatz",
                    aiVotes = 5,
                ),
            ),
        )
        assertTrue(directory.assess("Tony Diffraction Beatz", SoundProofPolicy()).isAi)
    }

    @Test
    fun `the dump parser reads the fields BitChord uses`() {
        val directory = SoundProof.parse(
            """
            [
              {
                "id": "suno-ai",
                "name": "Suno AI",
                "verified": false,
                "votes": 2,
                "human_votes": 1,
                "ai_votes": 3,
                "created_at": "2026-11-09T04:57:21Z",
                "platform": "music"
              },
              {
                "id": "daft-punk",
                "name": "Daft Punk",
                "verified": true,
                "human_votes": 2,
                "ai_votes": 0
              }
            ]
            """.trimIndent(),
        )
        assertEquals(2, directory.size)
        assertEquals(3, directory.find("Suno AI")?.aiVotes)
        assertEquals(1, directory.find("Suno AI")?.humanVotes)
        assertEquals(true, directory.find("Daft Punk")?.verified)
    }

    @Test
    fun `a malformed dump fails instead of replacing the cache`() {
        assertFailsWith<Exception> { SoundProof.parse("this is not the dump") }
    }
}
