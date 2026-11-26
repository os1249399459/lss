package dev.longshot.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.longshot.core.PairStatus
import kotlin.math.roundToInt
import androidx.compose.foundation.Image as ComposeImage

/**
 * Drag a horizontal line over a screen to set how much of the top or bottom to
 * keep.
 *
 * A slider would be simpler, but a line is what the user is actually looking at:
 * "cut here, below the status bar" is a drag, not a percentage. The preview shows
 * the exact row cut and the resulting retained height, so the value is never
 * abstract.
 */
@Composable
fun CropLineEditor(
    bitmap: Bitmap,
    top: Int,
    bottom: Int,
    onTopChange: (Int) -> Unit,
    onBottomChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxWidth().height(420.dp)) {
        // Convert preview px <-> screen rows. The image is FitWidth, so its drawn
        // height is width * aspect; using the box height instead put the crop
        // lines off the image on every screen narrower than the box.
        val boxW = constraints.maxWidth.toFloat()
        val drawnH = boxW * bitmap.height / bitmap.width
        // Rows per preview pixel. Held in a val so both the Canvas drawing and the
        // drag math use exactly the same mapping.
        val rowsPerPx = bitmap.height / drawnH
        ComposeImage(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "Screen to crop",
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.FillWidth,
        )

        // Dim the rows that will be dropped, so the cut is unambiguous.
        Canvas(Modifier.fillMaxSize()) {
            // ContentScale.FillWidth letterboxes the image: its drawn height is
            // width * aspect, which can be shorter than the box. Anchoring the
            // lines to `size.height` put them off the image entirely.
            val topY = top * rowsPerPx
            val botY = (bitmap.height - bottom) * rowsPerPx
            drawRect(
                Color(0xB3000000), Offset(0f, 0f),
                androidx.compose.ui.geometry.Size(size.width, topY),
            )
            drawRect(
                Color(0xB3000000), Offset(0f, botY),
                androidx.compose.ui.geometry.Size(size.width, (drawnH - botY).coerceAtLeast(0f)),
            )
            // The two lines are drawn in different colours so a mismatch with the
            // labels below is immediately obvious.
            drawLine(Color(0xFF4CAF50), Offset(0f, topY), Offset(size.width, topY), strokeWidth = 4f)
            drawLine(Color(0xFFFF5252), Offset(0f, botY), Offset(size.width, botY), strokeWidth = 4f)
        }

        // One drag surface for the whole image, deciding which line to move from
        // the finger's starting position. Two half-height boxes (one per line) did
        // not work: the halves are laid out over a letterboxed image, so a drag
        // that started inside the image could land outside the layer that owns the
        // line, and nothing moved.
        Box(
            Modifier
                .fillMaxSize()
                // Key on the image only. Keying on `top`/`bottom` restarted the
                // gesture detector on every change, so a 240 px drag moved the crop
                // by one row: each recomposition cancelled the in-flight drag and
                // only the last small delta was applied. The accumulated delta below
                // is what makes the drag continuous.
                .pointerInput(bitmap.width, bitmap.height) {
                    var draggingTop = false
                    var startTop = 0
                    var startBottom = 0
                    var accum = 0f
                    detectDragGestures(
                        onDragStart = { start ->
                            val topY = top * rowsPerPx
                            val botY = (bitmap.height - bottom) * rowsPerPx
                            draggingTop = kotlin.math.abs(start.y - topY) <=
                                kotlin.math.abs(start.y - botY)
                            startTop = top
                            startBottom = bottom
                            accum = 0f
                        },
                    ) { change, drag ->
                        change.consume()
                        accum += drag.y
                        val rows = (accum * rowsPerPx).roundToInt()
                        if (draggingTop) onTopChange(startTop + rows)
                        else onBottomChange(startBottom - rows)
                    }
                },
        )
    }

    Text(
        "keep ${bitmap.height - top - bottom} of ${bitmap.height} rows" +
            "  (top $top, bottom $bottom)",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(top = 4.dp),
    )
}

/**
 * The composed long image with a line at every seam.
 *
 * Seams that could not be trusted are red, and a legend says why: that is the
 * whole point of showing them, since a clean-looking seam that silently skipped a
 * screen is worse than a visible red one.
 */
@Composable
fun SeamPreview(
    bitmap: Bitmap,
    seams: List<SeamUi>,
    modifier: Modifier = Modifier,
) {
    val previewH = 520f
    val scale = previewH / bitmap.height.coerceAtLeast(1)

    Column(modifier) {
        Box(Modifier.fillMaxWidth().height(520.dp).background(Color(0xFF101010))) {
            ComposeImage(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "Stitched preview with seams",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.FillWidth,
            )
            Canvas(Modifier.fillMaxSize()) {
                for (s in seams) {
                    val y = s.atRow * scale
                    drawLine(
                        if (s.isProblem) Color(0xFFFF1744) else Color(0xFF00E676),
                        Offset(0f, y), Offset(size.width, y),
                        strokeWidth = if (s.isProblem) 6f else 3f,
                    )
                }
            }
        }

        if (seams.isNotEmpty()) {
            Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for (s in seams) {
                    Text(
                        (if (s.isProblem) "▲ " else "· ") + s.label,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (s.isProblem) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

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
    onRemove: () -> Unit,
    onSelect: () -> Unit,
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
                        append("$usedRows rows kept")
                        if (isFirst) append(" · first (top crop)")
                        if (isLast) append(" · last (bottom crop)")
                        if (userEdited) append(" · edited")
                    },
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            TextButton(onClick = onSelect) { Text("Crop") }
            TextButton(onClick = onMoveUp, enabled = index > 0) { Text("↑") }
            TextButton(onClick = onMoveDown, enabled = true) { Text("↓") }
            TextButton(onClick = onRemove, enabled = canRemove) { Text("✕") }
        }
    }
}

/** The failure banner that must accompany a result with any named problem. */
@Composable
fun FlagsBanner(flags: List<String>, onConfirm: (() -> Unit)?) {
    if (flags.isEmpty()) return
    Card(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = RoundedCornerShape(8.dp),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "This result is marked:",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
            )
            for (f in flags) {
                Text("• " + f.replace('_', ' '), color = MaterialTheme.colorScheme.error)
            }
            if (onConfirm != null) {
                Button(onClick = onConfirm) { Text("I understand — export anyway") }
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
