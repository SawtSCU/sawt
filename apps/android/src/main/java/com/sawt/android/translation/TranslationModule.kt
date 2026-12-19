package com.sawt.android.translation

import android.content.Context
import com.sawt.android.BuildConfig
import com.sawt.android.esl.EslModel
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Builds the translation pieces from what is installed: the API URL baked into the build, and the
 * on-device model (a downloaded export in app storage, else the synthetic demo model in debug builds).
 */
object TranslationModule {
    /** Where a downloaded `sawt-esl export-mobile` model is stored (download arrives with the Phase 4 manifest). */
    const val MODEL_FILE = "esl_model.mobile.json"
    private const val DEMO_MODEL_ASSET = "esl-prep-v1/demo-model.json"

    fun onlineTranslator(accessToken: () -> String?): OnlineTranslator? {
        val base = BuildConfig.API_BASE_URL.toHttpUrlOrNull() ?: return null
        val client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            // between two events; the coordinator's 3 s fallback bounds the wait for the text
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        return HttpTranslationApi(base, client, accessToken)
    }

    fun onDeviceTranslator(context: Context): OnDeviceTranslator? {
        val phrases = OnDeviceTranslator.parsePhrases(asset(context, "phrases.json") ?: "{}")
        val downloaded = File(context.filesDir, MODEL_FILE).takeIf { it.isFile }?.readText()
        val json = downloaded ?: asset(context, DEMO_MODEL_ASSET) ?: return null
        return OnDeviceTranslator(EslModel.fromJson(json), phrases)
    }

    fun asset(context: Context, name: String): String? = try {
        context.assets.open(name).bufferedReader().use { it.readText() }
    } catch (e: IOException) {
        null
    }
}
