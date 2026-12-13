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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.FolderSpecial
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.vortex.ui.VortexUiState

@Composable
fun SettingsScreen(
    state: VortexUiState,
    onToggleMemoryScanner: (Boolean) -> Unit,
    onToggleIoRedirection: (Boolean) -> Unit,
    onToggleZeroCopyObb: (Boolean) -> Unit,
    onToggleAutoClean: (Boolean) -> Unit,
    onUpdateVirtualSpaceName: (String) -> Unit,
    onSelectPreferredAbi: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var folderNameInput by remember(state.settings.virtualSpaceName) {
        mutableStateOf(state.settings.virtualSpaceName)
    }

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
                    .border(
                        width = 1.dp,
                        color = if (state.settings.memoryScannerEnabled)
                            MaterialTheme.colorScheme.secondary
                        else
                            MaterialTheme.colorScheme.outline,
                        shape = RoundedCornerShape(16.dp)
                    )
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingSwitchRow(
                        icon = Icons.Default.Memory,
                        title = "Memory Scanner Bawaan (Lazy-Load)",
                        subtitle = "Default NONAKTIF. Jika aktif, modul libvortex_memscan.so hanya dimuat saat Anda menekan FAB scanner di dalam sesi game.",
                        checked = state.settings.memoryScannerEnabled,
                        onCheckedChange = onToggleMemoryScanner,
                        testTag = "setting_memory_scanner_switch"
                    )
                    Text(
                        text = "Status di Memori Host Saat Ini: ${if (state.isMemScanLibLoaded) "LOADED" else "UNLOADED (0 overhead)"}",
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.isMemScanLibLoaded)
                            MaterialTheme.colorScheme.secondary
                        else
                            MaterialTheme.colorScheme.tertiary
                    )
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SettingSwitchRow(
                        icon = Icons.Default.FolderSpecial,
                        title = "IO Redirection Native",
                        subtitle = "Alihkan akses /Android/data & /obb secara langsung via hook PLT/GOT.",
                        checked = state.settings.ioRedirectionEnabled,
                        onCheckedChange = onToggleIoRedirection,
                        testTag = "setting_io_redirect_switch"
                    )
                    SettingSwitchRow(
                        icon = Icons.Default.Speed,
                        title = "Zero-Copy OBB Linking",
                        subtitle = "Hindari penyalinan ulang file OBB besar saat game diluncurkan ulang.",
                        checked = state.settings.zeroCopyObbEnabled,
                        onCheckedChange = onToggleZeroCopyObb,
                        testTag = "setting_zerocopy_obb_switch"
                    )
                    SettingSwitchRow(
                        icon = Icons.Default.CleaningServices,
                        title = "Pembersihan Sesi Otomatis",
                        subtitle = "Bersihkan buffer scanner & service latar belakang saat keluar dari sesi tamu.",
                        checked = state.settings.autoCleanSessionOnExit,
                        onCheckedChange = onToggleAutoClean,
                        testTag = "setting_autoclean_switch"
                    )
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Nama Direktori Ruang Virtual", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "Data dan OBB tamu disimpan pada Android_<nama>/{data,obb}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = folderNameInput,
                            onValueChange = { folderNameInput = it },
                            prefix = { Text("Android_") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = { onUpdateVirtualSpaceName(folderNameInput) },
                            modifier = Modifier.minimumInteractiveComponentSize()
                        ) {
                            Text("Simpan")
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Target ABI Prioritas Ekstraksi .so", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("arm64-v8a", "armeabi-v7a", "x86_64").forEach { abi ->
                            FilterChip(
                                selected = state.settings.preferredAbi == abi,
                                onClick = { onSelectPreferredAbi(abi) },
                                label = { Text(abi) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
