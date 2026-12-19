package com.sawt.android.esl

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** The training-time settings the on-device model needs (a subset of `esl.config.Config`). */
data class EslConfig(
    val gridFs: Double = 50.0,
    val streams: Set<String> = setOf("semg", "xiao", "armband"),
    val shapePoints: Int = 8,
    val restWinS: Double = 0.5,
    val segEmgRatio: Double = 2.0,
    val segGyroDps: Double = 20.0,
    val segSmoothS: Double = 0.3,
    val segPadS: Double = 0.3,
    val segMinS: Double = 0.5,
)

/** Grid frames [start, stop) that hold the gesture; [found] is false when it fell back to the whole window. */
data class GestureSegment(val start: Int, val stop: Int, val found: Boolean)

/**
 * Port of `esl.wire.prepared_from_payload` (segmentation) and `esl.features.extract_features`: the
 * hand-crafted sEMG + IMU features the logistic-regression model was trained on. The server worker
 * runs the Python originals on the same [SignalWindow], so online and offline results agree.
 */
object EslFeatures {
    private val XIAO_NAMES = listOf("ax", "ay", "az", "gx", "gy", "gz")
    private val ARM_NAMES = listOf("arm_ax", "arm_ay", "arm_az", "arm_gx", "arm_gy", "arm_gz", "pitch", "roll", "yaw")

    /** `esl.preprocess.segment_activity` on a received window. */
    fun segment(w: SignalWindow, cfg: EslConfig): GestureSegment {
        val m = w.grid.size
        val envSum = EslPrep.rowSums(column(w.grid, 0, 8))
        val n = max(1, min((cfg.restWinS * cfg.gridFs).toInt(), m))
        val q = EslPrep.quietWindowStart(envSum, n)
        var acc = 0.0
        for (i in q until q + n) acc += envSum[i]
        val quiet = acc / n + 1e-9
        val active = BooleanArray(m) { i ->
            val r = w.grid[i]
            val gyro = sqrt(r[11] * r[11] + r[12] * r[12] + r[13] * r[13])
            envSum[i] / quiet > cfg.segEmgRatio || gyro > cfg.segGyroDps
        }
        val k = max(1, (cfg.segSmoothS * cfg.gridFs).toInt()) or 1
        val smooth = Dsp.medianFilterReflect(active, k)
        val first = smooth.indexOfFirst { it }
        val last = smooth.indexOfLast { it }
        if (first < 0 || (last - first) / cfg.gridFs < cfg.segMinS) return GestureSegment(0, m, false)
        val pad = (cfg.segPadS * cfg.gridFs).toInt()
        return GestureSegment(max(0, first - pad), min(m, last + 1 + pad), true)
    }

    /** Feature name -> value, in the same order as Python's `extract_features`. */
    fun extract(w: SignalWindow, cfg: EslConfig): LinkedHashMap<String, Double> {
        val seg = segment(w, cfg)
        val a = seg.start
        val b = seg.stop
        val f = LinkedHashMap<String, Double>()
        if ("semg" in cfg.streams) {
            // Prepared.segment(): sEMG samples between the first and last grid time of the gesture
            val semgT = DoubleArray(w.semg.size) { it / EslPrep.SEMG_HZ.toDouble() }
            val s0 = Dsp.searchsorted(semgT, a / EslPrep.GRID_HZ.toDouble())
            val s1 = Dsp.searchsorted(semgT, (b - 1) / EslPrep.GRID_HZ.toDouble())
            semgTimeDomain(Array(8) { c -> DoubleArray(s1 - s0) { w.semg[s0 + it][c] } }, f)
            val env = Array(8) { c -> DoubleArray(b - a) { w.grid[a + it][c] } }
            val len = b - a
            val q = len / 3
            val r = len % 3
            var start = 0
            for (k in 0 until 3) {
                val size = if (k < r) q + 1 else q
                for (i in 0 until 8) {
                    var acc = 0.0
                    for (j in start until start + size) acc += env[i][j]
                    f["emg_env_third${k}_${i + 1}"] = ln(acc / size + 1e-6)
                }
                start += size
            }
        }
        if ("xiao" in cfg.streams) {
            val xiao = Array(6) { c -> DoubleArray(b - a) { w.grid[a + it][8 + c] } }
            stats(xiao, XIAO_NAMES, "xiao_", cfg.shapePoints, f)
            val g = DoubleArray(b - a) { sqrt(xiao[3][it] * xiao[3][it] + xiao[4][it] * xiao[4][it] + xiao[5][it] * xiao[5][it]) }
            f["xiao_gyro_mag_mean"] = g.sum() / g.size
            f["xiao_gyro_mag_max"] = g.max()
        }
        if ("armband" in cfg.streams) {
            stats(Array(9) { c -> DoubleArray(b - a) { w.grid[a + it][14 + c] } }, ARM_NAMES, "arm_", cfg.shapePoints, f)
        }
        return f
    }

