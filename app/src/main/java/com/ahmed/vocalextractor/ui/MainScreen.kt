package com.ahmed.vocalextractor.ui

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ahmed.vocalextractor.core.separation.BenchmarkResult
import com.ahmed.vocalextractor.core.separation.InferenceBackend
import com.ahmed.vocalextractor.core.separation.InferenceConfig
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import com.ahmed.vocalextractor.R
import com.ahmed.vocalextractor.work.ExtractionError
import com.ahmed.vocalextractor.work.ExtractionWorker

@Composable
fun MainScreen(vm: MainViewModel) {
    val url by vm.url.collectAsStateWithLifecycle()
    val urlValid by vm.urlValid.collectAsStateWithLifecycle()
    val fast by vm.fast.collectAsStateWithLifecycle()
    val model by vm.model.collectAsStateWithLifecycle()
    val quickModel by vm.quickModel.collectAsStateWithLifecycle()
    val useQuick by vm.useQuick.collectAsStateWithLifecycle()
    val job by vm.job.collectAsStateWithLifecycle()
    val speed by vm.speed.collectAsStateWithLifecycle()
    val engine by vm.engine.collectAsStateWithLifecycle()
    val batteryExempt by vm.batteryExempt.collectAsStateWithLifecycle()
    val running = job is JobState.Running || job is JobState.Paused
    val testing = speed is SpeedTestState.Running

    // A job runs fastest while the app is on screen: keep the screen on until it ends.
    val view = LocalView.current
    DisposableEffect(running, testing) {
        view.keepScreenOn = running || testing
        onDispose { view.keepScreenOn = false }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .safeDrawingPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.title), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.subtitle), style = MaterialTheme.typography.bodyMedium)

            if (model != ModelState.Ready) ModelCard(model, vm)

            UrlField(url, urlValid, enabled = !running, onChange = vm::setUrl)

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.fast_mode), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.fast_mode_desc), style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.width(12.dp))
                Switch(checked = fast, onCheckedChange = vm::setFast, enabled = !running)
            }

            if (model == ModelState.Ready) {
                QuickModelRow(quickModel, useQuick, enabled = !running, onToggle = vm::setUseQuick, onDownload = vm::downloadQuickModel)
            }

            Button(
                onClick = vm::start,
                enabled = !running && !testing && urlValid && model == ModelState.Ready,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(stringResource(R.string.start)) }

            when (val j = job) {
                is JobState.Running -> ProgressCard(j, onCancel = vm::cancel)
                is JobState.Paused -> ResultCard(
                    title = stringResource(R.string.paused_title, j.percent),
                    body = stringResource(R.string.paused_body),
                    isError = false,
                    onDismiss = vm::cancel,
                    dismissLabel = stringResource(R.string.cancel),
                )
                is JobState.Done -> ResultCard(
                    title = stringResource(R.string.done_title),
                    body = stringResource(R.string.done_body, j.fileName),
                    isError = false,
                    onDismiss = vm::dismissResult,
                )
                is JobState.Failed -> ResultCard(
                    title = stringResource(R.string.error_title),
                    body = j.error.message(LocalContext.current, j.detail),
                    isError = j.error != ExtractionError.CANCELLED,
                    onDismiss = vm::dismissResult,
                )
                JobState.Idle -> Unit
            }

            if (model == ModelState.Ready) {
                SpeedCard(speed, engine, enabled = !running, onRun = vm::runSpeedTest)
            }
            if (!batteryExempt) BatteryCard()
            ShareLogButton(vm)

            Text(
                stringResource(R.string.notice_personal),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun UrlField(url: String, valid: Boolean, enabled: Boolean, onChange: (String) -> Unit) {
    val context = LocalContext.current
    Column {
        OutlinedTextField(
            value = url,
            onValueChange = onChange,
            enabled = enabled,
            singleLine = true,
            label = { Text(stringResource(R.string.url_label)) },
            placeholder = { Text(stringResource(R.string.url_hint)) },
            // Links read left to right even in an Arabic layout.
            textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            isError = url.isNotBlank() && !valid,
            supportingText = if (url.isNotBlank() && !valid) {
                { Text(stringResource(R.string.url_invalid)) }
            } else {
                null
            },
            trailingIcon = if (url.isNotEmpty() && enabled) {
                { IconButton(onClick = { onChange("") }) { Icon(Icons.Filled.Clear, stringResource(R.string.clear)) } }
            } else {
                null
            },
            modifier = Modifier.fillMaxWidth(),
        )
        TextButton(
            onClick = {
                context.getSystemService(ClipboardManager::class.java)?.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(context)?.toString()
                    ?.let(onChange)
            },
            enabled = enabled,
        ) { Text(stringResource(R.string.paste)) }
    }
}

@Composable
private fun ModelCard(state: ModelState, vm: MainViewModel) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importModel(uri)
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.model_title), style = MaterialTheme.typography.titleMedium)
            when (state) {
                is ModelState.Installing -> {
                    Text(stringResource(R.string.model_downloading, state.percent))
                    LinearProgressIndicator(progress = { state.percent / 100f }, modifier = Modifier.fillMaxWidth())
                }
                else -> {
                    Text(stringResource(R.string.model_missing), style = MaterialTheme.typography.bodyMedium)
                    if (state is ModelState.Failed) {
                        Text(
                            if (state.badFile) stringResource(R.string.model_error_bad_file)
                            else stringResource(R.string.model_error_download, state.message),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = vm::downloadModel) { Text(stringResource(R.string.model_download)) }
                        OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.model_import)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProgressCard(state: JobState.Running, onCancel: () -> Unit) {
    val context = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.padding(end = 12.dp).width(20.dp).height(20.dp), strokeWidth = 2.dp)
                Text(
                    ExtractionWorker.stageText(context, state.stage, state.chunksDone, state.chunksTotal),
                    modifier = Modifier.weight(1f),
                )
                Text(stringResource(R.string.progress_percent, state.percent))
            }
            // Progress runs left to right like a timeline, whatever the layout direction.
            androidx.compose.runtime.CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                LinearProgressIndicator(progress = { state.percent / 100f }, modifier = Modifier.fillMaxWidth())
            }
            if (state.etaSeconds >= 0) {
                val left = if (state.etaSeconds < 60) {
                    stringResource(R.string.eta_less_than_minute)
                } else {
                    stringResource(R.string.eta_minutes, ((state.etaSeconds + 30) / 60).toInt())
                }
                Text(stringResource(R.string.eta, left), style = MaterialTheme.typography.bodyMedium)
            }
            Text(stringResource(R.string.keep_open_hint), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
        }
    }
}

