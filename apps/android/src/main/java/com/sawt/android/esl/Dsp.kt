package com.sawt.android.esl

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Numerical building blocks of the esl-prep-v1 pipeline, each a port of the numpy/scipy routine named
 * in its doc comment. They follow the reference algorithms step by step (same padding, initial
 * conditions and evaluation formulas) so results match Python to rounding error; the golden-vector
 * tests in `EslGoldenTest` hold them to that.
 */
internal object Dsp {

    /** `scipy.signal.lfilter_zi`: steady-state initial conditions for a step input. */
    fun lfilterZi(b: DoubleArray, a: DoubleArray): DoubleArray {
        val n = max(a.size, b.size)
        val an = DoubleArray(n) { if (it < a.size) a[it] / a[0] else 0.0 }
        val bn = DoubleArray(n) { if (it < b.size) b[it] / a[0] else 0.0 }
        val m = n - 1
        // (I - companion(a)^T) zi = b[1:] - a[1:] * b[0]; companion row 0 = -a[1:], sub-diagonal = 1
        val mat = Array(m) { i ->
            DoubleArray(m) { j ->
                val companionJI = if (j == 0) -an[i + 1] else if (j == i + 1) 1.0 else 0.0
                (if (i == j) 1.0 else 0.0) - companionJI
            }
        }
        val rhs = DoubleArray(m) { bn[it + 1] - an[it + 1] * bn[0] }
        return solve(mat, rhs)
    }

    /** `scipy.signal.sosfilt_zi`. */
    fun sosfiltZi(sos: Array<DoubleArray>): Array<DoubleArray> {
        var scale = 1.0
        return Array(sos.size) { s ->
            val b = sos[s].copyOfRange(0, 3)
            val a = sos[s].copyOfRange(3, 6)
            val zi = lfilterZi(b, a).map { it * scale }.toDoubleArray()
            scale *= b.sum() / a.sum()
            zi
        }
    }

    /** `scipy.signal.sosfilt` with initial state [zi] (transposed direct form II, `a0 == 1`). */
    fun sosfilt(sos: Array<DoubleArray>, x: DoubleArray, zi: Array<DoubleArray>): DoubleArray {
        val z = Array(zi.size) { zi[it].copyOf() }
        return DoubleArray(x.size) { i ->
            var v = x[i]
            for (s in sos.indices) {
                val c = sos[s]
                val out = c[0] * v + z[s][0]
                z[s][0] = c[1] * v - c[4] * out + z[s][1]
                z[s][1] = c[2] * v - c[5] * out
                v = out
            }
            v
        }
    }

    /** `scipy.signal.lfilter` with initial state [zi] (transposed direct form II). */
    fun lfilter(b: DoubleArray, a: DoubleArray, x: DoubleArray, zi: DoubleArray): DoubleArray {
        val n = max(a.size, b.size)
        val an = DoubleArray(n) { if (it < a.size) a[it] / a[0] else 0.0 }
        val bn = DoubleArray(n) { if (it < b.size) b[it] / a[0] else 0.0 }
        val z = zi.copyOf()
        return DoubleArray(x.size) { i ->
            val xi = x[i]
            val y = bn[0] * xi + z[0]
            for (k in 1 until n - 1) z[k - 1] = bn[k] * xi - an[k] * y + z[k]
            z[n - 2] = bn[n - 1] * xi - an[n - 1] * y
            y
        }
    }

    /** `scipy.signal._arraytools.odd_ext`. */
    fun oddExt(x: DoubleArray, n: Int): DoubleArray {
        val last = x.size - 1
        return DoubleArray(x.size + 2 * n) { i ->
            when {
                i < n -> 2 * x[0] - x[n - i]
                i < n + x.size -> x[i - n]
                else -> 2 * x[last] - x[last - 1 - (i - n - x.size)]
            }
        }
    }

