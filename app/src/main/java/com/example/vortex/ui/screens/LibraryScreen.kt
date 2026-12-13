package com.example.vortex.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.vortex.model.ImportSource
import com.example.vortex.model.InstalledAppCandidate
import com.example.vortex.model.ProfilePreset
import com.example.vortex.model.VirtualAppEntry
import com.example.vortex.ui.VortexUiState
import com.example.vortex.ui.formatBytes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    state: VortexUiState,
    onPickExternalApk: () -> Unit,
    onOpenInstalledPicker: () -> Unit,
    onImportCandidate: (InstalledAppCandidate) -> Unit,
    onAttachObb: (VirtualAppEntry) -> Unit,
    onChangeProfile: (String, ProfilePreset) -> Unit,
    onLaunchApp: (VirtualAppEntry) -> Unit,
    onOpenSandboxLab: (VirtualAppEntry) -> Unit,
    onDeleteApp: (VirtualAppEntry) -> Unit,
    showInstalledSheet: Boolean,
    onDismissInstalledSheet: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            HeroStatusBanner(state = state)
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onPickExternalApk,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("import_external_apk_button")
                ) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Impor .APK")
                }
                OutlinedButton(
                    onClick = onOpenInstalledPicker,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("import_installed_app_button")
                ) {
                    Icon(Icons.Default.Apps, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Dari Terinstal")
                }
            }
        }

        if (state.apps.isEmpty()) {
            item {
                EmptyLibraryCard(
                    virtualSpaceName = state.settings.virtualSpaceName,
                    onPickExternalApk = onPickExternalApk,
                    onOpenInstalledPicker = onOpenInstalledPicker
                )
            }
        } else {
            item {
                Text(
                    text = "Kontainer Game Aktif (${state.apps.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }
            items(state.apps, key = { it.packageName }) { entry ->
                VirtualAppCard(
                    entry = entry,
                    virtualSpaceName = state.settings.virtualSpaceName,
                    onAttachObb = { onAttachObb(entry) },
                    onChangeProfile = { preset -> onChangeProfile(entry.packageName, preset) },
                    onLaunch = { onLaunchApp(entry) },
                    onOpenLab = { onOpenSandboxLab(entry) },
                    onDelete = { onDeleteApp(entry) }
                )
            }
        }
    }

    if (showInstalledSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = onDismissInstalledSheet,
            sheetState = sheetState
        ) {
            InstalledAppsSheet(
                candidates = state.installedCandidates,
                isLoading = state.isLoadingCandidates,
                existingPackages = state.apps.map { it.packageName }.toSet(),
                onSelect = { candidate ->
                    onImportCandidate(candidate)
                    onDismissInstalledSheet()
                }
            )
        }
    }
}

@Composable
private fun HeroStatusBanner(state: VortexUiState) {
    val gradient = Brush.linearGradient(
        colors = listOf(
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f),
            MaterialTheme.colorScheme.surfaceContainerHigh
        )
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(gradient)
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(18.dp))
            .padding(18.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Android_${state.settings.virtualSpaceName}",
                        style = MaterialTheme.typography.titleLarge,
                        fontFamily = JetBrainsMonoFontFamily,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Proses Tamu Terisolasi (:guest_p0) • ${state.nativeCoreArch}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = "Status Isolasi",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MiniBadge(
                    text = if (state.settings.ioRedirectionEnabled) "IO Redirect ON" else "IO Redirect OFF",
                    active = state.settings.ioRedirectionEnabled
                )
                MiniBadge(
                    text = if (state.settings.memoryScannerEnabled) "Scanner Ready" else "Scanner OFF (0 MB)",
                    active = state.settings.memoryScannerEnabled
                )
                MiniBadge(
                    text = "${state.apps.size} App",
                    active = state.apps.isNotEmpty()
                )
            }
        }
    }
}

