package com.music.bitchord.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SoundProofVoteTest {

    private lateinit var server: MockWebServer
    private lateinit var client: SoundProofVoteClient

    @BeforeTest
    fun start() {
        server = MockWebServer()
        server.start()
        client = SoundProofVoteClient(
            baseUrl = server.url("/rest/v1/rpc/").toString(),
            client = OkHttpClient(),
        )
    }

    @AfterTest
    fun stop() = server.shutdown()

    private fun status(json: String) = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody(json)

    private fun success() = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody("\"SUCCESS\"")

    private fun nextRequest(): RecordedRequest? = server.takeRequest(1, TimeUnit.SECONDS)

    @Test
    fun `an AI vote is posted with the artist name and music platform`() {
        server.enqueue(status("[]"))
        server.enqueue(success())

        assertEquals(SoundProofVoteResult.ACCEPTED, client.markAi("Suno AI"))

        val lookup = nextRequest()!!
        assertEquals("/rest/v1/rpc/get_artist_status", lookup.path)
        val lookupBody = Json.parseToJsonElement(lookup.body.readUtf8()).jsonObject
        assertEquals("suno ai", lookupBody.getValue("target_id").jsonPrimitive.content)
        val vote = nextRequest()!!
        assertEquals("/rest/v1/rpc/handle_vote", vote.path)
        assertEquals("POST", vote.method)
        val body = Json.parseToJsonElement(vote.body.readUtf8()).jsonObject
        assertEquals("Suno AI", body.getValue("artist_id_input").jsonPrimitive.content)
        assertEquals("ai", body.getValue("vote_type_input").jsonPrimitive.content)
        assertEquals("music", body.getValue("platform_input").jsonPrimitive.content)
    }

    @Test
    fun `a human vote is posted with the artist name and music platform`() {
        server.enqueue(status("[]"))
        server.enqueue(success())

        assertEquals(SoundProofVoteResult.ACCEPTED, client.markHuman("Suno AI"))

        val lookup = nextRequest()!!
        assertEquals("/rest/v1/rpc/get_artist_status", lookup.path)
        val lookupBody = Json.parseToJsonElement(lookup.body.readUtf8()).jsonObject
        assertEquals("suno ai", lookupBody.getValue("target_id").jsonPrimitive.content)
        val vote = nextRequest()!!
        assertEquals("/rest/v1/rpc/handle_vote", vote.path)
        val body = Json.parseToJsonElement(vote.body.readUtf8()).jsonObject
        assertEquals("Suno AI", body.getValue("artist_id_input").jsonPrimitive.content)
        assertEquals("human", body.getValue("vote_type_input").jsonPrimitive.content)
        assertEquals("music", body.getValue("platform_input").jsonPrimitive.content)
    }

    @Test
    fun `an existing human vote is left alone so it is not toggled off`() {
        server.enqueue(
            status("""[{"out_human":2,"out_ai":0,"out_verified":false,"my_current_vote":"human"}]"""),
        )

        assertEquals(SoundProofVoteResult.ALREADY_VOTED, client.markHuman("Suno AI"))
        assertEquals("/rest/v1/rpc/get_artist_status", nextRequest()!!.path)
        assertNull(nextRequest(), "voting the same side twice would remove the vote")
    }

    @Test
    fun `a verified artist is not voted on as human`() {
        server.enqueue(
            status("""[{"out_human":1,"out_ai":0,"out_verified":true,"my_current_vote":null}]"""),
        )

        assertEquals(SoundProofVoteResult.VERIFIED, client.markHuman("Taylor Swift"))
        assertEquals("/rest/v1/rpc/get_artist_status", nextRequest()!!.path)
        assertNull(nextRequest(), "a locked artist must not receive a vote")
    }

    @Test
    fun `an AI vote is replaced by a human vote`() {
        server.enqueue(
            status("""[{"out_human":0,"out_ai":2,"out_verified":false,"my_current_vote":"ai"}]"""),
        )
        server.enqueue(success())

        assertEquals(SoundProofVoteResult.ACCEPTED, client.markHuman("Suno AI"))
        assertEquals("/rest/v1/rpc/get_artist_status", nextRequest()!!.path)
        val vote = nextRequest()!!
        assertEquals("/rest/v1/rpc/handle_vote", vote.path)
        assertEquals(
            "human",
            Json.parseToJsonElement(vote.body.readUtf8())
                .jsonObject.getValue("vote_type_input").jsonPrimitive.content,
        )
    }

    @Test
    fun `a blank name is never sent for a human vote`() {
        assertEquals(SoundProofVoteResult.FAILED, client.markHuman("   "))
        assertNull(nextRequest())
    }

    @Test
    fun `a verified artist is not voted on`() {
        server.enqueue(
            status("""[{"out_human":1,"out_ai":0,"out_verified":true,"my_current_vote":null}]"""),
        )

        assertEquals(SoundProofVoteResult.VERIFIED, client.markAi("Taylor Swift"))
        assertEquals("/rest/v1/rpc/get_artist_status", nextRequest()!!.path)
        assertNull(nextRequest(), "a locked artist must not receive a vote")
    }

    @Test
    fun `an existing AI vote is left alone so it is not toggled off`() {
        server.enqueue(
            status("""[{"out_human":0,"out_ai":2,"out_verified":false,"my_current_vote":"ai"}]"""),
        )

        assertEquals(SoundProofVoteResult.ALREADY_VOTED, client.markAi("Suno AI"))
        assertEquals("/rest/v1/rpc/get_artist_status", nextRequest()!!.path)
        assertNull(nextRequest(), "voting the same side twice would remove the vote")
    }

    @Test
    fun `a verified artist is locked even when the row comes back as an object`() {
        server.enqueue(
            status("""{"out_human":1,"out_ai":0,"out_verified":true,"my_current_vote":null}"""),
        )

        assertEquals(SoundProofVoteResult.VERIFIED, client.markAi("Taylor Swift"))
        assertEquals("/rest/v1/rpc/get_artist_status", nextRequest()!!.path)
        assertNull(nextRequest(), "a locked artist must not receive a vote")
    }

    @Test
    fun `a messy name is folded before it is looked up and voted on`() {
        server.enqueue(status("[]"))
        server.enqueue(success())

        assertEquals(SoundProofVoteResult.ACCEPTED, client.markAi("  Hype   Raker  "))
        val lookup = nextRequest()!!
        val lookupBody = Json.parseToJsonElement(lookup.body.readUtf8()).jsonObject
        assertEquals("hype raker", lookupBody.getValue("target_id").jsonPrimitive.content)
        val vote = nextRequest()!!
        val voteBody = Json.parseToJsonElement(vote.body.readUtf8()).jsonObject
        assertEquals("Hype Raker", voteBody.getValue("artist_id_input").jsonPrimitive.content)
    }

    @Test
    fun `a Topic channel is voted on under the artist name`() {
        server.enqueue(status("[]"))
        server.enqueue(success())

        assertEquals(SoundProofVoteResult.ACCEPTED, client.markAi("Suno AI - Topic"))
        nextRequest()
        val vote = nextRequest()!!
        val body = Json.parseToJsonElement(vote.body.readUtf8()).jsonObject
        assertEquals("Suno AI", body.getValue("artist_id_input").jsonPrimitive.content)
    }

    @Test
    fun `an artist missing from the database can still be voted on`() {
        server.enqueue(status("[]"))
        server.enqueue(success())

        assertEquals(SoundProofVoteResult.ACCEPTED, client.markAi("A New Artist"))
        assertEquals(
            "/rest/v1/rpc/get_artist_status",
            nextRequest()!!.path,
        )
        assertEquals("/rest/v1/rpc/handle_vote", nextRequest()!!.path)
    }

    @Test
    fun `a human vote is replaced by an AI vote`() {
        server.enqueue(
            status("""[{"out_human":2,"out_ai":1,"out_verified":false,"my_current_vote":"human"}]"""),
        )
        server.enqueue(success())

        assertEquals(SoundProofVoteResult.ACCEPTED, client.markAi("Suno AI"))
        assertEquals("/rest/v1/rpc/get_artist_status", nextRequest()!!.path)
        val vote = nextRequest()!!
        assertEquals("/rest/v1/rpc/handle_vote", vote.path)
        assertEquals(
            "ai",
            Json.parseToJsonElement(vote.body.readUtf8())
                .jsonObject.getValue("vote_type_input").jsonPrimitive.content,
        )
    }

    @Test
    fun `a refused vote is reported`() {
        server.enqueue(status("[]"))
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"message":"nope"}"""),
        )

        assertEquals(SoundProofVoteResult.FAILED, client.markAi("Suno AI"))
    }

    @Test
    fun `a failed status lookup still tries the vote`() {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(success())

        assertEquals(SoundProofVoteResult.ACCEPTED, client.markAi("Suno AI"))
        assertEquals("/rest/v1/rpc/get_artist_status", nextRequest()!!.path)
        assertEquals("/rest/v1/rpc/handle_vote", nextRequest()!!.path)
    }

    @Test
    fun `a blank name is never sent`() {
        assertEquals(SoundProofVoteResult.FAILED, client.markAi("   "))
        assertNull(nextRequest())
    }
}
