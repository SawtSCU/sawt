package com.sawt.android.translation

import com.sawt.android.esl.SignalWindow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class HttpTranslationApiTest {
    private val server = MockWebServer()
    private val window = SignalWindow(Array(500) { DoubleArray(8) }, Array(50) { DoubleArray(23) })

    @Before fun start() = server.start()

    @After fun stop() = server.shutdown()

    private fun api(token: String? = "jwt-1") =
        HttpTranslationApi(server.url("/api/v1/"), OkHttpClient(), { token })

    @Test
    fun postsTheWindowAndStreamsEvents() = runBlocking {
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "event: final_text\n" +
                    """data: {"text":"أهلاً","gloss":"WAVE","confidence":0.9,"modelVersion":"m","audio":{"encoding":"pcm_s16le","sampleRateHz":16000,"channels":1}}""" +
                    "\n\nevent: tts_chunk\ndata: {\"seq\":0,\"audio\":\"AAA=\"}\n\n" +
                    "event: done\ndata: {\"ttsChunkCount\":1}\n\n",
            ),
        )
        val events = api().stream(window).toList()

        assertEquals(listOf("FinalText", "TtsChunk", "Done"), events.map { it.javaClass.simpleName })
        assertEquals("أهلاً", (events[0] as TranslationEvent.FinalText).text)
        val req = server.takeRequest()
        assertEquals("/api/v1/translations", req.path)
        assertEquals("Bearer jwt-1", req.getHeader("Authorization"))
        assertEquals("text/event-stream", req.getHeader("Accept"))
        assertEquals("esl-prep-v1", JSONObject(req.body.readUtf8()).getString("featureVersion"))
    }

    @Test
    fun refusalCarriesStatusAndErrorCode() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"code":"CONCURRENT_SESSION_LIMIT_EXCEEDED","message":"m"}"""))
        try {
            api().stream(window).toList()
            fail("expected a refusal")
        } catch (e: TranslationRejectedException) {
            assertEquals(429, e.status)
            assertEquals("CONCURRENT_SESSION_LIMIT_EXCEEDED", e.code)
        }
    }

    @Test
    fun noAuthorizationHeaderWhenSignedOut() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"code":"UNAUTHORIZED"}"""))
        runCatching { api(token = null).stream(window).toList() }
        assertTrue(server.takeRequest().getHeader("Authorization") == null)
    }
}
