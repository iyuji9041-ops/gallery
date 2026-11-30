package com.photo.gallery.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Screenshot
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Precision
import coil3.size.Scale
import com.photo.gallery.data.model.AlbumItem
import com.photo.gallery.ui.theme.BentoAccent
import com.photo.gallery.ui.theme.BentoAccentContainer
import com.photo.gallery.ui.theme.BentoBg
import com.photo.gallery.ui.theme.BentoBorder
import com.photo.gallery.ui.theme.BentoSurfaceCard
import com.photo.gallery.ui.theme.BentoTextPrimary
import com.photo.gallery.ui.theme.BentoTextSecondary
import com.photo.gallery.ui.theme.BentoTextTertiary

/**
 * Albums Screen rendered in clean Android Gallery 3-column layout:
 * Crisp square cover thumbnails with 14.dp corners, album title & item count below.
 */
@Composable
fun AlbumScreen(
    albums: List<AlbumItem>,
    bottomContentPadding: Dp = 110.dp,
    onAlbumClick: (String) -> Unit,
    onToggleAlbumLock: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BentoBg)
            .testTag("album_screen")
    ) {
        if (albums.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text("No folders found", color = BentoTextSecondary)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                contentPadding = PaddingValues(start = 12.dp, top = 8.dp, end = 12.dp, bottom = bottomContentPadding),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(albums, key = { it.name }) { album ->
                    BentoAlbumCard(
                        album = album,
                        onClick = { onAlbumClick(album.name) },
                        onToggleLock = { onToggleAlbumLock(album.name) }
                    )
                }
            }
        }
    }
}

@Composable
private fun BentoAlbumCard(
    album: AlbumItem,
    onClick: () -> Unit,
    onToggleLock: () -> Unit
) {
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .testTag("album_card_${album.name}")
    ) {
        // Album Cover Thumbnail
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(14.dp))
                .background(BentoSurfaceCard)
                .border(
                    width = if (album.isLocked) 1.5.dp else 0.5.dp,
                    color = if (album.isLocked) BentoAccent else BentoBorder.copy(alpha = 0.5f),
                    shape = RoundedCornerShape(14.dp)
                )
        ) {
            if (album.coverUri != null) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(album.coverUri)
                        .size(320, 320)
                        .scale(Scale.FILL)
                        .precision(Precision.INEXACT)
                        .crossfade(true)
                        .build(),
                    contentDescription = album.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when {
                            album.name.contains("Camera", ignoreCase = true) -> Icons.Default.CameraAlt
                            album.name.contains("Screenshot", ignoreCase = true) -> Icons.Default.Screenshot
                            album.name.contains("Download", ignoreCase = true) -> Icons.Default.Download
                            else -> Icons.Default.Folder
                        },
                        contentDescription = null,
                        tint = BentoTextTertiary,
                        modifier = Modifier.size(36.dp)
                    )
                }
            }

            // Subtle top-right lock toggle button
            IconButton(
                onClick = onToggleLock,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(if (album.isLocked) BentoAccent else Color.Black.copy(alpha = 0.55f))
                    .testTag("album_lock_toggle_${album.name}")
            ) {
                Icon(
                    imageVector = if (album.isLocked) Icons.Default.Lock else Icons.Default.LockOpen,
                    contentDescription = if (album.isLocked) "Unlock Album" else "Lock Album",
                    tint = if (album.isLocked) BentoAccentContainer else Color.White.copy(alpha = 0.85f),
                    modifier = Modifier.size(14.dp)
                )
            }

            // Subtle bottom gradient for polish
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(28.dp)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.45f))
                        )
                    )
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = album.name,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = BentoTextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp)
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${album.itemCount} items",
                fontSize = 11.sp,
                color = BentoTextSecondary,
                maxLines = 1
            )
            if (album.isLocked) {
                Text(
                    text = "LOCKED",
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    color = BentoAccent
                )
            }
        }
    }
}