    /** `scipy.signal.sosfiltfilt(sos, x)` with the default odd padding. */
    fun sosfiltfilt(sos: Array<DoubleArray>, x: DoubleArray): DoubleArray {
        val zerosB2 = sos.count { it[2] == 0.0 }
        val zerosA2 = sos.count { it[5] == 0.0 }
        val edge = 3 * (2 * sos.size + 1 - min(zerosB2, zerosA2))
        require(x.size > edge) { "signal too short to filter: ${x.size} <= $edge samples" }
        val ext = oddExt(x, edge)
        val zi = sosfiltZi(sos)
        val fwd = sosfilt(sos, ext, scale(zi, ext[0]))
        val back = sosfilt(sos, fwd.reversedArray(), scale(zi, fwd.last())).reversedArray()
        return back.copyOfRange(edge, back.size - edge)
    }

    /** `scipy.signal.filtfilt(b, a, x)` with the default odd padding. */
    fun filtfilt(b: DoubleArray, a: DoubleArray, x: DoubleArray): DoubleArray {
        val edge = 3 * max(a.size, b.size)
        require(x.size > edge) { "signal too short to filter: ${x.size} <= $edge samples" }
        val ext = oddExt(x, edge)
        val zi = lfilterZi(b, a)
        val fwd = lfilter(b, a, ext, zi.map { it * ext[0] }.toDoubleArray())
        val back = lfilter(b, a, fwd.reversedArray(), zi.map { it * fwd.last() }.toDoubleArray()).reversedArray()
        return back.copyOfRange(edge, back.size - edge)
    }

    /** `sqrt(max(np.convolve(x**2, ones(win)/win, mode="same"), 0))`: centred moving RMS. */
    fun movingRms(x: DoubleArray, win: Int): DoubleArray {
        val k = 1.0 / win
        val offset = (win - 1) / 2 // numpy's "same" keeps full-convolution samples [offset, offset + n)
        return DoubleArray(x.size) { i ->
            var acc = 0.0
            for (j in 0 until win) {
                val src = i + offset - j
                if (src in x.indices) acc += x[src] * x[src] * k
            }
            sqrt(max(acc, 0.0))
        }
    }

    /** `np.arange(start, stop, step)` for floats, including numpy's way of filling the values. */
    fun arange(start: Double, stop: Double, step: Double): DoubleArray {
        val n = ceil((stop - start) / step).toInt()
        if (n <= 0) return DoubleArray(0)
        val delta = (start + step) - start
        return DoubleArray(n) { if (it == 1) start + step else start + it * delta }
    }

