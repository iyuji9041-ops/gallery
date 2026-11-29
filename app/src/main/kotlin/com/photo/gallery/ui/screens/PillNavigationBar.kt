package com.photo.gallery.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
        label = "Setup",
        icon = Icons.Default.Security,
        testTag = "nav_tab_settings",
        contentDesc = "Setup tab, security and app preferences"
    )
)

/**
 * Floating Pill Bottom Dock (styled after PhoneCursor's FloatingBottomDock):
 * - Compact wrap-content capsule floating above system navigation bars.
 * - Inline icon + label active pill with snappy animated color transitions.
 * - Hidden Vault remains hidden from the dock (accessible via search bar secret phrase).
 */
@Composable
fun PillNavigationBar(
    currentTab: GalleryTab,
    onTabSelected: (GalleryTab) -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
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
            )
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
        shape = RoundedCornerShape(24.dp),
        color = pillColor,
        modifier = Modifier
            .semantics {
                this.role = Role.Tab
                this.selected = isSelected
                this.contentDescription = contentDesc
            }
            .clip(RoundedCornerShape(24.dp))
            .clickable(onClick = onClick)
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
