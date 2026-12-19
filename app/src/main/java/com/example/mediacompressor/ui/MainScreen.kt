@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.example.mediacompressor.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.mediacompressor.codec.ImageFormat
import com.example.mediacompressor.codec.Quality
import com.example.mediacompressor.codec.VideoCodec
import com.example.mediacompressor.codec.DeviceCapabilities
import java.util.Locale

@Composable
fun MainScreen(vm: MainViewModel) {
    val state by vm.state.collectAsState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty()) vm.addMedia(uris)
    }
    val queued = state.jobs.count { it.status == JobStatus.QUEUED }
    val completed = state.jobs.count { it.status == JobStatus.DONE }
    val active = state.jobs.count { it.status == JobStatus.RUNNING }
    // Codec discovery is static for the lifetime of this screen; avoid rescanning on queue updates.
    val deviceLabel = remember { DeviceCapabilities.deviceLabel() }
    val encoderReport = remember { DeviceCapabilities.videoReport() }

    Scaffold(topBar = {
        TopAppBar(title = {
            Column {
                Text("MediaForge", fontWeight = FontWeight.Bold)
                Text("On-device media encoding", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        })
    }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Keep the detail.\nLose the bulk.",
                                style = MaterialTheme.typography.headlineMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer)
                            Text("Convert photos and videos to modern formats. Your files stay on your device.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer)
                            Text("●  PRIVATE · OFFLINE PROCESSING",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Metric("Queued", queued.toString(), Modifier.weight(1f))
                        Metric("Active", active.toString(), Modifier.weight(1f))
                        Metric("Done", completed.toString(), Modifier.weight(1f))
                    }
                }
            }
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Device profile", fontWeight = FontWeight.Bold)
                        Text(deviceLabel, style = MaterialTheme.typography.bodySmall)
                        encoderReport.forEach { line ->
                            Text(line, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text("Encoder availability is checked on this phone; actual speed and maximum resolution depend on the active codec.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item {
                Section("Photo format", "Choose the output format for images")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ImageFormat.entries.forEach { f ->
                        FilterChip(state.imageFormat == f, { vm.setImageFormat(f) }, { Text(f.label) }, enabled = !state.running)
                    }
                }
                if (state.imageFormat == ImageFormat.JXL) {
                    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Switch(state.jxlLosslessJpeg, vm::setJxlLosslessJpeg, enabled = !state.running)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text("Reversible JPEG recompression", fontWeight = FontWeight.Medium)
                                Text("Recover the original JPEG bit-for-bit when supported.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            item {
                Section("Video codec", "Choose the output encoder")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VideoCodec.entries.forEach { c ->
                        FilterChip(state.videoCodec == c, { vm.setVideoCodec(c) }, { Text(c.label) }, enabled = !state.running)
                    }
                }
                state.videoWarning?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
            item {
                Section("Quality profile", "Balance file size against visual fidelity")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Quality.entries.forEach { q ->
                        FilterChip(state.quality == q, { vm.setQuality(q) }, { Text(q.label) }, enabled = !state.running)
                    }
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(state.quality.blurb, Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                        enabled = !state.running, modifier = Modifier.weight(1f),
                    ) { Text("＋  Add media") }
                    if (state.running) {
                        Button(vm::cancel, modifier = Modifier.weight(1f)) { Text("Cancel") }
                    } else {
                        Button(vm::start, enabled = queued > 0, modifier = Modifier.weight(1f)) {
                            Text(if (queued > 0) "Encode $queued" else "Encode")
                        }
                    }
                }
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Processing queue", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    TextButton(vm::clearFinished, enabled = !state.running && completed > 0) { Text("Clear done") }
                }
            }
            if (state.jobs.isEmpty()) {
                item {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("＋", style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.primary)
                            Text("Your queue is empty", fontWeight = FontWeight.SemiBold)
                            Text("Add photos or videos to get started.", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            } else {
                items(state.jobs, key = { it.id }) { job -> JobCard(job, onRemove = { vm.removeJob(job.id) }, onOpen = { vm.openOutput(job) }) }
            }
            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun Metric(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier = modifier, shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Section(title: String, subtitle: String) {
    Column(Modifier.padding(top = 4.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun JobCard(job: MediaJob, onRemove: () -> Unit, onOpen: () -> Unit) {
    val statusColor = when (job.status) {
        JobStatus.DONE -> MaterialTheme.colorScheme.primary
        JobStatus.FAILED -> MaterialTheme.colorScheme.error
        JobStatus.RUNNING -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(if (job.isVideo) "VIDEO" else "PHOTO", Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(8.dp))
                Text(job.status.name.lowercase().replaceFirstChar { it.uppercase() },
                    style = MaterialTheme.typography.labelMedium, color = statusColor, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                if (job.status != JobStatus.RUNNING) {
                    TextButton(onClick = onRemove, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                        Text("Remove", style = MaterialTheme.typography.labelSmall)
                    }
                }
                if (job.inputBytes > 0) Text(formatBytes(job.inputBytes),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(job.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 2)
            MediaComparison(inputUri = job.uri, outputUri = job.outputUri, isVideo = job.isVideo)
            if (job.status == JobStatus.RUNNING) {
                if (job.isVideo) {
                    LinearProgressIndicator({ job.progress.coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
                    Text("${(job.progress * 100).toInt().coerceIn(0, 100)}% complete",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Encoding image…", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            job.outputBytes?.let { output ->
                val saved = if (job.inputBytes > 0) 100.0 * (job.inputBytes - output) / job.inputBytes else 0.0
                Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                    Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Output size", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(formatBytes(output), fontWeight = FontWeight.Bold)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("Size change", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(if (saved >= 0) "${saved.toInt()}% smaller" else "${(-saved).toInt()}% larger",
                                fontWeight = FontWeight.SemiBold,
                                color = if (saved >= 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
            if (job.status == JobStatus.DONE && job.outputUri != null) {
                OutlinedButton(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
                    Text("Open exported file")
                }
            }
            job.note?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

private fun formatBytes(bytes: Long): String =
    if (bytes >= 1_048_576L) String.format(Locale.US, "%.2f MB", bytes / 1_048_576.0)
    else if (bytes >= 1_024L) String.format(Locale.US, "%.1f KB", bytes / 1_024.0)
    else "$bytes B"