@Composable
private fun ResultCard(
    title: String,
    body: String,
    isError: Boolean,
    onDismiss: () -> Unit,
    dismissLabel: String = stringResource(R.string.dismiss),
) {
    val colors = if (isError) {
        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    } else {
        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    }
    Card(Modifier.fillMaxWidth(), colors = colors) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body)
            TextButton(onClick = onDismiss) { Text(dismissLabel) }
        }
    }
}

@Composable
private fun engineName(config: InferenceConfig): String = when (config.backend) {
    InferenceBackend.CPU -> stringResource(R.string.engine_cpu, config.threads)
    InferenceBackend.XNNPACK -> stringResource(R.string.engine_xnnpack, config.threads)
    InferenceBackend.NNAPI_FP16 -> stringResource(R.string.engine_nnapi)
}

@Composable
private fun SpeedCard(state: SpeedTestState, engine: Pair<InferenceConfig, Float>, enabled: Boolean, onRun: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.speed_title), style = MaterialTheme.typography.titleMedium)
            val (config, seconds) = engine
            if (seconds > 0) {
                // 5-minute song: 68 chunks in standard mode, 53 in fast mode.
                Text(
                    stringResource(
                        R.string.speed_tested,
                        engineName(config),
                        seconds,
                        (68 * seconds / 60).roundToInt().coerceAtLeast(1),
                        (53 * seconds / 60).roundToInt().coerceAtLeast(1),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                // The quick model needs about 30% of the compute (225 vs 759 GFLOP per chunk).
                Text(
                    stringResource(R.string.speed_quick_estimate, (68 * seconds * QUICK_RATIO / 60).roundToInt().coerceAtLeast(1)),
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Text(stringResource(R.string.speed_untested, engineName(config)), style = MaterialTheme.typography.bodyMedium)
            }
            val results: List<BenchmarkResult> = when (state) {
                is SpeedTestState.Running -> state.results
                is SpeedTestState.Done -> state.results
                else -> emptyList()
            }
            for (r in results) {
                val verdict = when {
                    r.error != null || r.runMillis == null -> stringResource(R.string.speed_result_unavailable)
                    !r.usable -> stringResource(R.string.speed_result_wrong)
                    else -> stringResource(R.string.speed_result_ms, r.runMillis!! / 1000f)
                }
                Text(stringResource(R.string.speed_result_line, engineName(r.config), verdict), style = MaterialTheme.typography.bodySmall)
            }
            when (state) {
                is SpeedTestState.Running -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.padding(end = 12.dp).width(20.dp).height(20.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.speed_running, engineName(state.testing)))
                }
                is SpeedTestState.Failed -> Text(
                    stringResource(R.string.speed_failed, state.message),
                    color = MaterialTheme.colorScheme.error,
                )
                else -> Unit
            }
            if (state !is SpeedTestState.Running) {
                OutlinedButton(onClick = onRun, enabled = enabled) { Text(stringResource(R.string.speed_run)) }
            }
        }
    }
}

@SuppressLint("BatteryLife") // Personal app, not on Google Play: asking directly is the point.
@Composable
private fun BatteryCard() {
    val context = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.battery_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.battery_body), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:${context.packageName}"))
                runCatching { context.startActivity(intent) }
                    .onFailure { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }) { Text(stringResource(R.string.battery_allow)) }
        }
    }
}

@Composable
private fun ShareLogButton(vm: MainViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val title = stringResource(R.string.share_log_title)
    TextButton(onClick = {
        scope.launch {
            val text = vm.diagnostics()
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, title)
                .putExtra(Intent.EXTRA_TEXT, text.takeLast(90_000))
            context.startActivity(Intent.createChooser(send, title))
        }
    }) { Text(stringResource(R.string.share_log)) }
}

/** Compute of the quick model relative to Kim Vocal 2 (225 / 759 GFLOP per chunk). */
private const val QUICK_RATIO = 0.3f

@Composable
private fun QuickModelRow(
    state: ModelState,
    useQuick: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onDownload: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.quick_model), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.quick_model_desc), style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = useQuick && state == ModelState.Ready,
                onCheckedChange = onToggle,
                enabled = enabled && state == ModelState.Ready,
            )
        }
        when (state) {
            ModelState.Ready -> Unit
            is ModelState.Installing -> {
                Text(stringResource(R.string.model_downloading, state.percent), style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(progress = { state.percent / 100f }, modifier = Modifier.fillMaxWidth())
            }
            else -> {
                if (state is ModelState.Failed) {
                    Text(
                        if (state.badFile) stringResource(R.string.model_error_bad_file)
                        else stringResource(R.string.model_error_download, state.message),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OutlinedButton(onClick = onDownload, enabled = enabled) { Text(stringResource(R.string.quick_model_download)) }
            }
        }
    }
}
