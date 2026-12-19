package com.sawt.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.sawt.android.esl.EslPrep
import com.sawt.android.esl.RawWindowJson
import com.sawt.android.translation.AndroidLocalSpeech
import com.sawt.android.translation.AudioTrackPlayer
import com.sawt.android.translation.TranslationCoordinator
import com.sawt.android.translation.TranslationModule
import com.sawt.android.translation.TranslationSource
import com.sawt.android.translation.TranslationState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Translation screen. Until the armband connection exists, sentences come from the sample windows
 * bundled with debug builds (the golden vectors in contracts/golden), run through the real pipeline:
 * on-phone preprocessing, then the server with a 3 s fallback to the on-device model.
 */
class MainActivity : ComponentActivity() {
    private var token by mutableStateOf("")
    private var offlineOnly by mutableStateOf(false)
    private var state by mutableStateOf<TranslationState?>(null)
    private var running: Job? = null

    private val player = AudioTrackPlayer()
    private lateinit var speech: AndroidLocalSpeech
    private lateinit var coordinator: TranslationCoordinator
    private var onlineAvailable = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        speech = AndroidLocalSpeech(this)
        val online = TranslationModule.onlineTranslator { token.trim().ifEmpty { null } }
        onlineAvailable = online != null
        coordinator = TranslationCoordinator(online, TranslationModule.onDeviceTranslator(this), player, speech)
        val samples = listOf("FIST" to "esl-prep-v1/fist.json", "WAVE" to "esl-prep-v1/wave.json")
            .mapNotNull { (name, asset) -> TranslationModule.asset(this, asset)?.let { name to it } }

        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    TranslationScreen(
                        state = state,
                        samples = samples.map { it.first },
                        onlineAvailable = onlineAvailable,
                        token = token,
                        onToken = { token = it },
                        offlineOnly = offlineOnly,
                        onOfflineOnly = { offlineOnly = it },
                        onSample = { name -> translate(samples.first { it.first == name }.second) },
                    )
                }
            }
        }
    }

    private fun translate(goldenJson: String) {
        running?.cancel()
        running = lifecycleScope.launch {
            val window = withContext(Dispatchers.Default) { EslPrep.prepare(RawWindowJson.parseGolden(goldenJson)) }
            coordinator.translate(window, forceOffline = offlineOnly).collect { state = it }
        }
    }

    override fun onDestroy() {
        running?.cancel()
        player.release()
        speech.shutdown()
        super.onDestroy()
    }
}

@Composable
private fun TranslationScreen(
    state: TranslationState?,
    samples: List<String>,
    onlineAvailable: Boolean,
    token: String,
    onToken: (String) -> Unit,
    offlineOnly: Boolean,
    onOfflineOnly: (Boolean) -> Unit,
    onSample: (String) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Sawt", style = MaterialTheme.typography.headlineLarge)
        if (onlineAvailable) {
            OutlinedTextField(
                value = token,
                onValueChange = onToken,
                label = { Text("Access token (from /auth/login)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Text("Online translation is not configured in this build.")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = offlineOnly || !onlineAvailable, onCheckedChange = onOfflineOnly, enabled = onlineAvailable)
            Text("  On-device model only")
        }
        if (samples.isEmpty()) {
            Text("No sensor input yet: connect the armband. Sample sentences are included in debug builds.")
        } else {
            Text("Sign a sample sentence:")
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                samples.forEach { Button(onClick = { onSample(it) }) { Text(it) } }
            }
        }
        ResultCard(state)
    }
}

@Composable
private fun ResultCard(state: TranslationState?) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (state) {
                null -> Text("Waiting for a sentence…")
                TranslationState.Translating -> Text("Translating…")
                is TranslationState.Failed -> Text("Could not translate: ${state.reason}")
                is TranslationState.Translated -> {
                    val mode = if (state.source == TranslationSource.ONLINE) "Online" else "Offline"
                    Text(mode, style = MaterialTheme.typography.labelLarge)
                    Text(
                        state.translation.text,
                        fontSize = 34.sp,
                        style = MaterialTheme.typography.headlineMedium.copy(textDirection = TextDirection.Rtl),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    state.translation.confidence?.let { Text("Confidence ${(it * 100).toInt()}%") }
                    state.fallbackReason?.let { Text("Offline because: $it") }
                    Text("Model ${state.translation.modelVersion} · speech: ${state.speech.name.lowercase()}")
                }
            }
        }
    }
}
