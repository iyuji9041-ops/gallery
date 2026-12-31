package com.photo.gallery.ui.screens

import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import android.view.WindowManager
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.photo.gallery.ui.components.AuthenticationDialog
import com.photo.gallery.ui.components.ExifBottomSheet
import com.photo.gallery.ui.theme.BentoAccent
import com.photo.gallery.ui.theme.BentoAccentContainer
import com.photo.gallery.ui.theme.BentoAccentSubtle
import com.photo.gallery.ui.theme.BentoBg
import com.photo.gallery.ui.theme.BentoBorder
import com.photo.gallery.ui.theme.BentoSurface
import com.photo.gallery.ui.theme.BentoSurfaceCard
import com.photo.gallery.ui.theme.BentoSurfaceElevated
import com.photo.gallery.ui.theme.BentoTextPrimary
import com.photo.gallery.ui.theme.BentoTextSecondary
import com.photo.gallery.ui.theme.BentoTextTertiary
import com.photo.gallery.ui.viewmodel.GalleryTab
import com.photo.gallery.ui.viewmodel.GalleryViewModel
import kotlinx.coroutines.launch

private val MAIN_PAGER_TABS = listOf(
    GalleryTab.TIMELINE,
    GalleryTab.ALBUMS,
    GalleryTab.SETTINGS
)

