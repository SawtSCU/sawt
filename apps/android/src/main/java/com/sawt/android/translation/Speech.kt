package com.sawt.android.translation

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioTrack
import android.speech.tts.TextToSpeech
import java.util.Locale
import kotlin.math.max
import android.media.AudioFormat as AndroidAudioFormat

/** Plays streamed server speech. [write] may block until the audio buffer has room. */
interface PcmPlayer {
    fun start(format: AudioFormat)
    fun write(pcm: ByteArray)

    /** Let queued audio finish playing. */
    fun finish()

    /** Stop at once and drop queued audio. */
    fun stop()
}

/** Speaks text on the phone (offline path, or when server speech fails). */
fun interface LocalSpeech {
    fun speak(text: String)
}

/** [PcmPlayer] on a streaming [AudioTrack]: chunks play as soon as they are written. */
class AudioTrackPlayer : PcmPlayer {
    private var track: AudioTrack? = null

    override fun start(format: AudioFormat) {
        require(format.encoding == "pcm_s16le") { "unsupported audio encoding ${format.encoding}" }
        release()
        val mask = if (format.channels == 1) AndroidAudioFormat.CHANNEL_OUT_MONO else AndroidAudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(format.sampleRateHz, mask, AndroidAudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AndroidAudioFormat.Builder()
                    .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(format.sampleRateHz)
                    .setChannelMask(mask)
                    .build(),
            )
            // ~250 ms of buffer: small enough to start quickly, large enough to ride out network jitter
            .setBufferSizeInBytes(max(min, format.sampleRateHz * 2 * format.channels / 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { it.play() }
    }

    override fun write(pcm: ByteArray) {
        track?.write(pcm, 0, pcm.size)
    }

    // In streaming mode stop() lets the written audio finish; the track is released on the next start().
    override fun finish() {
        track?.stop()
    }

    override fun stop() {
        track?.pause()
        track?.flush()
        track?.stop()
    }

    fun release() {
        track?.release()
        track = null
    }
}

/** [LocalSpeech] with Android's on-device text-to-speech, in Egyptian Arabic when installed. */
class AndroidLocalSpeech(context: Context) : LocalSpeech {
    @Volatile private var ready = false
    private var pending: String? = null
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale.forLanguageTag("ar-EG")
            ready = true
            pending?.let { speak(it) }
            pending = null
        }
    }

    override fun speak(text: String) {
        if (!ready) {
            pending = text
            return
        }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "sawt-translation")
    }

    fun shutdown() = tts.shutdown()
}