    /** Hudgins time-domain set + log-RMS per channel (`esl.features._semg_td`). */
    private fun semgTimeDomain(x: Array<DoubleArray>, f: MutableMap<String, Double>) {
        val eps = 1e-6
        val n = x[0].size
        val mav = DoubleArray(8) { c -> x[c].sumOf { abs(it) } / n }
        val mavSum = ((mav[0] + mav[1]) + (mav[2] + mav[3])) + ((mav[4] + mav[5]) + (mav[6] + mav[7]))
        for (c in 0 until 8) {
            val v = x[c]
            val rms = sqrt(v.sumOf { it * it } / n)
            var wl = 0.0
            for (i in 0 until n - 1) wl += abs(v[i + 1] - v[i])
            wl /= (n - 1)
            val thr = 0.01 * (v.maxOf { abs(it) } + eps)
            var zc = 0
            for (i in 0 until n - 1) if (v[i] * v[i + 1] < 0 && abs(v[i] - v[i + 1]) > thr) zc++
            var ssc = 0
            for (i in 0 until n - 2) {
                val d0 = v[i + 1] - v[i]
                val d1 = v[i + 2] - v[i + 1]
                if (d0 * d1 < 0 && (abs(d0) > thr || abs(d1) > thr)) ssc++
            }
            val ch = c + 1
            f["emg_logrms_$ch"] = ln(rms + eps)
            f["emg_logwl_$ch"] = ln(wl + eps)
            f["emg_zc_$ch"] = zc.toDouble() / (n - 1)
            f["emg_ssc_$ch"] = ssc.toDouble() / (n - 2)
            f["emg_pattern_$ch"] = mav[c] / (mavSum + eps)
        }
    }

    /** Mean, std, min, max, roughness and an N-point time-normalized shape per channel (`_stats`). */
    private fun stats(cols: Array<DoubleArray>, names: List<String>, prefix: String, points: Int, f: MutableMap<String, Double>) {
        for ((i, name) in names.withIndex()) {
            val c = cols[i]
            val mean = c.sum() / c.size
            val variance = c.sumOf { (it - mean) * (it - mean) } / c.size
            var rough = 0.0
            for (k in 0 until c.size - 1) rough += abs(c[k + 1] - c[k])
            f["$prefix${name}_mean"] = mean
            f["$prefix${name}_std"] = sqrt(variance)
            f["$prefix${name}_min"] = c.min()
            f["$prefix${name}_max"] = c.max()
            f["$prefix${name}_absdiff"] = if (c.size > 1) rough / (c.size - 1) else 0.0
            val shape = Dsp.resample(c, points)
            for (k in 0 until points) f["$prefix${name}_shape$k"] = shape[k]
        }
    }

    private fun column(rows: Array<DoubleArray>, from: Int, count: Int) =
        Array(count) { c -> DoubleArray(rows.size) { rows[it][from + c] } }
}
