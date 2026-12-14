package com.automate.ui.regularization

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.automate.engine.RegularizationCalc

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RegularizationScreen(
    onNavigateBack: () -> Unit,
    viewModel: RegularizationViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsState()
    LaunchedEffect(Unit) { viewModel.load() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Regularization") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.Default.ArrowBack, "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.load() }, enabled = !state.loading) {
                        Icon(Icons.Default.Refresh, "Refresh")
                    }
                }
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when {
                state.loading -> {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }

                state.error != null -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            state.error.orEmpty(),
                            color = MaterialTheme.colorScheme.error
                        )
                        Button(onClick = { viewModel.load() }) { Text("Retry") }
                    }
                }

                state.items.isEmpty() -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("No regularizable days in the 7-day window.")
                        Button(onClick = { viewModel.load() }) { Text("Refresh") }
                    }
                }

                else -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (state.items.any { !it.applied }) {
                            Button(
                                onClick = { viewModel.applyAll() },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp)
                            ) {
                                Text("Apply all")
                            }
                        }
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            itemsIndexed(
                                items = state.items,
                                key = { _, item -> item.candidate.dateKey }
                            ) { index, item ->
                                CandidateCard(
                                    item = item,
                                    onLocationChange = { viewModel.onLocationChange(index, it) },
                                    onRemarkChange = { viewModel.onRemarkChange(index, it) },
                                    onApply = { viewModel.apply(index) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CandidateCard(
    item: RegularizationViewModel.ItemUi,
    onLocationChange: (String) -> Unit,
    onRemarkChange: (String) -> Unit,
    onApply: () -> Unit
) {
    val candidate = item.candidate
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "${candidate.day} ${candidate.date}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    candidate.currentStatus,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Text(
                "Current: In ${candidate.currentInTime.ifBlank { "—" }} · " +
                    "Out ${candidate.currentOutTime.ifBlank { "—" }}",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "Proposed: In ${candidate.proposedInTime} · Out ${candidate.proposedOutTime}" +
                    if (candidate.proposedOutDate != candidate.date) " (next day)" else "",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "Preview: ${candidate.previewStatus}" +
                    if (candidate.previewHours.isNotBlank()) " · ${candidate.previewHours}" else "",
                style = MaterialTheme.typography.bodySmall
            )
            if (candidate.noTimeIn) {
                Text(
                    "No Time In recorded — using the shift start time.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            OutlinedTextField(
                value = item.locationName,
                onValueChange = onLocationChange,
                label = { Text("Location name") },
                singleLine = true,
                enabled = !item.applied && !item.applying,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = item.remark,
                onValueChange = onRemarkChange,
                label = { Text("Remark (optional)") },
                supportingText = {
                    Text(
                        "${item.previewRemark.length}/${RegularizationCalc.MAX_REASON_LENGTH} · " +
                            item.previewRemark
                    )
                },
                enabled = !item.applied && !item.applying,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onApply,
                    enabled = !item.applied && !item.applying
                ) {
                    if (item.applying) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(if (item.applied) "Applied" else "Apply")
                }
                item.result?.let { result ->
                    Text(
                        result,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (item.applied) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        }
                    )
                }
            }
        }
    }
}
