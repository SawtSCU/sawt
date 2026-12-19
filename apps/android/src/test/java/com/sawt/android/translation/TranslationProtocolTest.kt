package com.sawt.android.translation

import com.sawt.android.esl.SignalWindow
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class TranslationProtocolTest {

    private fun parseAll(text: String): List<SseEvent> {
        val p = SseParser()
        return text.split("\n").mapNotNull { p.feed(it) }
    }

    @Test
    fun parsesEventsCommentsAndMultiLineData() {
        val events = parseAll(": keep-alive\nevent: final_text\ndata: {\"a\":\ndata: 1}\n\nevent: done\ndata:{}\n\n")
        assertEquals(listOf(SseEvent("final_text", "{\"a\":\n1}"), SseEvent("done", "{}")), events)
    }

    @Test
    fun blankLineWithoutDataEmitsNothing() {
        assertEquals(emptyList<SseEvent>(), parseAll("event: ping\n\n"))
    }

    @Test
    fun decodesTypedEvents() {
        val text = TranslationEvent.from(SseEvent("final_text",
            """{"text":"أهلاً","gloss":"WAVE","confidence":0.9,"modelVersion":"m","audio":{"encoding":"pcm_s16le","sampleRateHz":16000,"channels":1}}""",
        )) as TranslationEvent.FinalText
        assertEquals("أهلاً", text.text)
        assertEquals(AudioFormat("pcm_s16le", 16000, 1), text.audio)

        val noGloss = TranslationEvent.from(SseEvent("final_text",
            """{"text":"x","gloss":null,"confidence":null,"modelVersion":"m","audio":{"encoding":"pcm_s16le","sampleRateHz":16000,"channels":1}}""",
        )) as TranslationEvent.FinalText
        assertNull(noGloss.gloss)
        assertNull(noGloss.confidence)

        val chunk = TranslationEvent.from(SseEvent("tts_chunk", """{"seq":3,"audio":"AAEC"}""")) as TranslationEvent.TtsChunk
        assertEquals(3, chunk.seq)
        assertArrayEquals(byteArrayOf(0, 1, 2), chunk.pcm)

        val err = TranslationEvent.from(SseEvent("error", """{"code":"TTS_FAILED","message":"m"}""")) as TranslationEvent.Error
        assertTrue(err.textWasDelivered)
        assertEquals(TranslationEvent.Done(2), TranslationEvent.from(SseEvent("done", """{"ttsChunkCount":2}""")))
    }

    @Test
    fun unknownEventsAreIgnored() {
        assertNull(TranslationEvent.from(SseEvent("partial_text", """{"text":"x"}""")))
        assertNull(TranslationEvent.from(SseEvent("metrics", "{}")))
    }

    @Test
    fun payloadIsSignalOnlyFloat32LittleEndian() {
        val semg = Array(500) { r -> DoubleArray(8) { c -> r * 0.5 + c } }
        val grid = Array(50) { r -> DoubleArray(23) { c -> -r - c / 10.0 } }
        val o = JSONObject(TranslationPayload.toJson(SignalWindow(semg, grid)))
        assertEquals(setOf("featureVersion", "semg", "grid"), o.keys().asSequence().toSet())
        assertEquals("esl-prep-v1", o.getString("featureVersion"))
        val g = o.getJSONObject("grid")
        assertEquals(50, g.getInt("sampleRateHz"))
        assertEquals(23, g.getInt("channelCount"))
        val floats = ByteBuffer.wrap(Base64.getDecoder().decode(g.getString("data"))).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        assertEquals(50 * 23, floats.remaining())
        assertEquals((-7 - 4 / 10.0).toFloat(), floats.get(7 * 23 + 4))
        assertEquals(500 * 8 * 4, Base64.getDecoder().decode(o.getJSONObject("semg").getString("data")).size)
    }
}
