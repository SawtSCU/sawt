package com.sawt.android.esl

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp

/** A classification: the most likely sign, its probability, and every class's probability. */
data class SignPrediction(val label: String, val confidence: Double, val probabilities: Map<String, Double>)

/**
 * The on-device sign model: a logistic regression exported by `sawt-esl export-mobile`
 * (`sawt-esl-mobile-v1` JSON). Evaluates StandardScaler -> LogisticRegression exactly as scikit-learn
 * does: `expit` for two classes, softmax for more.
 */
class EslModel(
    val modelVersion: String,
    val classes: List<String>,
    private val featureNames: List<String>,
    private val mean: DoubleArray,
    private val scale: DoubleArray,
    private val coef: Array<DoubleArray>,
    private val intercept: DoubleArray,
    val config: EslConfig,
) {
    fun predictProba(window: SignalWindow): DoubleArray {
        val features = EslFeatures.extract(window, config)
        val z = DoubleArray(featureNames.size) { i ->
            val v = features[featureNames[i]] ?: error("model needs feature ${featureNames[i]}")
            (v - mean[i]) / scale[i]
        }
        val d = DoubleArray(coef.size) { r -> coef[r].indices.sumOf { coef[r][it] * z[it] } + intercept[r] }
        if (classes.size == 2) {
            val p = 1.0 / (1.0 + exp(-d[0]))
            return doubleArrayOf(1 - p, p)
        }
        val top = d.max()
        val e = DoubleArray(d.size) { exp(d[it] - top) }
        val sum = e.sum()
        return DoubleArray(e.size) { e[it] / sum }
    }

    fun classify(window: SignalWindow): SignPrediction {
        val p = predictProba(window)
        val k = p.indices.maxBy { p[it] }
        return SignPrediction(classes[k], p[k], classes.indices.associate { classes[it] to p[it] })
    }

    companion object {
        const val FORMAT = "sawt-esl-mobile-v1"

        /** Parse an exported model. Throws [IllegalArgumentException] for another format or feature version. */
        fun fromJson(text: String): EslModel {
            val o = JSONObject(text)
            require(o.getString("format") == FORMAT) { "unsupported model format ${o.getString("format")}" }
            require(o.getString("featureVersion") == EslPrep.FEATURE_VERSION) {
                "model expects ${o.getString("featureVersion")}, this app produces ${EslPrep.FEATURE_VERSION}"
            }
            val cfg = o.getJSONObject("config")
            val coef = o.getJSONArray("coef")
            return EslModel(
                modelVersion = o.getString("modelVersion"),
                classes = o.getJSONArray("classes").strings(),
                featureNames = o.getJSONArray("featureNames").strings(),
                mean = o.getJSONArray("scalerMean").doubles(),
                scale = o.getJSONArray("scalerScale").doubles(),
                coef = Array(coef.length()) { coef.getJSONArray(it).doubles() },
                intercept = o.getJSONArray("intercept").doubles(),
                config = EslConfig(
                    gridFs = cfg.getDouble("grid_fs"),
                    streams = cfg.getJSONArray("streams").strings().toSet(),
                    shapePoints = cfg.getInt("shape_points"),
                    restWinS = cfg.getDouble("rest_win_s"),
                    segEmgRatio = cfg.getDouble("seg_emg_ratio"),
                    segGyroDps = cfg.getDouble("seg_gyro_dps"),
                    segSmoothS = cfg.getDouble("seg_smooth_s"),
                    segPadS = cfg.getDouble("seg_pad_s"),
                    segMinS = cfg.getDouble("seg_min_s"),
                ),
            )
        }

        private fun JSONArray.strings() = List(length()) { getString(it) }
        private fun JSONArray.doubles() = DoubleArray(length()) { getDouble(it) }
    }
}