@Composable
fun GalleryAppRoot(viewModel: GalleryViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(
        initialPage = MAIN_PAGER_TABS.indexOf(uiState.currentTab).coerceAtLeast(0),
        pageCount = { MAIN_PAGER_TABS.size }
    )
    var pillHeightPx by remember { mutableIntStateOf(0) }
    val navBarBottomPx = WindowInsets.navigationBars.getBottom(density)
    val bottomContentPadding = computePillBottomPadding(
        measuredPillHeightPx = pillHeightPx,
        navBarBottomPx = navBarBottomPx,
        density = density
    )

    // Keep pager aligned when tab changes programmatically (e.g. dock tap, album click, Back button)
    LaunchedEffect(uiState.currentTab) {
        val targetIndex = MAIN_PAGER_TABS.indexOf(uiState.currentTab)
        if (targetIndex >= 0 && pagerState.currentPage != targetIndex) {
            pagerState.animateScrollToPage(
                page = targetIndex,
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow)
            )
        }
    }

    // Only sync ViewModel when the pager actually settles on a new page from a swipe,
    // never on intermediate frames during a programmatic scroll after tapping the pill dock.
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .collect { settledPage ->
                if (!pagerState.isScrollInProgress && uiState.currentTab != GalleryTab.VAULT) {
                    val settledTab = MAIN_PAGER_TABS.getOrNull(settledPage)
                    if (settledTab != null && settledTab != uiState.currentTab) {
                        viewModel.selectTab(settledTab)
                    }
                }
            }
    }

    // Scoped Storage Deletion IntentSender launcher (Android 11+)
    val intentSenderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        viewModel.onIntentSenderHandled(result.resultCode == Activity.RESULT_OK)
    }

    // Launch IntentSender if ViewModel requests it
    LaunchedEffect(uiState.pendingDeleteRequest) {
        uiState.pendingDeleteRequest?.let { request ->
            intentSenderLauncher.launch(request)
        }
    }

    // Query storage permission state
    fun queryCurrentPermissionState(): com.photo.gallery.ui.viewmodel.StoragePermissionState {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasImages = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
            val hasVideos = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
            val hasSelected = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
            if (hasImages && hasVideos) {
                com.photo.gallery.ui.viewmodel.StoragePermissionState.GRANTED
            } else if (hasSelected) {
                com.photo.gallery.ui.viewmodel.StoragePermissionState.PARTIAL
            } else {
                com.photo.gallery.ui.viewmodel.StoragePermissionState.DENIED
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val hasImages = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
            val hasVideos = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
            if (hasImages && hasVideos) com.photo.gallery.ui.viewmodel.StoragePermissionState.GRANTED else com.photo.gallery.ui.viewmodel.StoragePermissionState.DENIED
        } else {
            val hasStorage = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            if (hasStorage) com.photo.gallery.ui.viewmodel.StoragePermissionState.GRANTED else com.photo.gallery.ui.viewmodel.StoragePermissionState.DENIED
        }
    }

    // Storage Permissions Request launcher
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val state = queryCurrentPermissionState()
        viewModel.updatePermissionState(state)
    }

    // Query initial permission state immediately; wait until the user acknowledges the
    // first-launch Experimental Release Notice before launching the system permission prompt
    // so the system dialog never obscures or pre-dismisses the notice.
    LaunchedEffect(Unit) {
        viewModel.updatePermissionState(queryCurrentPermissionState())
    }

    LaunchedEffect(uiState.isSettingsLoaded, uiState.securitySettings.hasSeenExperimentalNotice) {
        if (!uiState.isSettingsLoaded || !uiState.securitySettings.hasSeenExperimentalNotice) {
            return@LaunchedEffect
        }
        val state = queryCurrentPermissionState()
        viewModel.updatePermissionState(state)
        if (state == com.photo.gallery.ui.viewmodel.StoragePermissionState.DENIED) {
            val permissionsToRequest = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                listOf(
                    android.Manifest.permission.READ_MEDIA_IMAGES,
                    android.Manifest.permission.READ_MEDIA_VIDEO,
                    android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                listOf(
                    android.Manifest.permission.READ_MEDIA_IMAGES,
                    android.Manifest.permission.READ_MEDIA_VIDEO
                )
            } else {
                listOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            permissionLauncher.launch(permissionsToRequest.toTypedArray())
        }
    }

    // Snackbar notifications
    LaunchedEffect(uiState.toastMessage) {
        uiState.toastMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.clearToastMessage()
        }
    }

    // SYSTEM BACK BUTTON HANDLING (Problem 8)
    // Back from Albums, Setup or the vault returns to Photos tab first.
    // Leaving the vault with back must lock it.
    BackHandler(enabled = uiState.activeViewerItem != null) {
        viewModel.closeViewer()
    }
    BackHandler(enabled = uiState.activeViewerItem == null && uiState.isSlideshowActive) {
        viewModel.stopSlideshow()
    }
    BackHandler(enabled = uiState.activeViewerItem == null && !uiState.isSlideshowActive && uiState.isSelectionMode) {
        viewModel.exitSelectionMode()
    }
    BackHandler(enabled = uiState.currentTab != GalleryTab.TIMELINE && uiState.activeViewerItem == null && !uiState.isSlideshowActive && !uiState.isSelectionMode) {
        if (uiState.currentTab == GalleryTab.VAULT) {
            viewModel.lockVault()
        }
        viewModel.selectTab(GalleryTab.TIMELINE)
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(BentoBg),
        snackbarHost = {
            val showPill = uiState.activeViewerItem == null && !uiState.isSlideshowActive && !uiState.isSelectionMode
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = if (showPill) {
                    Modifier.padding(bottom = (bottomContentPadding - 16.dp).coerceAtLeast(0.dp))
                } else {
                    Modifier
                }
            )
        },
        topBar = {
            if (uiState.activeViewerItem == null && !uiState.isSlideshowActive && !uiState.isSelectionMode) {
                BentoHeader(
                    currentTab = uiState.currentTab,
                    mediaCount = uiState.mediaItems.size,
                    albumCount = uiState.albums.size,
                    onSearchClick = {
                        viewModel.selectTab(GalleryTab.TIMELINE)
                        viewModel.toggleSearchExpanded()
                        scope.launch { pagerState.animateScrollToPage(0) }
                    },
                    onSecurityClick = {
                        viewModel.selectTab(GalleryTab.SETTINGS)
                        scope.launch { pagerState.animateScrollToPage(2) }
                    },
                    isLocked = uiState.securitySettings.deletionLockEnabled
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = innerPadding.calculateTopPadding())
        ) {
            if (uiState.currentTab == GalleryTab.VAULT) {
                HiddenVaultScreen(
                    isVaultUnlocked = uiState.isVaultUnlocked,
                    hiddenItems = uiState.hiddenVaultItems,
                    isMonitoringActive = uiState.isVaultEncrypted,
                    bottomContentPadding = bottomContentPadding,
                    onRequestUnlock = { viewModel.requestVaultUnlock() },
                    onLockVault = { viewModel.lockVault() },
                    onRestoreItem = { viewModel.restoreFromVault(it) },
                    onDeleteItem = { viewModel.deleteFromVault(it) }
                )
            } else {
                HorizontalPager(
                    state = pagerState,
                    beyondViewportPageCount = 2,
                    userScrollEnabled = !uiState.isSelectionMode,
                    modifier = Modifier.fillMaxSize()
                ) { page ->
                    when (MAIN_PAGER_TABS[page]) {
                        GalleryTab.TIMELINE -> {
                            MainGridScreen(
                                mediaItems = uiState.mediaItems,
                                selectedAlbum = uiState.selectedAlbum,
                                filter = uiState.filter,
                                searchQuery = uiState.searchQuery,
                                isSearchExpanded = uiState.isSearchExpanded,
                                dateFilter = uiState.dateFilter,
                                folderFilter = uiState.folderFilter,
                                availableFolders = uiState.availableFolders,
                                isSelectionMode = uiState.isSelectionMode,
                                selectedItemIds = uiState.selectedItemIds,
                                isLoading = uiState.isLoading,
                                permissionState = uiState.permissionState,
                                bottomContentPadding = bottomContentPadding,
                                onRequestPermission = {
                                    val permissionsToRequest = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                        listOf(
                                            android.Manifest.permission.READ_MEDIA_IMAGES,
                                            android.Manifest.permission.READ_MEDIA_VIDEO,
                                            android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                                        )
                                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        listOf(
                                            android.Manifest.permission.READ_MEDIA_IMAGES,
                                            android.Manifest.permission.READ_MEDIA_VIDEO
                                        )
                                    } else {
                                        listOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                                    }
                                    permissionLauncher.launch(permissionsToRequest.toTypedArray())
                                },
                                onOpenSettings = {
                                    val intent = android.content.Intent(
                                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        android.net.Uri.fromParts("package", context.packageName, null)
                                    )
                                    context.startActivity(intent)
                                },
                                onFilterChange = { viewModel.setFilter(it) },
                                onSearchChange = { viewModel.setSearchQuery(it) },
                                onToggleSearch = { viewModel.toggleSearchExpanded() },
                                onDateFilterChange = { viewModel.setDateFilter(it) },
                                onFolderFilterChange = { viewModel.setFolderFilter(it) },
                                onClearAlbumFilter = { viewModel.selectAlbum(null) },
                                onItemClick = { viewModel.openViewer(it) },
                                onItemLongClick = { viewModel.enterSelectionMode(it.id) },
                                onToggleSelectionMode = { if (it) viewModel.enterSelectionMode() else viewModel.exitSelectionMode() },
                                onToggleItemSelection = { viewModel.toggleItemSelection(it) },
                                onSelectAll = { viewModel.selectAll() },
                                onDeselectAll = { viewModel.deselectAll() },
                                onBulkLock = { viewModel.bulkLockSelected() },
                                onBulkVault = { viewModel.bulkMoveToVault() },
                                onBulkDelete = { viewModel.bulkDeleteSelected() },
                                onBulkShare = {
                                    val selectedItems = uiState.mediaItems.filter { m -> uiState.selectedItemIds.contains(m.id) }
                                    com.photo.gallery.util.ShareHelper.shareMedia(context, selectedItems)
                                },
                                onStartSlideshow = { viewModel.startSlideshow() }
                            )
                        }
                        GalleryTab.ALBUMS -> {
                            AlbumScreen(
                                albums = uiState.albums,
                                bottomContentPadding = bottomContentPadding,
                                onAlbumClick = { albumName ->
                                    viewModel.selectAlbum(albumName)
                                    viewModel.selectTab(GalleryTab.TIMELINE)
                                },
                                onToggleAlbumLock = { albumName ->
                                    viewModel.toggleAlbumLock(albumName)
                                }
                            )
                        }
                        GalleryTab.SETTINGS -> {
                            SettingsScreen(
                                securitySettings = uiState.securitySettings,
                                isBiometricAvailable = uiState.isBiometricAvailable,
                                bottomContentPadding = bottomContentPadding,
                                onSetPinClick = { viewModel.requestChangePin() },
                                onToggleBiometrics = { viewModel.setBiometricsEnabled(it) },
                                onToggleDeletionLock = { viewModel.requestToggleDeletionEngine(it) },
                                onRequestChangeVaultCode = { viewModel.requestChangeVaultCode() },
                                onToggleSecureModeAppWide = { viewModel.setSecureModeAppWide(it) },
                                onSelectAutoLockDelay = { viewModel.setAutoLockDelay(it) }
                            )
                        }
                        GalleryTab.VAULT -> Unit
                    }
                }
            }

            // Floating Pill Bottom Dock (styled after PhoneCursor with fast HorizontalPager switching)
            if (uiState.activeViewerItem == null && !uiState.isSlideshowActive && !uiState.isSelectionMode) {
                PillNavigationBar(
                    currentTab = uiState.currentTab,
                    onTabSelected = { tab ->
                        viewModel.selectTab(tab)
                        val targetIndex = MAIN_PAGER_TABS.indexOf(tab)
                        if (targetIndex >= 0) {
                            scope.launch {
                                pagerState.animateScrollToPage(
                                    page = targetIndex,
                                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow)
                                )
                            }
                        }
                    },
                    onPillHeightMeasured = { measuredPx -> pillHeightPx = measuredPx },
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }

        // Full Screen Slideshow
        AnimatedVisibility(
            visible = uiState.isSlideshowActive,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            SlideshowScreen(
                items = uiState.slideshowItems,
                startIndex = uiState.slideshowStartIndex,
                onClose = { viewModel.stopSlideshow() }
            )
        }

        // Full Screen Image Viewer
        AnimatedVisibility(
            visible = uiState.activeViewerItem != null,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            uiState.activeViewerItem?.let { item ->
                val startIndex = uiState.mediaItems.indexOfFirst { it.id == item.id }.coerceAtLeast(0)
                ImageViewerScreen(
                    items = uiState.mediaItems,
                    initialIndex = startIndex,
                    onBack = { viewModel.closeViewer() },
                    onToggleLock = { viewModel.toggleMediaLock(it) },
                    onMoveToVault = { viewModel.moveToVault(it) },
                    onShowExif = { viewModel.toggleExifDialog(true) },
                    onDeleteRequest = { viewModel.requestDeleteMedia(it) },
                    onPageChanged = { viewModel.onViewerPageChanged(it) }
                )
            }
        }

        // EXIF Bottom Sheet
        if (uiState.showExifDialog && uiState.activeViewerItem != null) {
            ExifBottomSheet(
                item = uiState.activeViewerItem!!,
                exifData = uiState.activeExifData,
                onDismiss = { viewModel.toggleExifDialog(false) }
            )
        }

        // One-time first-launch disclaimers (show Experimental Release Notice first, then Vault Tutorial)
        if (uiState.isSettingsLoaded && !uiState.securitySettings.hasSeenExperimentalNotice) {
            ExperimentalReleaseNoticeDialog(
                onAcknowledge = { viewModel.dismissExperimentalNotice() }
            )
        } else if (uiState.isSettingsLoaded && !uiState.securitySettings.hasSeenVaultTutorial) {
            VaultTutorialDialog(
                onSaveSecretCode = { code ->
                    viewModel.setVaultSecretCode(code)
                },
                onDismiss = { viewModel.dismissVaultTutorial() }
            )
        }

        // Authentication Dialog (Flagship Deletion Lock & Vault Unlock)
        if (uiState.authDialogState != null) {
            val auth = uiState.authDialogState!!
            AuthenticationDialog(
                reason = auth.reason,
                title = auth.title,
                description = auth.description,
                hasPinSet = uiState.securitySettings.hasPinSet,
                configuredPinLength = uiState.securitySettings.pinLength,
                initialLockoutSeconds = uiState.securitySettings.lockoutSecondsRemaining,
                isBiometricAvailable = uiState.isBiometricAvailable,
                biometricsEnabled = uiState.securitySettings.biometricsEnabled,
                biometricCryptoObject = auth.cryptoObject,
                biometricAuthManager = viewModel.biometricAuthManager,
                onVerifyPin = { pin, callback -> viewModel.verifyPin(pin, callback) },
                onSetPin = { pin -> viewModel.setMasterPin(pin) },
                onBiometricSuccess = { result -> viewModel.onBiometricAuthSuccess(result) },
                onSuccess = { viewModel.onAuthSuccess(auth.reason, auth.targetItem) },
                onDismiss = { viewModel.dismissAuthDialog() }
            )
        }

        // Vault Access Code editor - only reachable AFTER requestChangeVaultCode()'s auth succeeds
        if (uiState.showVaultCodeEditor) {
            VaultCodeEditDialog(
                onConfirm = { newCode ->
                    viewModel.setVaultSecretCode(newCode)
                    viewModel.dismissVaultCodeEditor()
                },
                onDismiss = { viewModel.dismissVaultCodeEditor() }
            )
        }
    }
}

