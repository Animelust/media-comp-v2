@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.example.mediacompressor.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.mediacompressor.codec.ImageFormat
import com.example.mediacompressor.codec.Quality
import com.example.mediacompressor.codec.VideoCodec
import java.util.Locale

@Composable
fun MainScreen(vm: MainViewModel) {
    val state by vm.state.collectAsState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty()) vm.addMedia(uris)
    }

    Scaffold(topBar = { TopAppBar(title = { Text("Media Compressor") }) }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Section("Photo format")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ImageFormat.entries.forEach { f ->
                            FilterChip(state.imageFormat == f, { vm.setImageFormat(f) }, { Text(f.label) }, enabled = !state.running)
                        }
                    }
                    if (state.imageFormat == ImageFormat.JXL) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(state.jxlLosslessJpeg, vm::setJxlLosslessJpeg, enabled = !state.running)
                            Text(
                                "  JPEGs: reversible recompression (no quality change)",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }

                    Section("Video codec")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        VideoCodec.entries.forEach { c ->
                            FilterChip(state.videoCodec == c, { vm.setVideoCodec(c) }, { Text(c.label) }, enabled = !state.running)
                        }
                    }
                    state.videoWarning?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }

                    Section("Quality")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Quality.entries.forEach { q ->
                            FilterChip(state.quality == q, { vm.setQuality(q) }, { Text(q.label) }, enabled = !state.running)
                        }
                    }
                    Text(state.quality.blurb, style = MaterialTheme.typography.bodySmall)

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                            },
                            enabled = !state.running,
                        ) { Text("Add photos / videos") }

                        if (state.running) {
                            Button(onClick = vm::cancel) { Text("Cancel") }
                        } else {
                            Button(onClick = vm::start, enabled = state.jobs.any { it.status == JobStatus.QUEUED }) {
                                Text("Compress")
                            }
                            TextButton(onClick = vm::clearFinished) { Text("Clear finished") }
                        }
                    }
                }
            }

            items(state.jobs, key = { it.id }) { job -> JobCard(job) }
        }
    }
}

@Composable
private fun Section(title: String) =
    Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))

@Composable
private fun JobCard(job: MediaJob) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(job.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
            Text(
                "${if (job.isVideo) "Video" else "Photo"} · ${job.status.name.lowercase().replaceFirstChar { it.uppercase() }}" +
                    sizeLine(job),
                style = MaterialTheme.typography.bodySmall,
            )
            if (job.status == JobStatus.RUNNING) {
                if (job.isVideo) {
                    LinearProgressIndicator(progress = { job.progress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            job.note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

private fun sizeLine(job: MediaJob): String {
    val out = job.outputBytes ?: return if (job.inputBytes > 0) " · ${mb(job.inputBytes)}" else ""
    val saved = if (job.inputBytes > 0) (100.0 * (job.inputBytes - out) / job.inputBytes) else 0.0
    return " · ${mb(job.inputBytes)} → ${mb(out)} (${String.format(Locale.US, "%+.0f%%", -saved)})"
}

private fun mb(bytes: Long) = String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
