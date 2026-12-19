package com.sawt.android.esl

import kotlin.math.max
import kotlin.math.min

/** One BT-11 armband notification: 10 sEMG samples of 8 raw uint8 channels + 9 armband IMU values. */
class SemgFrame(
    val hostS: Double,
    val deviceMs: Long,
    val samples: Array<IntArray>,
    val armband: IntArray,
)

/** One XIAO IMU packet: accel x, y, z (g) and gyro x, y, z (deg/s). */
class ImuPacket(val hostS: Double, val values: DoubleArray)

/** The raw packets of one sentence window (about 1 s of rest, the sign, about 1 s of rest). */
class RawWindow(val semgFrames: List<SemgFrame>, val imu: List<ImuPacket>)

/**
 * An `esl-prep-v1` window, row-major: [semg] (n x 8) at 500 Hz and [grid] (m x 23) at 50 Hz
 * (sEMG envelope 8 | XIAO IMU 6 | armband 9). This is what is uploaded, and what the on-device model reads.
 */
class SignalWindow(val semg: Array<DoubleArray>, val grid: Array<DoubleArray>) {
    val durationS: Double get() = grid.size.toDouble() / EslPrep.GRID_HZ
}

/**
 * Port of `esl.data.take_from_streams` + `esl.preprocess.prepare` + `esl.wire.payload_from_prepared`
 * (tools/esl-model): band-pass and notch filtering, envelope, resampling onto the 50 Hz grid and rest
 * normalization. Matches the Python reference to rounding error (see `EslGoldenTest`).
 */
object EslPrep {
    const val FEATURE_VERSION = "esl-prep-v1"
    const val SEMG_HZ = 500
    const val GRID_HZ = 50
    const val SEMG_CHANNELS = 8
    const val GRID_CHANNELS = 23
    private const val SEMG_OFFSET = 127.5
    private const val ENVELOPE_WIN = 50 // 0.1 s at 500 Hz
    private const val REST_WIN = 25 // 0.5 s at 50 Hz

