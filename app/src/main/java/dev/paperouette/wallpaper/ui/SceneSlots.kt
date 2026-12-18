package dev.paperouette.wallpaper.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ImageNotSupported
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.paperouette.wallpaper.data.CatalogSnapshot
import dev.paperouette.wallpaper.data.ImageSource
import dev.paperouette.wallpaper.data.PaperouetteSettings
import dev.paperouette.wallpaper.data.Preset
import dev.paperouette.wallpaper.model.Remix

/**
 * The saved Scenes: a tap fills an empty slot with what is on the stage, or puts back what a full
 * one holds.
 *
 * Every slot is always drawn, empty ones included, because the empty ones are the way to save — a
 * separate button would have to ask which slot it meant. Replacing and deleting are behind a hold
 * and then a button in place, like removing an import: the app has no dialogs, and a tap that
 * overwrote a Scene meant to be loaded could not be taken back.
 */
@Composable
fun SceneSlots(
    presets: List<Preset?>,
    catalogue: CatalogSnapshot,
    settings: PaperouetteSettings,
    activeRemixId: String,
    resolveArtwork: (String) -> ImageSource,
    onSave: (Int) -> Unit,
    onApply: (Int) -> Unit,
    onDelete: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var managing by remember { mutableStateOf<Int?>(null) }
    Column(modifier.fillMaxWidth().testTag("scenes")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            PaperouetteSectionLabel("Scenes", top = 0.dp)
            Spacer(Modifier.weight(1f))
            Text(
                if (presets.all { it == null }) {
                    "Tap to save what's on the stage"
                } else {
                    "Hold one to replace or delete it"
                },
                modifier = Modifier.padding(bottom = 6.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            presets.forEachIndexed { slot, preset ->
                SceneSlot(
                    name = "Scene ${slot + 1}",
                    filled = preset != null,
                    artwork = preset?.let { catalogue.remixOrNull(it.remixId) },
                    selected = preset?.isShowing(activeRemixId, settings) == true,
                    managing = managing == slot,
                    resolveArtwork = resolveArtwork,
                    onClick = {
                        managing = null
                        if (preset == null) onSave(slot) else onApply(slot)
                    },
                    onHold = { managing = if (managing == slot) null else slot },
                    modifier = Modifier.weight(1f).testTag("scene_$slot"),
                )
            }
        }
        val managed = managing?.takeIf { presets.getOrNull(it) != null }
        if (managed != null) {
            Row(
                Modifier.fillMaxWidth().padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PaperouetteGhostAction(
                    label = "Replace",
                    icon = Icons.Outlined.Refresh,
                    modifier = Modifier.testTag("scene_replace"),
                ) {
                    managing = null
                    onSave(managed)
                }
                PaperouetteGhostAction(
                    label = "Delete",
                    icon = Icons.Outlined.Delete,
                    modifier = Modifier.testTag("scene_delete"),
                ) {
                    managing = null
                    onDelete(managed)
                }
            }
        }
    }
}

/**
 * One slot. The number is what tells two Scenes of the same artwork apart, since the tile shows
 * the artwork and not the dim or the centre that was set on it.
 *
 * [artwork] is null for an empty slot, and also for a full one whose import has been removed. That
 * one keeps its place rather than emptying itself: an import's ids come from its content, so
 * bringing the same pack back makes the Scene work again.
 */
@Composable
private fun SceneSlot(
    name: String,
    filled: Boolean,
    artwork: Remix?,
    selected: Boolean,
    managing: Boolean,
    resolveArtwork: (String) -> ImageSource,
    onClick: () -> Unit,
    onHold: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val description = when {
        !filled -> "$name, empty"
        artwork == null -> "$name, artwork missing"
        else -> "$name, ${artwork.label}"
    }
    Column(
        modifier
            .clip(MaterialTheme.shapes.small)
            .combinedClickable(
                role = Role.Button,
                onClickLabel = if (filled) "Load" else "Save what's on the stage",
                onLongClickLabel = if (filled) "Replace or delete" else null,
                onLongClick = if (filled) onHold else null,
                onClick = onClick,
            )
            .semantics {
                this.selected = selected
                contentDescription = description
            },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (artwork != null) {
            ArtworkThumbnail(
                source = resolveArtwork(artwork.previews.thumb),
                loadingColor = artwork.colors.loadingColor,
                selected = selected,
                contentDescription = null,
                modifier = Modifier.fillMaxWidth().aspectRatio(1f).clearAndSetSemantics {},
            )
        } else {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .border(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant,
                        MaterialTheme.shapes.small,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (filled) Icons.Outlined.ImageNotSupported else Icons.Outlined.Add,
                    null,
                    Modifier.size(22.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            name,
            modifier = Modifier.padding(top = 6.dp, bottom = 2.dp).clearAndSetSemantics {},
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (selected || managing) FontWeight.Bold else FontWeight.Normal,
            color = when {
                selected -> MaterialTheme.colorScheme.primary
                managing -> MaterialTheme.colorScheme.onSurface
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
