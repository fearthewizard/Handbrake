package app.handbrakemobile

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { App() }
            }
        }
    }
}

sealed interface UiState {
    data object Idle : UiState
    data object Running : UiState
    data class Done(val outBytes: Long, val uri: Uri?) : UiState
    data class Failed(val message: String) : UiState
}

fun fmtSize(b: Long): String = when {
    b >= 1_000_000_000 -> String.format(Locale.US, "%.2f GB", b / 1e9)
    b >= 1_000_000 -> String.format(Locale.US, "%.1f MB", b / 1e6)
    else -> String.format(Locale.US, "%d KB", b / 1000)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var info by remember { mutableStateOf<VideoInfo?>(null) }
    var presetName by remember { mutableStateOf(Presets.all[2].name) }
    var maxHeight by remember { mutableStateOf<Int?>(Presets.all[2].maxHeight) }
    var codec by remember { mutableStateOf(Presets.all[2].codec) }
    var rf by remember { mutableFloatStateOf(Presets.all[2].rf.toFloat()) }
    var audioKbps by remember { mutableIntStateOf(128) }
    var state by remember { mutableStateOf<UiState>(UiState.Idle) }
    var transformer by remember { mutableStateOf<Transformer?>(null) }
    var progress by remember { mutableIntStateOf(0) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            runCatching { readInfo(ctx, uri) }
                .onSuccess { info = it; state = UiState.Idle }
                .onFailure { state = UiState.Failed("Couldn't read that video: ${it.message}") }
        }
    }

    LaunchedEffect(transformer) {
        val t = transformer ?: return@LaunchedEffect
        val holder = ProgressHolder()
        while (true) {
            if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) progress = holder.progress
            delay(300)
        }
    }

    Column(
        Modifier.safeDrawingPadding().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("HandBrake Mobile", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Shrink videos with constant-quality style presets.",
            style = MaterialTheme.typography.bodyMedium,
        )

        Button(onClick = {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }, enabled = state != UiState.Running) { Text(if (info == null) "Choose video" else "Change video") }

        val v = info
        if (v != null) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(v.name, style = MaterialTheme.typography.titleSmall)
                    Text("${v.width}×${v.height} · ${v.durationMs / 1000}s · ${fmtSize(v.sizeBytes)}")
                }
            }

            Text("Preset", style = MaterialTheme.typography.titleSmall)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Presets.all.forEach { p ->
                    FilterChip(selected = presetName == p.name, onClick = {
                        presetName = p.name; maxHeight = p.maxHeight; codec = p.codec; rf = p.rf.toFloat()
                    }, label = { Text(p.name) })
                }
            }

            Text("Resolution", style = MaterialTheme.typography.titleSmall)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf<Pair<String, Int?>>("Original" to null, "1080p" to 1080, "720p" to 720, "480p" to 480).forEach { (l, h) ->
                    FilterChip(selected = maxHeight == h, onClick = { maxHeight = h; presetName = "Custom" }, label = { Text(l) })
                }
            }

            Text("Video codec", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Codec.entries.forEach { c ->
                    FilterChip(selected = codec == c, onClick = { codec = c; presetName = "Custom" }, label = { Text(c.label) })
                }
            }

            Text("Quality (RF ${rf.toInt()}) — lower is better quality, larger file", style = MaterialTheme.typography.titleSmall)
            Slider(value = rf, onValueChange = { rf = it; presetName = "Custom" }, valueRange = 16f..34f, steps = 17)
            Text(
                "HandBrake suggests RF 18–22 for 480p, 19–23 for 720p, 20–24 for 1080p, 22–28 for 4K.",
                style = MaterialTheme.typography.bodySmall,
            )

            Text("Audio (AAC)", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(96, 128, 192).forEach { k ->
                    FilterChip(selected = audioKbps == k, onClick = { audioKbps = k }, label = { Text("$k kbps") })
                }
            }

            val plan = makePlan(v, maxHeight, rf.toInt(), codec, audioKbps)
            val est = estimateBytes(plan, v.durationMs)
            Text(
                "Output ${plan.outW}×${plan.outH}, ~${fmtSize(est)} (estimate)" +
                    if (v.sizeBytes > 0) " vs ${fmtSize(v.sizeBytes)} original" else "",
                style = MaterialTheme.typography.bodyLarge,
            )

            when (val s = state) {
                UiState.Running -> {
                    LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                    Text("Encoding… $progress%")
                    OutlinedButton(onClick = {
                        transformer?.cancel(); transformer = null; state = UiState.Idle
                    }) { Text("Cancel") }
                }
                else -> {
                    Button(onClick = {
                        progress = 0
                        state = UiState.Running
                        val out = File(ctx.cacheDir, "encode_tmp.mp4")
                        transformer = startExport(ctx, v, plan, out,
                            onDone = { result ->
                                transformer = null
                                scope.launch {
                                    val base = v.name.substringBeforeLast('.')
                                    val saved = withContext(Dispatchers.IO) {
                                        saveToGallery(ctx, out, "${base}_hb_${System.currentTimeMillis() / 1000}.mp4")
                                    }
                                    val size = out.length()
                                    out.delete()
                                    state = UiState.Done(size, saved)
                                }
                            },
                            onError = { e -> transformer = null; state = UiState.Failed(e.message ?: "Encode failed") })
                    }, modifier = Modifier.fillMaxWidth()) { Text("Start encode") }

                    if (s is UiState.Done) {
                        val saving = if (v.sizeBytes > 0) 100 - (s.outBytes * 100 / v.sizeBytes) else 0
                        Text("Done: ${fmtSize(s.outBytes)} ($saving% smaller). Saved to Movies/HandBrakeMobile.")
                        s.uri?.let { u ->
                            OutlinedButton(onClick = {
                                ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "video/mp4")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                            }) { Text("Play result") }
                        }
                    }
                    if (s is UiState.Failed) Text(s.message, color = MaterialTheme.colorScheme.error)
                }
            }
        } else if (state is UiState.Failed) {
            Text((state as UiState.Failed).message, color = MaterialTheme.colorScheme.error)
        }
    }
}
