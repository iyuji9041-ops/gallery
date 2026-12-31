package com.photo.gallery.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.photo.gallery.ui.theme.BentoAccent
import com.photo.gallery.ui.theme.BentoAccentContainer
import com.photo.gallery.ui.theme.BentoBorder
import com.photo.gallery.ui.theme.BentoSurfaceElevated
import com.photo.gallery.ui.theme.BentoTextSecondary
import com.photo.gallery.ui.viewmodel.GalleryTab

private data class GalleryDockTab(
    val tab: GalleryTab,
    val label: String,
    val icon: ImageVector,
    val testTag: String,
    val contentDesc: String
)

private val DOCK_TABS = listOf(
    GalleryDockTab(
        tab = GalleryTab.TIMELINE,
        label = "Photos",
        icon = Icons.Default.PhotoLibrary,
        testTag = "nav_tab_photos",
        contentDesc = "Photos tab, shows all images and videos"
    ),
    GalleryDockTab(
        tab = GalleryTab.ALBUMS,
        label = "Albums",
        icon = Icons.Default.Folder,
        testTag = "nav_tab_albums",
        contentDesc = "Albums tab, organized folders"
    ),
    GalleryDockTab(
        tab = GalleryTab.SETTINGS,
        label = "Security",
        icon = Icons.Default.Security,
        testTag = "nav_tab_settings",
        contentDesc = "Security tab, privacy and app preferences"
    )
)

/**
 * Computes exact bottom content padding required so the last item/row of any scrollable screen
 * clears the measured floating pill bar, its outer vertical margin, WindowInsets.navigationBars,
 * and an extra breathing gap (handles gesture nav, 3-button nav, and fontScale 1.3+).
 */
internal fun computePillBottomPadding(
    measuredPillHeightPx: Int,
    navBarBottomPx: Int,
    density: Density,
    outerVerticalPaddingDp: Dp = 28.dp,
    extraGapDp: Dp = 12.dp,
    fallbackPillHeightDp: Dp = 64.dp
): Dp {
    val pillHeightDp = if (measuredPillHeightPx > 0) {
        with(density) { measuredPillHeightPx.toDp() }
    } else {
        fallbackPillHeightDp
    }
    val navBarBottomDp = with(density) { navBarBottomPx.coerceAtLeast(0).toDp() }
    return pillHeightDp + navBarBottomDp + outerVerticalPaddingDp + extraGapDp
}

/**
 * Floating Pill Bottom Dock:
 * - Subtle bottom gradient scrim so scrolling media/cards softly fade underneath.
 * - Compact wrap-content capsule floating above system navigation bars.
 * - Inline icon + label active pill with snappy animated color transitions.
 * - Hidden Vault remains hidden from the dock (accessible via search bar secret phrase).
 */
@Composable
fun PillNavigationBar(
    currentTab: GalleryTab,
    onTabSelected: (GalleryTab) -> Unit,
    modifier: Modifier = Modifier,
    onPillHeightMeasured: (Int) -> Unit = {}
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    colors = listOf(
                        Color.Transparent,
                        com.photo.gallery.ui.theme.BentoBg.copy(alpha = 0.72f),
                        com.photo.gallery.ui.theme.BentoBg.copy(alpha = 0.94f)
                    )
                )
            )
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(horizontal = 20.dp, vertical = 14.dp)
            .testTag("gallery_bottom_nav"),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(32.dp),
            color = BentoSurfaceElevated.copy(alpha = 0.94f),
            tonalElevation = 6.dp,
            shadowElevation = 10.dp,
            border = BorderStroke(
                width = 1.dp,
                color = BentoBorder.copy(alpha = 0.65f)
            ),
            modifier = Modifier.onSizeChanged { size ->
                onPillHeightMeasured(size.height)
            }
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DOCK_TABS.forEach { item ->
                    val isSelected = currentTab == item.tab
                    PillNavItem(
                        icon = item.icon,
                        label = item.label,
                        isSelected = isSelected,
                        onClick = { onTabSelected(item.tab) },
                        testTag = item.testTag,
                        contentDesc = item.contentDesc
                    )
                }
            }
        }
    }
}

@Composable
private fun PillNavItem(
    icon: ImageVector,
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    testTag: String,
    contentDesc: String
) {
    val pillColor by animateColorAsState(
        targetValue = if (isSelected) BentoAccentContainer else Color.Transparent,
        animationSpec = tween(durationMillis = 160),
        label = "galleryNavPillColor"
    )
    val contentColor by animateColorAsState(
        targetValue = if (isSelected) BentoAccent else BentoTextSecondary,
        animationSpec = tween(durationMillis = 160),
        label = "galleryNavContentColor"
    )

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(24.dp),
        color = pillColor,
        modifier = Modifier
            .semantics {
                this.role = Role.Tab
                this.selected = isSelected
                this.contentDescription = contentDesc
            }
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