    /** `np.searchsorted(a, v, side="left")`. */
    fun searchsorted(a: DoubleArray, v: Double): Int {
        var lo = 0
        var hi = a.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (a[mid] < v) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /**
     * `esl.preprocess._interp`: scipy `PchipInterpolator` (no extrapolation) that holds the edge
     * values outside the source span. Repeated or decreasing source times are dropped first.
     */
    fun pchipHold(tSrc: DoubleArray, ySrc: DoubleArray, tDst: DoubleArray): DoubleArray {
        val keep = tSrc.indices.filter { it == 0 || tSrc[it] - tSrc[it - 1] > 0 }
        val x = DoubleArray(keep.size) { tSrc[keep[it]] }
        val y = DoubleArray(keep.size) { ySrc[keep[it]] }
        if (x.size == 1) return DoubleArray(tDst.size) { y[0] }
        val d = pchipDerivatives(x, y)
        val n = x.size
        return DoubleArray(tDst.size) { i ->
            val t = tDst[i]
            when {
                t < x[0] -> y[0]
                t > x[n - 1] -> y[n - 1]
                else -> {
                    var k = searchsortedRight(x, t) - 1
                    k = k.coerceIn(0, n - 2)
                    // scipy CubicHermiteSpline -> PPoly coefficients, evaluated by Horner's rule
                    val h = x[k + 1] - x[k]
                    val slope = (y[k + 1] - y[k]) / h
                    val tt = (d[k] + d[k + 1] - 2 * slope) / h
                    val c0 = tt / h
                    val c1 = (slope - d[k]) / h - tt
                    val s = t - x[k]
                    ((c0 * s + c1) * s + d[k]) * s + y[k]
                }
            }
        }
    }

    /** `scipy.interpolate.PchipInterpolator._find_derivatives` for one column. */
    private fun pchipDerivatives(x: DoubleArray, y: DoubleArray): DoubleArray {
        val n = x.size
        val h = DoubleArray(n - 1) { x[it + 1] - x[it] }
        val m = DoubleArray(n - 1) { (y[it + 1] - y[it]) / h[it] }
        if (n == 2) return doubleArrayOf(m[0], m[0])
        val d = DoubleArray(n)
        for (k in 1 until n - 1) {
            val flat = sign(m[k]) != sign(m[k - 1]) || m[k] == 0.0 || m[k - 1] == 0.0
            if (!flat) {
                val w1 = 2 * h[k] + h[k - 1]
                val w2 = h[k] + 2 * h[k - 1]
                val whmean = (w1 / m[k - 1] + w2 / m[k]) / (w1 + w2)
                d[k] = 1.0 / whmean
            }
        }
        d[0] = pchipEdge(h[0], h[1], m[0], m[1])
        d[n - 1] = pchipEdge(h[n - 2], h[n - 3], m[n - 2], m[n - 3])
        return d
    }

    private fun pchipEdge(h0: Double, h1: Double, m0: Double, m1: Double): Double {
        val d = ((2 * h0 + h1) * m0 - h0 * m1) / (h0 + h1)
        return when {
            sign(d) != sign(m0) -> 0.0
            sign(m0) != sign(m1) && abs(d) > 3.0 * abs(m0) -> 3.0 * m0
            else -> d
        }
    }

    private fun searchsortedRight(a: DoubleArray, v: Double): Int {
        var lo = 0
        var hi = a.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (a[mid] <= v) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** `scipy.ndimage.median_filter(x, size)` for booleans, default `mode="reflect"`. */
    fun medianFilterReflect(x: BooleanArray, size: Int): BooleanArray {
        val n = x.size
        val half = size / 2
        fun at(i: Int): Boolean {
            // reflect: (d c b a | a b c d | d c b a)
            var j = i
            while (j < 0 || j >= n) j = if (j < 0) -j - 1 else 2 * n - j - 1
            return x[j]
        }
        return BooleanArray(n) { i ->
            var ones = 0
            for (o in -half..half) if (at(i + o)) ones++
            ones * 2 > size
        }
    }

    /** `np.linspace(0, n - 1, points)` followed by `np.interp` per point (esl `_resample_to`). */
    fun resample(x: DoubleArray, points: Int): DoubleArray {
        val last = x.size - 1
        val step = last.toDouble() / (points - 1)
        return DoubleArray(points) { p ->
            val pos = if (p == points - 1) last.toDouble() else p * step
            val j = pos.toInt().coerceAtMost(last)
            // np.interp: slope * (x - xp[j]) + fp[j], with unit spacing between source points
            if (j == last) x[last] else (x[j + 1] - x[j]) * (pos - j) + x[j]
        }
    }

    private fun scale(zi: Array<DoubleArray>, f: Double) = Array(zi.size) { s -> DoubleArray(zi[s].size) { zi[s][it] * f } }

    private fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray {
        val n = b.size
        val m = Array(n) { a[it].copyOf() }
        val r = b.copyOf()
        for (col in 0 until n) {
            val p = (col until n).maxBy { abs(m[it][col]) }
            m[col] = m[p].also { m[p] = m[col] }
            r[col] = r[p].also { r[p] = r[col] }
            for (row in col + 1 until n) {
                val f = m[row][col] / m[col][col]
                for (c in col until n) m[row][c] -= f * m[col][c]
                r[row] -= f * r[col]
            }
        }
        val out = DoubleArray(n)
        for (row in n - 1 downTo 0) {
            var acc = r[row]
            for (c in row + 1 until n) acc -= m[row][c] * out[c]
            out[row] = acc / m[row][row]
        }
        return out
    }
}
