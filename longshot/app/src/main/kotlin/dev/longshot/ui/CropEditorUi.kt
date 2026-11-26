package dev.longshot.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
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
import androidx.compose.ui.res.stringResource
import dev.longshot.R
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
    /** Which line the next drag moves. Chosen explicitly, never guessed. */
    activeEdge: CropEdge = CropEdge.Top,
    onActiveEdgeChange: (CropEdge) -> Unit = {},
    /** Edges this screen may edit: top on the first, bottom on the last, both between. */
    allowedEdges: Set<CropEdge> = setOf(CropEdge.Top, CropEdge.Bottom),
) {
    // Measured preview size, so the drag math uses exactly the size the Canvas
    // draws into. Guessing from constraints produced a mapping that disagreed with
    // what was on screen.
    // The drag lambda outlives a recomposition, so it must read the CURRENT values.
    // Capturing `top`/`bottom` directly meant every drag wrote back the value from
    // when the gesture handler was created, which is why a drag toward the bottom
    // line left the crop at zero.
    val currentTop by androidx.compose.runtime.rememberUpdatedState(top)
    val currentBottom by androidx.compose.runtime.rememberUpdatedState(bottom)
    val currentEdge by androidx.compose.runtime.rememberUpdatedState(activeEdge)

    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val fit = remember(boxSize, bitmap.width, bitmap.height) {
        PreviewFit.of(boxSize, bitmap.width, bitmap.height)
    }

    Box(
        modifier
            .fillMaxWidth()
            .height(420.dp)
            .onSizeChanged { boxSize = it },
    ) {
        ComposeImage(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "Screen to crop",
            modifier = Modifier.fillMaxSize(),
            // Fit, not FillWidth: FillWidth scales by width only, so a 1080x2400
            // screen in a ~1080x1100 box becomes 4536 px tall and is clipped — the
            // user sees only the top quarter and the bottom crop line is never on
            // screen. Fit keeps the whole screen visible, which is the point of a
            // crop editor.
            contentScale = ContentScale.Fit,
        )

        // Dim the rows that will be dropped, so the cut is unambiguous.
        Canvas(Modifier.fillMaxSize()) {
            val offX = fit.offsetX
            val offY = fit.offsetY
            val imgW = fit.width
            val imgH = fit.height
            val topY = offY + top * fit.rowsPerPx
            val botY = offY + (bitmap.height - bottom) * fit.rowsPerPx
            drawRect(
                Color(0xC0000000), Offset(offX, offY),
                androidx.compose.ui.geometry.Size(imgW, (topY - offY).coerceAtLeast(0f)),
            )
            drawRect(
                Color(0xC0000000), Offset(offX, botY),
                androidx.compose.ui.geometry.Size(imgW, (offY + imgH - botY).coerceAtLeast(0f)),
            )
            // The two lines are drawn in different colours so a mismatch with the
            // labels below is immediately obvious.
            drawLine(
                Color(0xFF00E676), Offset(offX, topY), Offset(offX + imgW, topY),
                strokeWidth = 5f,
            )
            drawLine(
                Color(0xFFFF1744), Offset(offX, botY), Offset(offX + imgW, botY),
                strokeWidth = 5f,
            )
        }

        // One drag surface for the whole image, deciding which line to move from
        // the finger's starting position. Two half-height boxes (one per line) did
        // not work: the halves are laid out over a letterboxed image, so a drag
        // that started inside the image could land outside the layer that owns the
        // line, and nothing moved.
        Box(
            Modifier
                .fillMaxSize()
                // Key on the image and the editable set only. Keying on
                // top/bottom restarted the detector mid-gesture; reading them from
                // stale closures then wrote back old values.
                .pointerInput(bitmap.width, bitmap.height, allowedEdges, fit) {
                    var startTop = 0
                    var startBottom = 0
                    var accum = 0f
                    detectDragGestures(
                        onDragStart = {
                            startTop = currentTop
                            startBottom = currentBottom
                            accum = 0f
                        },
                    ) { change, drag ->
                        change.consume()
                        accum += drag.y
                        if (!allowedEdges.contains(currentEdge)) return@detectDragGestures
                        val rows = (accum * fit.rowsPerPx).roundToInt()
                        // Dragging DOWN reveals less top and less bottom, so the
                        // top crop grows and the bottom crop shrinks by the same
                        // amount. Both are clamped by the view model.
                        if (currentEdge == CropEdge.Top) onTopChange(startTop + rows)
                        else onBottomChange(startBottom - rows)
                    }
                },
        )

    }

    // The selector lives here, not in the caller: three attempts to render it from
    // EditorScreen produced nothing on the device while everything inside this
    // composable renders reliably. Keeping it here is the isolation result.
    for (e in allowedEdges) {
        val isActive = e == activeEdge
        val label = stringResource(
            if (e == CropEdge.Top) R.string.crop_edge_top else R.string.crop_edge_bottom
        )
        val click = { onActiveEdgeChange(e) }
        if (isActive) {
            androidx.compose.material3.Button(
                onClick = click,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.crop_edge_selected, label)) }
        } else {
            androidx.compose.material3.OutlinedButton(
                onClick = click,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(label) }
        }
    }
    Text(
        stringResource(
            R.string.crop_keep_hint,
            bitmap.height - top - bottom,
            bitmap.height,
            top,
            bottom,
        ),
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
    // Same geometry rule as the crop editor: derive where the image lands from the
    // measured size, or the seam lines are drawn at rows that are not where the
    // seams are. `previewH / bitmap.height` ignored the letterboxing and the fact
    // that a 3888-row image does not fill a 520dp box by width.
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val fit = remember(boxSize, bitmap.width, bitmap.height) {
        PreviewFit.of(boxSize, bitmap.width, bitmap.height)
    }

    Column(modifier) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(520.dp)
                .background(Color(0xFF101010))
                .onSizeChanged { boxSize = it },
        ) {
            ComposeImage(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = stringResource(R.string.preview_desc_seam),
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
            Canvas(Modifier.fillMaxSize()) {
                for (s in seams) {
                    val y = fit.offsetY + s.atRow * fit.rowsPerPx
                    drawLine(
                        if (s.isProblem) Color(0xFFFF1744) else Color(0xFF00E676),
                        Offset(fit.offsetX, y), Offset(fit.offsetX + fit.width, y),
                        strokeWidth = if (s.isProblem) 6f else 3f,
                    )
                }
            }
        }

        if (seams.isNotEmpty()) {
            Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for (s in seams) {
                    Text(
                        (if (s.isProblem) "▲ " else "· ") + seamLabel(s),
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
    onRemove: (() -> Unit)?,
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
                        append(stringResource(R.string.rows_kept, usedRows))
                        if (isFirst) append(stringResource(R.string.screen_first))
                        if (isLast) append(stringResource(R.string.screen_last))
                        if (userEdited) append(stringResource(R.string.screen_edited))
                    },
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            TextButton(onClick = onSelect) { Text(stringResource(R.string.action_crop)) }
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
data class PreviewFit(
    val offsetX: Float,
    val offsetY: Float,
    val width: Float,
    val height: Float,
    val rowsPerPx: Float,
) {
    companion object {
        /** ContentScale.Fit geometry for [srcW]x[srcH] inside [box]. */
        fun of(box: IntSize, srcW: Int, srcH: Int): PreviewFit {
            if (box.width <= 0 || box.height <= 0 || srcW <= 0 || srcH <= 0) {
                return PreviewFit(0f, 0f, 0f, 0f, 1f)
            }
            val scale = minOf(box.width.toFloat() / srcW, box.height.toFloat() / srcH)
            val w = srcW * scale
            val h = srcH * scale
            return PreviewFit(
                offsetX = (box.width - w) / 2f,
                offsetY = (box.height - h) / 2f,
                width = w,
                height = h,
                // rows per preview px: the whole image spans `h` pixels
                rowsPerPx = if (h > 0f) srcH / h else 1f,
            )
        }
    }
}

/** Which boundary a drag edits. */
enum class CropEdge { Top, Bottom }


/** Localized legend line for one seam. */
@Composable
private fun seamLabel(s: SeamUi): String = when (s.status) {
    PairStatus.Ok -> stringResource(R.string.seam_label_ok, s.index, s.overlap)
    PairStatus.OverlapTooSmall ->
        stringResource(R.string.seam_label_too_small, s.index, s.overlap, s.overlapMin)
    PairStatus.SuspectedMissingScreen -> stringResource(R.string.seam_label_missing, s.index)
    PairStatus.DuplicateFrame -> stringResource(R.string.seam_label_duplicate, s.index)
    PairStatus.Unreliable -> stringResource(R.string.seam_label_unreliable, s.index)
    PairStatus.LowTexture -> stringResource(R.string.seam_label_low_texture, s.index)
    PairStatus.RangesLeaveNoOverlap -> stringResource(R.string.seam_label_crop_removed, s.index)
}

/**
 * Localized name for a result flag.
 *
 * The flag KEYS are the contract (they go into log lines and export metadata and
 * must stay stable and untranslated); only the display text is localized.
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
