package com.sawt.android.translation

import org.json.JSONObject
import java.util.Base64

/** One raw Server-Sent Event. */
data class SseEvent(val event: String, val data: String)

/**
 * Incremental `text/event-stream` parser (WHATWG rules for the `event` and `data` fields): feed it one
 * line at a time, without the line terminator; a blank line completes an event.
 */
class SseParser {
    private var event: String? = null
    private val data = StringBuilder()
    private var hasData = false

    fun feed(line: String): SseEvent? {
        if (line.isEmpty()) {
            val done = if (hasData) SseEvent(event ?: "message", data.toString()) else null
            event = null
            data.setLength(0)
            hasData = false
            return done
        }
        if (line.startsWith(":")) return null // comment / keep-alive
        val colon = line.indexOf(':')
        val field = if (colon < 0) line else line.substring(0, colon)
        val value = if (colon < 0) "" else line.substring(colon + 1).removePrefix(" ")
        when (field) {
            "event" -> event = value
            "data" -> {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
        }
        return null
    }
}

/** PCM format announced by `final_text` for the `tts_chunk` audio that follows. */
data class AudioFormat(val encoding: String, val sampleRateHz: Int, val channels: Int)

/** The translation stream's events (contracts/openapi.yml, `POST /translations`). */
sealed interface TranslationEvent {
    data class FinalText(
        val text: String,
        val gloss: String?,
        val confidence: Double?,
        val modelVersion: String,
        val audio: AudioFormat,
    ) : TranslationEvent

    class TtsChunk(val seq: Int, val pcm: ByteArray) : TranslationEvent

    data class Done(val ttsChunkCount: Int) : TranslationEvent

    /** `TTS_FAILED` arrives after the text; every other code means no text was produced. */
    data class Error(val code: String, val message: String) : TranslationEvent {
        val textWasDelivered: Boolean get() = code == "TTS_FAILED"
    }

    companion object {
        /** Typed event, or null for an event this client does not know (ignored, so the server can add some). */
        fun from(e: SseEvent): TranslationEvent? {
            val o = when (e.event) {
                "final_text", "tts_chunk", "done", "error" -> JSONObject(e.data)
                else -> return null
            }
            return when (e.event) {
                "final_text" -> {
                    val a = o.getJSONObject("audio")
                    FinalText(
                        text = o.getString("text"),
                        gloss = if (o.isNull("gloss")) null else o.optString("gloss").ifEmpty { null },
                        confidence = if (o.isNull("confidence")) null else o.optDouble("confidence"),
                        modelVersion = o.getString("modelVersion"),
                        audio = AudioFormat(a.getString("encoding"), a.getInt("sampleRateHz"), a.getInt("channels")),
                    )
                }
                "tts_chunk" -> TtsChunk(o.getInt("seq"), Base64.getDecoder().decode(o.getString("audio")))
                "done" -> Done(o.getInt("ttsChunkCount"))
                else -> Error(o.getString("code"), o.optString("message"))
            }
        }
    }
}
