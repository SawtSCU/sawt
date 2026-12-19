package com.sawt.android.translation

import com.sawt.android.esl.SignalWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Which model produced the text, and what spoke it. */
enum class TranslationSource { ONLINE, OFFLINE }
enum class SpeechSource { SERVER, DEVICE }

sealed interface TranslationState {
    data object Translating : TranslationState

    data class Translated(
        val translation: Translation,
        val source: TranslationSource,
        val speech: SpeechSource,
        /** Why the online path was not used, when [source] is OFFLINE. */
        val fallbackReason: String? = null,
    ) : TranslationState

    data class Failed(val reason: String) : TranslationState
}

/**
 * Translates one sentence window: online first, falling back to the on-device model.
 *
 * - Online text must arrive within [fallbackMillis] (~3 s, PRD F1) of the request, or the online call
 *   is cancelled and the on-device model answers instead. Errors and refusals fall back the same way.
 * - After online text, server speech streams to [player]; if it fails (`TTS_FAILED`, dropped
 *   connection), the text is spoken with [localSpeech] instead.
 * - Offline text is always spoken with [localSpeech].
 *
 * @param online null when the online path is off (no API URL or not signed in)
 * @param offline null when no on-device model is installed
 */
class TranslationCoordinator(
    private val online: OnlineTranslator?,
    private val offline: OnDeviceTranslator?,
    private val player: PcmPlayer,
    private val localSpeech: LocalSpeech,
    private val fallbackMillis: Long = 3_000,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val compute: CoroutineDispatcher = Dispatchers.Default,
) {
    fun translate(window: SignalWindow, forceOffline: Boolean = false): Flow<TranslationState> = channelFlow {
        send(TranslationState.Translating)
        val reason = if (online == null || forceOffline) {
            if (forceOffline) "offline mode selected" else "online translation unavailable"
        } else {
            val events = Channel<TranslationEvent>(Channel.UNLIMITED)
            val call = launch {
                try {
                    online.stream(window).collect { events.send(it) }
                    events.close()
                } catch (e: Exception) {
                    events.close(e)
                }
            }
            val first = withTimeoutOrNull(fallbackMillis) { events.receiveCatching() }
            val text = first?.getOrNull()
            if (text is TranslationEvent.FinalText) {
                val t = Translation(text.text, text.gloss, text.confidence, text.modelVersion)
                send(TranslationState.Translated(t, TranslationSource.ONLINE, SpeechSource.SERVER))
                if (!playServerSpeech(text.audio, events)) {
                    localSpeech.speak(t.text)
                    send(TranslationState.Translated(t, TranslationSource.ONLINE, SpeechSource.DEVICE))
                }
                return@channelFlow
            }
            call.cancel()
            when {
                first == null -> "no answer within ${fallbackMillis / 1000.0} s"
                text is TranslationEvent.Error -> "server error ${text.code}"
                text != null -> "unexpected server event"
                else -> first.exceptionOrNull()?.let { describe(it) } ?: "server closed the stream"
            }
        }

        if (offline == null) {
            send(TranslationState.Failed("$reason, and no on-device model is installed"))
            return@channelFlow
        }
        val t = try {
            withContext(compute) { offline.translate(window) }
        } catch (e: IllegalArgumentException) {
            send(TranslationState.Failed("on-device model could not read this window: ${e.message}"))
            return@channelFlow
        }
        localSpeech.speak(t.text)
        send(TranslationState.Translated(t, TranslationSource.OFFLINE, SpeechSource.DEVICE, fallbackReason = reason))
    }

    /** Plays `tts_chunk` audio until `done`. Returns false if server speech did not complete. */
    private suspend fun playServerSpeech(format: AudioFormat, events: Channel<TranslationEvent>): Boolean =
        withContext(io) {
            try {
                player.start(format)
                for (e in events) {
                    when (e) {
                        is TranslationEvent.TtsChunk -> player.write(e.pcm)
                        is TranslationEvent.Done -> {
                            player.finish()
                            return@withContext true
                        }
                        is TranslationEvent.Error -> break
                        else -> Unit
                    }
                }
                player.stop()
                false
            } catch (e: CancellationException) {
                player.stop() // the caller gave up: stop the audio, do not fall back to local speech
                throw e
            } catch (e: Exception) {
                player.stop()
                false
            }
        }

    private fun describe(e: Throwable) = when (e) {
        is TranslationRejectedException -> "server refused the request (HTTP ${e.status}${e.code?.let { " $it" } ?: ""})"
        else -> "connection failed (${e.javaClass.simpleName})"
    }
}
