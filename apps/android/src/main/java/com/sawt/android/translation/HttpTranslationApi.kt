package com.sawt.android.translation

import com.sawt.android.esl.SignalWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

/** The online path: a window in, the server's event stream out. */
fun interface OnlineTranslator {
    fun stream(window: SignalWindow): Flow<TranslationEvent>
}

/** The server refused the request before streaming (400 / 401 / 413 / 429 ...). */
class TranslationRejectedException(val status: Int, val code: String?) :
    IOException("translation rejected: HTTP $status ${code.orEmpty()}")

/**
 * `POST /api/v1/translations` over OkHttp, reading the `text/event-stream` reply line by line.
 * Cancelling the collector cancels the HTTP call, which closes the connection; the API then cancels
 * its worker call and frees the user's concurrency slot.
 *
 * @param baseUrl API root ending in `/api/v1/`
 * @param accessToken current Phase 1 access JWT, or null when signed out (the request then fails with 401)
 */
class HttpTranslationApi(
    private val baseUrl: HttpUrl,
    private val client: OkHttpClient,
    private val accessToken: () -> String?,
) : OnlineTranslator {

    override fun stream(window: SignalWindow): Flow<TranslationEvent> = callbackFlow {
        val request = Request.Builder()
            .url(baseUrl.resolve("translations")!!)
            .header("Accept", "text/event-stream")
            .apply { accessToken()?.let { header("Authorization", "Bearer $it") } }
            .post(TranslationPayload.toJson(window).toRequestBody(JSON))
            .build()
        val call = client.newCall(request)
        launch(Dispatchers.IO) {
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        val code = runCatching { JSONObject(response.body!!.string()).optString("code") }.getOrNull()
                        throw TranslationRejectedException(response.code, code?.ifEmpty { null })
                    }
                    val source = response.body!!.source()
                    val parser = SseParser()
                    while (true) {
                        val line = source.readUtf8Line() ?: break
                        parser.feed(line)?.let { raw -> TranslationEvent.from(raw)?.let { send(it) } }
                    }
                    parser.feed("")?.let { raw -> TranslationEvent.from(raw)?.let { send(it) } }
                }
                close()
            } catch (e: Exception) {
                close(e)
            }
        }
        awaitClose { call.cancel() }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
    }
}