    /** butter(4, (20, 200), "band", fs=500, output="sos"); must equal contracts/golden/esl-prep-v1/filters.json. */
    internal val BANDPASS_SOS: Array<DoubleArray> = arrayOf(
        doubleArrayOf(0.30239179203701383, 0.6047835840740277, 0.30239179203701383, 1.0, 0.9983102341981517, 0.2763258189734926),
        doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.5507491526190176, 0.6091319098202674),
        doubleArrayOf(1.0, 2.0, 1.0, 1.0, 1.3300538838182236, 0.6515262413343962),
        doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.776946601647783, 0.8358302801979053),
    )

    /** iirnotch(50 and 100 Hz, Q=30, fs=500) as (b, a). */
    internal val NOTCHES: List<Pair<DoubleArray, DoubleArray>> = listOf(
        doubleArrayOf(0.9896361753628921, -1.6012649682336106, 0.9896361753628921) to
            doubleArrayOf(1.0, -1.6012649682336106, 0.9792723507257841),
        doubleArrayOf(0.9794827609814495, -0.6053536376811252, 0.9794827609814495) to
            doubleArrayOf(1.0, -0.6053536376811252, 0.958965521962899),
    )

    /** Preprocess [raw] into the window to send. Throws [IllegalArgumentException] if it is too short. */
    fun prepare(raw: RawWindow): SignalWindow {
        // ---- take_from_streams: one row per sEMG sample ----
        val devMs = ArrayList<Long>()
        val hostS = ArrayList<Double>()
        val counts = ArrayList<IntArray>()
        val frameArmband = ArrayList<IntArray>()
        for (f in raw.semgFrames) for (s in f.samples) {
            devMs += f.deviceMs; hostS += f.hostS; counts += s; frameArmband += f.armband
        }
        require(devMs.size >= SEMG_HZ && raw.imu.size >= 5) { "not enough data" }
        val semgTAbs = semgSampleTimes(devMs.toLongArray(), hostS.toDoubleArray())
        val imuTAbs = DoubleArray(raw.imu.size) { raw.imu[it].hostS }
        val t0 = min(semgTAbs[0], imuTAbs[0])
        val semgT = DoubleArray(semgTAbs.size) { semgTAbs[it] - t0 }
        val imuT = DoubleArray(imuTAbs.size) { imuTAbs[it] - t0 }
        val frameStart = devMs.indices.filter { it == 0 || devMs[it] != devMs[it - 1] }
        val armT = DoubleArray(frameStart.size) { semgT[frameStart[it]] }
        val armband = Array(9) { c -> DoubleArray(frameStart.size) { frameArmband[frameStart[it]][c] - SEMG_OFFSET } }
        val semg = Array(SEMG_CHANNELS) { c -> DoubleArray(counts.size) { counts[it][c] - SEMG_OFFSET } }
        val imu = Array(6) { c -> DoubleArray(raw.imu.size) { raw.imu[it].values[c] } }

        // ---- prepare ----
        val semgF = Array(SEMG_CHANNELS) { filterSemg(semg[it]) }
        val env500 = Array(SEMG_CHANNELS) { Dsp.movingRms(semgF[it], ENVELOPE_WIN) }
        val tStart = max(semgT[0], imuT[0])
        val tEnd = min(semgT.last(), imuT.last())
        val t = Dsp.arange(tStart, tEnd, 1.0 / GRID_HZ)
        require(t.size >= REST_WIN) { "not enough data" }
        val emgEnv = Array(SEMG_CHANNELS) { Dsp.pchipHold(semgT, env500[it], t) }
        val xiao = Array(6) { Dsp.pchipHold(imuT, imu[it], t) }
        val arm = Array(9) { Dsp.pchipHold(armT, armband[it], t) }

        // rest normalization: per channel, the mean envelope of the window's quietest 0.5 s
        val q = quietWindowStart(rowSums(emgEnv), REST_WIN)
        val n = min(REST_WIN, t.size)
        for (c in 0 until SEMG_CHANNELS) {
            var acc = 0.0
            for (i in q until q + n) acc += emgEnv[c][i]
            val rest = acc / n + 1e-6
            for (i in t.indices) emgEnv[c][i] /= rest
            for (i in semgF[c].indices) semgF[c][i] /= rest
        }

        // ---- payload_from_prepared: sEMG samples within the grid's time span ----
        val s0 = Dsp.searchsorted(semgT, t[0])
        val s1 = Dsp.searchsorted(semgT, t[0] + t.size.toDouble() / GRID_HZ)
        val semgRows = Array(s1 - s0) { i -> DoubleArray(SEMG_CHANNELS) { c -> semgF[c][s0 + i] } }
        val gridRows = Array(t.size) { i ->
            DoubleArray(GRID_CHANNELS) { c ->
                when {
                    c < 8 -> emgEnv[c][i]
                    c < 14 -> xiao[c - 8][i]
                    else -> arm[c - 14][i]
                }
            }
        }
        return SignalWindow(semgRows, gridRows)
    }

    /** `esl.data.semg_sample_times`: device clock -> host clock, samples spread evenly over a frame. */
    internal fun semgSampleTimes(devMs: LongArray, hostS: DoubleArray): DoubleArray {
        val n = devMs.size
        val frameIdx = IntArray(n)
        val frameStarts = ArrayList<Int>()
        for (i in 0 until n) {
            if (i == 0 || devMs[i] != devMs[i - 1]) frameStarts += i
            frameIdx[i] = frameStarts.size - 1
        }
        val offset = frameStarts.minOf { hostS[it] - devMs[it] / 1e3 }
        val frameLen = IntArray(frameStarts.size) { k ->
            (if (k + 1 < frameStarts.size) frameStarts[k + 1] else n) - frameStarts[k]
        }
        return DoubleArray(n) { i ->
            val k = frameIdx[i]
            val pos = i - frameStarts[k]
            // the device timestamp marks the end of acquisition of the frame's last sample
            devMs[i] / 1e3 + offset - (frameLen[k] - 1 - pos) / SEMG_HZ.toDouble()
        }
    }

    /** `esl.preprocess.filter_semg` for one channel. */
    private fun filterSemg(x: DoubleArray): DoubleArray {
        val mean = x.sum() / x.size
        var y = Dsp.sosfiltfilt(BANDPASS_SOS, DoubleArray(x.size) { x[it] - mean })
        for ((b, a) in NOTCHES) y = Dsp.filtfilt(b, a, y)
        return y
    }

    /** `esl.preprocess.quiet_window`: start of the [win] frames with the lowest summed envelope [sums]. */
    internal fun quietWindowStart(sums: DoubleArray, win: Int): Int {
        val n = max(1, min(win, sums.size))
        var best = 0
        var bestMean = Double.POSITIVE_INFINITY
        for (i in 0..sums.size - n) {
            var acc = 0.0
            for (j in 0 until n) acc += sums[i + j] * (1.0 / n)
            if (acc < bestMean) { bestMean = acc; best = i }
        }
        return best
    }

    /** Per-frame sum over channels (numpy sums 8 values pairwise: ((0+1)+(2+3))+((4+5)+(6+7))). */
    internal fun rowSums(env: Array<DoubleArray>): DoubleArray = DoubleArray(env[0].size) { i ->
        if (env.size == 8) {
            ((env[0][i] + env[1][i]) + (env[2][i] + env[3][i])) + ((env[4][i] + env[5][i]) + (env[6][i] + env[7][i]))
        } else {
            env.sumOf { it[i] }
        }
    }
}
