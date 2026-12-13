package com.example.vortex.ui.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.DeveloperBoard
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.Route
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.vortex.ui.VortexUiState
import com.example.vortex.ui.formatBytes

@Composable
fun StorageAndAbiScreen(
    state: VortexUiState,
    onProbeTranslation: (String) -> String,
    onPurgeOrphaned: () -> Unit,
    onResetAllCache: () -> Unit,
    onClearCrashHistory: () -> Unit,
    modifier: Modifier = Modifier
) {
    val overview = state.storageOverview
    var probeInput by remember {
        mutableStateOf("/storage/emulated/0/Android/obb/com.demo.game/main.1.com.demo.game.obb")
    }
    var probeOutput by remember { mutableStateOf("") }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.FolderCopy, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text("Isolasi Android_${state.settings.virtualSpaceName}", style = MaterialTheme.typography.titleMedium)
                    }
                    if (overview != null) {
                        Text(
                            text = "Data Root: ${overview.dataRootPath}\nOBB Root: ${overview.obbRootPath}",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Total Data: ${formatBytes(overview.totalDataBytes)}", style = MaterialTheme.typography.bodyMedium)
                            Text("Total OBB: ${formatBytes(overview.totalObbBytes)}", style = MaterialTheme.typography.bodyMedium)
                        }
                        Text(
                            text = "Penghematan Zero-Copy OBB: ${formatBytes(overview.zeroCopyObbBytesSaved)} • Native Redirect Hits: ${overview.redirectHitCount}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }
            }
        }

        // Live IO Redirection Tester
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Route, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
                        Spacer(Modifier.width(8.dp))
                        Text("Uji Translasi Path C++ (PLT/GOT)", style = MaterialTheme.typography.titleMedium)
                    }
                    OutlinedTextField(
                        value = probeInput,
                        onValueChange = { probeInput = it },
                        label = { Text("Path Asli yang Diakses Game") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = { probeOutput = onProbeTranslation(probeInput) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .testTag("probe_io_translate_btn")
                    ) {
                        Text("Terjemahkan via libvortex_core.so")
                    }
                    if (probeOutput.isNotBlank()) {
                        Text(
                            text = "Target Terisolasi:\n$probeOutput",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }
            }
        }

        // ABI & DEX/SO Cache Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.DeveloperBoard, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text("Arsitektur ABI & Cache Artefak", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        text = "ABI Aktif Host/Native: ${state.nativeCoreArch}\n" +
                            "Device Supported ABIs: ${state.deviceSupportedAbis.joinToString(", ")}\n" +
                            "Ukuran Cache DEX & .so: ${formatBytes(overview?.totalCacheBytes ?: 0L)}",
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onPurgeOrphaned,
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("purge_orphan_cache_btn")
                        ) {
                            Icon(Icons.Default.CleaningServices, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Cache Yatim")
                        }
                        OutlinedButton(
                            onClick = onResetAllCache,
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                        ) {
                            Text("Reset Semua Cache")
                        }
                    }
                }
            }
        }

        // Crash Isolation Logs
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.BugReport, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.width(6.dp))
                    Text("Log Isolasi Crash (:guest_p0)", style = MaterialTheme.typography.titleMedium)
                }
                if (state.crashReports.isNotEmpty()) {
                    OutlinedButton(onClick = onClearCrashHistory) {
                        Text("Bersihkan")
                    }
                }
            }
        }

        if (state.crashReports.isEmpty()) {
            item {
                Text(
                    text = "Belum ada insiden crash proses tamu. Uji isolasi crash langsung dari sesi game mana pun.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(state.crashReports, key = { it.id }) { report ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.25f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "${report.displayName} • ${report.crashType}",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                        Text(report.summary, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "Proses: ${report.processName} • Status Host: Tetap Stabil",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }
            }
        }
    }
}