/**
 * Clean Gallery Top App Bar:
 * Dynamic title per tab ("Gallery", "Albums", "Security", "Private Vault")
 * with subtle item count and compact circular action buttons.
 */
@Composable
fun BentoHeader(
    currentTab: GalleryTab,
    mediaCount: Int,
    albumCount: Int,
    onSearchClick: () -> Unit,
    onSecurityClick: () -> Unit,
    isLocked: Boolean
) {
    val title = when (currentTab) {
        GalleryTab.TIMELINE -> "Gallery"
        GalleryTab.ALBUMS -> "Albums"
        GalleryTab.SETTINGS -> "Security"
        GalleryTab.VAULT -> "Hidden Vault"
    }
    val subtitle = when (currentTab) {
        GalleryTab.TIMELINE -> if (mediaCount > 0) "$mediaCount photos & videos" else "All media"
        GalleryTab.ALBUMS -> if (albumCount > 0) "$albumCount folders" else "Collections"
        GalleryTab.SETTINGS -> if (isLocked) "Deletion Lock active" else "Privacy & Vault"
        GalleryTab.VAULT -> "Encrypted local storage"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(BentoBg)
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = BentoTextPrimary,
                letterSpacing = (-0.3).sp
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = BentoTextSecondary,
                fontSize = 12.sp
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(BentoSurface)
                    .border(1.dp, BentoBorder.copy(alpha = 0.7f), CircleShape)
                    .clickable { onSearchClick() }
                    .testTag("bento_header_search_btn"),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = "Search",
                    tint = BentoTextPrimary,
                    modifier = Modifier.size(19.dp)
                )
            }

            if (currentTab != GalleryTab.SETTINGS) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(if (isLocked) BentoAccentSubtle else BentoSurface)
                        .border(
                            width = 1.dp,
                            color = if (isLocked) BentoAccent.copy(alpha = 0.6f) else BentoBorder.copy(alpha = 0.7f),
                            shape = CircleShape
                        )
                        .clickable { onSecurityClick() }
                        .testTag("bento_header_lock_btn"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isLocked) Icons.Default.Lock else Icons.Default.LockOpen,
                        contentDescription = "Security Settings",
                        tint = if (isLocked) BentoAccent else BentoTextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}



