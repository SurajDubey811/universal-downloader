package com.suraj.universaldownloader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Queue
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.suraj.universaldownloader.core.ui.UniversalDownloaderTheme
import com.suraj.universaldownloader.feature.albums.AlbumPreviewScreen
import com.suraj.universaldownloader.feature.history.HistoryScreen
import com.suraj.universaldownloader.feature.home.HomeScreen
import com.suraj.universaldownloader.feature.home.HomeViewModel
import com.suraj.universaldownloader.feature.library.LibraryScreen
import com.suraj.universaldownloader.feature.provider.ProviderStatusScreen
import com.suraj.universaldownloader.feature.queue.QueueScreen
import com.suraj.universaldownloader.feature.settings.SettingsScreen
import dagger.hilt.android.AndroidEntryPoint

sealed class AppRoute(val route: String, val label: String, val icon: ImageVector? = null) {
    data object Home : AppRoute("home", "Home", Icons.Outlined.Home)
    data object Queue : AppRoute("queue", "Queue", Icons.Outlined.Queue)
    data object Library : AppRoute("library", "Library", Icons.Outlined.Folder)
    data object History : AppRoute("history", "History", Icons.Outlined.History)
    data object Settings : AppRoute("settings", "Settings", Icons.Outlined.Settings)
    data object AlbumPreview : AppRoute("album_preview/{previewId}", "Album Preview") {
        fun create(previewId: String) = "album_preview/${Uri.encode(previewId)}"
    }
    data object Providers : AppRoute("providers", "Providers & Auth")
}

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    private var pendingSharedText by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pendingSharedText = extractSharedUrl(intent)
        setContent {
            UniversalDownloaderTheme {
                UniversalDownloaderRoot(
                    sharedText = pendingSharedText,
                    onSharedTextConsumed = { pendingSharedText = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractSharedUrl(intent)?.let { pendingSharedText = it }
    }

    private fun extractSharedUrl(intent: Intent?): String? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }?.takeIf { it.isNotBlank() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UniversalDownloaderRoot(
    sharedText: String?,
    onSharedTextConsumed: () -> Unit,
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    var askedNotificationPermission by rememberSaveable { mutableStateOf(false) }
    var askedLegacyStoragePermission by rememberSaveable { mutableStateOf(false) }
    var showLegacyStorageRationale by rememberSaveable { mutableStateOf(false) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ -> }
    val legacyStoragePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    LaunchedEffect(Unit) {
        if (!askedLegacyStoragePermission && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            askedLegacyStoragePermission = true
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) showLegacyStorageRationale = true
        }
        if (!askedNotificationPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            askedNotificationPermission = true
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    if (showLegacyStorageRationale) {
        AlertDialog(
            onDismissRequest = { showLegacyStorageRationale = false },
            title = { Text("Save downloads to Downloads") },
            text = { Text("Android 8 and 9 require storage access to save files in the public Downloads folder. Your downloads stay on this device unless you share them.") },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        showLegacyStorageRationale = false
                        legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    },
                ) { Text("Continue") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { showLegacyStorageRationale = false }) {
                    Text("Not now")
                }
            },
        )
    }

    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route
    val topLevel = listOf(AppRoute.Home, AppRoute.Queue, AppRoute.Library, AppRoute.History, AppRoute.Settings)

    val title = when {
        currentRoute == AppRoute.Home.route -> "Universal Downloader"
        currentRoute == AppRoute.Queue.route -> "Download Queue"
        currentRoute == AppRoute.Library.route -> "Library"
        currentRoute == AppRoute.History.route -> "History"
        currentRoute == AppRoute.Settings.route -> "Settings"
        currentRoute?.startsWith("album_preview/") == true -> "Album & Folder Preview"
        currentRoute == AppRoute.Providers.route -> "Providers & Credentials"
        else -> "Universal Downloader"
    }

    val isSubScreen = currentRoute?.startsWith("album_preview/") == true ||
        currentRoute == AppRoute.Providers.route

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    if (isSubScreen) {
                        IconButton(onClick = { navController.navigateUp() }) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    if (currentRoute != AppRoute.Providers.route) {
                        IconButton(onClick = { navController.navigate(AppRoute.Providers.route) }) {
                            Icon(Icons.Outlined.Hub, contentDescription = "Providers & Credentials")
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (!isSubScreen) {
                NavigationBar {
                    topLevel.forEach { dest ->
                        val selected = backStack?.destination?.hierarchy?.any { it.route == dest.route } == true
                        NavigationBarItem(
                            selected = selected,
                            onClick = {
                                navController.navigate(dest.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = { Icon(dest.icon!!, contentDescription = dest.label) },
                            label = { Text(dest.label) },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = AppRoute.Home.route,
            modifier = Modifier.padding(innerPadding),
        ) {
            composable(AppRoute.Home.route) {
                val homeVm: HomeViewModel = hiltViewModel()
                LaunchedEffect(sharedText) {
                    if (!sharedText.isNullOrBlank()) {
                        homeVm.handleIncomingSharedUrl(sharedText)
                        onSharedTextConsumed()
                    }
                }
                HomeScreen(
                    viewModel = homeVm,
                    onOpenAlbumPreview = { previewId ->
                        navController.navigate(AppRoute.AlbumPreview.create(previewId))
                    },
                    onNavigateToQueue = {
                        navController.navigate(AppRoute.Queue.route) {
                            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                    onNavigateToLibrary = {
                        navController.navigate(AppRoute.Library.route) {
                            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                    onNavigateToProviders = {
                        navController.navigate(AppRoute.Providers.route)
                    },
                )
            }
            composable(AppRoute.Queue.route) {
                QueueScreen()
            }
            composable(AppRoute.Library.route) {
                LibraryScreen()
            }
            composable(AppRoute.History.route) {
                HistoryScreen()
            }
            composable(AppRoute.Settings.route) {
                SettingsScreen(
                    onOpenProvidersScreen = { navController.navigate(AppRoute.Providers.route) },
                )
            }
            composable(
                route = AppRoute.AlbumPreview.route,
                arguments = listOf(navArgument("previewId") { type = NavType.StringType }),
            ) {
                AlbumPreviewScreen(
                    onEnqueuedNavigateToQueue = {
                        navController.navigate(AppRoute.Queue.route) {
                            popUpTo(AppRoute.Home.route) { saveState = false }
                            launchSingleTop = true
                        }
                    },
                )
            }
            composable(AppRoute.Providers.route) {
                ProviderStatusScreen()
            }
        }
    }
}
