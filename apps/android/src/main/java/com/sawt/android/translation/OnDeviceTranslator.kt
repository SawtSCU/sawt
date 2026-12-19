package com.sawt.android.translation

import com.sawt.android.esl.EslModel
import com.sawt.android.esl.SignalWindow
import org.json.JSONObject

/** A translated sentence, from either path. */
data class Translation(val text: String, val gloss: String?, val confidence: Double?, val modelVersion: String)

/**
 * The offline path: the same sign model as the server worker, exported for the phone, plus the shared
 * label -> Arabic phrase table (contracts/esl/phrases.json).
 */
class OnDeviceTranslator(private val model: EslModel, private val phrases: Map<String, String>) {
    fun translate(window: SignalWindow): Translation {
        val p = model.classify(window)
        // An unmapped label is still spoken as its gloss rather than dropped (same as the worker).
        return Translation(phrases[p.label] ?: p.label, p.label, p.confidence, model.modelVersion)
    }

    companion object {
        /** Parse contracts/esl/phrases.json; keys starting with `_` are comments. */
        fun parsePhrases(json: String): Map<String, String> {
            val o = JSONObject(json)
            return o.keys().asSequence().filterNot { it.startsWith("_") }.associateWith { o.getString(it) }
        }
    }
}