/**
 * One-time setup tutorial (Problem 9):
 * Lets the user choose their own secret phrase to trigger the Hidden Vault from search.
 * Never displays default or previous code in plaintext.
 */
@Composable
private fun VaultTutorialDialog(
    onSaveSecretCode: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var codeInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BentoSurface,
        icon = {
            Icon(
                imageVector = Icons.Default.VisibilityOff,
                contentDescription = null,
                tint = BentoAccent
            )
        },
        title = {
            Text(
                text = "Setup Hidden Vault",
                color = BentoTextPrimary,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            val dialogView = LocalView.current
            SideEffect {
                (dialogView.parent as? DialogWindowProvider)?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            Column {
                Text(
                    text = "For maximum privacy, the Vault is hidden behind the search bar. Choose your own secret access phrase:",
                    color = BentoTextSecondary,
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = codeInput,
                    onValueChange = { codeInput = it },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false
                    ),
                    placeholder = { Text("e.g. myvault, private123", color = BentoTextTertiary) },
                    colors = TextFieldDefaults.colors(
                        focusedTextColor = BentoTextPrimary,
                        unfocusedTextColor = BentoTextPrimary,
                        focusedIndicatorColor = BentoAccent,
                        unfocusedIndicatorColor = BentoTextTertiary,
                        cursorColor = BentoAccent
                    ),
                    modifier = Modifier.fillMaxWidth().testTag("vault_tutorial_code_input")
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Typing this phrase in search opens the vault. Stored securely as a cryptographic hash.",
                    color = BentoTextSecondary,
                    fontSize = 12.sp
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val trimmed = codeInput.trim()
                    if (trimmed.isNotEmpty()) {
                        onSaveSecretCode(trimmed)
                    } else {
                        onDismiss()
                    }
                }
            ) {
                Text(
                    text = if (codeInput.isNotBlank()) "Save Phrase" else "Skip",
                    color = BentoAccent,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    )
}

@Composable
private fun ExperimentalReleaseNoticeDialog(
    onAcknowledge: () -> Unit
) {
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        ),
        containerColor = BentoSurface,
        icon = {
            Icon(
                imageVector = Icons.Default.Info,
                contentDescription = null,
                tint = BentoAccent
            )
        },
        title = {
            Text(
                text = "Experimental Release Notice",
                color = BentoTextPrimary,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Text(
                text = "This Gallery app is an independent experimental build provided \"as-is.\"\n\nBecause this app modifies and deletes files directly on your device storage, please ensure you maintain regular backups of your important photos and videos. The developer is not responsible for accidental file loss during early testing.",
                color = BentoTextSecondary,
                fontSize = 13.sp
            )
        },
        confirmButton = {
            TextButton(
                onClick = onAcknowledge,
                modifier = Modifier.testTag("experimental_notice_confirm_button")
            ) {
                Text(
                    text = "I Understand",
                    color = BentoAccent,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    )
}
