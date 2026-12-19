package com.sawt.android.esl

import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads the `input` packets of a golden vector (the JSON files in contracts/golden/esl-prep-v1). Used by the
 * parity tests and by the debug demo, which replays the same recorded-like windows without an armband.
 */
object RawWindowJson {
    fun parse(input: JSONObject): RawWindow {
        val frames = input.getJSONArray("semgFrames")
        val imu = input.getJSONArray("imu")
        return RawWindow(
            semgFrames = List(frames.length()) {
                val f = frames.getJSONObject(it)
                val samples = f.getJSONArray("samples")
                SemgFrame(
                    hostS = f.getDouble("hostS"),
                    deviceMs = f.getLong("deviceMs"),
                    samples = Array(samples.length()) { s -> samples.getJSONArray(s).ints() },
                    armband = f.getJSONArray("armband").ints(),
                )
            },
            imu = List(imu.length()) {
                val p = imu.getJSONObject(it)
                val v = p.getJSONArray("values")
                ImuPacket(p.getDouble("hostS"), DoubleArray(v.length()) { i -> v.getDouble(i) })
            },
        )
    }

    /** A whole golden-vector file -> its raw window. */
    fun parseGolden(text: String): RawWindow = parse(JSONObject(text).getJSONObject("input"))

    private fun JSONArray.ints() = IntArray(length()) { getInt(it) }
}