@Composable
private fun MiniBadge(text: String, active: Boolean) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (active)
            MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f)
        else
            MaterialTheme.colorScheme.surface.copy(alpha = 0.7f)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (active)
                MaterialTheme.colorScheme.onTertiaryContainer
            else
                MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun VirtualAppCard(
    entry: VirtualAppEntry,
    virtualSpaceName: String,
    onAttachObb: () -> Unit,
    onChangeProfile: (ProfilePreset) -> Unit,
    onLaunch: () -> Unit,
    onOpenLab: () -> Unit,
    onDelete: () -> Unit
) {
    var profileMenuExpanded by remember { mutableStateOf(false) }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
            .testTag("virtual_app_card_${entry.packageName}")
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.SportsEsports,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${entry.packageName} • v${entry.versionName}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("delete_app_${entry.packageName}")
                ) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = "Hapus dari ruang virtual",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MiniBadge(
                    text = if (entry.sourceType == ImportSource.EXTERNAL_APK) "APK Eksternal" else "Zero-Copy Terinstal",
                    active = true
                )
                MiniBadge(text = "ABI ${entry.primaryAbi}", active = true)
                MiniBadge(text = "${entry.componentCount} Komponen", active = false)
            }

            Text(
                text = "Isolasi: Android_$virtualSpaceName/{data,obb}/${entry.packageName}\n" +
                    "OBB: ${entry.obbFileCount} file (${formatBytes(entry.obbTotalBytes)}) • " +
                    "Native Cache: ${formatBytes(entry.nativeLibBytes)} • Launch: ${entry.launchCount}x",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box {
                    OutlinedButton(
                        onClick = { profileMenuExpanded = true },
                        modifier = Modifier.minimumInteractiveComponentSize()
                    ) {
                        Text(entry.activeProfile.label, maxLines = 1)
                    }
                    DropdownMenu(
                        expanded = profileMenuExpanded,
                        onDismissRequest = { profileMenuExpanded = false }
                    ) {
                        ProfilePreset.entries.forEach { preset ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(preset.label, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            preset.description,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                },
                                onClick = {
                                    profileMenuExpanded = false
                                    onChangeProfile(preset)
                                }
                            )
                        }
                    }
                }

                OutlinedButton(
                    onClick = onAttachObb,
                    modifier = Modifier.minimumInteractiveComponentSize()
                ) {
                    Icon(Icons.Default.FolderZip, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("OBB")
                }

                OutlinedButton(
                    onClick = onOpenLab,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("lab_app_${entry.packageName}")
                ) {
                    Text("Lab")
                }

                Button(
                    onClick = onLaunch,
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .testTag("launch_app_${entry.packageName}")
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Jalankan")
                }
            }
        }
    }
}

@Composable
private fun EmptyLibraryCard(
    virtualSpaceName: String,
    onPickExternalApk: () -> Unit,
    onOpenInstalledPicker: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(18.dp))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Memory,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(44.dp)
            )
            Text(
                text = "Ruang Virtual Masih Kosong",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Impor file .apk tanpa instalasi OS atau kloning game terinstal ke sandbox terisolasi Android_$virtualSpaceName.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onPickExternalApk) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Pilih APK")
                }
                OutlinedButton(onClick = onOpenInstalledPicker) {
                    Text("Pilih Terinstal")
                }
            }
        }
    }
}

@Composable
private fun InstalledAppsSheet(
    candidates: List<InstalledAppCandidate>,
    isLoading: Boolean,
    existingPackages: Set<String>,
    onSelect: (InstalledAppCandidate) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var onlyGames by remember { mutableStateOf(false) }

    val filtered = remember(candidates, searchQuery, onlyGames) {
        candidates.filter { item ->
            val matchQuery = searchQuery.isBlank() ||
                item.displayName.contains(searchQuery, ignoreCase = true) ||
                item.packageName.contains(searchQuery, ignoreCase = true)
            val matchGame = !onlyGames || item.isGameCategory
            matchQuery && matchGame
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Impor dari Aplikasi Terinstal", style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            label = { Text("Cari nama game atau package...") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = !onlyGames,
                onClick = { onlyGames = false },
                label = { Text("Semua Aplikasi (${candidates.size})") }
            )
            FilterChip(
                selected = onlyGames,
                onClick = { onlyGames = true },
                label = { Text("Kategori Game (${candidates.count { it.isGameCategory }})") }
            )
        }
        HorizontalDivider()

        if (isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        } else if (filtered.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("Tidak ada aplikasi cocok ditemukan.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filtered, key = { it.packageName }) { item ->
                    val alreadyAdded = item.packageName in existingPackages
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                            .clickable(enabled = !alreadyAdded) { onSelect(item) }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.displayName,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${item.packageName} • ${formatBytes(item.apkSizeBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        AnimatedVisibility(visible = item.isGameCategory) {
                            MiniBadge(text = "GAME", active = true)
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (alreadyAdded) "Ada" else "Impor",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (alreadyAdded)
                                MaterialTheme.colorScheme.onSurfaceVariant
                            else
                                MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}
