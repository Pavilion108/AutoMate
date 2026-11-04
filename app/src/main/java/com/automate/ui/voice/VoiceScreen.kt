package com.automate.ui.voice

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.automate.voice.ModelKind
import com.automate.voice.ModelStatus
import com.automate.voice.VoiceStage

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceScreen(
    onNavigateBack: () -> Unit,
    autoStart: Boolean = false,
    viewModel: VoiceViewModel = hiltViewModel()
) {
    val voice by viewModel.voice.collectAsState()
    val models by viewModel.models.collectAsState()
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) viewModel.toggleMic()
    }

    // QS tile / shortcut opens this screen and immediately starts listening.
    LaunchedEffect(autoStart) {
        if (autoStart && viewModel.hasMicPermission() && voice.stage == VoiceStage.IDLE) {
            viewModel.toggleMic()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Voice Assistant") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.Default.ArrowBack, "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Models", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            models.values.sortedBy { it.entry.kind.ordinal }.forEach { status ->
                ModelCard(status = status, onDownload = { viewModel.download(status.entry.id) })
            }

            Spacer(Modifier.height(4.dp))
            Text("Assistant", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

            FilledTonalButton(
                onClick = {
                    if (viewModel.hasMicPermission()) {
                        viewModel.toggleMic()
                    } else {
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                enabled = voice.stage != VoiceStage.TRANSCRIBING && voice.stage != VoiceStage.THINKING,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    if (voice.stage == VoiceStage.LISTENING) Icons.Default.Stop else Icons.Default.Mic,
                    contentDescription = null,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(Modifier.size(8.dp))
                Text(
                    when (voice.stage) {
                        VoiceStage.LISTENING -> "Listening… tap to stop"
                        VoiceStage.TRANSCRIBING -> "Transcribing…"
                        VoiceStage.THINKING -> "Thinking…"
                        VoiceStage.ERROR -> "Tap to retry"
                        VoiceStage.IDLE -> "Tap to speak"
                    }
                )
            }

            if (voice.transcript.isNotBlank()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("You", style = MaterialTheme.typography.labelMedium)
                        Text(voice.transcript, style = MaterialTheme.typography.bodyMedium)
                        if (voice.response.isNotBlank()) {
                            Text("AutoMate", style = MaterialTheme.typography.labelMedium)
                            Text(voice.response, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }

            voice.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            if (voice.log.isNotEmpty()) {
                Text("Recent", style = MaterialTheme.typography.labelLarge)
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        voice.log.joinToString("\n\n"),
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun ModelCard(status: ModelStatus, onDownload: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(status.entry.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text(
                        "${status.entry.sizeBytes / 1_000_000} MB · ${status.entry.kind.name}",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                when {
                    status.present -> Text("Ready", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                    status.downloading -> Text("${(status.progress * 100).toInt()}%", style = MaterialTheme.typography.labelLarge)
                    else -> Button(onClick = onDownload) { Text("Download") }
                }
            }
            if (status.downloading) {
                LinearProgressIndicator(progress = { status.progress }, modifier = Modifier.fillMaxWidth())
            }
            status.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
