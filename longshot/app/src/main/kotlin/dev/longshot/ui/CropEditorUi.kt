package dev.longshot.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import dev.longshot.R
import dev.longshot.core.PairStatus
import androidx.compose.foundation.Image as ComposeImage

/**
 * Drag a horizontal line over a screen to set how much of the top or bottom to
 * keep.
 *
 * A slider would be simpler, but a line is what the user is actually looking at:
 * "cut here, below the status bar" is a drag, not a percentage. The preview shows
 * the exact row cut and the resulting retained height, so the value is never
 * abstract.

/** One row in the screen list, with reorder / delete controls. */
@Composable
fun ScreenRow(
    index: Int,
    label: String,
    usedRows: Int,
    userEdited: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    canRemove: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: (() -> Unit)?,
) {
    Card(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("${index + 1}.", Modifier.width(28.dp), fontWeight = FontWeight.SemiBold)
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodySmall)
                Text(
                    buildString {
                        append(stringResource(R.string.rows_kept, usedRows))
                        if (isFirst) append(stringResource(R.string.screen_first))
                        if (isLast) append(stringResource(R.string.screen_last))
                        if (userEdited) append(stringResource(R.string.screen_edited))
                    },
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            TextButton(onClick = onMoveUp, enabled = index > 0) { Text("↑") }
            TextButton(onClick = onMoveDown, enabled = true) { Text("↓") }
            // Hidden when null: P8.2 parks the delete flow.
            if (onRemove != null) {
                TextButton(onClick = onRemove, enabled = canRemove) { Text("✕") }
            }
        }
    }
}

/** The failure banner that must accompany a result with any named problem. */
@Composable
fun FlagsBanner(flags: List<String>, onConfirm: (() -> Unit)?) {
    // Render whenever there is something to say. The policy-unavailable case has no
    // stitch flags but still needs the confirmation button, and returning early on
    // an empty flag list hid it — leaving an "Confirm above to export" button with
    // nothing above to confirm.
    if (flags.isEmpty() && onConfirm == null) return
    Card(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = RoundedCornerShape(8.dp),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(
                    if (flags.isEmpty()) R.string.flags_title_check_missing
                    else R.string.flags_title_marked
                ),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
            )
            for (f in flags) {
                Text("• " + flagLabel(f), color = MaterialTheme.colorScheme.error)
            }
            if (onConfirm != null) {
                Button(onClick = onConfirm) { Text(stringResource(R.string.action_understood)) }
            }
        }
    }
}

/** Convenience for the status line. */
fun PairStatus.shortLabel(): String = when (this) {
    PairStatus.Ok -> "ok"
    PairStatus.OverlapTooSmall -> "overlap too small"
    PairStatus.SuspectedMissingScreen -> "missing screen"
    PairStatus.Unreliable -> "unreliable"
    PairStatus.DuplicateFrame -> "duplicate"
    PairStatus.LowTexture -> "low texture"
    PairStatus.RangesLeaveNoOverlap -> "crop broke seam"
}

/**
 * Where the image actually lands inside its preview box, and how many screen rows
 * one preview pixel covers.
 *
 * A single object for drawing and for dragging: when these two computed the mapping
 * separately they disagreed, and the crop lines were drawn outside the visible
 * image while a drag moved the crop by the wrong number of rows.
 */
@Composable
private fun flagLabel(key: String): String = when (key) {
    "truncated" -> stringResource(R.string.flag_truncated)
    "unreliable" -> stringResource(R.string.flag_unreliable)
    "overlap_too_small" -> stringResource(R.string.flag_overlap_too_small)
    "suspected_missing_screen" -> stringResource(R.string.flag_suspected_missing_screen)
    "duplicate_frame" -> stringResource(R.string.flag_duplicate_frame)
    "low_texture" -> stringResource(R.string.flag_low_texture)
    "ranges_leave_no_overlap" -> stringResource(R.string.flag_ranges_leave_no_overlap)
    else -> key.replace('_', ' ')
}
