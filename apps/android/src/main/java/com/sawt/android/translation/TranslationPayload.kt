package com.sawt.android.translation

import com.sawt.android.esl.EslPrep
import com.sawt.android.esl.SignalWindow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/**
 * Request body of `POST /api/v1/translations` (contracts/openapi.yml `TranslationRequest`): the
 * window's two streams as Base64 float32 little-endian, row-major. Signal fields only; no context.
 */
object TranslationPayload {
    fun toJson(w: SignalWindow): String =
        """{"featureVersion":"${EslPrep.FEATURE_VERSION}",""" +
            """"semg":${stream(EslPrep.SEMG_HZ, EslPrep.SEMG_CHANNELS, w.semg)},""" +
            """"grid":${stream(EslPrep.GRID_HZ, EslPrep.GRID_CHANNELS, w.grid)}}"""

    private fun stream(rate: Int, channels: Int, rows: Array<DoubleArray>): String =
        """{"sampleRateHz":$rate,"channelCount":$channels,"data":"${encode(rows, channels)}"}"""

    internal fun encode(rows: Array<DoubleArray>, channels: Int): String {
        val buf = ByteBuffer.allocate(rows.size * channels * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (r in rows) {
            require(r.size == channels) { "expected $channels channels, got ${r.size}" }
            for (v in r) buf.putFloat(v.toFloat())
        }
        return Base64.getEncoder().encodeToString(buf.array())
    }
}
