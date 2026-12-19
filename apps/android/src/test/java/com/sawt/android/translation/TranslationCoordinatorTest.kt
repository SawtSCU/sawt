package com.sawt.android.translation

import com.sawt.android.esl.EslModel
import com.sawt.android.esl.EslPrep
import com.sawt.android.esl.RawWindowJson
import com.sawt.android.esl.SignalWindow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class TranslationCoordinatorTest {

    private fun resource(name: String) = javaClass.classLoader!!.getResource("esl-prep-v1/$name")!!.readText()

    // The real on-device path: demo model + a FIST window preprocessed from golden packets.
    private val window: SignalWindow = EslPrep.prepare(RawWindowJson.parseGolden(resource("fist.json")))
    private val offline = OnDeviceTranslator(EslModel.fromJson(resource("demo-model.json")), mapOf("FIST" to "استنى لحظة"))
    private val format = AudioFormat("pcm_s16le", 16000, 1)
    private val serverText = TranslationEvent.FinalText("أهلاً", "WAVE", 0.9, "server-model", format)

    private class FakePlayer : PcmPlayer {
        val calls = mutableListOf<String>()
        override fun start(format: AudioFormat) { calls += "start" }
        override fun write(pcm: ByteArray) { calls += "write${pcm.size}" }
        override fun finish() { calls += "finish" }
        override fun stop() { calls += "stop" }
    }

    private val player = FakePlayer()
    private val spoken = mutableListOf<String>()

    private fun TestScope.coordinator(online: OnlineTranslator?, offlineModel: OnDeviceTranslator? = offline): TranslationCoordinator {
        val d = StandardTestDispatcher(testScheduler)
        return TranslationCoordinator(online, offlineModel, player, { spoken += it }, 3_000, io = d, compute = d)
    }

    private fun events(vararg e: TranslationEvent, delayMs: Long = 0): OnlineTranslator =
        OnlineTranslator { flow { delay(delayMs); e.forEach { emit(it) } } }

    private fun translated(states: List<TranslationState>) = states.filterIsInstance<TranslationState.Translated>()

    @Test
    fun onlineTextThenServerSpeech() = runTest {
        val states = coordinator(events(serverText, TranslationEvent.TtsChunk(0, ByteArray(3200)), TranslationEvent.Done(1)))
            .translate(window).toList()
        assertEquals(TranslationState.Translating, states.first())
        val t = translated(states).single()
        assertEquals(TranslationSource.ONLINE, t.source)
        assertEquals(SpeechSource.SERVER, t.speech)
        assertEquals("أهلاً", t.translation.text)
        assertEquals(listOf("start", "write3200", "finish"), player.calls)
        assertTrue(spoken.isEmpty())
    }

    @Test
    fun slowServerFallsBackAfterThreeSeconds() = runTest {
        var cancelled = false
        val slow = OnlineTranslator {
            flow<TranslationEvent> {
                try { awaitCancellation() } finally { cancelled = true }
            }
        }
        val states = coordinator(slow).translate(window).toList()
        val t = translated(states).single()
        assertEquals(TranslationSource.OFFLINE, t.source)
        assertEquals("FIST", t.translation.gloss)
        assertEquals(listOf("استنى لحظة"), spoken)
        assertEquals(3_000L, currentTime)
        assertTrue("online call must be cancelled", cancelled)
        assertTrue(t.fallbackReason!!.startsWith("no answer within 3.0 s"))
    }

    @Test
    fun textJustBeforeTheDeadlineStaysOnline() = runTest {
        val states = coordinator(events(serverText, TranslationEvent.Done(0), delayMs = 2_900)).translate(window).toList()
        assertEquals(TranslationSource.ONLINE, translated(states).single().source)
    }

    @Test
    fun serverErrorBeforeTextFallsBack() = runTest {
        val states = coordinator(events(TranslationEvent.Error("TRANSLATION_TIMEOUT", "m"))).translate(window).toList()
        val t = translated(states).single()
        assertEquals(TranslationSource.OFFLINE, t.source)
        assertEquals("server error TRANSLATION_TIMEOUT", t.fallbackReason)
    }

    @Test
    fun refusalFallsBackWithItsReason() = runTest {
        val refused = OnlineTranslator { flow<TranslationEvent> { throw TranslationRejectedException(429, "CONCURRENT_SESSION_LIMIT_EXCEEDED") } }
        val t = translated(coordinator(refused).translate(window).toList()).single()
        assertEquals(TranslationSource.OFFLINE, t.source)
        assertEquals("server refused the request (HTTP 429 CONCURRENT_SESSION_LIMIT_EXCEEDED)", t.fallbackReason)
    }

    @Test
    fun ttsFailureKeepsServerTextAndSpeaksLocally() = runTest {
        val states = coordinator(events(serverText, TranslationEvent.TtsChunk(0, ByteArray(10)), TranslationEvent.Error("TTS_FAILED", "m")))
            .translate(window).toList()
        val t = translated(states)
        assertEquals(listOf(SpeechSource.SERVER, SpeechSource.DEVICE), t.map { it.speech })
        assertTrue(t.all { it.source == TranslationSource.ONLINE })
        assertEquals(listOf("أهلاً"), spoken)
        assertEquals("stop", player.calls.last())
    }

    @Test
    fun droppedConnectionAfterTextSpeaksLocally() = runTest {
        val drops: OnlineTranslator = OnlineTranslator { flow { emit(serverText); throw IOException("reset") } }
        val t = translated(coordinator(drops).translate(window).toList())
        assertEquals(SpeechSource.DEVICE, t.last().speech)
        assertEquals(listOf("أهلاً"), spoken)
    }

    @Test
    fun forcedOfflineNeverCallsTheServer() = runTest {
        var called = false
        val online = OnlineTranslator { called = true; flow<TranslationEvent> {} }
        val t = translated(coordinator(online).translate(window, forceOffline = true).toList()).single()
        assertEquals(TranslationSource.OFFLINE, t.source)
        assertTrue(!called)
    }

    @Test
    fun failsWhenNeitherPathIsAvailable() = runTest {
        val states: List<TranslationState> = coordinator(online = null, offlineModel = null).translate(window).toList()
        val failed = states.last() as TranslationState.Failed
        assertEquals("online translation unavailable, and no on-device model is installed", failed.reason)
    }
}
