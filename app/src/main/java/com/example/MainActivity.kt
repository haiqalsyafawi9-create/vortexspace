package com.example

import com.example.vortex.ui.VortexViewModel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import com.example.vortex.storage.VirtualStorageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderSpecial
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.outlined.FolderSpecial
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.VortexSpaceTheme
import com.example.vortex.runtime.GuestSessionBridge
import com.example.vortex.ui.screens.LibraryScreen
import com.example.vortex.ui.screens.SettingsScreen
import com.example.vortex.ui.screens.StorageAndAbiScreen

private enum class VortexRoute(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    LIBRARY("library", "Ruang Virtual", Icons.Filled.SportsEsports, Icons.Outlined.SportsEsports),
    STORAGE("storage", "Storage & ABI", Icons.Filled.FolderSpecial, Icons.Outlined.FolderSpecial),
    SETTINGS("settings", "Pengaturan", Icons.Filled.Settings, Icons.Outlined.Settings)
}

class MainActivity : ComponentActivity() {
    private val viewModel: VortexViewModel by viewModels()

    private val guestEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                GuestSessionBridge.ACTION_GUEST_CRASH -> viewModel.scanForCrashFiles()
                GuestSessionBridge.ACTION_GUEST_CLEAN_EXIT -> viewModel.refreshStorageMetrics()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ensureExternalStorageReady()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val filter = IntentFilter().apply {
            addAction(GuestSessionBridge.ACTION_GUEST_CRASH)
            addAction(GuestSessionBridge.ACTION_GUEST_CLEAN_EXIT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(guestEventReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(guestEventReceiver, filter)
        }

        setContent {
            VortexSpaceTheme {
                VortexSpaceRoot(viewModel = viewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ensureExternalStorageReady()
        viewModel.scanForCrashFiles()
        viewModel.refreshStorageMetrics()
    }

    private fun ensureExternalStorageReady() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
            !android.os.Environment.isExternalStorageManager()
        ) {
            try {
                val intent = android.content.Intent(
                    android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    android.net.Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } catch (_: Exception) {
                try {
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (_: Exception) {
                }
            }
            return
        }
        try {
            val storageManager = com.example.vortex.storage.VirtualStorageManager(applicationContext)
            val spaceName = viewModel.uiState.value.virtualSpaceName.ifBlank { "VortexSpace" }
            storageManager.getVirtualRoot(spaceName)
            storageManager.getDataRoot(spaceName)
            storageManager.getObbRoot(spaceName)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(guestEventReceiver) }
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VortexSpaceRoot(viewModel: VortexViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: VortexRoute.LIBRARY.route
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    var showInstalledSheet by remember { mutableStateOf(false) }
    var pendingObbTargetPkg by remember { mutableStateOf<String?>(null) }

    val apkPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importExternalApk(uri)
        }
    }

    val obbPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val pkg = pendingObbTargetPkg
        pendingObbTargetPkg = null
        if (uri != null && pkg != null) {
            viewModel.attachObbFile(pkg, uri)
        }
    }

    LaunchedEffect(state.statusBanner) {
        val msg = state.statusBanner
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.dismissStatusBanner()
        }
    }

    // Adaptive layout: use NavigationRail on medium/expanded widths
    val isWideScreen = LocalConfiguration.current.screenWidthDp >= 600

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                title = {
                    Text(
                        text = "VortexSpace",
                        style = MaterialTheme.typography.titleLarge
                    )
                }
            )
        },
        bottomBar = {
            if (!isWideScreen) {
                NavigationBar {
                    VortexRoute.entries.forEach { dest ->
                        val selected = currentRoute == dest.route
                        NavigationBarItem(
                            selected = selected,
                            onClick = {
                                if (!selected) {
                                    navController.navigate(dest.route) {
                                        popUpTo(VortexRoute.LIBRARY.route) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                    contentDescription = dest.label
                                )
                            },
                            label = { Text(dest.label) },
                            modifier = Modifier.testTag("nav_${dest.route}")
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (isWideScreen) {
                NavigationRail {
                    VortexRoute.entries.forEach { dest ->
                        val selected = currentRoute == dest.route
                        NavigationRailItem(
                            selected = selected,
                            onClick = {
                                if (!selected) {
                                    navController.navigate(dest.route) {
                                        popUpTo(VortexRoute.LIBRARY.route) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                    contentDescription = dest.label
                                )
                            },
                            label = { Text(dest.label) },
                            modifier = Modifier.testTag("nav_rail_${dest.route}")
                        )
                    }
                }
                Spacer(Modifier.width(4.dp))
            }

            Box(modifier = Modifier.weight(1f)) {
                NavHost(
                    navController = navController,
                    startDestination = VortexRoute.LIBRARY.route
                ) {
                    composable(VortexRoute.LIBRARY.route) {
                        LibraryScreen(
                            state = state,
                            onPickExternalApk = {
                                apkPickerLauncher.launch(
                                    arrayOf("application/vnd.android.package-archive", "*/*")
                                )
                            },
                            onOpenInstalledPicker = {
                                viewModel.loadInstalledApps()
                                showInstalledSheet = true
                            },
                            onImportCandidate = { candidate ->
                                viewModel.importInstalledApp(candidate)
                            },
                            onAttachObb = { entry ->
                                pendingObbTargetPkg = entry.packageName
                                obbPickerLauncher.launch(arrayOf("*/*"))
                            },
                            onChangeProfile = { pkg, preset ->
                                viewModel.updateAppProfile(pkg, preset)
                            },
                            onLaunchApp = { entry ->
                                context.startActivity(viewModel.buildLaunchIntent(entry))
                            },
                            onOpenSandboxLab = { entry ->
                                context.startActivity(viewModel.buildSandboxLabIntent(entry))
                            },
                            onDeleteApp = { entry ->
                                viewModel.removeVirtualApp(entry)
                            },
                            showInstalledSheet = showInstalledSheet,
                            onDismissInstalledSheet = { showInstalledSheet = false }
                        )
                    }

                    composable(VortexRoute.STORAGE.route) {
                        StorageAndAbiScreen(
                            state = state,
                            onProbeTranslation = { raw -> viewModel.probeIoTranslation(raw) },
                            onPurgeOrphaned = { viewModel.purgeOrphanedCaches() },
                            onResetAllCache = { viewModel.clearAllArtifactCaches() },
                            onClearCrashHistory = { viewModel.clearCrashHistory() }
                        )
                    }

                    composable(VortexRoute.SETTINGS.route) {
                        SettingsScreen(
                            state = state,
                            onToggleMemoryScanner = { viewModel.setMemoryScannerEnabled(it) },
                            onToggleIoRedirection = { viewModel.setIoRedirectionEnabled(it) },
                            onToggleZeroCopyObb = { viewModel.setZeroCopyObbEnabled(it) },
                            onToggleAutoClean = { viewModel.setAutoCleanSession(it) },
                            onUpdateVirtualSpaceName = { viewModel.setVirtualSpaceName(it) },
                            onSelectPreferredAbi = { viewModel.setPreferredAbi(it) }
                        )
                    }
                }
            }
        }
    }

    val activeCrash = state.latestIsolatedCrash
    if (activeCrash != null) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissCrashDialog() },
            title = { Text("Crash Tamu Terisolasi (:guest_p0)") },
            text = {
                Text(
                    text = "${activeCrash.displayName} mengalami ${activeCrash.crashType}.\n\n" +
                        "VortexSpace utama tetap aktif & stabil.\n\n" +
                        activeCrash.details.take(450),
                    fontFamily = JetBrainsMonoFontFamily,
                    style = MaterialTheme.typography.labelSmall
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissCrashDialog() }) {
                    Text("Tutup")
                }
            }
        )
    }
}
